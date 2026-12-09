# CONTEXT - payment-service

The shared rules, ports, build order and the run are in the root [`CONTEXT.md`](../CONTEXT.md); the boundary decision
(why only this service talks to the provider) and the payment key are in rule 8 of §3 there. The provider is described in
[`fake-payment-provider/CONTEXT.md`](../fake-payment-provider/CONTEXT.md), the door for its notifications in
[`webhook-service/CONTEXT.md`](../webhook-service/CONTEXT.md).

## 1. What it is

The platform's only client of the payment provider, internal, reached by individuals-api alone:

- the payment methods a user may deposit with, for a currency and a country;
- a payment at the provider: a deposit (`POST /api/v1/transactions` of the provider) or a payout
  (`POST /api/v1/payouts`), created once per `paymentKey`;
- the payment's status, finished by the event `PaymentStatusUpdated` from `payment.status.updated`.

It knows nothing about wallets and transactions: no transaction id, no balance. transaction-service knows nothing about
the provider.

**One link for the whole payment chain: `externalId = paymentKey`.** transaction-service creates `paymentKey` at the
confirm and commits it; individuals-api passes it here; this service sends it to the provider as `externalId`; the
provider returns it in the notification; webhook-service publishes the event keyed by it; this service and
transaction-service find their rows by it. The name changes here only on the way out: `FakePaymentProviderAdapter`
puts `paymentKey` into `externalId` (`createPayment`, `createPayout`). The service's own id `payment_id` is internal:
returned in the answer, never used to look a payment up.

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
| `rest/PaymentRestControllerV1` | the three endpoints; 201 for a new payment, 200 for a repeat |
| `service/PaymentService` | the methods by rules, `create` (the key first), `findPayment`, `applyOutcome` |
| `provider/PaymentProviderPort` | the port: `createPayment`, `createPayout` → `ProviderResult` ACCEPTED / REJECTED / UNKNOWN |
| `adapter/FakePaymentProviderAdapter` | the only class that knows the provider's classes: the request, the retries through the breaker, the answer by meaning |
| `kafka/PaymentKafkaConsumer` | reads `payment.status.updated` → `applyOutcome` |
| `repository/PaymentRepository` | `findByPaymentKey`, `insertNew` (`ON CONFLICT DO NOTHING`), `markPending`, `markFailed` (both only from NEW), `findByPaymentKeyForUpdate` |
| `repository/PaymentMethodRepository` | the rules of active methods for a currency and a country (the country's and the empty one) |
| `config/KafkaConfig` | the retries and the own DLT `payment.status.updated.payment-service.dlt`; trusts the event package for Avro |
| `config/FakePaymentProviderClientConfig` | `RestClient` with Basic Auth and timeouts, the `provider` breaker, the retry template |
| `metrics/PaymentMetrics` | the meters of §6 |

## 2. Data

PostgreSQL `payment-postgres`, Flyway `V001__create_tables.sql`, `V002__seed_payment_methods.sql`.

| Table | Holds |
|---|---|
| `payment_methods` | `code` (CARD, BANK_TRANSFER), `name`, `provider_method` (the provider's name), `active` |
| `payment_method_rules` | per method: `currency_code`, `country_alpha3` (NULL = every country), `min_amount`, `max_amount`; `UNIQUE NULLS NOT DISTINCT (method, currency, country)` - one rule per country and one for every country |
| `payments` | `payment_id` (own id), `payment_key` (`uk_payments_payment_key`), `user_uid`, `type` DEPOSIT / WITHDRAWAL, `status` NEW / PENDING / SUCCESS / FAILED, `amount`, `currency_code`, `payment_method_uid` (deposit only), `provider_payment_id`, `failure_reason`; rows are never deleted |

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
3. `insertNew` commits the row NEW in its own DB transaction, before the call. 0 rows (a concurrent request with the
   same key won) → step 1's repeat on the stored row.
4. The provider call, outside any DB transaction: `externalId = paymentKey`, `notificationUrl` of webhook-service.
   Every attempt goes through the `provider` breaker; `RetryTemplate`: 2 attempts, 300 ms apart.
5. The answer by meaning:

| Provider answer | Result | Row | Answer |
|---|---|---|---|
| 201 / 200 (200 = the same `externalId` again) | ACCEPTED | `markPending` with `provider_payment_id` | **201** PENDING |
| 4xx | REJECTED | `markFailed` `PROVIDER_REJECTED` | **502** `PROVIDER_REJECTED` |
| 400 `IDEMPOTENCY_CONFLICT` | UNKNOWN: the provider holds this `externalId` with other data | `markFailed` `PROVIDER_UNAVAILABLE`, ERROR log | **503** `PROVIDER_UNAVAILABLE` |
| 5xx, no answer, read timeout, the breaker open | UNKNOWN | `markFailed` `PROVIDER_UNAVAILABLE` | **503** `PROVIDER_UNAVAILABLE` |

`markPending` and `markFailed` change only a NEW row: 0 rows means the outcome event came first, and the stored
payment is returned as it is (**201**). On 502 / 503 individuals-api cancels the transaction in transaction-service.

**The known limit of UNKNOWN.** A 5xx or a timeout may hide an operation the provider did create. The payment is
FAILED, the transaction is cancelled; if the provider's SUCCESS comes later, both services log it as
`PAYMENT_INCONSISTENT` / `TRANSACTION_INCONSISTENT` (ERROR, counter, critical alert) and change nothing: the money is
settled by support, found by `paymentKey` in both databases and at the provider by `externalId`. Rejected: keeping the
transaction PENDING until the provider's notification - with a provider that never answers it would hang forever and
needs a reconciliation job against the provider, a separate task.

## 4. The outcome event

`PaymentKafkaConsumer` reads `payment.status.updated` (group `payment-service`, `read_committed`) → `applyOutcome` in
one DB transaction under the row lock (`findByPaymentKeyForUpdate`, `FOR UPDATE`): a provider answer arriving at the
same moment waits and then finds the status changed.

| Current status | Event | Result |
|---|---|---|
| NEW or PENDING | SUCCESS / FAILED | the status set; SUCCESS keeps `provider_payment_id`, FAILED keeps the reason (cut to 64) |
| the same final status | the same | a repeat, INFO, nothing changes |
| the other final status | the opposite | `PAYMENT_INCONSISTENT`, ERROR, counter after the commit, nothing changes |
| no row | any | `PAYMENT_NOT_FOUND` → the DLT at once |

Retries: 3 with a growing pause from 1 s for a database error, then `payment.status.updated.payment-service.dlt`, counted
after the publish. An unreadable message → the DLT at once. Support republishes the event to the original topic with
the same key; a repeat changes nothing.

## 5. Errors and security

RFC 9457 bodies with `error`, `traceId`, `details`, as the other internal services.

| Status | `error` | When |
|---|---|---|
| 400 (the request breaks the contract) | `VALIDATION_ERROR` | a field, a pattern, `amount <= 0`, an unknown type, `paymentKey` not a UUID |
| 401 (we do not know who you are) | `AUTHENTICATION_REQUIRED` | no token or a forged one |
| 403 (we know you, but you may not) | `ACCESS_DENIED` | a token without the realm role `SERVICE`, a user's token |
| 404 (not found) | `PAYMENT_NOT_FOUND` | no payment with this key |
| 409 (conflict) | `PAYMENT_METHOD_NOT_APPLICABLE`, `PAYMENT_KEY_REUSED` | §3 |
| 502 (the provider refused) | `PROVIDER_REJECTED` | §3 |
| 503 (no result from the provider) | `PROVIDER_UNAVAILABLE` | §3 |
| 500 | `INTERNAL_ERROR` | anything unexpected |

Inbound: a Keycloak service token with the realm role `SERVICE` (`jwk-set-uri`, as transaction-service), only
individuals-api holds one. Outbound: Basic Auth with the platform's merchant (`PROVIDER_MERCHANT_ID`,
`PROVIDER_SECRET_KEY` in `.env`, issued by the provider; production: Vault or a Kubernetes Secret); the secret and the
`Authorization` header are never logged.

## 6. Configuration, metrics, alerts

| Property | Default | Meaning |
|---|---|---|
| `payment.provider.url`, `merchant-id`, `secret-key` | `.env` | the provider and the merchant |
| `payment.provider.connect-timeout` / `read-timeout` | 1 s / 2 s | per attempt |
| `payment.provider.retry` | 2 attempts, 300 ms | the same `externalId` each time |
| `payment.notification.*-url` | `WEBHOOK_PUBLIC_URL` + path | where the provider sends the outcome |
| `payment.kafka.*` | DLT name, 3 retries from 1 s | the consumer |
| `payment.metrics.new-stale-after` | 1 min | a NEW row older than this is stuck |
| `resilience4j.circuitbreaker.instances.provider` | window 10, from 5 calls, 50 %, open 30 s | records only 5xx and `ResourceAccessException` |

| Meter | Tags | Counts |
|---|---|---|
| `payment.created` | `type`, `result` | provider calls by their result |
| `payment.provider.retry` | | repeated attempts |
| `payment.finished` | `type`, `status` | payments finished by the event, after the commit |
| `payment.inconsistent` | | outcomes contradicting a final status, after the commit |
| `payment.new.stale` | | NEW rows older than `new-stale-after` (gauge) |
| `payment.events.dead.letter` | `topic` | events sent to the DLT |

Alerts (group `payment-service`): `PaymentInconsistent` (critical), `PaymentStuckNew`, `ProviderCircuitBreakerOpen`
(critical), `PaymentDeadLetters`. Dashboard `infra/grafana/dashboards/payment-service.json`.

## 7. Tests

- `unit/` - `PaymentServiceTest` (16), `FakePaymentProviderAdapterTest` (10).
- `integration/` - real PostgreSQL and Kafka (Testcontainers), the provider faked over real HTTP, one class per
  interaction: `PaymentMethodsIT` (the rule choice), `PaymentProviderIT` (every provider answer, repeats, the key
  reused, two requests with one key at once), `PaymentStatusUpdatedIT` (outcomes, repeats, contradictions, the DLT and its counter),
  `ServiceAuthIT` (401 / 403).
- Postman: `postman/payment-service.postman_collection.json` - the methods, a deposit and a withdrawal created for real
  transactions of transaction-service, the repeat, the key reused, the outcome through webhook-service, a refused
  payment and its cancel, every failure.

## 8. State

Done: §1-§7 in code; Postman collection written. Next: the full build and run of module 6.
