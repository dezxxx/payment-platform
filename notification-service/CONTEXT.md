# CONTEXT - notification-service

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only notification-service.

| Linked with | How | Details |
|---|---|---|
| person-service | no call: it publishes `UserRegistered` to `user.registered` once a registration is confirmed | [`person-service/CONTEXT.md`](../person-service/CONTEXT.md) §4 |
| transaction-service | no call: it publishes `TransactionStatusChanged` to `transaction.status.changed` | [`transaction-service/CONTEXT.md`](../transaction-service/CONTEXT.md) §4 |
| individuals-api | the only REST caller: the user's list and "mark as read"; service token with the role `SERVICE` | [`individuals-api/CONTEXT.md`](../individuals-api/CONTEXT.md) §7 |
| Mailpit | the mail server of the stand, over SMTP | §5 |
| Keycloak | only its public keys (JWKS, JSON Web Key Set), to check the service token | root, rule 7 of §3 |

Diagrams: `docs/diagrams/notification-service/` (container, component, sequences); the whole registration chain:
`docs/diagrams/sequence-registration.puml`.

---

## 1. What it is

Turns finished business events into notifications the user reads in the application, and sends a welcome email after
a registration. It calls no other platform service and decides nothing about users or money.

| Event | Subject | Message | Email |
|---|---|---|---|
| `UserRegistered` | Welcome! | Your registration is complete | yes |
| DEPOSIT COMPLETED | Wallet topped up | Your deposit has been credited to your wallet | no |
| DEPOSIT FAILED | Deposit failed | Your deposit was not completed, your wallet was not credited | no |
| WITHDRAWAL COMPLETED | Withdrawal completed | Your withdrawal has been completed | no |
| WITHDRAWAL FAILED | Withdrawal failed | Your withdrawal was not completed, the money is back in your wallet | no |

| Decision | Why | Rejected |
|---|---|---|
| No notification about a transfer | it goes between the user's own wallets and is final in the answer itself; the event has no such type | an event and a notification about what the user has just seen |
| Reads `transaction.status.changed`, not `payment.status.updated` | it is published in the DB transaction that moved the money, so "the money is back in your wallet" is already true | the provider's outcome: at that moment the reserve of a failed withdrawal is not returned yet |
| `failureReason` is not shown | a technical code, the text tells what happened to the money | passing it into the message |
| The texts are an enum, `NotificationText` | five fixed texts | templates in the database or a template engine |

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Kafka, Avro, Spring Mail, Spring Data JPA, Flyway, PostgreSQL 18, Gradle per module |
| Port | 8089; the database `notification-postgres` 5441 on the host |
| Package | `com.dezxxx.notification` |
| Contract | `openapi/notification-service.yaml`: the server interface `NotificationsApi` and the client `notification-service-client`, published to Nexus by `make notification-publish`; Swagger UI `/swagger-ui.html` |
| Events | `event-contracts`: `UserRegistered`, `TransactionStatusChanged`, `EventTopics` |

| Package / class | Does |
|---|---|
| `kafka/NotificationKafkaConsumer` | two `@KafkaListener` methods, one per topic: the event → the service |
| `service/NotificationService` | event → notification, once per `event_id`; the email task in the same DB transaction; the list and "mark as read" |
| `service/NotificationText` | subject and message by the event |
| `email/EmailSender` | every second: due rows of `email_outbox` → SMTP, each in its own DB transaction |
| `repository/*` | `insertIfEventIsNew` (`ON CONFLICT DO NOTHING`), `markCompleted`, `queueEmailOfEvent`, `lockNextDue` (`FOR UPDATE SKIP LOCKED`) |
| `rest/NotificationRestControllerV1`, `mapper/NotificationMapper` | the API; entity → DTO, the email address is in neither |
| `config/KafkaConfig` | the dead letter topics, the retries, which classes Avro may create |
| `metrics/NotificationMetrics` | the meters of §8 |
| `config/SecurityConfig`, `exception/*` | this service's own copies (root, rule 9 of §3) |

---

## 2. Database

Tables from Flyway `V001__create_tables.sql`; rows are never deleted.

| Table | Row | Key facts |
|---|---|---|
| `notifications` | one per event | `event_id` UNIQUE - the idempotency key; `user_uid`, `subject`, `message`, `notification_status` `NEW` / `COMPLETED` (CHECK), `created_by` = `SYSTEM`, `created_at`, `modified_at`; index `(user_uid, created_at DESC, id DESC)` for the list |
| `email_outbox` | one per email to send | `notification_id` is the primary key and the foreign key: at most one email per notification; `recipient` (1024), `next_attempt_at`, `sent_at`, `failed_at` + `failure_reason` |

| Decision | Why | Rejected |
|---|---|---|
| The email is a row in the same DB transaction as the notification | the Kafka offset depends on the database only; a mail server that is down delays the email and nothing else | SMTP inside the listener: a slow mail server stops the partition, and a redelivery sends the email again |
| The address lives in `email_outbox` only | the list never shows it, and the table of notifications holds no personal data | a column of `notifications` |
| `notification_status` says only "read or not" | the user's status and the delivery of the email are two different things | one status for both: "sent" would hide "unread" |

---

## 3. An event, step by step

1. The listener reads an event in the consumer group `notification-service` (`read_committed`, from the earliest offset).
2. One DB transaction: `INSERT INTO notifications … ON CONFLICT (event_id) DO NOTHING`.
   - 1 row: new. For `UserRegistered` also `INSERT INTO email_outbox`.
   - 0 rows: this event is stored already, nothing more is written, so no second email.
   Two copies at the same moment: the UNIQUE index makes the second INSERT wait for the COMMIT of the first, then it
   gets 0 rows.
3. The offset is committed after the COMMIT of the database. A crash between the two brings the event again → 0 rows.

| Failure | What happens |
|---|---|
| the message cannot be read (broken bytes, an unknown enum value) | dead letter topic at once: a repeat gives the same error and would hold the partition |
| the database is down | ROLLBACK, the same event again every 30 s, 20 times; the offset stays. Then the dead letter topic |
| an event in the dead letters | ERROR log, `notification.events.dead.letter`, alert `NotificationDeadLetters`; support republishes the event, a notification that exists already is not doubled |

Dead letter topics: `user.registered.notification-service.dlt`, `transaction.status.changed.notification-service.dlt`,
created here (4 partitions). The main topics belong to their publishers.

`KafkaConfig` allows Avro to create the classes of the package of `event-contracts` (`ClassSecurityValidator`): without
it Avro 1.12 refuses them.

---

## 4. The API

`/api/v1/notifications`, for individuals-api only.

| Method | Path | Answer | Does |
|---|---|---|---|
| GET | `/{userUid}?page=0&size=20` | 200, a list, `[]` when empty | the user's notifications, newest first; `size` 1-100 |
| PATCH | `/{id}/status` + header `X-User-Uid`, body `{"status": "COMPLETED"}` | 200, the notification | marks it as read |

"Mark as read" is `UPDATE … WHERE id AND user_uid AND status = 'NEW'`, then the row is read by `id` and `user_uid`. A
repeat updates 0 rows and answers the same notification with the same `modifiedAt`. A foreign id and an unknown one are
the same 404, so ids cannot be probed. `COMPLETED` is the only value of the request: there is no way back to `NEW`.

| Status | `error` | When |
|---|---|---|
| 400 (the request is wrong) | `VALIDATION_ERROR`, `MALFORMED_REQUEST` | `page` / `size` out of range, an id of the wrong kind, no `X-User-Uid`; an unreadable body or another status |
| 401 (we do not know who you are) | `AUTHENTICATION_REQUIRED` | no token or a foreign signature |
| 403 (we know you, but you may not) | `ACCESS_DENIED` | a token without the role `SERVICE` |
| 404 (not found) | `NOTIFICATION_NOT_FOUND`, `NOT_FOUND` | unknown id or another user's notification; unknown path |
| 405, 415 | `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE` | - |
| 500 | `INTERNAL_ERROR` | anything unexpected, the database too |

The body is RFC 9457 (root, rule 10 of §3).

---

## 5. The email, step by step

1. `EmailSender.sendDueEmails` runs every second and takes emails one by one until none is due; each in its own DB
   transaction, so one email never rolls back another.
2. `lockNextDue`: the oldest row with `sent_at` and `failed_at` NULL and `next_attempt_at <= now`, under
   `FOR UPDATE SKIP LOCKED`: a second instance takes another row.
3. SMTP, 5 s to connect and 5 s for an answer.

| The mail server | Written | Then |
|---|---|---|
| accepted | `sent_at` | - |
| down, slow, a temporary refusal (4xx), login refused | `next_attempt_at` = now + 1 min, WARN | tried again for 24 h since the notification was created |
| the address is malformed or refused for good (5xx) | `failed_at`, `failure_reason`, ERROR | alert; support fixes the cause, clears both columns and sets `next_attempt_at = now()` |
| 24 h have passed | the same | the same |

`failure_reason` and the logs carry the event id and `user_uid`, never the address: the exception text contains it, so
only its type is written.

**Known limit.** A crash after the mail server accepted the email and before the COMMIT sends it once more: SMTP has no
key to recognise a repeat. A second welcome email harms nobody; a lost one would be worse.

The stand uses Mailpit: it accepts every email and shows it on <http://localhost:8025>. Another server is configuration
only: `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_SMTP_AUTH`, `MAIL_SMTP_STARTTLS`, `MAIL_FROM`.

---

## 6. Security

Inbound REST: root, rule 7 of §3 - the service token with `SERVICE`. The user comes in `X-User-Uid` and is trusted only
because the caller proved to be a platform service; individuals-api takes it from the checked token. The service holds
no Keycloak client.

## 7. Configuration

| Property | Default | Meaning |
|---|---|---|
| `spring.datasource.*` | `NOTIFICATION_DB_HOST` / `PORT` / `NAME` / `USER` / `PASSWORD`, locally `localhost:5441/notification` | - |
| `notification.email.send-interval` / `retry-interval` / `give-up-after` | 1 s / 1 min / 24 h | §5 |
| `notification.email.from` | `MAIL_FROM`, `no-reply@payment-platform.local` | - |
| `notification.kafka.retry-interval` / `retry-attempts` | 30 s / 20 | §3, a database that is down |
| `notification.kafka.partitions` | 4 | of the dead letter topics |
| `management.health.mail.enabled` | `false` | the mail server down must not make the service unhealthy: the list and the events work without it |

## 8. Metrics, alerts, dashboard

| Meter | Tags | Meaning |
|---|---|---|
| `notification.email.unsent` | - | gauge: rows of `email_outbox` that wait |
| `notification.email.failed` | - | gauge: rows set aside |
| `notification.events.dead.letter` | `topic` | counter: events given up on |

Alerts (`infra/prometheus/alerts.yml`, group `notification-service`): `NotificationDeadLetters`,
`NotificationEmailsNotSent` (5 min), `NotificationEmailFailed`. Dashboard
`infra/grafana/dashboards/notification-service.json`. The trace of a registration goes on through Kafka
(`observation-enabled`) into the listener.

## 9. Tests

`make notification-test` (unit), `make notification-it` (integration), `make notification-check` - both, the contract
and line coverage of at least 80 %. Integration tests run the whole application with a real Kafka, PostgreSQL and
Mailpit (Testcontainers), one class per interaction:

| Class | Checks |
|---|---|
| `NotificationEventsIT` | Kafka → notification: a registration with its email, a repeat, two threads with one event at the same moment, a deposit and a refused withdrawal without emails, an unreadable event → dead letters and the counter |
| `EmailSendIT` | the queue → Mailpit: one email; a malformed address does not hold the next one; the mail server down → the notification is visible, the email goes out after it is back |
| `NotificationRestControllerV1IT` | the list, the pages, "mark as read" and its repeat, a foreign notification, no owner, back to `NEW`, 401 and 403 |

Unit: `NotificationServiceTest`, `EmailSenderTest`, `NotificationMapperTest`, `NotificationMetricsTest`.

Postman: `postman/notification-service.postman_collection.json` - a registration, its notification and its email in
Mailpit, a repeated confirmation, every refusal.
