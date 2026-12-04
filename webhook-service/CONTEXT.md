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

**Database: a journal of every exchange with the gateway.** PostgreSQL `webhook-postgres`, tables created by Flyway
(`db/migration/V001__create_tables.sql`), rows are never deleted:

- `provider_calls` - one row per transaction (`transaction_id` is the key): what was sent (`request`, JSONB), the
  gateway's answer (`status`, `provider_operation_id`, `last_error`), `attempts`, and the flag
  `provider_may_have_created`, which only ever goes from false to true;
- `provider_webhooks` - one row per incoming webhook, rejected ones and repeats included: `path`, the raw `body` (NULL
  over 64 KB), `signature`, `signature_valid`, our `transaction_id`, `provider_operation_id` and `outcome` once parsed,
  `response_status`, `error`, `received_at`, `answered_at`. No foreign key to `provider_calls`: a webhook may come for a
  transaction we have no row for; they are linked by `transaction_id` (indexed).

Why a database: the decision after the retries - "did the gateway surely create nothing?" - needs facts that outlive a
restart, and support needs to see what was sent and what came back. Each fact has one owner: the gateway's operation is
the gateway's, the money and the transaction status are transaction-service's, what this service sent and received is
its own. Rejected: an in-memory mark of "the outcome is unknown" instead of a table - a restart in the middle of a
retry series loses it, and a following series of 401 ends as `PROVIDER_UNAVAILABLE` for an operation the gateway may
have created; keeping only unanswered calls and deleting the rest - support loses the history.

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Kafka, Avro, Spring Data JPA, Flyway, PostgreSQL 18, Resilience4j circuit breaker, Gradle per module |
| Port | 8089; the database `webhook-postgres` 5439 on the host |
| Package | `com.dezxxx.webhook` |
| Gateway client | `fake-payment-provider-client` from Nexus, generated from the gateway's OpenAPI (`TransactionsApi`, `PayoutsApi`) on `RestClient` |
| Events | `transaction-events` from Nexus (the Avro classes and `EventTopics` of transaction-service) |

| Package / class | Does |
|---|---|
| `kafka/BankRequestConsumer` | reads `deposit-requested`, `withdrawal-requested`; hands each event to the adapter |
| `adapter/FakePaymentProviderAdapter` | the scenario: a `provider_calls` row before the call, the call through the breaker, the answer into the row, the outcome to Kafka |
| `mapper/FakePaymentProviderMapper` | event → gateway request, gateway webhook → event, both ways; `externalId` = our `transactionId`, `metadata.userId` = `user_uid` |
| `kafka/OutcomeKafkaProducer` | `sendAndAwaitAck`: returns only after Kafka confirmed the event |
| `config/KafkaConfig` | retries and their pauses per failure; when they end, the decision by the `provider_calls` row: `PROVIDER_UNAVAILABLE` or the dead letters |
| `config/BankClientConfig` | `RestClient` with Basic Auth and timeouts, the `bank` breaker, the gateway clients |
| `security/WebhookSignatureFilter` | body limit and HMAC signature on the raw bytes, before any DTO; the `provider_webhooks` row and the answer written into it |
| `rest/FakePaymentProviderAdapterRestControllerV1` | `/webhook/transaction`, `/webhook/payout`: our ids are UUIDs → adapter → 200 |
| `entity/ProviderCall`, `ProviderWebhook` | the two tables; `ProviderCallStatus`, `ProviderOperation` (DEPOSIT, WITHDRAWAL) |
| `repository/ProviderCallRepository` | native SQL, each write its own short DB transaction: `startCall`, `markAccepted`, `markRefused`, `markNotReached`, `markOutcomeUnknown`, `markFailedAsUnavailable`, `markDeadLettered` |
| `repository/ProviderWebhookRepository` | `save` (received), `recordParsed`, `recordAnswer` |
| `exception/GlobalExceptionHandler` | `{error, message}` bodies: 400, 503, 500; leaves the message for the `provider_webhooks` row |
| `metrics/WebhookMetrics` | the counters of §7 |

The webhook endpoints are written by hand: the gateway's `WebhooksApi` in the client jar is a client
(`@PostExchange`), not a server interface. There is no Swagger: the only caller is the gateway, its contract is the
gateway's `StatusUpdate`.

## 2. To the gateway: a request from Kafka

1. `BankRequestConsumer` reads the event (`ack-mode: record`, the offset is committed only after the handler returns).
2. The adapter reads the `provider_calls` row. A repeated event never calls the gateway once the outcome is known:
   - `ACCEPTED` → nothing is done, the outcome comes by webhook;
   - `REFUSED` → `*Failed` is published again with the stored `last_error`;
   - `FAILED_UNAVAILABLE` → `*Failed PROVIDER_UNAVAILABLE` is published again (the earlier publish did not get the Kafka
     ack).

   A new call there could only do harm: after `ACCEPTED` it could end as "bank unavailable" and fail an operation the
   gateway holds; after `REFUSED` (a limit raised meanwhile) it could create an operation the platform already failed.
3. The mapper builds the request: deposit `amount` = the event's `total` (amount + fee: the card is charged with the fee),
   `method: CARD`; withdrawal `amount`; `externalId` = `transactionId`, `notificationUrl` =
   `WEBHOOK_PUBLIC_URL/webhook/transaction|payout`, `metadata.userId`.
4. `startCall`, its own DB transaction, committed before the call:

   ```sql
   INSERT INTO provider_calls (transaction_id, operation, request, status, attempts)
   VALUES (:transactionId, :operation, CAST(:request AS jsonb), 'CALLING', 1)
   ON CONFLICT (transaction_id) DO UPDATE SET
       provider_may_have_created = provider_calls.provider_may_have_created
                                   OR provider_calls.status NOT IN ('NOT_REACHED', 'REFUSED', 'FAILED_UNAVAILABLE'),
       status = 'CALLING', attempts = provider_calls.attempts + 1, updated_at = now()
   ```

   Only `NOT_REACHED`, `REFUSED` and `FAILED_UNAVAILABLE` prove the gateway created nothing. Any other row may have
   reached it: `CALLING` (the earlier call never finished - a crash, the database lost after the call), `UNKNOWN`,
   `DEAD_LETTERED` (support republished the event). The flag is set and never goes back.
5. The call goes through the `bank` circuit breaker, with no DB transaction open.
6. The answer decides (decision 11 of the module: **do we know the gateway created nothing?**) and is written to the
   row in its own DB transaction:

| Gateway answer | Means | Row | What happens |
|---|---|---|---|
| 201 / 200 | accepted (200 = the same `externalId` again, the existing operation) | `ACCEPTED`, `provider_operation_id` | nothing is published, the outcome comes by webhook |
| 400 | considered and refused | `REFUSED`, `last_error` | then `*Failed` at once, reason `error: message` of the gateway (cut to 256 characters) |
| 400 `IDEMPOTENCY_CONFLICT` | **the operation exists**: the gateway holds this `externalId` with other data (e.g. `notificationUrl` changed between attempts) | `UNKNOWN`, flag true, `last_error` | `ProviderIdempotencyConflictException`, no retries (the same request gets the same answer): `<topic>-dlt`, `DEAD_LETTERED`, **never `*Failed`**; the real outcome comes by the gateway's webhook |
| 401, connection refused or not made in time, the breaker open | this attempt did not reach the gateway | `NOT_REACHED`, or `UNKNOWN` when the flag is already true | `BankUnavailableException`: growing pauses (1 s doubling to 30 s, 8 retries, about 2 minutes) |
| 5xx, read timeout, a broken connection | **the gateway may have created it** | `UNKNOWN`, flag true | `BankOutcomeUnknownException`: the same request again (20 retries, 30 s apart, about 10 minutes) |
| an unreadable message, any other error | will not heal by itself | none | `<topic>-dlt` at once |

Why a 5xx never ends as `FAILED`: the card may already be charged; the gateway's later `SUCCESS` would meet a
`FAILED` transaction that transaction-service no longer changes - money lost. The repeat is safe because the gateway is
idempotent on `externalId` (`UNIQUE (merchant_id, external_id)`: a second request returns the first operation).

**When the retries end, the decision is read from the row** (the recoverer of `KafkaConfig`):

- flag false and status `NOT_REACHED` (or `FAILED_UNAVAILABLE`) → `FAILED_UNAVAILABLE` is written, then
  `*Failed PROVIDER_UNAVAILABLE: the bank did not accept the request` (a withdrawal gets its money back);
- anything else - the flag true, a row left in `CALLING`, no row → `<topic>-dlt` with the broker's ack, then
  `DEAD_LETTERED`, an alert, **never `*Failed`**.

So a deposit that got a 500 and then met an open breaker or a series of 401 goes to the dead letters: its first call may
have created the operation. Rejected: treating every open breaker as an unknown outcome - a gateway that is simply down
(refused connections open the breaker too) would send every new deposit to the dead letters after ten minutes instead of
`PROVIDER_UNAVAILABLE` after two.

**The status is written before the event is published**, for both endings that publish:

- `REFUSED` first: if Kafka then does not confirm, the message is read again and step 2 publishes the refusal again
  without calling the gateway. Publishing first would leave `CALLING`, the repeat would set the flag, and an operation
  the gateway refused would end in the dead letters.
- `FAILED_UNAVAILABLE` first: if the publish fails, the message is read again and step 2 publishes the failure again
  without calling the gateway. Publishing first and then losing the database would leave `NOT_REACHED`, and the next
  read would call the gateway for an operation transaction-service has already failed - the card could be charged for
  nothing.

**The database unavailable.** Recognised as `DataAccessException` or `TransactionException` (a lost connection fails
the DB transaction before any SQL runs) and given the long pauses of an unknown outcome.

- At step 2 or 4: the gateway is not called.
- At step 6: the message is read again; the row is still `CALLING`, so the next try counts as "may have created", and
  the gateway answers 200 by `externalId`.
- At the decision: no decision without the row - nothing is published, the message is read again.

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
the operation at the gateway by `externalId` (the row has the request that was sent) and publishes the event again to
the original topic. A repeat is safe: the gateway answers by `externalId`, and the flag of the row stays true, so this
transaction can never end as `PROVIDER_UNAVAILABLE`.

## 3. From the gateway: a webhook

1. `WebhookSignatureFilter` (Spring Security, chain `/webhook/**`) reads at most `webhook.receiver.max-body-size`
   (64 KB) and computes HMAC-SHA256 of the raw bytes with `PROVIDER_WEBHOOK_SECRET`, hex, constant-time compare with
   `X-Signature`. Before any DTO: an unsigned body is never parsed.
2. The `provider_webhooks` row is inserted (its own DB transaction): `path`, `body` (NULL over the limit), `signature`,
   `signature_valid`. The database unavailable → **503** `SERVICE_UNAVAILABLE` "The webhook was not recorded, send it
   again": nothing is parsed or published, the gateway repeats.
3. Over the limit → **400** `VALIDATION_ERROR` "Body is larger than 64KB", read no further. Wrong or missing signature
   → **401** `UNAUTHORIZED` "Wrong signature". Either answer is written to the row.
4. The controller: `@Valid` `StatusUpdate` (`id`, `status` SUCCESS | FAILED required); `externalId` and
   `metadata.userId` must be UUIDs, otherwise **400** naming the field.
5. The adapter writes `transaction_id`, `provider_operation_id`, `outcome` to the row (the database unavailable →
   **503**, nothing published) and maps the webhook to `DepositCompleted` / `DepositFailed` (transaction) or
   `WithdrawalCompleted` / `WithdrawalFailed` (payout), key `transactionId`.
6. `sendAndAwaitAck`: **200** only after Kafka confirmed the event. Kafka not confirming within
   `webhook.kafka.send-timeout` (10 s) → **503** `SERVICE_UNAVAILABLE` "Kafka is unavailable, send the webhook again":
   the gateway keeps the webhook undelivered and repeats it.
7. After the answer the filter writes `response_status`, `error` (the message `GlobalExceptionHandler` left in a request
   attribute) and `answered_at`. The database unavailable here → the answer stands (the outcome is already in Kafka),
   the row keeps no answer, ERROR in the log.

The filter writes the answer, not the controller: 400 and 503 are made by `GlobalExceptionHandler`, and only the filter
sees the final status of every answer.

Any other path → **403** (chain 2: only `/actuator/health/**`, `info`, `prometheus`, `metrics/**` are open).

**Delivery guarantee.** An HTTP call to the gateway sits between the two topics and cannot join a Kafka transaction,
so Kafka exactly-once does not apply; every step is at-least-once plus
idempotent: the offset only after the gateway answered; the gateway's create by `externalId`; 200 only after the Kafka
ack (the gateway repeats otherwise); transaction-service applies an outcome with `WHERE status = 'PENDING'`, a repeat
changes 0 rows. A repeated webhook is one more row in `provider_webhooks`.

## 4. Errors

Body `{error, message}` - the gateway's shape, not RFC 9457: the only reader is the gateway.

| Status | `error` | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | body over the limit, not JSON, unknown status, a missing field, `externalId` / `metadata.userId` not a UUID |
| 401 | `UNAUTHORIZED` | wrong or missing signature |
| 403 | - | a path outside `/webhook/**` and the infrastructure |
| 503 | `SERVICE_UNAVAILABLE` | Kafka did not confirm the outcome, or the database is unavailable |
| 500 | `INTERNAL_ERROR` | anything unexpected |

5xx are logged at ERROR, 4xx at WARN. Every gateway failure on the request side logs a WARN with the exception
(unavailable, unknown), so a failing gateway is visible before the dead letters.

## 5. Security

- Inbound: only the gateway's HMAC signature; no Keycloak (the gateway is a foreign system, it has no token of ours).
- Outbound: Basic Auth with the platform's merchant at the gateway (`PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY`).
- The merchant is issued by the gateway: on an empty gateway database the gateway admin calls
  `POST /api/v1/merchants`, the three values go into `.env`, webhook-service is restarted (decision 13). The secrets are
  never generated by the platform. Production: Vault or a Kubernetes Secret.
- webhook-service calls no other platform service and holds no Keycloak client: it talks only to Kafka, the gateway and
  its own database.
- The journal stores no secret: the request carries none (credentials go in the `Authorization` header), the
  `X-Signature` of a webhook is not a key.

## 6. Configuration

| Property | Default | Meaning |
|---|---|---|
| `spring.datasource.*` | `WEBHOOK_DB_HOST` / `PORT` / `NAME` / `USER` / `PASSWORD`, locally `localhost:5439/webhook` | the journal |
| `spring.jpa.hibernate.ddl-auto` | `validate` | the tables come from Flyway only |
| `webhook.bank.url` | `PROVIDER_URL` | the gateway |
| `webhook.bank.merchant-id`, `secret-key`, `webhook-secret` | `.env` | the platform's merchant; empty values fail the start (`@NotBlank`) |
| `webhook.bank.connect-timeout` / `read-timeout` | 2 s / 10 s | read counts from the start of the request |
| `webhook.bank.deposit-method` | `CARD` | the method of deposits; payouts are `BANK_TRANSFER` at the gateway |
| `webhook.notification.*-url` | `WEBHOOK_PUBLIC_URL` + path | where the gateway sends the outcome |
| `webhook.receiver.max-body-size` | 64 KB | |
| `webhook.retry.unavailable` | 8 retries, 1 s → 30 s | before the decision by the row |
| `webhook.retry.unknown-outcome` | 20 retries, 30 s | an unknown outcome, Kafka or the database unavailable; then the decision by the row |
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

- `src/test/.../unit/` - one class of code, one test class with the same name + `Test`, neighbours mocked (48).
- `src/test/.../integration/` - the whole application, a real Kafka and PostgreSQL (Testcontainers `apache/kafka`,
  `postgres:18.2`, `mock://` Schema Registry), the gateway faked by `FakeBank` (a JDK `HttpServer` with queued answers
  and a call journal) over real HTTP; one class per interaction (33):
  - `BankRequestIT` - Kafka → gateway → Kafka: accepted, refused, 401 retries, read timeout repeats the same request,
    500 to the dead letters, an unreadable message;
  - `BankConnectionRefusedIT` - nothing listens at the gateway's address: `PROVIDER_UNAVAILABLE`;
  - `BankCircuitBreakerIT` - on the real breaker settings: 5xx open it, an open breaker sends nothing, 400 do not count,
    an unknown outcome stays unknown when the breaker opens;
  - `ProviderCallJournalIT` - the `provider_calls` row: `ACCEPTED` with the request sent, `REFUSED` with the reason,
    `IDEMPOTENCY_CONFLICT` → the dead letters at once and no `DepositFailed`, a row left in `CALLING` and then only 401 → the dead letters and no `WithdrawalFailed`, 500 and then 401 → the dead
    letters, only 401 → `FAILED_UNAVAILABLE`, a repeat after `FAILED_UNAVAILABLE` does not call the gateway, a repeat
    after `ACCEPTED` with the gateway down calls nothing and publishes no `DepositFailed`, a repeat after `REFUSED`
    publishes the stored refusal without a call, a republished `DEAD_LETTERED` with the gateway down goes to the dead
    letters again;
  - `WebhookReceiveIT` - gateway → Kafka: signed SUCCESS / FAILED, wrong signature, validation, Kafka paused → 503,
    other paths 403;
  - `ProviderWebhookJournalIT` - the `provider_webhooks` row of an accepted webhook, a wrong signature, foreign ids, a
    body over the limit, a repeat (two rows).
- One context per IT class (`@DirtiesContext(AFTER_CLASS)`): two live contexts would consume the same topic in one
  group. The shared IT profile `breaker-never-opens` keeps the breaker out of the other classes.
- Counters are checked as "value before + 1": the registry lives as long as the context, the test order is not promised.
- JaCoCo line coverage at least 80 % (`./gradlew check`).

## 9. State

Done: the code of §1-§7 with the journal, unit and integration tests green, the dashboard and the alerts, the Postman
collection `postman/webhook-service.postman_collection.json` (every refusal: signature, size, path, validation; the
accepted path runs through the individuals-api collection). The journal is checked by the integration tests only: it
changes what the service writes, not what it answers.

Next: the full stack run with the failure scenarios (gateway stopped or paused, webhook-service stopped, a wrong
signature) watched in Grafana, Kafka UI and Tempo; individuals-api integration tests for the deposit and the withdrawal
through the gateway.
