# CONTEXT - fake-payment-provider

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only fake-payment-provider.
It is a foreign system: the platform's rules on tokens (7) and on the error body (10) do not apply to it.

| Linked with | How | Details |
|---|---|---|
| payment-service | it calls this gateway with Basic Auth: payments and payouts | [`payment-service/CONTEXT.md`](../payment-service/CONTEXT.md) §3 |
| webhook-service | this gateway calls it: signed notifications on the `notificationUrl` of the payment | [`webhook-service/CONTEXT.md`](../webhook-service/CONTEXT.md) §3 |
| every other service, Kafka, Keycloak | no link | root, rule 8 of §3 |

Diagrams: `docs/diagrams/fake-payment-provider/` - container, component, tables and one sequence per flow.

---

## 1. What it is

The imitation of an **external payment gateway**: a system that does not belong to the platform and is written here
only because no real one is available. It has its own database, its own REST API with its own authentication, and it
knows nothing of Kafka, Keycloak, `user_uid` or the transaction shards. It shares no code with the platform.

What it imitates, and nothing more:

1. accept an operation and answer **201 `PENDING`** (accepted, the outcome comes later);
2. refuse at once: **400** over the method limit, an invalid request, a conflicting repeat; **401** without valid credentials;
3. after the delay of the payment method, set **`SUCCESS`** (the simulator of the payment network);
4. take an outcome from the payment network on `/webhook/*` (signed), which is how **`FAILED`** happens;
5. send the outcome to the merchant as a signed webhook on its `notificationUrl`, up to 5 attempts;
6. show the merchant its own operations.

**No balances, no accounts, no currency bookkeeping.** Money exists only in the platform's wallets; the gateway only
confirms. Every branch of the integration (success, refusal, unknown outcome, repeat, duplicate) can be checked without
balances, and a refusal "not enough money on the card" is not imitated: refusals come from the limit and from a `FAILED`
of the network.

Who talks to it: **payment-service** is the only platform service that calls the gateway (creates the payments and
payouts); **webhook-service** only receives its signed webhooks and turns them into `PaymentStatusUpdated` in Kafka.
Each translates the gateway's format in one place (an Anti-Corruption Layer per direction). The platform is
**one merchant**.

Rejected:
- accepting the gateway's webhook in transaction-service - a domain service holding money would be open to the outside;
- transaction-service or individuals-api calling the gateway - the gateway's secrets and the change of provider would
  spread over services that hold money or orchestrate (root CONTEXT, rule 8 of §3).

## 2. Build, package, ports

| | |
|---|---|
| Module | its own Gradle build, package `com.dezxxx.provider`, Spring MVC, port **8086** |
| Database | its own PostgreSQL `provider-postgres`, host port **5438**, database / user `provider`; Flyway `V001__create_tables.sql`, `V002__add_webhook_event_id.sql`, `V003__rename_external_id_to_transaction_uid.sql`, `ddl-auto: validate` |
| Contract | `openapi/fake-payment-provider.yaml`; the server interfaces are generated (`interfaceOnly`, `delegatePattern`, `useBeanValidation`, suffix `Dto`); controllers `rest/*RestControllerV1` implement them |
| Client | the same contract generates `fake-payment-provider-client` (non-reactive `@HttpExchange` interfaces + DTOs), published to Nexus (`make provider-publish`); payment-service and webhook-service use it, the contract lives in one place |
| Image | the `Dockerfile` builds the jar inside the image; the gateway reads nothing from Nexus |
| Libraries | Spring Security, Data JPA, Flyway, RestClient (webhook delivery), Resilience4j circuit breaker, Micrometer + Prometheus, OpenTelemetry tracing, springdoc, Lombok |

Packages: `rest` (controllers), `service` (business flow), `simulator` (the payment network), `scheduler` (webhook
delivery), `security` (signature filter), `crypto` (HMAC and AES-GCM), `repository`, `entity`, `mapper`, `metrics`,
`config` (properties records), `exception`, `util` (the notification address check).

## 3. API

Every path, its codes and its bodies are in the contract; Swagger UI on http://localhost:8086/swagger-ui.html.

| Method | Path | Who | Answers |
|---|---|---|---|
| `POST` | `/api/v1/merchants` | `ADMIN` | **201** `{merchantId, secretKey, webhookSecret}`, shown once |
| `POST` | `/api/v1/transactions` | `MERCHANT` | **201** new `PENDING` deposit; **200** the same operation for a repeat |
| `GET` | `/api/v1/transactions` | `MERCHANT` | **200** own deposits, newest first; `start_date`, `end_date` optional, `page` (0), `size` (20, max 100) |
| `GET` | `/api/v1/transactions/{uid}` | `MERCHANT` | **200**; a foreign or unknown id **404** `Transaction not found` |
| `POST` | `/api/v1/payouts` | `MERCHANT` | the same as deposits, always `BANK_TRANSFER` |
| `GET` | `/api/v1/payouts`, `/api/v1/payouts/{uid}` | `MERCHANT` | the same as deposits; **404** `Payout not found` |
| `POST` | `/webhook/transaction`, `/webhook/payout` | the payment network, signed | **200**; unknown id **404**; wrong signature **401**; body over 64 KB or invalid **400** |

Requests:

- `TransactionRequest`: `transactionUid` (1-100), `amount`, `currency` (`^[A-Z]{3}$`), `method` (`CARD`, `BANK_TRANSFER`),
  `description` (≤ 255, optional), `notificationUrl`, `metadata` (optional, ≤ 20 string keys → string values).
- `PayoutRequest`: the same without `method` and `description`.
- `amount`: minimum `0.01`, at most two decimals (`@Digits(16, 2)`); `BigDecimal` in code, `NUMERIC(18, 2)` in the
  database. A JSON number without `format: double`: money in a float loses cents.
- `notificationUrl`: a string, `maxLength: 2048`, pattern `^https?://\S+$`. **Not `format: uri`**: the generator makes
  it `java.net.URI`, and the `@Size` generated from `maxLength` cannot validate a `URI` - Hibernate Validator fails with
  HV000030 and every create answers 500. The pattern checks only the scheme, so `create` starts with
  `NotificationUrlValidator.requireValid`: the address must parse as a URI and have a host, otherwise **400**
  `VALIDATION_ERROR` "notificationUrl is not a valid URL: …" and nothing is stored. `http://[` passes the pattern and
  would fail only at the delivery.
- `StatusUpdate` (incoming): `uid`, `status` (`SUCCESS` or `FAILED`; `PENDING` is refused),
  `reason` (optional).

Answers carry `uid`, `merchantId` (the login), `transactionUid`, the terms, `status`, `createdAt`, `updatedAt`.
The outgoing webhook to the merchant is `WebhookNotification`: `eventId` (the same in every attempt, the receiver
recognises a repeat by it), `type` (`PAYMENT` for a deposit, `PAYOUT`), `uid`, `transactionUid` (the merchant's id of
the operation, the platform finds its transaction by it), `status`, `reason`, `occurredAt`. Headers `X-Webhook-Timestamp` (epoch seconds of
the send) and `X-Webhook-Signature` (hex HMAC-SHA256 of `"timestamp.body"`); the receiver refuses a timestamp outside
its window, so a captured webhook cannot be replayed later.

**Errors**: one body `ErrorResponse {error, message}`.

| `error` | HTTP | When |
|---|---|---|
| `VALIDATION_ERROR` | 400 | a broken field (`field: reason`, several sorted and joined by `; `), not JSON or an unknown enum (`Request body is not valid JSON`), a bad query parameter, a webhook body over 64 KB |
| `LIMIT_EXCEEDED` | 400 | over the method limit: `Transfer limit for CARD is 10000.00` |
| `IDEMPOTENCY_CONFLICT` | 400 | the `transactionUid` exists with other terms: `transactionUid order-100 is already used with other data` |
| `UNAUTHORIZED` | 401 | no or wrong Basic credentials (`WWW-Authenticate: Basic realm="fake-payment-provider"`), wrong webhook signature (`Wrong signature`) |
| `FORBIDDEN` | 403 | the role does not fit: a merchant registers a merchant, the admin calls the merchant API |
| `NOT_FOUND` | 404 | a foreign or unknown operation, an unknown path |
| `METHOD_NOT_ALLOWED` | 405 | e.g. `DELETE /api/v1/transactions/{uid}` |
| `INTERNAL_ERROR` | 500 | anything else; logged at ERROR with the stack trace |

One 400 for every refused request, the reason is in `error`. Rejected: 422 for the limit - `error` already tells the
cases apart, and the gateway's own spec knows only 400, 401, 403 and 404.

## 4. Merchants and authentication

- **Basic Auth** everywhere except `/webhook/*` and the infrastructure endpoints (`/actuator/health/**`, `info`,
  `prometheus`, `metrics/**`, `/v3/api-docs/**`, `/openapi/**`, Swagger UI): `permitAll`. Anything else is `denyAll`.
- **Two roles.** `ADMIN` - one account from the environment (`PROVIDER_ADMIN_USER` / `PROVIDER_ADMIN_PASSWORD`;
  `@NotBlank`, the gateway does not start without the password), the only one who registers merchants. `MERCHANT` -
  every row of `merchants`. `AuthService` is the `UserDetailsService`: the admin login gives `ROLE_ADMIN` with a BCrypt
  hash of the configured password, any other login is looked up in `merchants`.
- **Registration** `POST /api/v1/merchants {name}`: the gateway generates `merchantId` `m_` + 16 hex, `secretKey`
  `sk_` + 32 random bytes base64url, `webhookSecret` `whsec_` + 32 random bytes (`SecureRandom`), and shows them **once**.
  Stored: `login`, `secret_key_hash` (BCrypt), `webhook_secret_encrypted`.
- **Why the webhook secret is encrypted, not hashed**: the gateway must sign every outgoing webhook with it, so it has
  to read the secret back; a hash cannot be read back. AES-GCM through `Encryptors.stronger(password, salt)`
  (`PROVIDER_ENCRYPTION_PASSWORD`, `PROVIDER_ENCRYPTION_SALT` - hex, at least 8 bytes, `@Pattern`): a fresh nonce every
  time, so two ciphers of one secret differ, and a changed byte fails the decryption. A cipher that does not decrypt
  (the password or salt changed) → `SecretDecryptionException`; that webhook's attempt is marked failed.
- **Why a separate webhook secret**: signing with `secretKey` would require storing it in clear. Each direction is set
  by the gateway: how to call it (its API: Basic Auth) and how it signs what it sends (HMAC). Another gateway would
  bring its own pair (API key, RSA signature, mTLS); payment-service absorbs the calling side, webhook-service the signatures.
- **The platform's merchant** on a local stand: an empty gateway database → one `POST /api/v1/merchants` by the admin →
  the three values into `.env` (`PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY`, `PROVIDER_WEBHOOK_SECRET`) → restart
  payment-service and webhook-service. Again after every wipe of the gateway database. A stand may keep its own seed
  outside the repository: `src/main/resources/db/seed-local/R__seed_platform_merchant.sql` (in `.gitignore`;
  repeatable, so it runs after every versioned migration: a numbered one would make Flyway refuse each later `V00N`) with
  the `INSERT ... ON CONFLICT (login) DO NOTHING` of that merchant row - the hash of the secret key and the webhook
  secret encrypted with that stand's `PROVIDER_ENCRYPTION_PASSWORD` and `PROVIDER_ENCRYPTION_SALT`; docker compose adds
  `classpath:db/seed-local` to `SPRING_FLYWAY_LOCATIONS`, so after a wipe Flyway creates the merchant again, and a
  clone without the folder skips the location. Rejected: the seed in `db/migration` - the merchant's secrets would be
  in the repository; creating the merchant from `.env` at start - code for a stub the gateway does not need.
  Production: the secrets go to Vault or a Kubernetes Secret.

Rejected:
- seeding the merchant in a migration - the secret or its hash in git, every change a new migration;
- the gateway creating the merchant from env at start - the secrets would be invented by the platform, not issued by
  the gateway;
- Keycloak for the gateway - the gateway is a foreign system.

## 5. Operations

**Idempotent create.** The first step is the lookup by the key `(merchant_id, transaction_uid)`; a found row is a repeat
and is answered from the row: compare the terms → **200** or **400** `IDEMPOTENCY_CONFLICT`. Only a new operation goes
on to the limit and the insert. `UNIQUE (merchant_id, transaction_uid)`; the insert is a native
`INSERT ... ON CONFLICT (merchant_id, transaction_uid) DO NOTHING` that returns the rows inserted:

- `1` → read the new row → **201**;
- `0` → an identical parallel request inserted first: read that row and compare the terms (`Operation.hasSameTerms`: amount by value - `500` equals `500.00`,
  currency, `notificationUrl`, metadata - a missing map equals an empty one; deposits also `method` and `description`)
  → **200** with that operation, or **400** `IDEMPOTENCY_CONFLICT`.

Why not `save()` and catch the unique violation: two identical requests at the same moment (a repeat after a timeout)
- the second would fail the whole database transaction and get 500 instead of 200. A check in code before the insert
lets both through. The parallel test sends 8 identical requests at once: one 201, seven 200, one row.

**The limit applies to a new operation only** (`PaymentMethodRules.checkWithinLimit`, after the lookup, before the
insert), so a refused request stores nothing. A repeat of a stored operation is never checked against the current limit:
it was accepted under the limit of its time, and a 400 to a repeat would tell the caller nothing was created while the
operation exists - the platform would fail a transaction the gateway still carries out. The limit is the gateway's rule;
the platform does not copy it.

**Reading.** `findOwn(uid)` and `findOwnPage(...)` filter by the authenticated merchant in the query
(`findByUidAndMerchantId`), so a foreign operation does not exist for the caller: **404**, not 403 - a 403 would confirm
that the id exists. Lists: `created_at BETWEEN :from AND :to`, newest first. A missing date becomes an open bound
(`CreatedAtRange`: `1970-01-01` .. `9999-12-31T23:59:59Z`). Not `:from IS NULL OR ...`: a NULL parameter has no type
and PostgreSQL fails with "could not determine data type of parameter".

**Identifiers.** The operation's own id outside is only `uid UUID` (the same name in JSON, `DEFAULT uuidv7()`, PostgreSQL 18: grows with time, so the index appends at
the end); inside `id BIGSERIAL` for keys. Sequential ids outside could be enumerated. One name in the
table and in JSON: rejected `id` in JSON, the column `id` is the row number, another value. For the platform this id
comes from outside, it keeps it as `externalId`; the platform's id of the operation is `transaction_uid` here. All times `TIMESTAMPTZ`, Hibernate
`jdbc.time_zone: UTC`.

## 6. The payment network (simulator) and the outcome

**Method rules** - data, not a Strategy: the methods differ only in numbers, the behaviour is one. A Strategy comes when
a method gets behaviour of its own.

| Method | Limit | Delay to `SUCCESS` |
|---|---|---|
| `CARD` | 10000 | 3 s |
| `BANK_TRANSFER` | 100000 | 15 s |

From `provider.methods` in `application.yml`; without a rule for every method the gateway does not start
(`IllegalStateException` naming the method). Payouts always go by `BANK_TRANSFER` (`PaymentMethodRules.PAYOUT_METHOD`).

**`SimulatorScheduler.finishDueOperations`**, every second (`provider.simulator.interval`), one database transaction:
per method, `lockPendingCreatedBefore(method, now - delay, 100)`:

```sql
SELECT * FROM transactions
WHERE status = 'PENDING' AND method = :method AND created_at <= :createdBefore
ORDER BY created_at LIMIT :limit
FOR UPDATE SKIP LOCKED
```

`SKIP LOCKED`: a second instance takes the next rows instead of waiting; the same for payouts. The condition repeats the
partial index `idx_*_pending ... WHERE status = 'PENDING'` word for word, otherwise the planner does not use it.

**`OperationOutcomeService`** sets the outcome for both callers - the simulator and the incoming webhook of the network:

1. `finishPending(id, status, PENDING)`: `UPDATE ... SET status = :status WHERE id = :id AND status = 'PENDING'`;
2. 1 row changed → an OUTBOUND row in `webhooks` (`event_id` = a new UUID set in code, payload = the
   `WebhookNotification` built from that row, so the body carries the same `eventId`; `next_attempt_at = now()`)
   in **the same** database transaction, and the counter after commit;
3. 0 rows → the operation already has its outcome: nothing changes, nothing is sent.

**The outcome is set once**, and the delivery of the webhook is a separate record: a webhook that is not delivered never
changes the status. Rejected: "`SUCCESS` only after the webhook is delivered, 3 failures → `FAILED`" - the money went
through, and the payment would fail because of the receiver's network.

**Incoming `/webhook/transaction`, `/webhook/payout`** (the network's answer): `findWithLockByUid` (row lock `FOR UPDATE`)
→ unknown **404**; an INBOUND row with the received body is always kept (audit, even when nothing changes) → then the
steps above. A repeated or late outcome → **200**, no second OUTBOUND.

## 7. Webhook delivery to the merchant

Outbox style: the row is written with the status, HTTP happens outside any database transaction.

**`WebhookDeliveryScheduler.deliverDueWebhooks`**, every second:

1. **claim** in a short transaction: `lockDueOutbound(50, 5)` -
   `direction = 'OUTBOUND' AND delivered = false AND attempts < 5 AND next_attempt_at <= now() ORDER BY next_attempt_at
   FOR UPDATE SKIP LOCKED`
   - and set `next_attempt_at = now + 30 s` (the **lease**): other instances skip these rows, and a crash before the
   result makes them due again after 30 s;
2. **sign**: `timestamp` = now in epoch seconds, taken anew for every attempt; HMAC-SHA256 of `"timestamp."` + the
   exact stored payload bytes with the merchant's decrypted `webhookSecret`, lowercase hex in `X-Webhook-Signature`,
   the timestamp in `X-Webhook-Timestamp`. The body and `eventId` are the same in every attempt;
3. **breaker** per merchant (named after its login): open → nothing is sent, nothing is marked, the row waits out its lease;
4. **POST** to `notificationUrl` (`RestClient`, connect 2 s, read 5 s);
5. **result** in its own short update: 2xx → `markDelivered` (`delivered = true`, `delivered_at`, `attempts + 1`);
   anything else, a redirect included, → `WebhookNotAcceptedException` (the code and `Location`) → `markFailed`
   (`attempts + 1`, `last_error` cut to 500 characters - `VARCHAR(500)`, a longer text would fail the update itself -
   and `next_attempt_at = now + backoff`). Any exception of one row is caught the same way, not only HTTP errors: a
   stored address that does not parse fails in `uri()`, and an exception leaving the loop would stop the rest of the
   batch every 30 s.

**Backoff** 10 s, 20 s, 40 s, 80 s: attempts at 0, 10, 30, 70 and 150 s, so a receiver down for half a minute still
gets it. **At most 5 attempts** (`max-attempts`): after the 5th failure the row stays `delivered = false`, the claim no
longer takes it, an ERROR log names the webhook, and the gauge of the oldest undelivered webhook keeps growing and raises
the alert `ProviderWebhookUndelivered`. The platform learns the outcome without the webhook: payment-service reads the
status of the operation itself (`GET` by `uid`, its §3a). Rejected: repeating forever - a dead
receiver gets hammered for days and the alert is the same.

**Breaker** `webhook-delivery`: window 10 calls, at least 5, opens at 50 % failures, open 30 s, then 1 trial call.

Rejected: retry in memory ("async later") - a restart loses the webhook; a separate database for webhooks - the
gateway's own table is enough.

## 8. Signature of the incoming webhooks

The network signs the body with `PROVIDER_NETWORK_SECRET` (HMAC-SHA256, hex, `X-Signature`). A separate security filter
chain for `/webhook/**` (`@Order(1)`, no Basic Auth, no session, `permitAll`) with `WebhookSignatureFilter` before
authorization:

1. read at most `max-body-size` (64 KB) + 1 bytes: `Content-Length` over the limit or more bytes than the limit →
   **400** `Body is larger than 65536B`, before the body is held in memory. The path is open to anyone, so without a
   limit one large request could take the memory;
2. compare the signature of the raw bytes in constant time (`MessageDigest.isEqual`: the response time does not tell how
   many characters matched) → **401** `Wrong signature`;
3. pass on a `CachedBodyRequest` so that the controller can read the body again.

The signature is checked on the raw bytes, before any DTO: a re-serialised object would not give the same bytes.
The filter is not a bean - created in `SecurityConfig` only for this chain, so it never runs on the merchant API.

HTTPS protects the road, not the door: the address of a webhook is public, so the sender must be proved by the
signature. mTLS is a possible production addition.

## 9. Tables

```
merchants     id, login UNIQUE, secret_key_hash, webhook_secret_encrypted BYTEA, name, created_at
transactions  id, uid UNIQUE, merchant_id FK, transaction_uid, amount, currency, method, status, description,
              notification_url, metadata JSONB, created_at, updated_at
              UNIQUE (merchant_id, transaction_uid); CHECK amount > 0, currency ^[A-Z]{3}$, method, status
payouts       the same without method and description
webhooks      id, merchant_id FK, direction (INBOUND | OUTBOUND), event_type (TRANSACTION | PAYOUT), entity_id,
              event_id UUID UNIQUE (the notification's eventId, the same in every attempt),
              payload JSONB, notification_url, delivered, attempts >= 0, next_attempt_at, last_error VARCHAR(500),
              created_at, delivered_at
              CHECK direction = 'INBOUND' OR (notification_url and next_attempt_at are set)
```

| Index | Serves |
|---|---|
| `idx_transactions_merchant_date`, `idx_payouts_merchant_date` `(merchant_id, created_at)` | the lists |
| `idx_transactions_pending`, `idx_payouts_pending` `(created_at) WHERE status = 'PENDING'` | the simulator |
| `idx_webhooks_due` `(next_attempt_at) WHERE direction = 'OUTBOUND' AND NOT delivered` | the delivery |

The database repeats every rule of the contract as a constraint, so a row is refused even if a check in code is lost.
`merchants.login` is the Basic login and `merchantId` in the API; `merchant_id` in the other tables is the foreign key
to `merchants.id` - one name, one meaning. A generated request carries an empty `metadata` map when the field is
missing, so a deposit without labels stores `{}`; `hasSameTerms` treats `{}` and NULL alike.

## 10. Configuration

| Property | Env | Default |
|---|---|---|
| `spring.datasource.*` | `PROVIDER_DB_HOST`, `_PORT`, `_NAME`, `_USER`, `_PASSWORD` | `localhost:5438/provider`, `provider` |
| `provider.admin.username / password` | `PROVIDER_ADMIN_USER`, `PROVIDER_ADMIN_PASSWORD` | `admin`, none (required) |
| `provider.encryption.password / salt` | `PROVIDER_ENCRYPTION_PASSWORD`, `PROVIDER_ENCRYPTION_SALT` | none (required) |
| `provider.network.webhook-secret` | `PROVIDER_NETWORK_SECRET` | none |
| `provider.network.max-body-size` | - | `64KB` |
| `provider.methods.{CARD,BANK_TRANSFER}.limit / delay` | - | 10000 / 3s, 100000 / 15s |
| `provider.simulator.interval / batch-size` | - | 1s / 100 |
| `provider.webhook.delivery-interval / batch-size / lease` | - | 1s / 50 / 30s |
| `provider.webhook.max-attempts / first-retry-delay / max-retry-delay` | - | 5 / 10s / 80s |
| `provider.webhook.connect-timeout / read-timeout` | - | 2s / 5s |
| `provider.metrics.refresh-interval` | - | 15s |
| `spring.task.scheduling.pool.size` | - | 3: simulator, delivery and metrics each get a thread, a slow merchant does not hold up the simulator |
| `spring.web.locale` | - | `en`, fixed: validation messages are English on any machine |

## 11. Observability

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `provider.operations.finished` | counter | `type` (`TRANSACTION`, `PAYOUT`), `status` | operations that reached their outcome, once each, counted **after commit** (a rolled back transaction is not counted) |
| `provider.webhook.delivery.attempts` | counter | `result` (`delivered`, `failed`) | attempts to deliver a webhook |
| `provider.webhook.undelivered.oldest` | gauge, seconds | - | age of the oldest undelivered OUTBOUND webhook, 0 when none; refreshed every 15 s, a scrape only reads it |

Prometheus job `fake-payment-provider` (`/actuator/prometheus`); `http.server.requests` with histogram buckets. Logs:
ECS JSON to stdout, `traceId` / `spanId`, INFO for business events (merchant registered, outcome set, webhook delivered),
WARN for refused requests and failed deliveries, ERROR for 5xx. No secret, key or signature is ever logged.

## 12. Tests

`make provider-test` (unit, `com.dezxxx.provider.unit.*`), `make provider-it` (integration, `com.dezxxx.provider.integration.*`,
Testcontainers `postgres:18.2`, Docker running), `make provider-check` (both + contract validation + JaCoCo **80 %** of
lines, excluding the generated code).

Unit (JUnit 5, Mockito): `WebhookSignerTest` (a reference HMAC pair), `WebhookSecretEncryptorTest`,
`NotificationUrlValidatorTest` (no host, does not parse),
`PaymentMethodRulesTest` (limits that are not the `application.yml` ones), `OperationTest`, `TransactionServiceTest`,
`OperationOutcomeServiceTest`, `WebhookDeliverySchedulerTest` (`MockRestServiceServer`, a real breaker registry),
`ProviderMetricsTest`, `AuthServiceTest`.

Integration - one class per interaction, against the whole application (`@SpringBootTest(RANDOM_PORT)`, `RestTestClient`):

| Class | Checks |
|---|---|
| `MerchantRegistrationIT` | 201, hash and cipher in the database, 401, 403 both ways, 400 |
| `TransactionRestIT` | create, a `notificationUrl` without a host → 400, repeat, a repeat over the current limit → 200, a conflict over the limit → `IDEMPOTENCY_CONFLICT`, 8 parallel repeats, conflicts, limits at the boundary, every invalid field, own / foreign, lists and their bounds, 405 |
| `PayoutRestIT` | the same for payouts, a repeat over the current limit, addresses `ftp://`, `http://[`, no host, amounts 0 / -5 / 1.001 |
| `SimulatorIT` | finished after the delay and once, not before; two simulators in parallel on 10 operations → 10 webhooks |
| `IncomingWebhookIT` | signed FAILED, late outcome, the same outcome twice, wrong / changed / missing signature, body over 64 KB |
| `WebhookDeliveryIT` | the merchant gets the stored payload with its `eventId`, the timestamp and the signature of `"timestamp.body"`; 500 (the retry sends the same body), 302 / 307 (not delivered, the redirect not followed), a broken stored address does not stop the batch, backoff 10 s and 80 s, no sixth attempt after five failures, a dead address, the breaker, the gauge |
| `DatabaseConstraintsIT` | every CHECK, UNIQUE and FK of the schema |
| `SchemaUpgradeIT` | a database at `V001` → `V003`: the rows stay, each webhook gets its own `event_id`, the ids of the operations are the same under `transaction_uid` and `uid`, an undelivered notification gets the new names and the fields its old body did not have (`eventId`, `type`, `occurredAt`) |
| `QueryPlanIT` | `EXPLAIN` of the simulator, delivery and list queries uses their indexes |

Support: `IntegrationTest` - one PostgreSQL container and one `FakeWebhookReceiver` (a JDK `HttpServer` that records
each webhook and answers with queued codes) for the whole run, started in a static block: Spring caches the context
across the test classes, and a container stopped after one class would leave the cached context on a dead port. The
scheduled intervals are set to 1000 days, so a scheduler never races a test; the tests call them.

Postman: `postman/fake-payment-provider.postman_collection.json` - fresh merchants on every run, every endpoint and
error, the simulator, the signed network outcome.

## 13. Local work

- `make provider-db` - only the gateway database, for SQL from the IDE (`localhost:5438`, schema `public`) or running
  the gateway from the IDE;
- `make provider-reset-db` - wipe the gateway database (merchants, operations, webhooks) and start it empty; Flyway
  creates the tables on the next start. The platform's merchant must be registered again, unless the stand keeps the
  local seed (section 4).
