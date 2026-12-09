# CONTEXT - webhook-service

The shared rules, ports, build order and the run are in the root [`CONTEXT.md`](../CONTEXT.md). The provider it hears
from is described in [`fake-payment-provider/CONTEXT.md`](../fake-payment-provider/CONTEXT.md); the service that calls
the provider is [`payment-service/CONTEXT.md`](../payment-service/CONTEXT.md).

## 1. What it is

The platform's door for the provider's notifications, one direction only: a signed notification on
`/webhook/transaction` (a deposit) or `/webhook/payout` (a withdrawal) becomes the event `PaymentStatusUpdated` in the
topic `payment.status.updated`, and only then the provider gets **200**. It calls nobody: not the provider, not another
platform service. It is the only place that knows the provider's notification format (an Anti-Corruption Layer on the
way in); payment-service is the only place that knows the provider's request format (the way out).

**One link for the whole payment chain: `externalId = paymentKey`.** transaction-service creates `paymentKey` at the
confirm, payment-service sends it to the provider as `externalId`, the provider returns it in the notification, and this
service puts it back into the event as `paymentKey` - the event's key and the field payment-service and
transaction-service find their row by. The name changes here only: `FakePaymentProviderMapper.paymentKeyOf`
(`externalId` → `paymentKey`). The transactionId never leaves transaction-service.

Why a separate service and not a controller in payment-service: the notification endpoint is open to the internet
(the provider is a foreign system without a token of ours), so it lives apart from the service that holds the
merchant's credentials and the payments; it scales and fails apart from it, and a flood of forged notifications reaches
no payment data. Rejected: receiving the notification in payment-service - one service would both be public and hold
the provider's secret key.

**Database: a journal of every notification.** PostgreSQL `webhook-postgres`, one table created by Flyway
(`db/migration/V001__create_tables.sql`), rows are never deleted:

- `provider_webhooks` - one row per incoming notification, rejected ones and repeats included: `path`, the raw `body`
  (NULL over 64 KB), `signature`, `signature_valid`, `payment_key`, `provider_operation_id` and `outcome` once parsed,
  `response_status`, `error`, `received_at`, `answered_at`; indexed by `payment_key`.

Why a journal: support sees what the provider sent and what we answered, including refused and repeated notifications;
the payment's status itself belongs to payment-service, the transaction's to transaction-service. Rejected: no database -
a forged or broken notification would leave no trace but a log line.

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Kafka, Avro, Spring Data JPA, Flyway, PostgreSQL 18, Gradle per module |
| Port | 8089; the database `webhook-postgres` 5439 on the host |
| Package | `com.dezxxx.webhook` |
| Provider format | `fake-payment-provider-client` from Nexus: its `StatusUpdateDto` is the notification body |
| Events | `event-contracts` from Nexus: `PaymentStatusUpdated`, `PaymentOutcome`, `EventTopics` |

| Package / class | Does |
|---|---|
| `security/WebhookSignatureFilter` | body limit and HMAC signature on the raw bytes, before any DTO; the `provider_webhooks` row and the answer written into it |
| `security/SignatureVerifier` | HMAC-SHA256 with the merchant's webhook secret, hex, constant-time compare |
| `rest/FakePaymentProviderAdapterRestControllerV1` | `/webhook/transaction`, `/webhook/payout`: `externalId` must be a UUID → adapter → 200 |
| `adapter/FakePaymentProviderAdapter` | the scenario: the parsed fields into the row first, then the event, then the counters |
| `mapper/FakePaymentProviderMapper` | `paymentKeyOf` (`externalId` → `paymentKey`), `toPaymentStatusUpdated` (SUCCESS → SUCCESS, anything else FAILED, the reason, `providerPaymentId`, a new `eventId`, `occurredAt`) |
| `kafka/OutcomeKafkaProducer` | `sendAndAwaitAck`: returns only after Kafka confirmed the event, keyed by `paymentKey` |
| `config/KafkaConfig` | creates `payment.status.updated` (4 partitions): the topic belongs to its publisher; trusts the event package for Avro |
| `repository/ProviderWebhookRepository` | `save` (received), `recordParsed`, `recordAnswer` |
| `exception/GlobalExceptionHandler` | `{error, message}` bodies: 400, 503, 500; leaves the message for the `provider_webhooks` row |
| `metrics/WebhookMetrics` | the counters of §6 |

The webhook endpoints are written by hand: the provider's `WebhooksApi` in the client jar is a client (`@PostExchange`),
not a server interface. There is no Swagger: the only caller is the provider, its contract is the provider's
`StatusUpdate`.

## 2. A notification, step by step

1. `WebhookSignatureFilter` (Spring Security, chain `/webhook/**`) reads at most `webhook.receiver.max-body-size`
   (64 KB) and computes HMAC-SHA256 of the raw bytes with `PROVIDER_WEBHOOK_SECRET`, hex, constant-time compare with
   `X-Signature`. Before any DTO: an unsigned body is never parsed.
2. The `provider_webhooks` row is inserted (its own DB transaction): `path`, `body` (NULL over the limit), `signature`,
   `signature_valid`. The database unavailable → **503** `SERVICE_UNAVAILABLE` "The webhook was not recorded, send it
   again": nothing is parsed or published, the provider repeats.
3. Over the limit → **400** `VALIDATION_ERROR` "Body is larger than 64KB", read no further. Wrong or missing signature
   → **401** `UNAUTHORIZED` "Wrong signature". Either answer is written to the row.
4. The controller: `@Valid` `StatusUpdate` (`id`, `status` SUCCESS | FAILED required); `externalId` must be a UUID -
   the payment key - otherwise **400** "externalId: must be a payment key". A missing status is never taken as FAILED.
5. The adapter writes `payment_key`, `provider_operation_id`, `outcome` to the row first (the database unavailable →
   **503**, nothing published): a notification Kafka did not take is still findable by its key.
6. `sendAndAwaitAck` publishes `PaymentStatusUpdated` keyed by `paymentKey`: **200** only after Kafka confirmed it
   (`acks: all`, idempotent producer). Kafka not confirming within `webhook.kafka.send-timeout` (10 s) → **503**
   `SERVICE_UNAVAILABLE` "Kafka is unavailable, send the webhook again": the provider keeps the notification undelivered
   and repeats it.
7. After the answer the filter writes `response_status`, `error` (the message `GlobalExceptionHandler` left in a request
   attribute) and `answered_at`. The database unavailable here → the answer stands (the outcome is already in Kafka),
   the row keeps no answer, ERROR in the log.

The filter writes the answer, not the controller: 400 and 503 are made by `GlobalExceptionHandler`, and only the filter
sees the final status of every answer. Any other path → **403** (chain 2: only `/actuator/health/**`, `info`,
`prometheus`, `metrics/**` are open).

**Delivery guarantee.** The HTTP notification cannot join a Kafka transaction, so every step is at-least-once plus
idempotent: 200 only after the Kafka ack (the provider repeats otherwise); each reader applies the outcome by status -
payment-service under a row lock from NEW/PENDING, transaction-service with `WHERE status = 'PENDING'` - so a repeated
event changes nothing. A repeated notification is one more row in `provider_webhooks` and one more event.

**Who reads the event.** payment-service and transaction-service, each in its own consumer group, each with its own
dead letter topic; this service only publishes. The key `paymentKey` keeps every event of one payment in one partition,
in order.

## 3. Errors

Body `{error, message}` - the provider's shape, not RFC 9457: the only reader is the provider.

| Status | `error` | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | body over the limit, not JSON, unknown status, a missing field, `externalId` not a UUID |
| 401 | `UNAUTHORIZED` | wrong or missing signature |
| 403 | - | a path outside `/webhook/**` and the infrastructure |
| 503 | `SERVICE_UNAVAILABLE` | Kafka did not confirm the outcome, or the database is unavailable |
| 500 | `INTERNAL_ERROR` | anything unexpected |

5xx are logged at ERROR, 4xx at WARN.

## 4. Security

- Inbound: only the provider's HMAC signature; no Keycloak (the provider is a foreign system, it has no token of ours).
- The webhook secret is issued by the provider with the platform's merchant (`POST /api/v1/merchants`, shown once);
  it goes into `.env` as `PROVIDER_WEBHOOK_SECRET`. This service holds only that secret: the merchant id and secret key
  belong to payment-service. Production: Vault or a Kubernetes Secret.
- webhook-service calls no other service and holds no Keycloak client: it talks only to Kafka and its own database.
- The journal stores no secret: `X-Signature` of a notification is not a key.

## 5. Configuration

| Property | Default | Meaning |
|---|---|---|
| `spring.datasource.*` | `WEBHOOK_DB_HOST` / `PORT` / `NAME` / `USER` / `PASSWORD`, locally `localhost:5439/webhook` | the journal |
| `spring.jpa.hibernate.ddl-auto` | `validate` | the table comes from Flyway only |
| `webhook.receiver.max-body-size` | 64 KB | |
| `webhook.receiver.webhook-secret` | `PROVIDER_WEBHOOK_SECRET` | empty fails the start (`@NotBlank`) |
| `webhook.kafka.send-timeout` | 10 s | the wait for the Kafka ack |
| `webhook.kafka.partitions` | 4 | of `payment.status.updated`, created here |
| `spring.kafka.producer.properties.max.block.ms` | 5 s | `send()` first waits for the topic's metadata up to this long (Kafka's default 60 s), only then the send timeout counts |

## 6. Metrics, alerts, dashboard

| Meter | Tags | Counts |
|---|---|---|
| `webhook.outcomes.published` | `operation` DEPOSIT / WITHDRAWAL, `status` SUCCESS / FAILED | notifications that became an event |
| `webhook.outcomes.not.published` | `operation` | notifications answered 503: Kafka did not confirm |
| `webhook.rejected` | `reason` signature / body_too_large | refused notifications |

Alerts (`infra/prometheus/alerts.yml`, group `webhook-service`): `OutcomeNotPublished`, `WebhookSignatureRejected`.
Dashboard `infra/grafana/dashboards/webhook-service.json`: notifications by path and status, outcomes published and not
published, Kafka sends, JVM, the logs.

## 7. Tests

- `src/test/.../unit/` - one class of code, one test class with the same name + `Test`, neighbours mocked (24).
- `src/test/.../integration/` - the whole application, a real Kafka and PostgreSQL (Testcontainers `apache/kafka`,
  `postgres:18.2`, `mock://` Schema Registry, the real `KafkaAvroSerializer`); one class per interaction (13):
  - `WebhookReceiveIT` - provider → Kafka: signed SUCCESS of a deposit and FAILED of a payout become
    `PaymentStatusUpdated` keyed by `paymentKey`, wrong signature, `externalId` not a payment key, no status, unknown
    status, Kafka paused → 503, other paths 403;
  - `ProviderWebhookJournalIT` - the `provider_webhooks` row of an accepted notification, a wrong signature, a foreign
    id, a body over the limit, a repeat (two rows).
- Counters are checked as "value before + 1": the registry lives as long as the context, the test order is not promised.
- JaCoCo line coverage at least 80 % (`./gradlew check`).

## 8. State

Done: §1-§6, unit tests green; the Postman collection `postman/webhook-service.postman_collection.json` (every
refusal: signature, size, path, validation; the accepted path runs through the individuals-api and payment-service
collections).

Next: the integration tests and the full stack run of module 6.
