# CONTEXT - transaction-service

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only transaction-service.

Wallets and their transactions: deposit, transfer, withdrawal. The source of truth about money.

| Linked with | How | Details |
|---|---|---|
| individuals-api | the only caller, service token with the role `SERVICE` and the user in `X-User-Uid` | [`individuals-api/CONTEXT.md`](../individuals-api/CONTEXT.md) §4 (what the client is told), §5, §6 (the saga: cancel, the provider's id) |
| payment-service | no call: individuals-api takes `transactionId` from the confirm answer to it | [`payment-service/CONTEXT.md`](../payment-service/CONTEXT.md) §3 |
| webhook-service | no call: through Kafka, `payment.status.updated` brings the outcome | [`webhook-service/CONTEXT.md`](../webhook-service/CONTEXT.md) §3, §4 |
| currency-rate-service | no call: individuals-api brings the rates in `transfer/init` | [`currency-rate-service/CONTEXT.md`](../currency-rate-service/CONTEXT.md) §4 |
| person-service | no link: a wallet belongs to `user_uid` | [`person-service/CONTEXT.md`](../person-service/CONTEXT.md) §1 |
| notification-service | no call: it reads `transaction.status.changed` | [`notification-service/CONTEXT.md`](../notification-service/CONTEXT.md) §3; §4 here |

---

## 1. Wallets and transactions

Diagrams: `docs/diagrams/transaction-service/`.

### What shapes the service

| Decision | Why |
|---|---|
| wallets live inside transaction-service, one database | the debit and the transaction row commit in one database transaction |
| a withdrawal is one database transaction: lock the wallet, debit, `PENDING` | a crash between two steps would leave money debited with no transaction |
| confirm writes `PENDING` and sends nothing; individuals-api creates the payment in payment-service by the transaction's id | the provider is called by payment-service only; the transaction committed before the call lets the outcome event always find the row |
| the outcome comes as `PaymentStatusUpdated` (`payment.status.updated`), published by webhook-service from the provider's notification | without it the operation never ends |
| a failed deposit ends `FAILED`, the balance does not change | otherwise it would stay `PENDING` forever |
| the outcome carries `transactionUid` only; `findById` reads both shards | the provider and the event know nothing of our users; one indexed read per shard |
| events in Avro with Schema Registry | the registry refuses an incompatible schema |
| `init` stores nothing and returns a signed `offerToken` with its terms (`requestId`, user, type, wallets, `amount`, `fee`, `expiresAt` = 5 minutes); `confirm` takes only that token and does exactly what it says. The `requestId` from the token goes to `transactions.request_id`, unique per `user_uid` | confirm carries out the offer init made, not new terms from the client; the signature makes the amount, fee and wallets unchangeable, and a repeated `confirm` returns the existing transaction instead of a second debit |
| individuals-api fills `userUid` from the token; every operation but the list of a user's wallets (the user is in its path) gets it in the header `X-User-Uid` | otherwise anyone could read others' wallets; the path already holds `walletUid` / `transactionId`, a GET has no body |
| six paths `/transactions/{deposit,withdrawal,transfer}/{init,confirm}`, each with its own body | different operations are not mixed, each body has its own class and its own validation |
| ShardingSphere-JDBC as the driver (`ShardingSphereDriver` + YAML rules) | its Spring Boot starter was removed in ShardingSphere 5.3 |
| the Kafka classes live in the package `kafka` | `client` is the package of the generated `transaction-service-client` |
| a transfer only between wallets of one user (one shard, one ACID transaction) | between users it would touch two shards and become a saga |

### Decisions

| Decision | Value |
|---|---|
| Web stack | Spring MVC, Spring Data JPA with Hibernate, over ShardingSphere-JDBC - blocking, like person-service. Only the generated `transaction-service-client` is reactive: it runs in individuals-api, never in transaction-service |
| Packages | by layer, as person-service (`entity`, `repository`, `service`, `mapper`, `rest`, `exception`, `config`, `validation`); inside `entity` grouped by topic: `entity.wallet` (`WalletEntity`, `WalletTypeEntity`, `WalletStatus`) and `entity.transaction` (`TransactionEntity`, `TransactionStatus`, `TransactionPaymentType`) - two topics, more entities to come. `TransactionPaymentType` is the Java name of the database enum `payment_type` |
| Sharding | 2 shards, key `user_uid`, `INLINE` algorithm `hash(user_uid) % 2` (`HASH_MOD` is an auto algorithm in 5.5.3 and would rename the tables to `wallets_0`, `wallets_1`); `wallets`, `transactions` by `user_uid`, `wallet_types` copied to every shard (`BROADCAST`). Rules in `sharding.yaml`. Every query carries `user_uid`, except the lookup of the outcome event by `uid` and the metrics, which read both shards on purpose |
| Migrations | Flyway runs on each shard directly (`ShardMigrations`), before the ShardingSphere DataSource is created: through ShardingSphere it would see one logical database. `flyway-core` without the Spring Boot starter. Each shard keeps its own `flyway_schema_history`. `V001` tables, `V002` constraints and indexes, `V003` wallet types, `V004` `external_id`, the recovery columns and `outbox_events`, without `payment_key` |
| Schema | tables in `public`: `wallet_types`, `wallets`, `transactions`, `outbox_events`; wallet types USD, EUR, UAH and ILS seeded by V003, the uid ends with the ISO 4217 number (`…0840`, `…0978`, `…0980`, `…0376`) |
| Delivery | no request event: confirm commits the transaction `PENDING`, individuals-api creates the payment after the commit (§3). This service reads the outcome and publishes only the final status (§4). Rejected: an outbox for a request event - the provider is called over REST by payment-service, a Kafka request would be a second way to the same call |
| Finalization | `TransactionKafkaConsumer.onPaymentStatusUpdated` → `TransactionService.finishPayment(transactionUid, outcome, failureReason, externalId)` in one transaction: the row by `uid` (both shards), then `finishPending` - `UPDATE transactions … WHERE uid AND user_uid AND type AND status = 'PENDING'`. 1 row - first processing (a deposit COMPLETED credits `amount`, a withdrawal FAILED returns `amount + fee`); 0 rows - the row is read again: another provider id stored → `PROVIDER_PAYMENT_MISMATCH` → the DLT at once, nothing changes (§4); the same outcome → a repeat (log INFO, nothing changes); the opposite outcome → `TRANSACTION_INCONSISTENT` (log ERROR, counter `transaction_inconsistent_total{type}`, alert): the provider took or paid money for a transaction already ended, support settles it. No row for the id → `TRANSACTION_NOT_FOUND` → the DLT at once. An exception → rollback, retry with a pause (`DefaultErrorHandler`), then the DLT |
| Retries and the DLT | an outcome is a fact (the card is already charged): it is never dropped, only applied later. A shard that is down: 20 retries, 30 s apart (`transaction.kafka.retry-*`), then `payment.status.updated.transaction-service.dlt` (the DLT is per consumer: payment-service reads the same topic with its own DLT). `TransactionServiceException` (an unknown key) and an unreadable message go to the DLT at once. While an outcome waits, its partition waits with it |
| DLT by hand | nothing reads the DLT; the `TransactionDeadLetters` alert says something is there. Kafka UI shows the message with its headers. Once the cause is fixed, the message is published again to `payment.status.updated` with the same key (`transactionUid`); a repeat is safe, the transition out of `PENDING` turns it into 0 rows |
| Incoming answers | an idempotent consumer, no inbox table: the transition out of `PENDING` already turns a repeated answer into 0 rows. An inbox (the message id written in the same transaction) is needed only when the processing itself is not idempotent |
| Events | `PaymentStatusUpdated` (`transactionUid`, `status` SUCCESS / FAILED, `reason`, `externalId`, `eventId`, `occurredAt`) from the `event-contracts` jar in Nexus, shared by payment-service, webhook-service and this service. The outcome carries no sums: what to credit comes from the database. Avro 1.12 loads only trusted classes: `KafkaConfig` adds the event package |
| Events jar | `event-contracts` (Nexus) is the shared events library: `PaymentStatusUpdated` is read here, `TransactionStatusChanged` is published here through the outbox (§4) |
| Topics | reads `payment.status.updated` (created by webhook-service, its publisher; key `transactionUid`, 4 partitions); creates its own DLT `payment.status.updated.transaction-service.dlt` and the topic it publishes, `transaction.status.changed` (§4) |
| Trace over Kafka | `traceparent` travels as a Kafka header, never as an Avro field. The listener observation reads the header, so the outcome continues the trace of the provider's notification in webhook-service. init and confirm are two HTTP requests, so two traces: init writes its `traceparent` into the signed offer (`OfferTerms.traceparent`, no database write at init, cannot be forged); confirm keeps its own trace - it comes from individuals-api, which goes on with it to payment-service - and starts a child span `offer.link` with a Span Link to the init span (`Span.Builder.addLink`; a link is set only when a span starts, and the confirm span is already running). Tempo shows the link both ways. Continuing init's trace instead was rejected: confirm would leave the trace of the request that actually arrived and the individuals-api part of it |
| Metrics | `@Observed` on the services: `transaction_operations_seconds`, `wallet_operations_seconds` by `operation` and `error`. `TransactionMetrics`: `transaction_pending` and `…_pending_oldest_seconds` (read from both shards every `transaction.metrics.refresh-interval`, 15 s; a scrape never queries the database; the age is counted by the database, `now() - created_at`), `transaction_events_dead_letter_total{topic}` (outcomes the consumer gave up on), `transaction_inconsistent_total{type}` (an outcome opposite to the stored status). `transaction_finished_total{type, status}` - transactions that reached `COMPLETED` or `FAILED`, once per transaction: counted only where the status really changes (`finishPending` changed a row, a transfer claimed its `requestId`) and only after the commit (`TransactionSynchronization.afterCommit`, registered by `TransactionMetrics.finishedAfterCommit`), so a repeated confirm, a repeated Kafka answer or a rollback adds nothing. The calls of `finishPayment` (`transaction_operations_seconds`) are no substitute: they include repeats and do not split `COMPLETED` from `FAILED`; the provider's counter does not prove transaction-service kept the result and has no transfers. `@TransactionalEventListener(AFTER_COMMIT)` was rejected: an event class, its publishing and a listener for one counter. Kafka client metrics (consumer lag) come from Spring Boot. The provider counts `provider_operations_finished_total{type, status}` |
| Aggregates over the shards | native SQL with an alias (`count(*) AS pending`): ShardingSphere 5.5.3 merges an aggregate by its alias, and Hibernate writes JPQL aggregates without one (`Can't find index: AggregationProjection`) |
| Alerts | `infra/prometheus/alerts.yml`, no Alertmanager: `TransactionPendingTooLong` (oldest `PENDING` > 5 min), `TransactionDeadLetters` (any in 5 min), `TransactionConsumerLag` (> 100 for 5 min), `TransactionInconsistent` (critical), `TransactionOutboxNotDrained` (unsent final statuses for 2 min, critical), `TransactionOutboxEventFailed` (a status event set aside, critical), `TransactionProviderPaymentMismatch` (another provider id reported). Firing ones are on Prometheus `/alerts` and on the dashboard |
| Shard metrics | `postgres_exporter` per shard (job `transaction-shards`, label `shard`); the pools ShardingSphere opens (`ds_0`, `ds_1`) bound by `ShardPoolMetrics` with Spring Boot's `DataSourcePoolMetrics`: `jdbc_connections_*{name="ds_0"}`. ShardingSphere's default pool is 50 connections per shard. No full route counter: ShardingSphere-JDBC exposes none without its Java agent |
| Dashboard | `infra/grafana/dashboards/transaction-service.json`: HTTP, operations, finished transactions by type and status (`transaction_finished_total`; the stat "Transactions finished" counts them, not `finishPayment` calls), `PENDING`, lag, DLT, the contradictions, the provider's operations, a Shards row (load, rows per table, size, connections, pools, locks, deadlocks) and the logs of both services |
| Offer token | `base64url(JSON OfferTerms) + "." + base64url(HMAC-SHA256)`: the terms are readable, not changeable; besides the money terms they carry the init request's `traceparent` (see "Trace over Kafka"). `OfferTokenSigner` issues and reads it (`readVerified`: the signature compared in constant time, `MessageDigest.isEqual`; a new `Mac` per call, it is not thread-safe); `OfferTokenValidator` adds the owner (`userUid` = `X-User-Uid`) and the type (= the endpoint). Any failure → `400 OFFER_TOKEN_INVALID`. The key is `transaction.offer.secret` from `TRANSACTION_OFFER_SECRET` (`.env`), no default: the service does not start without it. Lifetime `transaction.offer.ttl`, 5 minutes; time comes from a `Clock` bean, tests fix it |
| Order in confirm | validate the token (nothing touched yet) → claim the `requestId` → taken: a repeat, `200` with the existing transaction, the expiry is not checked → new: the expiry (`400 OFFER_EXPIRED`, the rollback frees the claim) → lock the wallet, check the funds, debit |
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
| Errors | the shared body: root, rule 10 of §3 |
| Caller | only a platform service with the service token: root, rule 7 of §3. Without it anyone who reaches the port 8084 could confirm a transaction as any user, because `X-User-Uid` is taken on trust. `SecurityConfig` is this service's own: root, rule 9 of §3 |

### Contract

`transaction-service/openapi/transaction-service.yaml`, generated with the same
plugin and settings as person-service: server interfaces `WalletsApi`,
`TransactionsApi` (implemented by `WalletRestControllerV1`,
`TransactionRestControllerV1`) and the reactive `transaction-service-client`.
The Avro classes of the events come from `event-contracts`.

| Item | Value |
|---|---|
| DTO names | the schemas: `CreateWalletRequest`, `WalletResponse`, `DepositInitRequest`, `WithdrawalInitRequest`, `TransferInitRequest`, `TransactionInitResponse`, `DepositConfirmRequest`, `WithdrawalConfirmRequest`, `TransferConfirmRequest`, `TransactionConfirmResponse`, `TransactionStatusResponse`, `ErrorResponse`. The generated Java classes carry a `Dto` suffix (`modelNameSuffix`), as in person-service: `WalletResponseDto` goes over HTTP, the entity stays inside |
| `TransactionInitResponse` | `amount`, `fee`, `total`, `expiresAt`, `offerToken`; a transfer between currencies also `rate`, `targetAmount` (§2) |
| `*ConfirmRequest` | only `offerToken` (`minLength: 1`); the terms come from inside it |
| `TransactionConfirmResponse` | `transactionId`, `status`; for a deposit and a withdrawal also what the payment is created with: `amount`, `currencyCode`, `paymentMethodId`, `country` |
| `PendingTransaction` | `userUid`, `type`, `transaction` (a `TransactionConfirmResponse`): what the recovery repeats the payment step with |
| `TransactionStatusResponse` | the same in the status and in the search: `transactionId`, `type`, `status`, `walletUid`, `targetWalletUid`, `amount`, `fee`, `rate`, `targetAmount` (between currencies only), `failureReason`, `createdAt` |
| `amount` checks | `> 0` from `exclusiveMinimum`; at most 2 decimals - the standard `@Digits(fraction = 2)` put on the field through `x-field-extra-annotation` |
| `walletUid ≠ targetWalletUid` | our own class-level `@DifferentWallets` with a `ConstraintValidator` in the `validation` package, put on `TransferInitRequest` through `x-class-extra-annotation`; confirm gets the wallets from the signed offer. Without it the same wallet twice reads as one row and would answer `404` |
| `TransferWallets` | interface with `getWalletUid()` and `getTargetWalletUid()`; `TransferInitRequest` implements it through `x-implements`, so the validator reads them without knowing the generated classes and works in the server and in the client jar alike |
| Enum query parameters | `?type=deposit` is converted by the contract value through the generated `EnumConverterConfiguration` (`fromValue`); `Enum.valueOf` knows only `DEPOSIT`. An unknown value → `400 VALIDATION_ERROR` |
| Client | `openApiGenerateClient`: `spring-http-interface`, reactive; its own `client` source set and `transaction-service-client` jar holding the client API, its DTOs and `@DifferentWallets` with its validator and `TransferWallets` (only these files of `validation`: the rest needs the service's own classes) |

### Known limits

- The query time per shard is not measured: `pg_stat_statements` is not loaded in the shards, the dashboard shows the
  service-side time; a full route counter needs the ShardingSphere Java agent.
- `transactions.type` is the database enum `payment_type`, so through ShardingSphere a parameter is compared as text
  (see "`payment_type` in SQL"). `VARCHAR(32)` with a CHECK would give the same protection without it.

---

## 2. Transfer between currencies

The rates live in currency-rate-service; transaction-service only
computes with the rates it is given. Diagrams: `docs/diagrams/transaction-service/sequence-transfer.puml` and
`docs/diagrams/currency-rate-service/sequence-transfer-between-currencies.puml`.

### Decisions

| Decision | Value |
|---|---|
| Who gets the rate | individuals-api asks currency-rate-service and passes the rates in `transfer/init`. transaction-service never calls currency-rate-service: no client, no token, no circuit breaker here. Why: only the orchestrator (individuals-api) holds a token and calls the services; inner services never call each other. Rejected: transaction-service asking for the rate itself |
| Request | `TransferInitRequest` + optional `sourceCode`, `destinationCode` (`^[A-Z]{3}$`), `rate`, `rateToUsd` (`> 0`, `@Valid`). One currency: none of them; two currencies: all four. The fields exist only in this service's contract: the client of individuals-api has its own three-field request and never sends a rate |
| `CURRENCY_MISMATCH` | `400`, the codes or rates in the request do not match the wallets: codes other than the wallets' currencies (source, then target), codes or a rate for one currency, no `rate` / `rateToUsd` for two. Codes in `WalletService.getActiveWallets`, rates in `TransactionService.conversion`. The codes come from this service's own wallets through individuals-api, so in normal work they always match: the check catches a bug in individuals-api (source and destination swapped → EUR→UAH ≈ 50.13 applied to 150 UAH, ≈ 7520 EUR credited instead of 2.99). It checks the codes only: a wrong rate under the right codes is not caught. individuals-api answers the client `500` - the client sent no codes |
| Amounts | `targetAmount = amount × rate`, HALF_UP to 2 digits; the rate is never rounded. Minimum: `amount × rateToUsd`, HALF_UP to 2 digits, `≥ transaction.transfer.min-conversion-amount-usd` (1.00, `TransferProperties`), else `400 AMOUNT_TOO_SMALL`; `targetAmount = 0.00` → `400 AMOUNT_TOO_SMALL`, nothing to credit. The fee stays 0.5 % of `amount` in the source currency; the funds are checked against `amount + fee` |
| Offer and confirm | `OfferTerms` carries `rate` and `targetAmount`, signed: confirm cannot get another rate, a rate updated after init does not touch an issued offer. The claim INSERT writes `rate` and `target_amount` into `transactions`; confirm debits `amount + fee` and credits `targetAmount` |
| No currency check on confirm | the currencies are checked at init only: they are inside the signed token, and a wallet never changes its type. If changing a wallet's type is ever added, confirm must check the currencies again after the DB row lock (`FOR NO KEY UPDATE`) |
| One currency: no rate | `rate` and `targetAmount` stay null in the token, NULL in `transactions`, absent from the answers (individuals-api drops nulls, `non_null`); confirm credits `amount`. Two mapper methods: `toInitResponse` and `toTransferInitResponse`. Rejected: `rate 1` and `targetAmount = amount` on every transfer - the row and the answer would show a conversion that never happened |
| Several wallets of one currency | allowed: the one-currency transfer moves money between them |

---

## 3. payment-service between the platform and the provider

The provider is called by payment-service only; this service keeps the money and
the transaction and learns the outcome from Kafka. Diagrams: `docs/diagrams/transaction-service/sequence-deposit.puml`,
`sequence-withdrawal.puml` and the cross-service `docs/diagrams/sequence-deposit.puml`, `sequence-withdrawal.puml`.

### Decisions

| Decision | Value |
|---|---|
| The id of the payment | the transaction's own `uid`: the answer of a confirm carries it as `transactionId` with the amount to pay (a deposit `amount + fee`, a withdrawal `amount`), payment-service and the event call it `transactionUid`, the outcome is looked up by it. Why our id and not payment-service's: it exists before payment-service is called, so a lost answer is resolved by repeating with the same id. Rejected: a separate key next to the transaction id (two ids of one thing), the payment's id plus a later attach call (one more call and one more half state). `V004` drops the column `payment_key` of the earlier schema and stops with an error while a PENDING deposit or withdrawal exists: its payment is known by that key, and its outcome would never find the transaction |
| Deposit init | `DepositInitRequest` + `paymentMethodId`, `country`: they travel in the signed offer to confirm and into `transactions.payment_method_id`; the method's limits are checked by individuals-api with payment-service before init |
| Cancel | `POST /api/v1/transactions/{transactionId}/cancel`: the compensation individuals-api calls once when the payment was not created. One database transaction: `finishPending` → `FAILED`, reason `CANCELLED`, and for a withdrawal `amount + fee` back to the wallet. A transfer, or a row no longer `PENDING` (the outcome event came first) → `409 TRANSACTION_NOT_CANCELLABLE`; another user's or unknown → `404 TRANSACTION_NOT_FOUND`. A failed cancel is reported by individuals-api (`503 PAYMENT_NOT_COMPENSATED`, ERROR, counter); the row stays `PENDING` and the recovery cancels it again |
| The recovery of a payment | `POST /api/v1/transactions/pending/claim`, no `X-User-Uid`: the `PENDING` deposits and withdrawals whose `next_check_at` has come, at most `transaction.recovery.batch-size` (20) per shard. `PendingTransactionRepository`, one statement per shard: `FOR UPDATE SKIP LOCKED`, `check_attempts + 1`, `next_check_at` moved by 2, 4, 8 min, then `transaction.recovery.max-pause` (10 min); the first check is due 1 minute after the confirm (the column default), when the confirm request is surely over. The pause is the lease: a second instance of individuals-api does not get the row. Straight to the shards (`ShardDataSources`): no `user_uid` to route by, and a shard that is down keeps back only its own rows. `country` is stored with the deposit, without it the creation could not be repeated. Why this service only gives the rows and does not call payment-service: inner services never call each other. Rejected: an outbox command to payment-service - the refusal would need an event back, a second way next to the saga |
| Complete | `POST /api/v1/transactions/{transactionId}/complete` `{externalId}`: payment-service says the payment is SUCCESS, the event did not come. The same `applyOutcome` as the event: only from `PENDING`, so the two together credit a deposit once; a transfer or another user's → `404 TRANSACTION_NOT_FOUND`, another provider id → `409 PROVIDER_PAYMENT_MISMATCH` |
| The outcome | `finishPayment` (§1 "Finalization"): only from `PENDING`; an outcome opposite to a cancel → `TRANSACTION_INCONSISTENT`, nothing changes, support settles it |

---

## 4. The provider's id and the final status for other services

The outcome comes from webhook-service (`payment.status.updated`, the same
event); this service keeps the provider's id of the operation and tells other services the final status. Diagrams:
`docs/diagrams/transaction-service/sequence-provider-payment.puml`, `sequence-status-changed-publish.puml`,
`sequence-deposit.puml`, `sequence-cancel.puml`.

### Decisions

| Decision | Value |
|---|---|
| The provider's id | `transactions.external_id` (index `idx_transactions_external_id`, one query per shard to find a transaction by the provider's id). The mapping transactionId ↔ externalId lives in one row here. Written once into an empty column, never overwritten; the status is not touched, so a finished transaction gets it too |
| Who writes it | `POST /api/v1/transactions/{transactionId}/provider-payment` `{externalId}`: individuals-api calls it once after payment-service answered with the payment. `setProviderPaymentIfEmpty` (`WHERE external_id IS NULL AND type <> 'TRANSFER'`: a transfer never reaches the provider) → 1 row → `200`. 0 rows → the row is read: unknown, another user's or a transfer → `404 TRANSACTION_NOT_FOUND`; the same id (a repeat, or the outcome came first) → `200`; another id → `409 PROVIDER_PAYMENT_MISMATCH`, nothing changes. The outcome event fills the empty column too (`finishPending`, `coalesce`), so a failed call loses nothing |
| Another id | ERROR `PROVIDER_PAYMENT_MISMATCH` with both ids, `transaction_provider_payment_mismatch_total{type}`, alert `TransactionProviderPaymentMismatch`; the outcome event with an id different from the stored one changes neither the status, the balance nor the id: `finishPending` matches only an empty or the same id, then the exception takes the event to the DLT for support. The condition is in the `UPDATE`, not in a check before it: individuals-api may write the id in between. Rejected: applying the status by `transactionUid` alone - it would move money by the outcome of another provider operation. A separate counter, not `transaction_inconsistent_total`: that one means money opposite to the status, this one a wrong mapping with no money moved |
| The final status | `TransactionStatusChanged` (event-contracts) on `transaction.status.changed`, created by this service (`KafkaConfig`): `eventId`, `transactionId`, `userUid`, `type` (DEPOSIT / WITHDRAWAL), `status` (COMPLETED / FAILED), `failureReason`, `occurredAt`. Only deposits and withdrawals: a transfer is final in its confirm answer |
| Outbox | `finishPending` that changed 1 row inserts an `outbox_events` row in the same database transaction as the status and the money (outcome or cancel); 0 rows (a repeat, a cancel after the outcome) insert nothing: one final status = one event. The row: `uid` = `eventId`, `payload` JSONB, `traceparent` of the request or event that finished it, `user_uid` (the sharding key, so the row lives in the shard of its transaction). Written through JPA (`OutboxEventEntity`, `Persistable` with `isNew = true`: no SELECT before the insert). Rejected: native SQL with `CAST(? AS jsonb)` - ShardingSphere's parser breaks it |
| The publisher | `TransactionStatusPublisher`, every `transaction.outbox.publish-interval` (1 s), each shard on its own through the storage-unit pools ShardingSphere already opened (`ShardDataSources`): in one shard transaction `FOR UPDATE SKIP LOCKED` up to `batch-size` rows by `created_at`, send with key `userUid` and wait for the ack (`send-timeout` 5 s, producer `acks=all`, idempotence on), then `sent_at`. The first row Kafka does not take stops the batch of that shard, so a later event of a user never overtakes an earlier one; a row that cannot be turned into an event gets `failed_at` + `failure_reason`, ERROR, and the batch goes on - it would fail on every run and hold the events of the whole shard (support fixes the cause and clears both columns, then it is sent); a shard that is down is logged and the other one is sent. Why not through ShardingSphere: `SKIP LOCKED` and a per-shard stop need one physical database. At-least-once: a crash after the ack resends the row with the same `eventId`, readers deduplicate by it |
| Metrics | `transaction_outbox_unsent{shard}` and `transaction_outbox_failed{shard}` (counted after each run, a scrape never queries; -1 when the shard cannot be counted), alerts `TransactionOutboxNotDrained` (unsent not 0 for 2 minutes, critical) and `TransactionOutboxEventFailed` (a row set aside, critical); dashboard panels "Status events not yet in Kafka, by shard" and "Another provider id reported" |

---

## 5. Tests

`make transaction-test` (unit), `make transaction-it` (integration, Testcontainers; the stack must be down - memory),
`make transaction-check` - both, the contract and line coverage of at least 80 %.

Integration tests run the whole application against two PostgreSQL shards and a real Kafka (the Schema Registry is
`mock://`). `TestTokens` signs the service token, `IntegrationTest` holds the containers and the common steps (a wallet,
an offer, a confirm).

| Integration class | Checks |
|---|---|
| `WalletRestControllerV1IT` | create, read, list; an unknown and an archived type, another user's and an archived wallet → 404 |
| `TransactionRestControllerV1IT` | deposit init / confirm: a repeat gives the same transaction; a changed, foreign or wrong-type `offerToken`; cancel, and a second cancel without a second refund |
| `TransactionWithdrawalIT` | `amount + fee` debited once, funds spent after init; 20 times: two confirms race for the funds of one, never below zero |
| `TransactionTransferIT` | money moved once, the same wallet twice, different currencies without a rate; 20 times: A→B and B→A at once, no deadlock |
| `TransactionConversionIT` | transfer between currencies: the rate and `targetAmount` kept, below 1 USD, a result of 0.00, wrong codes |
| `TransactionDepositFeeIT` | a 2 % deposit fee reaches every party: the offer, the provider's total, the row, the wallet |
| `TransactionStatusSearchIT` | the status, every search filter, pages, nothing of another user |
| `TransactionKafkaIT` | `payment.status.updated` → the outcome: success, failure with a refund, a repeat, success after a cancel, an unknown transaction and another provider's id → DLT |
| `StatusChangedPublishIT` | outbox → `transaction.status.changed`: one event per final status, an unreadable row does not hold the next one |
| `ProviderPaymentIT` | the provider's id written once, a repeat, another id → 409, a transfer → 404 |
| `PendingTransactionIT` | the recovery: what is due, two callers never get the same transaction, complete credits once |
| `ServiceAuthIT` | 401, 403 for a user's token (no money moves), the open actuator |
| `ShardingIT` | the migrations on both shards, a wallet on exactly one, a wallet type on both, the `requestId` claim waits for the first one |
| `SchemaUpgradeIT` | a shard of the previous release keeps its rows; a `PENDING` withdrawal known only by its payment key stops the migration |
| `TransactionMetricsIT` | the gauges add up both shards, each shard has its connection gauges |

Unit: `TransactionServiceTest` (deposit), `TransactionServiceWithdrawalTest`, `TransactionServiceTransferTest`,
`TransactionServiceFinalizeTest` (the outcome and the cancel), `TransactionServiceQueryTest`, `WalletServiceTest`,
`OfferTokenSignerTest`, the validators (`OfferTokenValidatorTest`, `DateRangeValidatorTest`,
`DifferentWalletsValidatorTest`), the mappers, `TransactionKafkaConsumerTest`, `TransactionMetricsTest`,
`GlobalExceptionHandlerTest`.

Postman: `postman/transaction-service.postman_collection.json` - wallets, deposit, withdrawal, transfer, transfer between
currencies, status and search, every failure, a direct request without the service token.
