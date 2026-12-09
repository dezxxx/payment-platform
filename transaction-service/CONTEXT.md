# CONTEXT - transaction-service

Modules 3 and 4. Shared rules, ports and how the platform is started: [`CONTEXT.md`](../CONTEXT.md).

---

## 1. Progress — module 3 (transaction-service)

Wallets and their transactions: deposit, transfer, withdrawal. Branch
`module-3-transaction-service`, PR #2. The teacher approved the design
(C4 diagrams in `docs/diagrams/transaction-service/`) on 2026-10-22; the code
follows the sequence diagrams step by step, and a question that comes up
while coding is decided before it is coded. The next push carries working code.

### Agreed deviations from the module 3 handout

| Handout | Here | Why |
|---|---|---|
| Wallets Service is a separate service with its own database (`WalletServiceClient`) | wallets live inside transaction-service, one database | the debit, the transaction row and the event commit in one database transaction |
| withdrawal: debit, then a separate `PENDING` write | one database transaction: lock the wallet, debit, `PENDING`, event | a crash between two steps would leave money debited with no transaction |
| confirm writes `PENDING`, then sends to Kafka | confirm writes `PENDING` with a new `payment_key` and sends nothing; individuals-api creates the payment in payment-service with that key | the provider is called by payment-service only; the key committed before the call lets the outcome event always find the row |
| `DepositCompleted` has no sender | the outcome comes as `PaymentStatusUpdated` (`payment.status.updated`) published by webhook-service from the provider's notification | without it no answer comes and the operation never ends |
| no failure event for a deposit | `DepositFailed` → `FAILED`, the balance does not change | otherwise a failed deposit stays `PENDING` forever |
| provider answers carry no `userId` | the outcome carries `paymentKey` only; `findByPaymentKey` reads both shards | the provider and the event know nothing of our users; one indexed read per shard, `payment_key` is a random UUID |
| events in JSON, amounts as `100.0` | Avro + Schema Registry, amounts as `decimal` | the registry refuses an incompatible schema; floating point rounds money |
| `init` and `confirm` are not linked | `init` stores nothing and returns a signed `offerToken` with its terms (`requestId`, user, type, wallets, `amount`, `fee`, `expiresAt` = 5 minutes); `confirm` takes only that token and does exactly what it says. The `requestId` from the token goes to `transactions.request_id`, unique per `user_uid` | the teacher's review of 2026-10-27: confirm must carry out the offer init made, not new terms from the client; the signature makes the amount, fee and wallets unchangeable, and a repeated `confirm` returns the existing transaction instead of a second debit |
| `userUid` comes from the client (`/wallets/user/{userUid}`, `?userUid=`) | individuals-api fills it from the token; every other operation gets it in the header `X-User-Uid` | otherwise anyone could read others' wallets; the path already holds `walletUid` / `transactionId`, a GET has no body |
| one path `/transactions/{type}/init` (and `/confirm`) with a `oneOf` body | six paths `/transactions/{deposit,withdrawal,transfer}/{init,confirm}`, each with its own body | the same URLs for the client; different operations are not mixed, each body has its own class and its own validation |
| `/transactions/{transactionId}/confirm` in the list of functions | `/transactions/{type}/confirm`, as in the contract | `init` creates nothing, so there is no `transactionId` before `confirm` |
| Feign client in individuals-api | the generated reactive `transaction-service-client`, as `person-service-client` | individuals-api is WebFlux, Feign would block the event loop |
| ShardingSphere Spring Boot Starter | ShardingSphere-JDBC as the driver (`ShardingSphereDriver` + YAML rules) | the starter was removed in ShardingSphere 5.3 |
| `client/KafkaProducer`, `client/KafkaConsumer` | `kafka/TransactionKafkaConsumer` | Kafka's own classes share those names; `client` is the package of the generated `transaction-service-client`, the Kafka classes get a package of their own |
| port 8082 | 8084 | 8082 is person-service, 8083 is Nexus |
| transfer between any wallets | transfer between wallets of one user (one shard, one ACID transaction) | transfers between users are out of scope for now; they would touch two shards and become a saga |

### Decisions

| Decision | Value |
|---|---|
| Web stack | Spring MVC, Spring Data JPA with Hibernate, over ShardingSphere-JDBC - blocking, like person-service. Only the generated `transaction-service-client` is reactive: it runs in individuals-api, never in transaction-service |
| Packages | by layer, as person-service (`entity`, `repository`, `service`, `mapper`, `rest`, `exception`, `config`, `validation`); inside `entity` grouped by topic: `entity.wallet` (`WalletEntity`, `WalletTypeEntity`, `WalletStatus`) and `entity.transaction` (`TransactionEntity`, `TransactionStatus`, `TransactionPaymentType`) - two topics, more entities to come. `TransactionPaymentType` is the Java name of the database enum `payment_type` |
| Sharding | 2 shards, key `user_uid`, `INLINE` algorithm `hash(user_uid) % 2` (`HASH_MOD` is an auto algorithm in 5.5.3 and would rename the tables to `wallets_0`, `wallets_1`); `wallets`, `transactions` by `user_uid`, `wallet_types` copied to every shard (`BROADCAST`). Rules in `sharding.yaml`. Every query carries `user_uid`, except the lookup by `payment_key` and the metrics, which read both shards on purpose |
| Migrations | Flyway runs on each shard directly (`ShardMigrations`), before the ShardingSphere DataSource is created: through ShardingSphere it would see one logical database. `flyway-core` without the Spring Boot starter. Each shard keeps its own `flyway_schema_history` |
| Schema | the handout's DDL, plus `transactions.request_id`, `payment_method_id`, `payment_key`; tables in `public` |
| Delivery | nothing is published to Kafka: confirm commits the transaction with its `paymentKey`, individuals-api creates the payment after the commit (§3). This service only reads the outcome. Rejected: an outbox for a request event - the provider is called over REST by payment-service, a Kafka request would be a second way to the same call |
| Finalization | `TransactionKafkaConsumer.onPaymentStatusUpdated` → `TransactionService.finishPayment(paymentKey, outcome, reason)` in one transaction: the row by `payment_key`, then `finishPending` - `UPDATE transactions … WHERE uid AND user_uid AND type AND status = 'PENDING'`. 1 row - first processing (a deposit COMPLETED credits `amount`, a withdrawal FAILED returns `amount + fee`); 0 rows - the status is read: the same outcome → a repeat (log INFO, nothing changes); the opposite outcome → `TRANSACTION_INCONSISTENT` (log ERROR, counter `transaction_inconsistent_total{type}`, alert): the provider took or paid money for a transaction already ended, support settles it. No row for the key → `TRANSACTION_NOT_FOUND` → the DLT at once. An exception → rollback, retry with a pause (`DefaultErrorHandler`), then the DLT |
| Retries and the DLT | an outcome is a fact (the card is already charged): it is never dropped, only applied later. A shard that is down: 20 retries, 30 s apart (`transaction.kafka.retry-*`), then `payment.status.updated.transaction-service.dlt` (the DLT is per consumer: payment-service reads the same topic with its own DLT). `TransactionServiceException` (an unknown key) and an unreadable message go to the DLT at once. While an outcome waits, its partition waits with it |
| DLT by hand | nothing reads the DLT; the `TransactionDeadLetters` alert says something is there. Kafka UI shows the message with its headers. Once the cause is fixed, the message is published again to `payment.status.updated` with the same key (`paymentKey`); a repeat is safe, the transition out of `PENDING` turns it into 0 rows |
| Incoming answers | an idempotent consumer, no inbox table: the transition out of `PENDING` already turns a repeated answer into 0 rows. An inbox (the message id written in the same transaction) is needed only when the processing itself is not idempotent |
| Events | `PaymentStatusUpdated` (`paymentKey`, `status` SUCCESS / FAILED, `reason`, `providerPaymentId`, `eventId`, `occurredAt`) from the `event-contracts` jar in Nexus, shared by payment-service, webhook-service and this service. The outcome carries no sums: what to credit comes from the database. Avro 1.12 loads only trusted classes: `KafkaConfig` adds the event package |
| Events jar | `event-contracts` (Nexus) is the shared events library; this service publishes no events of its own |
| Topics | reads `payment.status.updated` (created by webhook-service, its publisher; key `paymentKey`, 4 partitions); creates only its own DLT `payment.status.updated.transaction-service.dlt` (`KafkaAdmin.NewTopics`) |
| Trace over Kafka | `traceparent` travels as a Kafka header, never as an Avro field. The listener observation reads the header, so the outcome continues the trace of the provider's notification in webhook-service. init and confirm are two HTTP requests, so two traces: init writes its `traceparent` into the signed offer (`OfferTerms.traceparent`, no database write at init, cannot be forged); confirm keeps its own trace - it comes from individuals-api, which goes on with it to payment-service - and starts a child span `offer.link` with a Span Link to the init span (`Span.Builder.addLink`; a link is set only when a span starts, and the confirm span is already running). Tempo shows the link both ways. Continuing init's trace instead was rejected: confirm would leave the trace of the request that actually arrived and the individuals-api part of it |
| Fake Payment Provider | a REST payment gateway in its own module (module 5); this service never talks to it: payment-service calls it, webhook-service hears its notifications |
| Metrics | `@Observed` on the services: `transaction_operations_seconds`, `wallet_operations_seconds` by `operation` and `error`. `TransactionMetrics`: `transaction_pending` and `…_pending_oldest_seconds` (read from both shards every `transaction.metrics.refresh-interval`, 15 s; a scrape never queries the database; the age is counted by the database, `now() - created_at`), `transaction_events_dead_letter_total{topic}` (outcomes the consumer gave up on), `transaction_inconsistent_total{type}` (an outcome opposite to the stored status). `transaction_finished_total{type, status}` - transactions that reached `COMPLETED` or `FAILED`, once per transaction: counted only where the status really changes (`finishPending` changed a row, a transfer claimed its `requestId`) and only after the commit (`TransactionSynchronization.afterCommit`, registered by `TransactionMetrics.finishedAfterCommit`), so a repeated confirm, a repeated Kafka answer or a rollback adds nothing. The calls of `finalize` (`transaction_operations_seconds`) are no substitute: they include repeats and do not split `COMPLETED` from `FAILED`; the provider's counter does not prove transaction-service kept the result and has no transfers. `@TransactionalEventListener(AFTER_COMMIT)` was rejected: an event class, its publishing and a listener for one counter. Kafka client metrics (consumer lag) come from Spring Boot. The provider counts `provider_payments_total{operation, outcome}` |
| Aggregates over the shards | native SQL with an alias (`count(*) AS pending`): ShardingSphere 5.5.3 merges an aggregate by its alias, and Hibernate writes JPQL aggregates without one (`Can't find index: AggregationProjection`) |
| Alerts | `infra/prometheus/alerts.yml`, no Alertmanager: `TransactionPendingTooLong` (oldest `PENDING` > 5 min), `TransactionDeadLetters` (any in 5 min), `TransactionConsumerLag` (> 100 for 5 min), `TransactionInconsistent` (critical). Firing ones are on Prometheus `/alerts` and on the dashboard |
| Shard metrics | `postgres_exporter` per shard (job `transaction-shards`, label `shard`); the pools ShardingSphere opens (`ds_0`, `ds_1`) bound by `ShardPoolMetrics` with Spring Boot's `DataSourcePoolMetrics`: `jdbc_connections_*{name="ds_0"}`. ShardingSphere's default pool is 50 connections per shard. No full route counter: ShardingSphere-JDBC exposes none without its Java agent |
| Dashboard | `infra/grafana/dashboards/transaction-service.json`: HTTP, operations, finished transactions by type and status (`transaction_finished_total`; the stat "Transactions finished" counts them, not `finalize` calls), `PENDING`, lag, DLT, the contradictions, the provider's operations, a Shards row (load, rows per table, size, connections, pools, locks, deadlocks) and the logs of both services |
| Offer token | `base64url(JSON OfferTerms) + "." + base64url(HMAC-SHA256)`: the terms are readable, not changeable; besides the money terms they carry the init request's `traceparent` (see "Trace over Kafka"). `OfferTokenSigner` issues and reads it (`readVerified`: the signature compared in constant time, `MessageDigest.isEqual`; a new `Mac` per call, it is not thread-safe); `OfferTokenValidator` adds the owner (`userUid` = `X-User-Uid`) and the type (= the endpoint). Any failure → `400 OFFER_TOKEN_INVALID`. The key is `transaction.offer.secret` from `TRANSACTION_OFFER_SECRET` (`.env`), no default: the service does not start without it. Lifetime `transaction.offer.ttl`, 5 minutes; time comes from a `Clock` bean, tests fix it |
| Order in confirm | validate the token (nothing touched yet) → claim the `requestId` → taken: a repeat, `200` with the existing transaction, the expiry is not checked → new: the expiry (`400 OFFER_EXPIRED`, the rollback frees the claim) → lock, funds, debit as before |
| Idempotency of confirm | the first statement of the confirm transaction claims the `requestId` of the token: `INSERT … 'PENDING', :requestId ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid`. 1 row - this request owns it; 0 rows - a repeat → `200` with the existing transaction and its status. Other terms under the same `requestId` cannot come: they would need a new signature. A concurrent second INSERT waits for the first transaction; a rollback frees the `requestId`. ShardingSphere 5.5.3 parses the statement; the concurrent case is checked by `ShardingIT` on two shards |
| Request validation | `@Valid` in the controller, before any database transaction: required fields, UUIDs, `amount > 0` with at most 2 decimals; for a transfer `walletUid ≠ targetWalletUid`. Failure → `400`, nothing written |
| Fee and balance | init computes the fee after the wallet is read and checks `balance < amount + fee` → `400`; the fee goes into the token. confirm takes `amount` and `fee` from the token (a fee rate changed in between does not touch an issued offer), inserts them with the claim and checks the balance again after the lock: the money may be gone since init |
| Fee rate | a share of the amount per operation in `transaction.fee` (`FeeProperties`): deposit `0`, withdrawal `0.01`, transfer `0.005`; rounded half up to cents. A private method of `TransactionService`, its only user; an environment variable such as `TRANSACTION_FEE_WITHDRAWAL` overrides it |
| Unknown wallet in confirm | the claim INSERT runs first and `transactions.wallet_uid` references `wallets`: a wallet missing from the user's shard fails it on `transactions_wallet_uid_fkey`. `GlobalExceptionHandler` answers `404 WALLET_NOT_FOUND` for that constraint (as person-service does for the email index); the transaction rolls back, the `requestId` stays free |
| `payment_type` in SQL | the type is a literal in the `requestId` claim (`'DEPOSIT'`), one statement per operation: ShardingSphere 5.5.3 rewrites `CAST(:type AS payment_type)` into broken SQL. The search filter and `finishPending` compare the column as text (`cast(type as varchar) = ?`, the parameter is `type.name()`): ShardingSphere binds the parameter as `varchar`, and PostgreSQL has no `payment_type = varchar` |
| Locks | confirm of a withdrawal and a transfer reads the wallet(s) `FOR NO KEY UPDATE`; a transfer locks both in `ORDER BY uid`, so two opposite transfers never deadlock. `NO KEY`, not `FOR UPDATE`: the claim INSERT has already put `FOR KEY SHARE` on the wallet through its foreign key, and `FOR UPDATE` would wait for that lock of a concurrent claim - two confirms on one wallet deadlocked. The lock guards different operations on one wallet, `requestId` guards repeats of the same one |
| Search | only the user's rows (`user_uid` first, so one shard); each filter given adds one condition (`TransactionSpecifications`); newest first, `uid` breaks a tie, so pages never overlap. A `Slice`, not a `Page`: the contract returns a plain array without a total, a `Page` would run a `count(*)` over all matching rows for nothing |
| Date range | `dateFrom` included, `dateTo` not; `dateFrom` after `dateTo` → `400 VALIDATION_ERROR` from `DateRangeValidator`, called by the service. Not a constraint on the controller: Bean Validation forbids parameter constraints on a method that implements an interface method, and the controller implements the generated `TransactionsApi` |
| Balance | never negative: `amount > 0`, the check after the fee, the lock. A `CHECK (balance >= 0)` in the migration as the last guard |
| Deposit | no balance check; the provider's refusal → `PaymentStatusUpdated FAILED` → the deposit `FAILED`, the balance does not change |
| Soft delete | every wallet read carries `archived_at IS NULL` |
| Failures | a database error at any step → rollback, `500`, nothing written. A response lost after the commit → the client repeats confirm with the same `offerToken` → `200` with the same transaction, even after the offer expired |
| Errors | RFC 9457 body with `timestamp`, `error`, `traceId`, `details`, as person-service |
| Caller | only a platform service gets in: every request except the actuator, the OpenAPI documents and Swagger UI needs a Keycloak token with the realm role `SERVICE` (`SecurityConfig`, resource server, `jwk-set-uri` from `KEYCLOAK_URL` / `KEYCLOAK_REALM`). No token or a foreign signature → `401 AUTHENTICATION_REQUIRED`, a user token → `403 ACCESS_DENIED`, through `GlobalExceptionHandler`. Why: the port 8084 is published and `X-User-Uid` is taken on trust, so without it anyone could confirm a transaction as any user. `X-User-Uid` is still trusted, now only from a caller with `SERVICE`. The decision, the rejected options and the `iss` trap: rule 7 in §3 of the root `CONTEXT.md`. `SecurityConfig` is deliberately this service's own: the same text sits in the other internal service, but a shared jar was rejected - they are settings of two applications and may diverge (another open path in one of them must not touch the other) |

### Contract

`transaction-service/openapi/transaction-service.yaml`, generated with the same
plugin and settings as person-service: server interfaces `WalletsApi`,
`TransactionsApi` (implemented by `WalletRestControllerV1`,
`TransactionRestControllerV1`) and the reactive `transaction-service-client`.
Avro classes of the events come from `.avsc` files in a later step.

| Item | Value |
|---|---|
| DTO names | schemas exactly the handout's: `CreateWalletRequest`, `WalletResponse`, `DepositInitRequest`, `WithdrawalInitRequest`, `TransferInitRequest`, `TransactionInitResponse`, `DepositConfirmRequest`, `WithdrawalConfirmRequest`, `TransferConfirmRequest`, `TransactionConfirmResponse`, `TransactionStatusResponse`, `ErrorResponse`. The generated Java classes carry a `Dto` suffix (`modelNameSuffix`), as in person-service: `WalletResponseDto` goes over HTTP, the entity stays inside |
| `TransactionInitResponse` | `amount`, `fee`, `total`, `expiresAt`, `offerToken`; a transfer between currencies also `rate`, `targetAmount` (§2) |
| `*ConfirmRequest` | only `offerToken` (`minLength: 1`); the terms come from inside it |
| `TransactionConfirmResponse` | `transactionId`, `status` |
| `TransactionStatusResponse` | the same in the status and in the search: `transactionId`, `type`, `status`, `walletUid`, `targetWalletUid`, `amount`, `fee`, `rate`, `targetAmount` (between currencies only), `failureReason`, `createdAt` |
| `amount` checks | `> 0` from `exclusiveMinimum`; at most 2 decimals - the standard `@Digits(fraction = 2)` put on the field through `x-field-extra-annotation` |
| `walletUid ≠ targetWalletUid` | our own class-level `@DifferentWallets` with a `ConstraintValidator` in the `validation` package, put on `TransferInitRequest` through `x-class-extra-annotation`; confirm gets the wallets from the signed offer. Without it the same wallet twice reads as one row and would answer `404` |
| `TransferWallets` | interface with `getWalletUid()` and `getTargetWalletUid()`; `TransferInitRequest` implements it through `x-implements`, so the validator reads them without knowing the generated classes and works in the server and in the client jar alike |
| Enum query parameters | `?type=deposit` is converted by the contract value through the generated `EnumConverterConfiguration` (`fromValue`); `Enum.valueOf` knows only `DEPOSIT`. An unknown value → `400 VALIDATION_ERROR` |
| Client | `openApiGenerateClient`: `spring-http-interface`, reactive; its own `client` source set and `transaction-service-client` jar holding the client API, its DTOs and `@DifferentWallets` with its validator and `TransferWallets` (only these files of `validation`: the rest needs the service's own classes) |

### Done

- [x] Module skeleton: `com.dezxxx.transaction`, Spring MVC, port 8084, unit and
      integration test tasks, `gradlew` executable
- [x] C4 diagrams: container, component and eight sequence diagrams (deposit,
      transfer, withdrawal, wallet create, wallet by id, a user's wallets,
      transaction status, search). Every failure branch, transaction boundaries
      and what is written to the database. English in the repository
- [x] The design review: every comment of the teacher answered in the diagrams;
      the design is approved
- [x] Contract decisions above
- [x] The contract `openapi/transaction-service.yaml`, server and client generation,
      `@DifferentWallets` with its unit tests. Swagger UI at `/swagger-ui.html` shows the contract file
      itself (springdoc, as in person-service); the endpoints not written yet answer `501`
- [x] `transaction-service-client` is published (`maven-publish`, as in person-service);
      in the `Makefile` under `transaction-*`
- [x] Migrations V001-V002, ShardingSphere-JDBC over two PostgreSQL shards, Flyway
      on each shard; `ShardingIT` checks both shards, the broadcast table, one shard
      per wallet, the concurrent `requestId` claim and `CHECK (balance >= 0)`
- [x] `Dockerfile`, both shards in compose, `make verify` / `rebuild` build the image,
      Prometheus scrapes `/actuator/prometheus`

- [x] Wallets by the diagrams: create, by id, a user's wallets. `WalletRestControllerV1` →
      `WalletService` → `WalletRepository`, `WalletTypeRepository`; `WalletMapper`;
      `GlobalExceptionHandler` (RFC 9457, as person-service) with `TransactionServiceException`
      (Spring already has a `TransactionException`). Wallet types USD and EUR seeded by V003,
      the uid ends with the ISO 4217 number (`…0840`, `…0978`). Tracing over OTLP, as person-service
- [x] Deposit init and confirm by the diagram: `TransactionRestControllerV1` → `TransactionService` →
      `TransactionRepository`, `WalletService`; `TransactionMapper`.
      confirm claims the `requestId`, writes the `PENDING` transaction and an unsent `DepositRequested`
      (JSON payload, `traceparent`) in one database transaction; a repeat → `200`
- [x] Kafka (KRaft) + Schema Registry in compose; `TransactionKafkaConsumer` (finalization, retries, DLT);
      `TransactionKafkaIT` against a real Kafka
- [x] Fake Payment Provider: its own module, image and `provider-*` targets in the `Makefile`
- [x] Metrics, alerts and the Grafana dashboard above; `TransactionMetricsIT` checks the sum over both
      shards and the shard pools; `postgres_exporter` per shard
- [x] Withdrawal init and confirm by the diagram: init and confirm check `balance >= amount + fee`
      (`400 INSUFFICIENT_FUNDS`); confirm reads the wallet `FOR NO KEY UPDATE`, debits `amount + fee` (a reserve),
      writes the `PENDING` transaction and `WithdrawalRequested` in one database transaction.
      `WithdrawalFailed` returns the reserve, `WithdrawalCompleted` keeps it. `TransactionWithdrawalIT`
      races two confirms on one wallet: one `200`, one `400`, the balance never below zero
- [x] Transfer init and confirm by the diagram: both wallets are the user's and `ACTIVE`
      (currencies: §2); confirm locks both `ORDER BY uid FOR NO KEY UPDATE`, debits `amount + fee`,
      credits `amount` (between currencies `targetAmount`) and finishes the transaction `COMPLETED` in one database transaction, without Kafka.
      `TransactionTransferIT` races A→B against B→A: both `200`, no deadlock
- [x] Transaction status and search by the diagrams: the status of the user's own transaction (another
      user's → `404 TRANSACTION_NOT_FOUND`); the search by wallet, type, status and dates, page by page,
      newest first. `TransactionStatusSearchIT` checks every filter, pages without overlap, another
      user's wallet → an empty list and the `400` answers
- [x] `postman/transaction-service.postman_collection.json`: Ivan's wallets, a deposit (completed and one
      above the provider limit, declined), a withdrawal, a transfer, the status and every search filter,
      then every error answer; the deposit and withdrawal statuses repeat themselves while `PENDING`.
      Each run makes fresh users. Swagger UI shows the contract file itself
- [x] The diagrams match the code: the search compares `type` as text and reads `size + 1` rows
      (a `Slice`), the confirm locks read `wallets` alone and the currency after the lock
- [x] transaction-service in the configuration map of the root `CONTEXT.md`
- [x] `transaction-service-client` in individuals-api, by the container diagram: the client beans,
      `/api/v1/wallets` and `/api/v1/transactions` with the user from the token (individuals-api `CONTEXT.md`)
- [x] The offer token links init and confirm (the teacher's review of 2026-10-27): `OfferTerms`,
      `OfferTokenSigner`, `OfferTokenValidator`, `OFFER_TOKEN_INVALID` and `OFFER_EXPIRED` instead of
      `409 REQUEST_ID_CONFLICT`; the contract, the sequence and component diagrams, unit tests of the signer
      on a real HMAC, integration tests for a forged token, another user's token and a token of another
      operation; both Postman collections; `TRANSACTION_OFFER_SECRET` in `.env.example` and compose
- [x] The teacher's review of PR #2, five fixes in one batch:
      - only a platform service gets in: `SecurityConfig`, `AUTHENTICATION_REQUIRED` / `ACCESS_DENIED`,
        `401` / `403` on every operation of the contract, `TestTokens`, `ServiceAuthIT`; Postman takes the
        service token first and ends with the refused requests (rule 7 of the root CONTEXT)
      - the deposit fee is charged: `total` in `DepositRequested`, the provider charges it,
        `TransactionDepositFeeIT` with a 2 % deposit fee
      - an answer of another type is not applied: `finishPending` matches the type,
        `TRANSACTION_TYPE_MISMATCH` → DLT, `answerOfAnotherTypeGoesToDlt`
      - confirm linked to its init (two traces, link one way: confirm → init): `traceparent` in `OfferTerms`, the `offer.link` span with a Span Link
      - the business counter `transaction_finished_total` by type and status, after the commit, only on a real
        status change; the dashboard panel; checked on repeated answers and repeated confirms

### Next

- [ ] Query time per shard: `pg_stat_statements` is not loaded in the shards, the dashboard shows
      the service-side time; a full route counter needs the ShardingSphere Java agent
- [ ] Grafana legends read like Java names (`@Observed` operation tags in camelCase)
- [ ] Open: `transactions.type` as `VARCHAR(32)` with a CHECK instead of the enum `payment_type` of the handout's DDL.
      The same protection against a wrong value, and plain `t.type = :type` would work through ShardingSphere: no
      literal per operation, no text comparison. Kept for now: it changes the handout's DDL and every workaround
      at once, not part of the review fixes; `finishPending` fell into this trap in the review fixes

---

## 2. Module 4 — transfer between currencies

Branch `module-4-currency-rate-service`. The rates live in currency-rate-service; transaction-service only
computes with the rates it is given. Diagrams: `docs/diagrams/transaction-service/sequence-transfer.puml` and
`docs/diagrams/currency-rate-service/sequence-transfer-between-currencies.puml`.

### Decisions

| Decision | Value |
|---|---|
| Who gets the rate | individuals-api asks currency-rate-service and passes the rates in `transfer/init`. transaction-service never calls currency-rate-service: no client, no token, no circuit breaker here. Why: the teacher's review of 2026-11-09 - only the orchestrator (individuals-api) holds a token and calls the services; inner services never call each other. Rejected: transaction-service asking for the rate itself |
| Request | `TransferInitRequest` + optional `sourceCode`, `destinationCode` (`^[A-Z]{3}$`), `rate`, `rateToUsd` (`> 0`, `@Valid`). One currency: none of them; two currencies: all four. The fields exist only in this service's contract: the client of individuals-api has its own three-field request and never sends a rate |
| `CURRENCY_MISMATCH` | `400`, the codes or rates in the request do not match the wallets: codes other than the wallets' currencies (source, then target), codes or a rate for one currency, no `rate` / `rateToUsd` for two. Codes in `WalletService.getActiveWallets`, rates in `TransactionService.conversion`. The codes come from this service's own wallets through individuals-api, so in normal work they always match: the check catches a bug in individuals-api (source and destination swapped → EUR→UAH ≈ 50.13 applied to 150 UAH, ≈ 7520 EUR credited instead of 2.99). It checks the codes only: a wrong rate under the right codes is not caught. individuals-api answers the client `500` - the client sent no codes |
| Amounts | `targetAmount = amount × rate`, HALF_UP to 2 digits; the rate is never rounded. Minimum: `amount × rateToUsd`, HALF_UP to 2 digits, `≥ transaction.transfer.min-conversion-amount-usd` (1.00, `TransferProperties`), else `400 AMOUNT_TOO_SMALL`; `targetAmount = 0.00` → `400 AMOUNT_TOO_SMALL`, nothing to credit. The fee stays 0.5 % of `amount` in the source currency; the funds are checked against `amount + fee` |
| Offer and confirm | `OfferTerms` carries `rate` and `targetAmount`, signed: confirm cannot get another rate, a rate updated after init does not touch an issued offer. The claim INSERT writes `rate` and `target_amount` into `transactions`; confirm debits `amount + fee` and credits `targetAmount` |
| No currency check on confirm | the currencies are checked at init only: they are inside the signed token, and a wallet never changes its type. If changing a wallet's type is ever added, confirm must check the currencies again after the DB row lock (`FOR NO KEY UPDATE`) |
| One currency: no rate | `rate` and `targetAmount` stay null in the token, NULL in `transactions`, absent from the answers (individuals-api drops nulls, `non_null`); confirm credits `amount`. Two mapper methods: `toInitResponse` and `toTransferInitResponse`. Rejected: `rate 1` and `targetAmount = amount` on every transfer - the row and the answer would show a conversion that never happened |
| Several wallets of one currency | allowed: the one-currency transfer of module 3 moves money between them |

### Done

- [x] V001: `transactions.rate`, `transactions.target_amount`; `TransactionEntity` fields; the claim of a transfer writes them
- [x] `getActiveWallets` / `lockActiveWallets`, the codes check, `TransferProperties`,
      `AMOUNT_TOO_SMALL`, `OfferTerms` with `rate` and `targetAmount`, `toTransferInitResponse`, the status with both fields
- [x] Tests: unit `WalletServiceTest`, `TransactionServiceTransferTest`, `TransactionMapperTest` with a non-zero fee
      and rate; integration `TransactionConversionIT` (offer, confirm with balances and the row, minimum, `0.00`,
      wrong codes, no rate, a rate for one currency)

### Next

- [ ] `transaction-service-client` published again: individuals-api needs `rate`, `targetAmount` and the new request fields
- [ ] Postman: a transfer between currencies and its refusals

---

## 3. Module 6 — payment-service between the platform and the provider

Branch `module-6-payment-service`. The provider is called by payment-service only; this service keeps the money and
the transaction and learns the outcome from Kafka. Diagrams: `docs/diagrams/transaction-service/sequence-deposit.puml`,
`sequence-withdrawal.puml` and the cross-service `docs/diagrams/sequence-deposit.puml`, `sequence-withdrawal.puml`.

### Decisions

| Decision | Value |
|---|---|
| The payment key | confirm of a deposit or a withdrawal creates `paymentKey` (`UUID.randomUUID()`) and writes it with the claim into `transactions.payment_key` (`uk_transactions_payment_key`, unique per shard; enough for a random UUID) in the same database transaction; the answer carries `paymentKey` and the amount to pay (a deposit `amount + fee`, a withdrawal `amount`). One link for the whole chain: `externalId = paymentKey` at the provider. Why a key of ours and not payment-service's id: it exists before payment-service is called, so a lost answer is resolved by repeating with the same key, and the outcome event always finds its row. Rejected: the transaction id as the key (payment-service would know transactions), the payment's id plus a later attach call (one more call and one more half state) |
| Deposit init | `DepositInitRequest` + `paymentMethodId`, `country`: they travel in the signed offer to confirm and into `transactions.payment_method_id`; the method's limits are checked by individuals-api with payment-service before init |
| Cancel | `POST /api/v1/transactions/{transactionId}/cancel`: the compensation individuals-api calls once when the payment was not created. One database transaction: `finishPending` → `FAILED`, reason `CANCELLED`, and for a withdrawal `amount + fee` back to the wallet. A transfer, or a row no longer `PENDING` (the outcome event came first) → `409 TRANSACTION_NOT_CANCELLABLE`; another user's or unknown → `404 TRANSACTION_NOT_FOUND`. A failed cancel is reported by individuals-api (`503 PAYMENT_NOT_COMPENSATED`, ERROR, counter); the row stays `PENDING` and `TransactionPendingTooLong` fires |
| The outcome | `finishPayment` (§1 "Finalization"): only from `PENDING`; an outcome opposite to a cancel → `TRANSACTION_INCONSISTENT`, nothing changes, support settles it |

### Done

- [x] V001: `transactions.payment_method_id`, `transactions.payment_key`; the claims write the key; the confirm answer
      carries `paymentKey`
- [x] `cancelTransaction`, `finishPayment`, `TransactionKafkaConsumer` on `payment.status.updated`, its DLT and the
      counters `transaction_inconsistent_total`, `transaction_events_dead_letter_total`
- [x] The alert `TransactionInconsistent`, the dashboard panel of contradictions, the lag on `payment.status.updated`
- [x] `postman/transaction-service.postman_collection.json`: the payment created in payment-service between confirm
      and the status, a refused payment and its cancel
- [x] The module-3 request events removed: `outbox_events`, the producer, its metrics, alert and panels, the
      schemas `avro/*.avsc` and the `transaction-service-events` jar; nothing publishes from this service

### Next

- [ ] The full build and run of module 6
