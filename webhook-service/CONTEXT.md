# CONTEXT - webhook-service

The shared rules, ports, build order and the run are in the root [`CONTEXT.md`](../CONTEXT.md). The gateway it talks to
is described in [`fake-payment-provider/CONTEXT.md`](../fake-payment-provider/CONTEXT.md); its design decisions on the
integration (who knows the gateway, why a separate service) are in §1 there.

## 1. What it is

The platform's integration with the payment gateway, in both directions, and the only service that knows the gateway
(an Anti-Corruption Layer: the gateway's format is translated in one place):

- **to the gateway:** `DepositRequested` / `WithdrawalRequested` from Kafka → `POST /api/v1/transactions` /
  `POST /api/v1/payouts` of the gateway → a refusal at once becomes `DepositFailed` / `WithdrawalFailed`;
- **from the gateway:** its signed webhook on `/webhook/transaction`, `/webhook/payout` → `*Completed` / `*Failed` in
  Kafka → **200** to the gateway.

**No database.** It keeps nothing of its own; Kafka is where its state lives: the committed offset says "this request
was handled", a confirmed event says "this outcome was handed over". Money and statuses belong to transaction-service
(wallets, transactions) and to the gateway (its operations).

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Kafka, Avro, Resilience4j circuit breaker, Gradle per module |
| Port | 8089 |
| Package | `com.dezxxx.webhook` |
| Gateway client | `fake-payment-provider-client` from Nexus, generated from the gateway's OpenAPI (`TransactionsApi`, `PayoutsApi`) on `RestClient` |
| Events | `transaction-events` from Nexus (the Avro classes and `EventTopics` of transaction-service) |

| Package / class | Does |
|---|---|
| `kafka/BankRequestConsumer` | reads `deposit-requested`, `withdrawal-requested`; hands each event to the adapter |
| `adapter/FakePaymentProviderAdapter` | the scenario: call the gateway through the breaker, classify the answer, publish the outcome |
| `mapper/FakePaymentProviderMapper` | event → gateway request, gateway webhook → event, both ways; `externalId` = our `transactionId`, `metadata.userId` = `user_uid` |
| `kafka/OutcomeKafkaProducer` | `sendAndAwaitAck`: returns only after Kafka confirmed the event |
| `config/KafkaConfig` | retries and their pauses per failure, the dead letters, `PROVIDER_UNAVAILABLE` |
| `config/BankClientConfig` | `RestClient` with Basic Auth and timeouts, the `bank` breaker, the gateway clients |
| `security/WebhookSignatureFilter` | body limit and HMAC signature on the raw bytes, before any DTO |
| `rest/FakePaymentProviderAdapterRestControllerV1` | `/webhook/transaction`, `/webhook/payout`: our ids are UUIDs → adapter → 200 |
| `exception/GlobalExceptionHandler` | `{error, message}` bodies: 400, 503, 500 |
| `metrics/WebhookMetrics` | the counters of §7 |

The webhook endpoints are written by hand: the gateway's `WebhooksApi` in the client jar is a client
(`@PostExchange`), not a server interface. There is no Swagger: the only caller is the gateway, its contract is the
gateway's `StatusUpdate`.

## 2. To the gateway: a request from Kafka

1. `BankRequestConsumer` reads the event (`ack-mode: record`, the offset is committed only after the handler returns).
2. The mapper builds the request: deposit `amount` = the event's `total` (amount + fee: the card is charged with the fee),
   `method: CARD`; withdrawal `amount`; `externalId` = `transactionId`, `notificationUrl` =
   `WEBHOOK_PUBLIC_URL/webhook/transaction|payout`, `metadata.userId`.
3. The call goes through the `bank` circuit breaker.
4. The answer decides (decision 11 of the module: **do we know the gateway created nothing?**):

| Gateway answer | Means | What happens |
|---|---|---|
| 201 / 200 | accepted (200 = the same `externalId` again, the existing operation) | nothing is published, the outcome comes by webhook |
| 400 | considered and refused | `*Failed` at once, reason `error: message` of the gateway (cut to 256 characters) |
| 401, connection refused or not made in time, the breaker open | the gateway did not take the request | `BankUnavailableException`: growing pauses (1 s doubling to 30 s, 8 retries, about 2 minutes), then `*Failed` reason `PROVIDER_UNAVAILABLE: the bank did not accept the request` |
| 5xx, read timeout, a broken connection | **the gateway may have created it** | `BankOutcomeUnknownException`: the same request again (20 retries, 30 s apart, about 10 minutes), then `<topic>-dlt` and an alert, **never `*Failed`** |
| an unreadable message, any other error | will not heal by itself | `<topic>-dlt` at once |

Why a 5xx never ends as `FAILED`: the card may already be charged; the gateway's later `SUCCESS` would meet a
`FAILED` transaction that transaction-service no longer changes - money lost. The repeat is safe because the gateway is
idempotent on `externalId` (`UNIQUE (merchant_id, external_id)`: a second request returns the first operation).

**The breaker opening during an unknown outcome.** A deposit gets 500, the breaker opens during its retries, the next
retry is "not called" - by itself that reads "nothing created". The adapter remembers every `transactionId` whose call
got a 5xx or a timeout (`outcomeUnknown`, an in-memory set); when the retries end on "unavailable", such a request goes
to the dead letters instead of `PROVIDER_UNAVAILABLE`. The mark is dropped on any clear answer and when the retries
end. It lives in memory: a restart in the middle of such a series loses it, and the request starts over as new.
Production would keep the mark in a table. Rejected: treating every open breaker as unknown - a gateway that is simply
down (refused connections open the breaker too) would send every new deposit to the dead letters after ten minutes
instead of `PROVIDER_UNAVAILABLE` after two.

**How "not made" is told from "unknown".** `ResourceAccessException` with a `ConnectException` anywhere in its cause
chain (the JDK client wraps one more exception inside it) → unavailable; otherwise unknown. The read timeout of Spring's
JDK request factory is counted from the start of the request, the connection included: it must stay longer than the
connect timeout (2 s and 10 s), or a slow refusal is classified as unknown.

**Pauses and Kafka.** `DefaultErrorHandler` seeks back and redelivers after each pause; one pause and one call fit far
below `max.poll.interval.ms`. The partition waits while a message is retried. The default back-off of the handler is
`FixedBackOff(0, 1)` and is never used: with a default of no retries spring-kafka goes straight to the recoverer and
never asks `setBackOffFunction`.

**Dead letters.** `deposit-requested-dlt`, `withdrawal-requested-dlt` (1 partition, created by this service: the
requested topics belong to transaction-service). Nothing reads them; the alert says something is there, support checks
the operation at the gateway by `externalId` and publishes the event again to the original topic (a repeat is safe).

## 3. From the gateway: a webhook

1. `WebhookSignatureFilter` (Spring Security, chain `/webhook/**`) reads at most `webhook.receiver.max-body-size`
   (64 KB): more → **400** `VALIDATION_ERROR` "Body is larger than 64KB", read no further.
2. HMAC-SHA256 of the raw bytes with `PROVIDER_WEBHOOK_SECRET`, hex, constant-time compare with `X-Signature`: wrong or
   missing → **401** `UNAUTHORIZED` "Wrong signature". Before any DTO: an unsigned body is never parsed.
3. The controller: `@Valid` `StatusUpdate` (`id`, `status` SUCCESS | FAILED required); `externalId` and
   `metadata.userId` must be UUIDs, otherwise **400** naming the field.
4. The adapter maps it to `DepositCompleted` / `DepositFailed` (transaction) or `WithdrawalCompleted` /
   `WithdrawalFailed` (payout), key `transactionId`.
5. `sendAndAwaitAck`: **200** only after Kafka confirmed the event. Kafka not confirming within
   `webhook.kafka.send-timeout` (10 s) → **503** `SERVICE_UNAVAILABLE` "Kafka is unavailable, send the webhook again":
   the gateway keeps the webhook undelivered and repeats it.

Any other path → **403** (chain 2: only `/actuator/health/**`, `info`, `prometheus`, `metrics/**` are open).

**Delivery guarantee.** The module-3 stub read and wrote Kafka in one Kafka transaction. Here an HTTP call to the
gateway sits between the two topics and cannot join a Kafka transaction, so every step is at-least-once plus
idempotent: the offset only after the gateway answered; the gateway's create by `externalId`; 200 only after the Kafka
ack (the gateway repeats otherwise); transaction-service applies an outcome with `WHERE status = 'PENDING'`, a repeat
changes 0 rows.

## 4. Errors

Body `{error, message}` - the gateway's shape, not RFC 9457: the only reader is the gateway.

| Status | `error` | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | body over the limit, not JSON, unknown status, a missing field, `externalId` / `metadata.userId` not a UUID |
| 401 | `UNAUTHORIZED` | wrong or missing signature |
| 403 | - | a path outside `/webhook/**` and the infrastructure |
| 503 | `SERVICE_UNAVAILABLE` | Kafka did not confirm the outcome |
| 500 | `INTERNAL_ERROR` | anything unexpected |

5xx are logged at ERROR, 4xx at WARN. Every gateway failure on the request side logs a WARN with the exception
(unavailable, unknown), so a failing gateway is visible before the dead letters.

## 5. Security

- Inbound: only the gateway's HMAC signature; no Keycloak (the gateway is a foreign system, it has no token of ours).
- Outbound: Basic Auth with the platform's merchant at the gateway (`PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY`).
- The merchant is issued by the gateway: on an empty gateway database the gateway admin calls
  `POST /api/v1/merchants`, the three values go into `.env`, webhook-service is restarted (decision 13). The secrets are
  never generated by the platform. Production: Vault or a Kubernetes Secret.
- webhook-service calls no other platform service and holds no Keycloak client: it talks only to Kafka and the gateway.

## 6. Configuration

| Property | Default | Meaning |
|---|---|---|
| `webhook.bank.url` | `PROVIDER_URL` | the gateway |
| `webhook.bank.merchant-id`, `secret-key`, `webhook-secret` | `.env` | the platform's merchant; empty values fail the start (`@NotBlank`) |
| `webhook.bank.connect-timeout` / `read-timeout` | 2 s / 10 s | read counts from the start of the request |
| `webhook.bank.deposit-method` | `CARD` | the method of deposits; payouts are `BANK_TRANSFER` at the gateway |
| `webhook.notification.*-url` | `WEBHOOK_PUBLIC_URL` + path | where the gateway sends the outcome |
| `webhook.receiver.max-body-size` | 64 KB | |
| `webhook.retry.unavailable` | 8 retries, 1 s → 30 s | before `PROVIDER_UNAVAILABLE` |
| `webhook.retry.unknown-outcome` | 20 retries, 30 s | before the dead letters |
| `webhook.kafka.send-timeout` | 10 s | the wait for the Kafka ack |
| `spring.kafka.producer.properties.max.block.ms` | 5 s | `send()` first waits for the topic's metadata up to this long (Kafka's default 60 s), only then the send timeout counts |
| `resilience4j.circuitbreaker.instances.bank` | window 10, from 5 calls, 50 %, open 30 s | records only 5xx and `ResourceAccessException`: a 400 or 401 is an answer, not a gateway failure |

## 7. Metrics, alerts, dashboard

| Meter | Tags | Counts |
|---|---|---|
| `webhook.bank.calls` | `operation` deposit / withdrawal, `result` accepted / refused / unavailable / unknown | every gateway call by its outcome |
| `webhook.bank.unavailable.failures` | `operation` | operations ended with `PROVIDER_UNAVAILABLE` |
| `webhook.rejected` | `reason` signature / body_too_large | refused webhooks |
| `webhook.events.dead.letter` | `topic` | requests sent to the dead letters |
| `resilience4j_circuitbreaker_state` | `name=bank` | the breaker |

Alerts (`infra/prometheus/alerts.yml`, group `webhook-service`): `BankUnavailableFailures` (critical),
`BankCircuitBreakerOpen` (critical, for 1 minute), `BankRequestDeadLetters`, `WebhookSignatureRejected`.
Dashboard `infra/grafana/dashboards/webhook-service.json`: gateway answers, webhooks by uri and status, the breaker,
outcomes published, consumer lag, JVM, the logs.

## 8. Tests

- `src/test/.../unit/` - one class of code, one test class with the same name + `Test`, neighbours mocked (42).
- `src/test/.../integration/` - the whole application, a real Kafka (Testcontainers `apache/kafka`, `mock://` Schema
  Registry), the gateway faked by `FakeBank` (a JDK `HttpServer` with queued answers and a call journal) over real HTTP;
  one class per interaction (21):
  - `BankRequestIT` - Kafka → gateway → Kafka: accepted, refused, 401 retries, read timeout repeats the same request,
    500 to the dead letters, an unreadable message;
  - `BankConnectionRefusedIT` - nothing listens at the gateway's address: `PROVIDER_UNAVAILABLE`;
  - `BankCircuitBreakerIT` - on the real breaker settings: 5xx open it, an open breaker sends nothing, 400 do not count,
    an unknown outcome stays unknown when the breaker opens;
  - `WebhookReceiveIT` - gateway → Kafka: signed SUCCESS / FAILED, wrong signature, validation, Kafka paused → 503,
    other paths 403.
- One context per IT class (`@DirtiesContext(AFTER_CLASS)`): two live contexts would consume the same topic in one
  group. The shared IT profile `breaker-never-opens` keeps the breaker out of the other classes.
- Counters are checked as "value before + 1": the registry lives as long as the context, the test order is not promised.
- JaCoCo line coverage at least 80 % (`./gradlew check`).

## 9. State

Done: the code of §1-§7, unit and integration tests green, the dashboard and the alerts, the Postman collection
`postman/webhook-service.postman_collection.json` (every refusal: signature, size, path, validation; the accepted path
runs through the individuals-api collection).

Next: the full stack run with the failure scenarios (gateway stopped or paused, webhook-service stopped, a wrong
signature) watched in Grafana, Kafka UI and Tempo; individuals-api integration tests for the deposit and the withdrawal
through the gateway.
