# CONTEXT - webhook-service

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only webhook-service.

| Linked with | How | Details |
|---|---|---|
| fake-payment-provider | it calls this service: signed notifications, no token of ours | [`fake-payment-provider/CONTEXT.md`](../fake-payment-provider/CONTEXT.md) §7, §8; here §3, §6 |
| payment-service | no call: it reads the event from Kafka in its own consumer group | [`payment-service/CONTEXT.md`](../payment-service/CONTEXT.md) §4 |
| transaction-service | no call: it reads the same event in its own consumer group | [`transaction-service/CONTEXT.md`](../transaction-service/CONTEXT.md) §1 "Finalization", §4 |
| individuals-api, Keycloak | no link | - |

Diagrams: `docs/diagrams/webhook-service/`.

## 1. What it is

The platform's door for the provider's notifications, one direction only: a signed notification on
`POST /api/v1/webhooks/{provider}` is stored (inbox) together with the event `PaymentStatusUpdated` it becomes
(outbox), in one DB transaction, and the provider gets **200** after the COMMIT. A scheduler sends the outbox rows to
the topic `payment.status.updated`. It calls nobody: not the provider, not another platform service. It is the only
place that knows the provider's notification format (an Anti-Corruption Layer on the way in); payment-service is the
only place that knows the provider's request format (the way out).

**The link of the payment chain is `transactionUid`** (root, rule 8 of §3, "The id of a payment"). The
provider's notification brings it back; here it becomes the event's key and the field the readers find their row by.
The provider's own `uid` goes next to it as `externalId`: `FakePaymentProviderAdapter` translates the name.

Why a separate service and not a controller in payment-service: the notification endpoint is open to the internet
(the provider is a foreign system without a token of ours), so it lives apart from the service that holds the
merchant's credentials and the payments; it scales and fails apart from it, and a flood of forged notifications reaches
no payment data. Rejected: receiving the notification in payment-service - one service would both be public and hold
the provider's secret key.

Why inbox + outbox and not "send to Kafka, then answer 200": the answer then depends on two systems at once, and a
notification Kafka took but whose 200 was lost comes again and makes a second event. With the outbox the answer depends
on the database only, the repeat is recognised by the provider's `eventId` (a unique key), and Kafka being down only
delays the event. Rejected: a Kafka transaction - an HTTP request and a PostgreSQL COMMIT cannot join it.

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Kafka, Avro, Spring Data JPA, Flyway, PostgreSQL 18, Gradle per module |
| Port | 8087; the database `webhook-postgres` 5439 on the host |
| Package | `com.dezxxx.webhook` |
| Provider format | `fake-payment-provider-client` from Nexus: its `WebhookNotificationDto` is the notification body |
| Events | `event-contracts`: `PaymentStatusUpdated`, `PaymentOutcome`, `EventTopics` |

| Package / class | Does |
|---|---|
| `security/WebhookSignatureFilter` | provider known (404), body limit (413), signature and time (401) on the raw bytes, before anything parses them |
| `security/SignatureVerifier` | HMAC-SHA256 of `timestamp.body` with the provider's webhook secret, hex, constant-time compare; the ±5 min window |
| `security/SecurityErrorWriter` | the filter's refusals as RFC 9457 `application/problem+json` (the filter answers before Spring MVC) |
| `rest/ProviderCallbackRestControllerV1` | `POST /api/v1/webhooks/{provider}`, body as bytes: adapter → service → 200 with no body |
| `adapter/FakePaymentProviderAdapter` | bytes → `ProviderCallback`, or `CallbackNotUnderstoodException` with the cause; unknown fields ignored |
| `service/ProviderCallbackService` | one DB transaction: `provider_callbacks` + `outbox_events`, or `unknown_callbacks` |
| `kafka/OutboxEventPublisher` | every second: unsent rows under `FOR UPDATE SKIP LOCKED`, send, wait for the ack, `sent_at`; a row that cannot be decoded is set aside |
| `repository/*` | `ProviderCallbackRepository.insertIfNewEvent` (`ON CONFLICT DO NOTHING`), `UnknownCallbackRepository`, `OutboxEventRepository` (`lockUnsent`, `markSent`, `markFailed`, `countUnsent`, `countFailed`) |
| `config/KafkaConfig` | creates `payment.status.updated` (4 partitions): the topic belongs to its publisher |
| `exception/GlobalExceptionHandler` | RFC 9457 bodies: 503 database, 500 unexpected |
| `metrics/WebhookMetrics` | the meters of §8 |
| `config/SecurityConfig` | two filter chains: the notification endpoint behind `WebhookSignatureFilter`, and the infrastructure endpoints; every other path 403 |
| `config/WebhookReceiverProperties`, `OutboxProperties`, `KafkaTopicProperties` | the validated settings `webhook.receiver.*`, `webhook.outbox.*`, the topic's partitions |
| `security/CachedBodyRequest` | gives the controller the body bytes the filter has already read |
| `exception/ProblemBodyFactory` | one RFC 9457 body for the filter and for the handler |

The endpoint is written by hand, one controller: the body must stay the exact bytes the signature was made over, and
the provider name is a path part, so one endpoint serves any provider that has settings. The contract is
described in `openapi/webhook-service.yaml`, nothing is generated from it. There is no Swagger UI: the only caller is
the provider, the body is the provider's `WebhookNotification`.

## 2. Database

PostgreSQL `webhook-postgres`, tables from Flyway `V002__create_callbacks_and_outbox.sql`, rows are never deleted.
`V001` made `provider_webhooks`, the journal of an earlier release: the table and its rows stay, no code reads them.

| Table | Row | Key facts |
|---|---|---|
| `provider_callbacks` (inbox) | one per understood notification | `UNIQUE (provider, provider_event_id)` - a repeat inserts 0 rows; `type`, `external_id`, `transaction_uid` (indexed), `status`, `reason`, `occurred_at`, the raw `payload` |
| `unknown_callbacks` | one per signed notification that was not understood | `cause` MALFORMED_JSON / MISSING_FIELD / UNKNOWN_VALUE, the raw `payload` |
| `outbox_events` | one per event to send | `uid` = the `eventId` inside `payload`: one id in the table, in Kafka and in the logs of the readers; `topic`, `event_key` (= transactionUid), `payload` BYTEA (Avro single-object encoding), `traceparent`, `sent_at` NULL until Kafka confirmed; `failed_at` + `failure_reason` (255) of a row set aside; partial indexes on the rows to send and on the rows set aside |

The text payloads replace the zero character (PostgreSQL text cannot hold it). Refused notifications (404/413/401) are
not stored: no journal of rejections, a WARN log line and a counter are enough.

## 3. A notification, step by step

1. `WebhookSignatureFilter` (Spring Security chain `/api/v1/webhooks/*`): the last path part names the provider; no
   settings for it → **404 (not found)** `PROVIDER_NOT_FOUND`.
2. Reads at most `webhook.receiver.max-body-size` (64 KB); more → **413 (body too large)** `PAYLOAD_TOO_LARGE`.
3. `X-Webhook-Timestamp` (epoch seconds) and `X-Webhook-Signature` (hex HMAC-SHA256 of `timestamp + "." + body`):
   missing, not a number or a wrong signature → **401** `SIGNATURE_INVALID`; a valid signature more than 5 min from the
   service clock (both ways) → **401** `TIMESTAMP_OUT_OF_RANGE`. The signature is checked first: an unsigned timestamp
   proves nothing. The window stops a captured notification from being replayed later.
4. The controller hands the same bytes to the adapter (read from the request's
   `InputStream`: `@RequestBody byte[]` is rebuilt by Spring from the parameters when `Content-Type` says a form, and that
   header is not signed; a signed request without a body is an empty array). Not JSON or empty → MALFORMED_JSON; one of `eventId`, `type`, `uid`,
   `transactionUid`, `status`, `occurredAt` missing → MISSING_FIELD; a value of the wrong kind (`transactionUid` not a UUID in the full 8-4-4-4-12 format,
   an unknown type or status, a `reason` over 255 characters or with the zero character) → UNKNOWN_VALUE. The parsed `transactionUid`
   is compared with the received text, upper or lower case: `UUID.fromString` alone completes `1-1-1-1-1` with zeros, and
   an event with an id nobody sent would go to Kafka. The length of `reason` is
   checked here because the generated DTO does not check it and the column would refuse it on every resend (503). Such a notification goes into `unknown_callbacks` and the answer is
   **200**: the provider would send the same bytes five times, support reads the row.
5. An understood notification, one DB transaction: `INSERT ... ON CONFLICT (provider, provider_event_id) DO NOTHING`.
   1 row → an `outbox_events` row with `PaymentStatusUpdated` (a new `eventId`, the `uid` of the row, `transactionUid`, `externalId`,
   `status`, `reason`, `occurredAt`), key `transactionUid`, and the request's `traceparent`. 0 rows → a repeat, nothing
   more is written. **200** with an empty body after the COMMIT either way.
6. The database unavailable → **503 (temporarily unavailable)** `SERVICE_UNAVAILABLE`, nothing stored; the provider
   sends the notification again (up to 5 attempts).

Any other path → **403 (not allowed)** (chain 2: only `/actuator/health/**`, `info`, `prometheus`, `metrics/**`
are open).

## 4. The outbox, step by step

1. `OutboxEventPublisher.publishUnsentEvents` runs every `webhook.outbox.publish-interval` (1 s), in one DB
   transaction: `lockUnsent(100)` - the oldest unsent rows, `FOR UPDATE SKIP LOCKED`, so a second instance takes other
   rows (a DB row lock, released at the COMMIT).
2. Each row in order: the Avro bytes are decoded, a producer span continues the trace from the row's `traceparent`,
   `kafkaTemplate.send(topic, transactionUid, event)` waits for the ack up to `webhook.outbox.send-timeout` (10 s,
   `acks: all`, idempotent producer); then `sent_at = now`.
3. The bytes cannot be decoded (broken, or written with a schema this release does not know) → `failed_at`,
   `failure_reason`, ERROR log, and the batch goes on: such a row fails on every run and would hold the outcomes of all
   other payments. The gauge `outbox.failed` and the alert `OutboxEventFailed` stay until support fixes the cause and
   clears both columns; then the row is sent as usual. The data of the event are also in `provider_callbacks`. Rejected:
   a separate table for such rows - the same row would live in two places and a resend would copy it back.
4. Kafka does not confirm → ERROR log, the batch stops (a later event never overtakes an earlier one of the same
   payment), `sent_at` stays NULL, the next run tries again. The gauge `outbox.unsent` shows the queue.

**Delivery guarantee.** At-least-once: a crash between the ack and the COMMIT of `sent_at` sends the event again. The
readers apply it idempotently - payment-service under a row lock from NEW/PENDING, transaction-service with
`WHERE status = 'PENDING'` - so a repeated event changes nothing. The key `transactionUid` keeps the events of one payment
in one partition, in order. payment-service and transaction-service read in their own consumer groups, each with its
own dead letter topic.

## 5. Errors

The RFC 9457 body with `code` and `traceId`: root, rule 10 of §3; `details` is always empty here. One
`ProblemBodyFactory` builds it for the filter and for the exception handler.

| Status | `code` | When |
|---|---|---|
| 404 (not found) | `PROVIDER_NOT_FOUND` | no settings for the provider in the path |
| 413 (body too large) | `PAYLOAD_TOO_LARGE` | body over 64 KB |
| 401 (unknown caller) | `SIGNATURE_INVALID` | missing headers, a broken timestamp, a wrong signature |
| 401 (unknown caller) | `TIMESTAMP_OUT_OF_RANGE` | a valid signature older or newer than 5 min |
| 403 (not allowed) | - | a path outside `/api/v1/webhooks/*` and the infrastructure |
| 503 | `SERVICE_UNAVAILABLE` | the database is unavailable |
| 500 | `INTERNAL_ERROR` | anything unexpected |

A notification that was signed but not understood is **200**, not 400: see §3 step 4. 5xx are logged at ERROR, 4xx
at WARN without the body.

## 6. Security

- Inbound: only the provider's HMAC signature with a timestamp; no Keycloak (the provider is a foreign system, it has
  no token of ours).
- The webhook secret is issued by the provider with the platform's merchant (`POST /api/v1/merchants`, shown once);
  it goes into `.env` as `PROVIDER_WEBHOOK_SECRET`, one entry per provider under `webhook.receiver.providers`. This
  service holds only that secret: the merchant id and secret key belong to payment-service. Production: Vault or a
  Kubernetes Secret.
- webhook-service calls no other service and holds no Keycloak client: it talks only to Kafka and its own database.

## 7. Configuration

| Property | Default | Meaning |
|---|---|---|
| `spring.datasource.*` | `WEBHOOK_DB_HOST` / `PORT` / `NAME` / `USER` / `PASSWORD`, locally `localhost:5439/webhook` | inbox and outbox |
| `spring.jpa.hibernate.ddl-auto` | `validate` | the tables come from Flyway only |
| `webhook.receiver.max-body-size` | 64 KB | |
| `webhook.receiver.timestamp-window` | 5 min | both ways |
| `webhook.receiver.providers.fake-payment-provider.webhook-secret` | `PROVIDER_WEBHOOK_SECRET` | empty fails the start (`@NotBlank`) |
| `webhook.outbox.publish-interval` / `batch-size` / `send-timeout` | 1 s / 100 / 10 s | |
| `webhook.kafka.partitions` | 4 | of `payment.status.updated`, created here |
| `spring.kafka.producer.properties.max.block.ms` | 5 s | `send()` first waits for the topic's metadata up to this long (Kafka's default 60 s) |

## 8. Metrics, alerts, dashboard

| Meter | Tags | Counts |
|---|---|---|
| `webhook.received` | `provider`, `result` accepted / duplicate / unknown / rejected | handled requests: the stored ones after the COMMIT, `rejected` together with `webhook.rejected` |
| `webhook.rejected` | `provider`, `cause` size / signature / timestamp | refused by the filter, nothing stored; 404 is not counted (the tag would take any path) |
| `outbox.unsent` | - | gauge: rows of `outbox_events` without `sent_at` that wait for Kafka |
| `outbox.failed` | - | gauge: rows of `outbox_events` set aside |

Alerts (`infra/prometheus/alerts.yml`, group `webhook-service`): `WebhookSignatureRejected`, `WebhookUnknownCallback`,
`OutboxNotDrained`, `OutboxEventFailed`. Dashboard `infra/grafana/dashboards/webhook-service.json`.

## 9. Tests

- `src/test/.../unit/` - one class of code, one test class with the same name + `Test`, neighbours mocked.
- `src/test/.../integration/` - the whole application, a real Kafka and PostgreSQL (Testcontainers `apache/kafka`,
  `postgres:18.2`, `mock://` Schema Registry, the real `KafkaAvroSerializer`); one class per interaction:
  - `WebhookReceiveIT` - provider → webhook-service: the stored row and its outbox row, a resend and two
    simultaneous deliveries of one `eventId` give one event, an empty body, not JSON, a foreign `transactionUid`, `1-1-1-1-1` and a `reason`
    of 256 characters go to `unknown_callbacks` (255 is an ordinary event), wrong signature, the same JSON with other
    spaces, old timestamp, a signed body sent as a form, other spellings of the path, unknown provider, body over the limit, database paused → 503, other paths 403;
  - `OutboxPublishIT` - webhook-service → Kafka: the event with its fields and `traceparent`, `sent_at`, a payout; Kafka paused
    → the row waits and `outbox.unsent` shows it, the event goes out after Kafka is back; a row that
    cannot be decoded is set aside and the next one is sent;
  - `SchemaUpgradeIT` - a database at `V001` with a journal row → `V002`: the row stays, the new tables are empty.
- Counters are checked as "value before + 1": the registry lives as long as the context, the test order is not promised.
- JaCoCo line coverage at least 80 % (`./gradlew check`).
