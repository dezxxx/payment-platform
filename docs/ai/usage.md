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
- A repeated create with the same `externalId` was checked against the limits before the lookup by `externalId`.
  The lookup now comes first: a repeat gets the stored operation, the limits apply only to a new one.

### Module 6 - payment-service
- The acceptance criteria were skipped in the first comparison of the specification with the built system.
- The effect of the reactive individuals-api on the saga was missed: a cancelled request stops the chain between
  steps, and no error handler runs.
- "Cancel after an unknown outcome" was called a hidden flaw of the specification, while the theory states it as an
  accepted limitation.
- "Fewer links between services" was read only as the bank boundary instead of the general rule "each service owns
  its data".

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
- **An event of another type (`DepositCompleted` with a withdrawal's id)** → `and type = :type` in the same UPDATE,
  `TRANSACTION_TYPE_MISMATCH` → DLT.
- **A shard is down, but the gateway's answer is a fact** → retries with a pause, then the DLT, never dropped.
- **The deposit fee never reached the gateway** → `total` in `DepositRequested`; money tests with a non-zero fee.

### currency-rate-service
- **Two instances update the rates at once** → ShedLock (a lock row in the database).
- **The provider serves an old rate as new** → the provider's publication time, the lifetime counted from it, a
  `max-age` check.
- **A provider rate needs a correction per pair** → a coefficient per pair in `rate_corrections`.

### fake-payment-provider (the gateway)
- **A repeat after a timeout creates a second operation** → `INSERT … ON CONFLICT (merchant_id, external_id) DO NOTHING`;
  same terms → 200 with the first operation, other terms → `IDEMPOTENCY_CONFLICT`.
- **Two gateway instances send one webhook twice / HTTP holds a transaction** → a short `FOR UPDATE SKIP LOCKED`
  transaction plus a lease on `next_attempt_at`, the POST outside any transaction.
- **The webhook secret is needed to sign, a hash cannot be read back** → AES-GCM instead of a hash; the API key is
  BCrypt.
- **A foreign operation visible by id** → filtered by merchant in the query, 404 not 403.
- **The payment outcome depending on the webhook delivery** → the status is set once, the delivery is a separate record
  with retries.

### webhook-service (the gateway adapter)
- **Exactly-once Kafka→Kafka is impossible with HTTP in the middle** → at-least-once plus idempotency at every step:
  the offset after the gateway answered, the gateway by `externalId`, 200 only after the Kafka ack, the consumer by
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

### Observability and tests
- **A failure seen only through complaints** → counters per outcome, alerts on the DLT, breakers, undelivered webhooks.
- **Unit tests on mocks green, the system broken** → integration tests on real Kafka / PostgreSQL / HTTP, one class per
  interaction.
