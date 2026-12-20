# AI usage

## Assistant and setup

The platform is built with Claude Code in agent mode. The setup:

- every file change, command and `git` operation needs the developer's confirmation;
- builds and tests are run by the developer, not by the assistant;
- `.env` is never read;
- work goes step by step: a plan, one step, a report, then the developer picks the next step;
- library behaviour is checked against current documentation (Context7), not taken from the model's memory;
- each design decision is recorded in `CONTEXT.md` with its reason and the rejected alternatives.

## What had to be fixed in the assistant's work

### Module 5 - fake-payment-provider, webhook-service
- A repeated create with the same `transactionUid` was checked against the limits before the lookup by `transactionUid`.
  The lookup now comes first: a repeat gets the stored operation, the limits apply only to a new one.

### Module 6 - payment-service
- The acceptance criteria were skipped in the first comparison of the specification with the built system.
- The effect of the reactive individuals-api on the saga was missed: a cancelled request stops the chain between
  steps, and no error handler runs.
- "Cancel after an unknown outcome" was called a hidden flaw of the specification, while the theory states it as an
  accepted limitation.
- "Fewer links between services" was read only as the bank boundary instead of the general rule "each service owns
  its data".
- webhook-service published nothing on the stack: Avro 1.12 refuses to build an untrusted class when serializing too,
  and only the reading side had been made to trust the event package. Every webhook got 500, deposits stayed PENDING.
- Metrics were added without the Prometheus scrape job, the Grafana panels and the alerts; the alerts and panels of the
  removed webhook-service metrics were left behind.
- A whole-stack reset was used to rerun one collection instead of restarting the one service that changed.
- A Postman assertion checked a field the answer does not have; a request of the removed flow was left in the webhook
  collection and published a junk event.
- The generated payment-service collection lost the body of its first request (the service token): Keycloak answered
  400 and the whole collection failed with 401.
- A webhook-service integration test counted two refusals for one webhook: the test HTTP client (Apache HttpClient 5
  behind `RestTestClient`) repeats a request after 503 on its own; the test client was switched to the JDK one.
- All seven images were built at once and choked the Docker VM; images are built two at a time.
- Nexus was started without need after the images were built; running services never call it.
- The README test counts were left stale after tests were added and removed; they are recounted from the build reports
  before a commit.

### Module 7 - webhook-service, unknown payment outcome, transaction status events
- Russian notes were left in the English CONTEXT of webhook-service; the file is checked for Cyrillic before handing
  over.
- The transaction-service outbox send timeout was set to 10 s while the approved diagram says 5 s.
- webhook-service was published on 8089 because Kafka UI held 8087; webhook-service has 8087, Kafka UI 8091.
- Released migrations were edited in place, so Flyway would stop on a database of the previous release; they are
  restored, the changes are new migrations, `SchemaUpgradeIT` upgrades a database with rows.
- An outcome with another `externalId` was only logged and still changed the status and the balance; it goes to
  the dead letters and changes nothing.
- One outbox row that cannot be decoded stopped the whole queue; it is set aside with the reason.
- The length of `reason` was not checked before the insert: 256 characters gave 503 on every resend.
- A Postman request expected `VALIDATION_ERROR` for a body field that is not a UUID; the service answers
  `MALFORMED_REQUEST` because the body is not read at all.
- A test line called a helper that does not exist; it was replaced by the partition-marker wait the other Kafka tests
  use.

#### Module 7, section 13 - the AI task: getting around the webhook signature
The task: give the assistant the signature check and the controller and ask for ways to make the service accept a
notification the provider did not send, or sent long ago; for each way a test, or a fix and a test.

| Question of the specification | Answer |
|---|---|
| How many ways did the assistant name? | 13 |
| Which of them worked before the fix? | one, number 13: a signed notification sent with the `Content-Type` of a form. The header is not signed, Spring built the body again from the parameters, the controller got an empty body and answered 200, the notification was lost. No payment could be forged |
| What was fixed? | the controller reads the request's `InputStream`, the same bytes the filter checked |
| Which required checks did it not name? | a missing field, an unknown value, an unknown extra field, a body that is not JSON, the mapping of a notification to the event, a payout notification, a body over 64 KB, a failure between the COMMIT and Kafka; all of them have tests |

The ways and their tests:

| # | Way | Result | Test |
|---|---|---|---|
| 1 | no signature or time header, or a broken one | 401 | `SignatureVerifierTest.refusesBrokenHeaders` |
| 2 | a signature made with another secret | 401 | `SignatureVerifierTest.refusesWrongSignatures`, `WebhookReceiveIT.refusesWrongSignature` |
| 3 | a changed body under the old signature | 401 | `SignatureVerifierTest.refusesWrongSignatures` |
| 4 | the same JSON with other spaces | 401 | `WebhookReceiveIT.refusesSameJsonWithOtherSpaces` |
| 5 | a fresh time with the old signature | 401 | `SignatureVerifierTest.refusesWrongSignatures` |
| 6 | an intercepted notification sent again 10 minutes later | 401 | `WebhookReceiveIT.refusesOldTimestamp` |
| 7 | a time in the future, to use the notification later | 401 | `SignatureVerifierTest.refusesOutsideWindow` |
| 8 | an intercepted notification sent again within 5 minutes | 200, nothing new is saved | `WebhookReceiveIT.resendWritesNothing` |
| 9 | two copies at the same moment | 200 twice, one event | `WebhookReceiveIT.simultaneousDeliveriesStoreOneEvent` |
| 10 | a part of the body moved into the time header, the signed text stays the same | 401 | `SignatureVerifierTest.refusesMovedBorder` |
| 11 | another spelling of the path, to miss the filter | refused | `WebhookReceiveIT.refusesOtherSpellingsOfPath` |
| 12 | an empty secret in the settings, so that anyone can sign | the service does not start | `WebhookReceiverPropertiesTest.refusesBlankSecret` |
| 13 | `Content-Type` of a form on a signed notification | **worked before the fix**, now saved as sent | `WebhookReceiveIT.keepsSignedBytesWhateverContentType` |

### Module 8 - notification-service, registration event
- The first design published the registration event when the individual was created; a registration rolled back later
  would still have sent the welcome email. The event goes out only after the confirmation.
- A confirmed registration could still be deleted by the compensation call, its welcome email would go out anyway:
  person-service now locks the row and answers 409.
- Only the roll-back locked the row at its first read. A confirmation at the same moment read the profile without a lock,
  updated 0 rows and answered 204 as "confirmed already", though the profile was deleted. Now both lock first, the
  confirmation that comes second gets 404.
- The recovery query in README had no age limit and returned users who were registering at that moment; it has the 10
  minutes of the alert now.
- README promised the email after any stop of the mail server; the retries end after 24 hours, then support returns it.
- The standard Kafka error logger printed the whole event, with the email address, when a dead letter could not be
  sent; notification-service logs it without the content.
- Private methods were moved to utility classes without asking; they are back in the classes that use them.
- The login after a registration was not covered by a test: a failed login must leave the registration confirmed.
- A person-service test switched off trace propagation together with the exporter, so the `traceparent` header was
  missing only in the test; the setting now turns off the OTLP exporter only.
- A test that counts the migrations was left at V005 after V006 was added.
- `/me` gave out `keycloakUserId` and `emailVerified` and asked Keycloak for the registration date on every call; the
  profile now comes from person-service alone.
- The token examples in the contract looked like real tokens and were pasted into Swagger as such; they are plain text now.
- The build of transaction-service had no coverage gate, unlike the other services, and its CONTEXT had no section about
  the tests; both are added.

## Problems met and how they were solved

Short: problem → solution.

### individuals-api (orchestrator)
- **Registration in two systems (person-service + Keycloak) fails half-way** → compensation removes the half; if that
  fails too → 503 `REGISTRATION_INCONSISTENT` and the `user_uid` in the log. `UserService.compensate`.
- **Inner services reachable from outside, anyone can send any `X-User-Uid`** → a Keycloak service token with the realm
  role `SERVICE`; `user_uid` only from the verified token. Only the orchestrator gets tokens.
- **The `iss` trap: a token issued for `localhost`, the service expects `keycloak:8080`** → `jwk-set-uri` instead of
  `issuer-uri`.
- **Cold start of person-service → 503 on the first registration** → a 30 s timeout.
- **A dependency is down** → a circuit breaker per client, 503 `DEPENDENCY_UNAVAILABLE` at once.

### person-service
- **A delete loses history and breaks references** → soft delete; the email is not freed by the API.
- **Who changed what and when** → Envers revision tables.

### transaction-service
- **init and confirm unlinked: the client changes the amount at confirm** → a signed `offerToken` (5 min) carrying the
  terms; confirm does exactly what the token says.
- **A repeated confirm = a double debit** → `request_id` from the token, unique per `user_uid`; a repeat returns the same
  transaction.
- **Two operations on one wallet at once** → a database row lock `FOR NO KEY UPDATE`.
- **The database committed but the Kafka event was lost (or the reverse)** → transactional outbox: the event is a row
  written in the same transaction.
- **A repeated Kafka event applies money twice** → `UPDATE … WHERE status = 'PENDING'`: a repeat changes 0 rows.
- **An outcome applied to the wrong transaction** → the event carries the id of our transaction, the row is found by it and its
  type is read from the row; an unknown key → DLT.
- **A shard is down, but the gateway's answer is a fact** → retries with a pause, then the DLT, never dropped.
- **The deposit fee never reached the gateway** → the confirm answers `amount + fee` and the payment is created for it; money tests with a non-zero fee.

### currency-rate-service
- **Two instances update the rates at once** → ShedLock (a lock row in the database).
- **The provider serves an old rate as new** → the provider's publication time, the lifetime counted from it, a
  `max-age` check.
- **A provider rate needs a correction per pair** → a coefficient per pair in `rate_corrections`.

### fake-payment-provider (the gateway)
- **A repeat after a timeout creates a second operation** → `INSERT … ON CONFLICT (merchant_id, transaction_uid) DO NOTHING`;
  same terms → 200 with the first operation, other terms → `IDEMPOTENCY_CONFLICT`.
- **Two gateway instances send one webhook twice / HTTP holds a transaction** → a short `FOR UPDATE SKIP LOCKED`
  transaction plus a lease on `next_attempt_at`, the POST outside any transaction.
- **The webhook secret is needed to sign, a hash cannot be read back** → AES-GCM instead of a hash; the API key is
  BCrypt.
- **A foreign operation visible by id** → filtered by merchant in the query, 404 not 403.
- **The payment outcome depending on the webhook delivery** → the status is set once, the delivery is a separate record
  with retries.

### webhook-service (the gateway adapter)
The first version called the gateway as well as receiving its webhooks; the calls later moved to payment-service.
- **Exactly-once Kafka→Kafka is impossible with HTTP in the middle** → at-least-once plus idempotency at every step:
  the offset after the gateway answered, the gateway by `transactionUid`, 200 only after the Kafka ack, the consumer by
  `PENDING`.
- **5xx / timeout: the gateway may have created the operation** → never FAILED; the same request for a long time, then
  the DLT and an alert.
- **"The gateway surely created nothing" was decided from memory** → an own database: a `provider_calls` row before
  every call, the result after, the flag "may have created"; FAILED only by the row. Every webhook is a
  `provider_webhooks` row.
- **A refused connection taken for an unknown outcome** → look for `ConnectException` in the whole cause chain.
- **No retries at all: spring-kafka never asked `setBackOffFunction`** → the default back-off `FixedBackOff(0, 1)`.
- **A foreign webhook / a changed body** → HMAC on the raw bytes in a Security filter before any DTO, a 64 KB limit.
- **Kafka down, the webhook hangs for a minute** → `max.block.ms: 5000`, `send-timeout`, 503 - the gateway repeats.

### payment-service (module 6)
- **The payment, the transaction and the provider's operation must be found from one another** → one id for the whole
  chain: the `uid` of the transaction, committed at confirm before any call, is sent to payment-service and to the
  provider as `transactionUid` and comes back in the webhook and the event.
- **A lost answer of payment-service or of the provider** → the id is looked up first: the same `transactionUid` with
  the same data returns the stored payment; other data → 409 `TRANSACTION_UID_REUSED`. The database holds the uniqueness.
- **The payment not created, the transaction already PENDING (two databases, no shared transaction)** → a saga:
  individuals-api cancels the transaction (`FAILED`, reason `CANCELLED`, the reserve returned in the same database
  transaction); a failed cancel → 503 `PAYMENT_NOT_COMPENSATED`, ERROR, counter, alert.
- **5xx or a timeout: the provider may have created it** → an accepted limit: FAILED and cancelled; a later SUCCESS is
  logged as `PAYMENT_INCONSISTENT` / `TRANSACTION_INCONSISTENT` with a critical alert and settled by support by the key.
- **A late provider answer and the outcome event at once** → the event is applied under the row lock, the answer
  changes only a NEW row.
- **Which method fits a country** → rules per method and currency with an optional country, `UNIQUE NULLS NOT DISTINCT`;
  the country's rule wins.
- **The transaction-service outbox had nothing left to publish** → the request events of the Kafka-only flow were
  removed with their table, producer, schemas, metrics, alert and panels; payments are created over HTTP by
  payment-service, outcomes come as `PaymentStatusUpdated`.
- **The first deposit on a cold stack fails** → the provider answers after the read timeout: the accepted limit above;
  collections run on a warm stack, the provider collection first.

### webhook-service (module 6)
- **Two services read one outcome** → one event `PaymentStatusUpdated` keyed by `transactionUid`, a consumer group and a
  DLT per reader; the topic is created by its publisher.
- **The webhook endpoint is public, the merchant's keys are not** → webhook-service holds only the webhook secret and
  calls nobody; the provider is called by payment-service.

### Module 7
- **The provider's answer is lost, the payment may exist** → three outcomes instead of two: payment-service answers 202
  and keeps the payment NEW, individuals-api cancels nothing; payment-service asks the provider again by `transactionUid`
  after 10/20/40/80 s and on (`next_check_at`, `FOR UPDATE SKIP LOCKED`), the NEW rows after 4 checks are a gauge with
  an alert. Only a request the provider did not handle on any attempt of a new row is FAILED.
- **payment-service down at confirm: the withdrawal debited, no payment, nobody to create it** → the first version left
  it to support. Now transaction-service gives the PENDING transactions under a lease (`next_check_at`), a scheduler in
  individuals-api repeats the payment step with the same id.
- **The provider refused the payment on a later check, the transaction stayed debited** → the same recovery gets FAILED
  from payment-service and cancels the transaction; a paid payment completes it.
- **A 401 of payment-service taken for "the payment does not exist"** → a list of refusals instead of "any 4xx": on a
  repeat a 401 comes before the payment is looked up, and a cancel would return the money of a payout that goes on.
- **The same key sent twice at once: the repeat accepted, the first call unreached and FAILED** → a repeat of a NEW
  payment never calls the provider, only the reconciliation does.
- **The checks stopped after the fourth one, a lost notification was never noticed** → the checks never stop, a PENDING
  payment is read at the provider by its id.
- **Two ids of one payment, `transactionId` and `paymentKey`** → the payment is known by the id of the transaction
  everywhere, the column and the field of the second id are gone.
- **The provider gave out a UUID under the name `id`, while `id` in its table is the row number** → the
  provider's `uid` in its tables and its JSON, `externalId` in the platform.
- **`externalId` carried the transaction's id in the provider's API, so one word could be read as two ids** → `externalId`
  is only the id the provider created, the id of the transaction is `transactionUid` at the provider too.
- **The webhook answered 200 only after Kafka took the event** → an inbox and an outbox in one database transaction of
  webhook-service: 200 after the COMMIT, a repeated `eventId` stores nothing (`ON CONFLICT DO NOTHING`), a publisher
  sends the outbox rows and marks them after the broker ack.
- **A replayed signed webhook** → the signature covers `timestamp.body`, a timestamp outside ±5 minutes is 401.
- **A signed body nobody understands** → `unknown_callbacks` and 200, so the provider stops repeating; a counter and an
  alert bring it to support.
- **Which provider operation belongs to which transaction** → `transactions.external_id`, written once by
  individuals-api after the payment is created and by the outcome event if still empty; another id is 409 and an ERROR,
  never an overwrite.
- **Other services need the final status of a transaction** → `TransactionStatusChanged` written to `outbox_events` in
  the same shard transaction as the status and the money, published per shard through the ShardingSphere storage-unit
  pools (`SKIP LOCKED` needs one physical database), keyed by `userUid`.
- **An outbox row with JSONB through ShardingSphere** → JPA with `@JdbcTypeCode(SqlTypes.JSON)` and `Persistable`:
  ShardingSphere's parser breaks `CAST(? AS jsonb)` in native SQL.

### Module 8
- **A welcome email for a registration that was rolled back** → the individual is created first, the Keycloak account
  after it and may fail: the event goes out only after individuals-api confirms the whole registration.
- **The confirmation must not be lost between Keycloak and Kafka** → individuals-api has no database, so person-service
  writes `registration_completed_at` and the outbox row in one transaction; a repeated call updates 0 rows and adds no event.
- **The confirmation never arrived** → a gauge of the registrations without it for over 10 minutes, an alert, a described
  recovery: the password and the role in Keycloak decide between a confirmation and a roll-back.
- **A confirmation and a roll-back at the same moment (a non-repeatable read)** → both start with `SELECT … FOR UPDATE` of
  the individual: the second one waits for the COMMIT of the first and gets 404 or 409, never a false 204.
- **One event delivered twice, two emails** → `UNIQUE (event_id)` with `ON CONFLICT DO NOTHING`, the email task in the
  same transaction only for a new notification.
- **The mail server is down** → the email is a row of `email_outbox`, not a call inside the Kafka listener: the offset
  moves on, the email is tried again every minute for 24 hours.
- **One bad address holds the queue** → each email has its own transaction, a refused address is set aside with the reason.
- **The money of a failed withdrawal is "back" before it is** → the notification follows `TransactionStatusChanged`,
  written together with the money, not the provider's outcome.
- **The email address in the logs** → the event id and `user_uid` are logged, the failure reason is the type of the
  error, the Kafka error logger prints no content.

### Observability and tests
- **A failure seen only through complaints** → counters per outcome, alerts on the DLT, breakers, undelivered webhooks.
- **Unit tests on mocks green, the system broken** → integration tests on real Kafka / PostgreSQL / HTTP, one class per
  interaction.
