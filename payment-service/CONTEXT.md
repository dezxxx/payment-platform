# CONTEXT - payment-service

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only payment-service.

| Linked with | How | Details |
|---|---|---|
| individuals-api | the only caller, service token with the role `SERVICE`: the methods, the payment by `paymentKey` | [`individuals-api/CONTEXT.md`](../individuals-api/CONTEXT.md) §6: what it does with every answer of §3 here |
| fake-payment-provider | this service calls it over REST with Basic Auth | [`fake-payment-provider/CONTEXT.md`](../fake-payment-provider/CONTEXT.md) §3-§5 |
| webhook-service | no call: through Kafka, `payment.status.updated` brings the outcome | [`webhook-service/CONTEXT.md`](../webhook-service/CONTEXT.md) §3, §4 |
| transaction-service | no link at all: it creates `paymentKey`, individuals-api brings it here | [`transaction-service/CONTEXT.md`](../transaction-service/CONTEXT.md) §3 |

Diagrams: `docs/diagrams/payment-service/`.

## 1. What it is

The platform's only client of the payment provider, internal, reached by individuals-api alone:

- the payment methods a user may deposit with, for a currency and a country;
- a payment at the provider: a deposit (`POST /api/v1/transactions` of the provider) or a payout
  (`POST /api/v1/payouts`), created once per `paymentKey`;
- the payment's status, finished by the event `PaymentStatusUpdated` from `payment.status.updated`.

It knows nothing about wallets and transactions: no transaction id, no balance. transaction-service knows nothing about
the provider.

**The link of the payment chain is `externalId = paymentKey`** (root, rule 8 of §3, "The payment key"). Here the name
changes only on the way out: `FakePaymentProviderAdapter` puts `paymentKey` into `externalId` (`createPayment`,
`createPayout`). The service's own id `payment_id` is returned in the answer, never used to look a payment up.

Why only this service talks to the provider: root, rule 8 of §3, "The external provider boundary".

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Data JPA, Flyway, PostgreSQL 18, Spring Kafka, Avro, Resilience4j circuit breaker, Spring Framework `RetryTemplate` (`org.springframework.core.retry`), Gradle per module |
| Port | 8090; the database `payment-postgres` 5440 on the host |
| Package | `com.dezxxx.payment` |
| Contract | `openapi/payment-service.yaml`, server interfaces generated (`Dto` suffix); Swagger UI at `/swagger-ui.html` shows the file itself |
| Provider client | `fake-payment-provider-client` from Nexus (`TransactionsApi`, `PayoutsApi` on `RestClient`, Basic Auth) |
| Events | `event-contracts` from Nexus: `PaymentStatusUpdated`, `PaymentOutcome`, `EventTopics` |

| Package / class | Does |
|---|---|
| `rest/PaymentRestControllerV1` | the three endpoints; 201 for a new payment, 200 for a repeat, 202 for an unknown outcome |
| `service/PaymentService` | the methods by rules, `create` (the key first), `findPayment`, `applyOutcome`, `recheckAtProvider` |
| `scheduler/PaymentReconciliationScheduler` | every 5 s: NEW rows whose check time has come, under `FOR UPDATE SKIP LOCKED` → `recheckAtProvider` |
| `provider/PaymentProviderPort` | the port: `createPayment`, `createPayout` → `ProviderResult` ACCEPTED / REJECTED / UNREACHED / UNKNOWN |
| `adapter/FakePaymentProviderAdapter` | the only class that knows the provider's classes: the request, the retries through the breaker, the answer by meaning |
| `kafka/PaymentKafkaConsumer` | reads `payment.status.updated` → `applyOutcome` |
| `repository/PaymentRepository` | `findByPaymentKey`, `insertNew` (`ON CONFLICT DO NOTHING`), `markPending`, `markFailed` (both only from NEW), `findByPaymentKeyForUpdate`, `lockDueChecks`, `recordCheck`, `countNewChecksUsedUp` |
| `repository/PaymentMethodRepository` | the rules of active methods for a currency and a country (the country's and the empty one) |
| `config/KafkaConfig` | the retries and the own DLT `payment.status.updated.payment-service.dlt`; trusts the event package for Avro |
| `config/FakePaymentProviderClientConfig` | `RestClient` with Basic Auth and timeouts, the `provider` breaker, the retry template |
| `metrics/PaymentMetrics` | the meters of §6 |
| `config/SecurityConfig` | the resource server: a token with the role `SERVICE`, otherwise 401 / 403 |
| `config/PaymentProperties` | the validated settings `payment.*` |
| `exception/GlobalExceptionHandler` | RFC 9457 bodies of `PaymentServiceException` and of the framework's errors |

## 2. Data

PostgreSQL `payment-postgres`, Flyway `V001__create_tables.sql`, `V002__seed_payment_methods.sql`.

| Table | Holds |
|---|---|
| `payment_methods` | `code` (CARD, BANK_TRANSFER), `name`, `provider_method` (the provider's name), `active` |
| `payment_method_rules` | per method: `currency_code`, `country_alpha3` (NULL = every country), `min_amount`, `max_amount`; `UNIQUE NULLS NOT DISTINCT (method, currency, country)` - one rule per country and one for every country |
| `payments` | `payment_id` (own id), `payment_key` (`uk_payments_payment_key`), `user_uid`, `type` DEPOSIT / WITHDRAWAL, `status` NEW / PENDING / SUCCESS / FAILED, `amount`, `currency_code`, `payment_method_uid` (deposit only), `provider_payment_id`, `failure_reason`, `next_check_at` and `check_attempts` (the reconciliation of a NEW row); rows are never deleted |

**The rule choice.** A method fits when it is active and has a rule with the currency and either the country or an empty
country; when both fit, the country's rule gives the limits. Seed: CARD - UAH every country 10-10000, UAH UKR 10-5000,
USD 1-10000, EUR 1-10000; BANK_TRANSFER - UAH UKR 100-100000, USD every country 10-100000.

## 3. Create a payment

1. **The key first:** `findByPaymentKey`. Found → a repeat: other data (user, type, amount by value, currency,
   method) → **409** `PAYMENT_KEY_REUSED`, ERROR log; the same data and the row NEW → the provider is called again with
   the same key (the earlier call broke between the row and the answer); otherwise **200** with the stored payment.
   The method rules are not checked for a repeat: a rule changed since must not refuse a payment already made.
2. A new DEPOSIT: the method must fit the currency, the country and the amount → else **409**
   `PAYMENT_METHOD_NOT_APPLICABLE`, nothing written, the provider not called. A WITHDRAWAL has no method.
3. `insertNew` commits the row NEW in its own DB transaction, before the call, with `next_check_at = now + 10 s` -
   later than the 8 s individuals-api waits. 0 rows (a concurrent request with the same key won) → step 1's repeat on
   the stored row.
4. The provider call, outside any DB transaction: `externalId = paymentKey`, `notificationUrl` =
   `WEBHOOK_PUBLIC_URL/api/v1/webhooks/fake-payment-provider` for a deposit and a payout.
   Every attempt goes through the `provider` breaker; `RetryTemplate`: 2 attempts, 300 ms apart.
5. The answer by meaning:

| Provider answer | Result | Row | Answer |
|---|---|---|---|
| 201 / 200 (200 = the same `externalId` again) | ACCEPTED | `markPending` with `provider_payment_id` | **201** PENDING |
| 4xx | REJECTED | `markFailed` `PROVIDER_REJECTED` | **502** `PROVIDER_REJECTED` |
| connection refused, connect timeout or the breaker open on every attempt, and the row created by this request | UNREACHED: the request was never sent | `markFailed` `PROVIDER_UNAVAILABLE` | **503** `PROVIDER_UNAVAILABLE` |
| 5xx or a read timeout on an attempt, an answer that cannot be read or a redirect (the request was sent), UNREACHED on a repeat of a NEW row, 400 `IDEMPOTENCY_CONFLICT` (ERROR log) | UNKNOWN: the provider may hold the operation | stays NEW | **202** with the payment NEW |

`markPending` and `markFailed` change only a NEW row: 0 rows means the outcome event came first, and the stored
payment is returned as it is. On 502 / 503 individuals-api cancels the transaction in transaction-service; on 202 it
does not - the transaction stays PENDING, the money reserved.

Why 202 and not FAILED for UNKNOWN: a timeout may hide an operation the provider did create; marking it FAILED and
cancelling the transaction would return money the provider may already have paid out. Rejected: FAILED with a support
case for every timeout.

## 3a. Reconciliation of an unknown outcome

`PaymentReconciliationScheduler` runs every `payment.reconciliation.interval` (5 s):

1. A short DB transaction: `lockDueChecks` - NEW rows with `next_check_at <= now` and `check_attempts < 4`,
   `FOR UPDATE SKIP LOCKED`, at most 50; `recordCheck` sets `check_attempts + 1` and the next check time (after
   check 1 → 20 s, 2 → 40 s, 3 → 80 s). The pause is also the lease: another instance does not see the row until then,
   a crash leaves it due again after the pause.
2. Each row outside a DB transaction: `PaymentService.recheckAtProvider` sends the same create with the same
   `externalId`. 200 / 201 → `markPending` with the provider's id; the outcome comes with the webhook. A 4xx →
   `markFailed` `PROVIDER_REJECTED`, ERROR `PAYMENT_RECONCILE_REJECTED`, alert: the transaction stays PENDING and
   support cancels it (this service never calls transaction-service). No result again → nothing, the row waits.
   `payment.reconcile` counts only a row the check changed: a webhook that finished the payment meanwhile leaves
   `markPending` / `markFailed` with 0 rows, and the check counts and alerts nothing. A check that throws is logged
   ERROR with `payment_key`; the other rows of the batch are still checked.
3. 5 attempts in all, as the provider retries its webhooks: the first call, then checks after 10, 20, 40, 80 s. A row
   still NEW after the 4th check is counted by `payment.new.stale` → alert, and the last check logs ERROR
   `PAYMENT_CHECKS_USED_UP` with `payment_key`; support finds the provider operation by `externalId = paymentKey`. A payment is never FAILED and money is never returned while the provider may hold it.

## 4. The outcome event

`PaymentKafkaConsumer` reads `payment.status.updated` (group `payment-service`, `read_committed`) → `applyOutcome` in
one DB transaction under the row lock (`findByPaymentKeyForUpdate`, `FOR NO KEY UPDATE`): a provider answer arriving at the
same moment waits and then finds the status changed.

| Current status | Event | Result |
|---|---|---|
| NEW or PENDING | SUCCESS / FAILED | the status set; `provider_payment_id` from the event if still empty; FAILED keeps the reason (cut to 64) |
| the same final status | the same | a repeat, INFO, nothing changes |
| the other final status | the opposite | `PAYMENT_INCONSISTENT`, ERROR, counter after the commit, nothing changes |
| no row | any | `PAYMENT_NOT_FOUND` → the DLT at once |

Retries: 3 with a growing pause from 1 s for a database error, then `payment.status.updated.payment-service.dlt`, counted
after the publish. An unreadable message → the DLT at once. Support republishes the event to the original topic with
the same key; a repeat changes nothing.

## 5. Errors and security

The shared body of the inner services: root, rule 10 of §3.

| Status | `error` | When |
|---|---|---|
| 400 (the request breaks the contract) | `VALIDATION_ERROR` | a field, a pattern, `amount <= 0`, an unknown type, `paymentKey` not a UUID |
| 401 (we do not know who you are) | `AUTHENTICATION_REQUIRED` | no token or a forged one |
| 403 (we know you, but you may not) | `ACCESS_DENIED` | a token without the realm role `SERVICE`, a user's token |
| 404 (not found) | `PAYMENT_NOT_FOUND` | no payment with this key |
| 409 (conflict) | `PAYMENT_METHOD_NOT_APPLICABLE`, `PAYMENT_KEY_REUSED` | §3 |
| 502 (the provider refused) | `PROVIDER_REJECTED` | §3 |
| 503 (no result from the provider) | `PROVIDER_UNAVAILABLE` | §3: the provider was not reached for sure |
| 500 | `INTERNAL_ERROR` | anything unexpected |

Inbound: the service token with the role `SERVICE` (root, rule 7 of §3). Outbound: Basic Auth with the platform's merchant (`PROVIDER_MERCHANT_ID`,
`PROVIDER_SECRET_KEY` in `.env`, issued by the provider; production: Vault or a Kubernetes Secret); the secret and the
`Authorization` header are never logged.

## 6. Configuration, metrics, alerts

| Property | Default | Meaning |
|---|---|---|
| `payment.provider.url`, `merchant-id`, `secret-key` | `.env` | the provider and the merchant |
| `payment.provider.connect-timeout` / `read-timeout` | 1 s / 2 s | per attempt |
| `payment.provider.retry` | 2 attempts, 300 ms | the same `externalId` each time |
| `payment.notification.url` | `WEBHOOK_PUBLIC_URL` + `/api/v1/webhooks/fake-payment-provider` | where the provider sends the outcome |
| `payment.reconciliation.*` | every 5 s, 50 rows, first check after 10 s, 4 checks | §3a |
| `payment.kafka.*` | DLT name, 3 retries from 1 s | the consumer |
| `resilience4j.circuitbreaker.instances.provider` | window 10, from 5 calls, 50 %, open 30 s | records only 5xx and `ResourceAccessException` |

| Meter | Tags | Counts |
|---|---|---|
| `payment.provider.calls` | `type`, `result` | provider calls by their result |
| `payment.provider.retry` | | repeated attempts |
| `payment.finished` | `type`, `status` | payments finished by the event, after the commit |
| `payment.inconsistent` | | outcomes contradicting a final status, after the commit |
| `payment.reconcile` | `type`, `result` | checks of unknown outcomes by the provider's answer |
| `payment.new.stale` | | NEW rows with every check used up (gauge) |
| `payment.events.dead.letter` | `topic` | events sent to the DLT |

Alerts (group `payment-service`): `PaymentInconsistent` (critical), `PaymentStuckNew`, `PaymentReconcileRejected`,
`ProviderCircuitBreakerOpen` (critical), `PaymentDeadLetters`. Dashboard `infra/grafana/dashboards/payment-service.json`.

## 7. Tests

- `unit/` - `PaymentServiceTest` (23), `FakePaymentProviderAdapterTest` (13), `PaymentMetricsTest` (2).
- `integration/` - real PostgreSQL and Kafka (Testcontainers), the provider faked over real HTTP, one class per
  interaction: `PaymentMethodsIT` (the rule choice), `PaymentProviderIT` (every provider answer, a timeout → 202 NEW,
  repeats, the key reused, two requests with one key at once), `PaymentReconciliationIT` (a check finds the operation,
  is refused, gets no result, the checks used up), `PaymentStatusUpdatedIT` (outcomes, repeats, contradictions, the DLT and its counter),
  `ServiceAuthIT` (401 / 403).
- Postman: `postman/payment-service.postman_collection.json` - the methods, a deposit and a withdrawal created for real
  transactions of transaction-service, the repeat, the key reused, the outcome through webhook-service, a refused
  payment and its cancel, every failure.
