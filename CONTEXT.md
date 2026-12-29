# CONTEXT

Project context for humans and LLMs. Read this first before touching anything.

---

## How to read this project

Two levels, and a fact lives in one of them only:

| Level | Holds | Does not hold |
|---|---|---|
| this file | what is true for every service: the platform and its money flows, versions, architectural rules, observability, ports, build, run, every test of the platform, values that must agree between files | how one service works inside |
| `<service>/CONTEXT.md` | one service: its neighbours, data, endpoints, algorithms with numbers, decisions with the reason and the rejected options, errors, configuration, metrics, what each of its tests checks | the shared rules: it links to them ("root, rule 7 of §3") |

Read this file first: it shows the whole life of the platform, and every step names the section with its details. Then
read the context of the service you build or change; the table of neighbours at its top names the contexts to read next.

| Service | What it is for | Context |
|---|---|---|
| individuals-api | the single entry and the orchestrator: registration, login, wallets, transactions, the payment saga | [`individuals-api/CONTEXT.md`](individuals-api/CONTEXT.md) |
| person-service | the individual, the user account, the address; issues `user_uid` | [`person-service/CONTEXT.md`](person-service/CONTEXT.md) |
| transaction-service | wallets, balances, transactions | [`transaction-service/CONTEXT.md`](transaction-service/CONTEXT.md) |
| currency-rate-service | exchange rates | [`currency-rate-service/CONTEXT.md`](currency-rate-service/CONTEXT.md) |
| payment-service | payment methods, payments at the provider, the reconciliation | [`payment-service/CONTEXT.md`](payment-service/CONTEXT.md) |
| webhook-service | the provider's signed notifications → events in Kafka | [`webhook-service/CONTEXT.md`](webhook-service/CONTEXT.md) |
| notification-service | events → the user's notifications and the welcome email | [`notification-service/CONTEXT.md`](notification-service/CONTEXT.md) |
| fake-payment-provider | the imitation of an external payment gateway | [`fake-payment-provider/CONTEXT.md`](fake-payment-provider/CONTEXT.md) |

Where a question that crosses services is answered:

| Question | Read |
|---|---|
| how a user is registered, welcomed and served, step by step | §1 "The life of a user" |
| how a deposit or a withdrawal goes from the click to the final status | §1 "How money moves"; the saga: individuals-api §6; the money: transaction-service §1, §3; the provider call: payment-service §3; the notification: webhook-service §3, §4 |
| what links one payment in every service | rule 8 of §3, "The id of a payment" |
| what happens when the provider's answer is unknown | payment-service §3a, individuals-api §6 step 4 |
| how a transfer between currencies is computed | the order of calls: individuals-api §5; the rate: currency-rate-service §3, §4; the money: transaction-service §2 |
| how a registration is confirmed and the welcome email goes out | individuals-api §2; the outbox: person-service §4; the notification and the email: notification-service §3, §5 |
| how a registration is rolled back | individuals-api §1 "Compensation policy", §2; person-service §3 |
| who may call whom, and with which token | rules 7 and 8 of §3 |
| which Kafka topics exist, who writes and who reads | §1 "Events in Kafka" |
| how the whole platform is tested, and which tests cover a flow that crosses services | §7 "Every test of the platform" |
| why something fails without an error | §8 "Values that must agree" |

---

## 1. What this repository is

`payment-platform` — monorepo of the payment platform.

| Component | Is the source of truth for |
|---|---|
| `person-service` | individuals: each holds its user (account) and the user's address |
| Keycloak | the account, tokens, roles, auth attributes |
| `individuals-api` | nothing — it only coordinates the two above |

**Where a value is stored is not who owns the truth about it.** The same first
name sits in person-service and in the Keycloak account, but only one of them
is the source: the account holds a copy, written once at registration, and
nobody keeps it in step afterwards. Reading a domain field out of Keycloak
because it happens to be there is the easiest way to lose this boundary — see
`/me` in §3 of `individuals-api/CONTEXT.md`: it reads the names from person-service,
not from the token.

The root is deliberately named after the platform, not after one service:
every service is a folder of its own here.

### The whole platform

Individuals API (individuals-api), Keycloak, Users Service (person-service),
Wallets and Transactions (both in transaction-service), Payment Service
(payment-service), Currency Service (currency-rate-service), Fake Payment Provider
(fake-payment-provider), Webhook Service (webhook-service), Notification Service
(notification-service).

| Service | Type | Owns | Talks to |
|---|---|---|---|
| **Individuals API** | orchestrator | nothing, no database | Keycloak (Admin + Token API), every domain service |
| **Keycloak** | external IAM | credentials, roles, JWT issuing and validation | - |
| **Users Service** (person-service) | domain | the business profile: name, country, address | called only through Individuals API; publishes a confirmed registration to Kafka |
| **Wallets** (transaction-service) | domain | wallets and balances, internal transfers | called only by Individuals API |
| **Transactions** (transaction-service) | domain | deposit, transfer and withdrawal transactions | called only by Individuals API; reads the outcome from Kafka; gets the rates from Individuals API |
| **Payment Service** | domain | payment methods and payments at the provider | called only by Individuals API; calls the provider over REST; reads the outcome from Kafka |
| **Currency Service** | utility | exchange rates from an external provider | called only by Individuals API |
| **Webhook Service** | integration | the provider's signed notification → the event `PaymentStatusUpdated` in Kafka | Kafka, its own PostgreSQL (inbox and outbox); calls nobody, processes no money |
| **Notification Service** (notification-service) | infrastructure | the user's notifications and the emails to send | reads Kafka; called only by Individuals API to list and mark as read; sends emails over SMTP; its own PostgreSQL |
| **Fake Payment Provider** | external stub | imitates a real payment gateway: merchants, operations, outcome after a delay, signed webhooks; its own PostgreSQL | called by Payment Service; sends webhooks to the merchant's address (webhook-service) |

### The life of a user

The whole chain in one place; how each step works inside and what happens when it fails is in the named section. The
diagram: `docs/diagrams/sequence-registration.puml`.

| Step | Who does it | What exists afterwards | Details |
|---|---|---|---|
| 1. Registration | individuals-api → person-service | the individual with its user and address; its id is the `user_uid` of the whole platform | individuals-api §2, person-service §3 |
| 2. The account | individuals-api → Keycloak | the account with `user_uid`, then its password and the role `USER` | individuals-api §2 |
| 3. The confirmation | individuals-api → person-service | the registration is complete and `UserRegistered` is in the outbox, one database transaction | person-service §4 |
| 4. The tokens | individuals-api → Keycloak | the client gets **201** with the access and refresh tokens, without waiting for the steps below | individuals-api §2 |
| 5. The event | person-service → Kafka | `UserRegistered` in `user.registered` | person-service §4 |
| 6. The notification | Kafka → notification-service | one notification and one queued email, one database transaction | notification-service §3 |
| 7. The email | notification-service → the mail server | the welcome email | notification-service §5 |
| 8. `/me` | individuals-api → person-service | the profile; Keycloak is not asked | individuals-api §3 |
| 9. The notifications | individuals-api → notification-service | the user reads the list and marks as read; also the final status of each deposit and withdrawal (below) | individuals-api §7, notification-service §4 |

A failure at step 2 rolls the registration back: the account and the individual are removed, the email is free again.
From step 3 on nothing is rolled back: the user is complete, and a late event or email is delivered later.

### How money moves

The diagrams of the whole chain: `docs/diagrams/sequence-deposit.puml`, `docs/diagrams/sequence-withdrawal.puml`.

- **`/init` writes nothing to the database.** It returns the terms and a signed
  `offerToken`; a transaction is persisted only in `/confirm`.
- **Transfer** (one currency or two): `/confirm` debits the source and credits
  the target in one database transaction and answers `COMPLETED`. No Kafka.
- **Deposit**: the user picks a payment method (payment-service, by currency and
  country); `/confirm` writes a `PENDING` transaction;
  individuals-api then creates the payment in payment-service by the transaction's id. The
  balance grows only on `PaymentStatusUpdated SUCCESS` from Kafka; `FAILED` leaves
  it unchanged.
- **Withdrawal**: `/confirm` debits `amount + fee` as a reserve and writes a
  `PENDING` transaction in one database transaction; then the
  payout is created the same way. `SUCCESS` keeps the reserve, `FAILED` returns it.
- **The payment refused for sure** (a refused method, a provider refusal, the
  provider not reached): individuals-api cancels the transaction (`/cancel`:
  `FAILED`, reason `CANCELLED`, the reserve returned) - the compensation of the
  saga. A failed cancel answers `503 PAYMENT_NOT_COMPENSATED` and is counted and
  alerted.
- **The outcome unknown** (no answer, a 5xx, a 401, payment-service could not learn the
  provider's answer - `202`): nothing is cancelled, the transaction stays
  `PENDING`. payment-service asks the provider until it answers (the
  reconciliation); individuals-api repeats the payment step for every transaction
  still `PENDING` (the recovery, below).
- **The payment created**: individuals-api keeps the provider's id with the
  transaction (`/provider-payment`, once); the outcome event fills it too.

**The recovery.** `PaymentRecoveryScheduler` in individuals-api takes the
`PENDING` deposits and withdrawals without an outcome from transaction-service
every 30 s and repeats the same payment step for each, with the same id: a payment
that was never created is created, a refused one cancels the transaction, a paid one
completes it (`/complete`). So a payment-service that was down at confirm, a failed
cancel, a refusal learned later and a lost notification all end without the client.
Why in individuals-api: it is the only service that may call both sides. Rejected: a
call from payment-service to transaction-service (inner services never call each
other); support by hand (a withdrawal stays debited until somebody looks).

One id for the whole chain: the transaction's `uid`. payment-service,
webhook-service, the events and the provider call it `transactionUid`; the
provider's signed notification brings it back to webhook-service, which
publishes `PaymentStatusUpdated` keyed by `transactionUid` to
`payment.status.updated`; payment-service and transaction-service each read it in
their own consumer group and finish their row only from a non-final status.
transaction-service then publishes each final status of a deposit or a withdrawal,
`TransactionStatusChanged` keyed by `userUid`, to `transaction.status.changed`
through its own outbox; notification-service turns it into the user's notification.

### Events in Kafka

The Avro schemas live in the module `event-contracts` (published to Nexus), with Schema Registry refusing an
incompatible change. A topic is created by its publisher.

| Topic | Event, key | Written by | Read by |
|---|---|---|---|
| `payment.status.updated` | `PaymentStatusUpdated`, `transactionUid` | webhook-service, from its outbox | payment-service, transaction-service, each in its own consumer group |
| `payment.status.updated.payment-service.dlt`, `payment.status.updated.transaction-service.dlt` | the events a reader gave up on (DLT, dead letter topic) | that reader | nobody: an alert, then support republishes the event |
| `transaction.status.changed` | `TransactionStatusChanged`, `userUid` | transaction-service, from its outbox | notification-service |
| `user.registered` | `UserRegistered`, `userUid` | person-service, from its outbox, once the registration is confirmed | notification-service |
| `user.registered.notification-service.dlt`, `transaction.status.changed.notification-service.dlt` | the events notification-service gave up on | notification-service | nobody: an alert, then support republishes the event |

Delivery is at-least-once: a publisher may send an event twice. The payment readers change a row only from a non-final
status, notification-service stores one notification per `eventId`.

Two integration styles coexist on purpose: synchronous REST where an answer is
needed now, Kafka where the work can finish later. Compensation exists because
of the first style - see "Compensation policy" in `individuals-api/CONTEXT.md`.

---

## 2. Fixed technical decisions

These are settled. Do not change them without an explicit decision.

| Decision | Value | Where it lives |
|---|---|---|
| Build layout | one independent Gradle build per module, no root project | each module's `settings.gradle.kts` |
| Base package | `com.dezxxx.<module>`: `individuals`, `person`, `transaction`, `currency`, `provider`, `payment`, `webhook`, `notification`, `event` | each module's `src/main/java` |
| Maven group | `com.dezxxx` | each module's `gradle.properties` |
| Java | 25 (Gradle toolchain, ignores `JAVA_HOME`) | each module's `gradle.properties` |
| Spring Boot | 4.1.0 | `gradle/libs.versions.toml`; every other module: its `build.gradle.kts` |
| Gradle | 9.5.1 via Wrapper | `gradle/wrapper/` |
| Lombok | yes - 1.18.46 | individuals-api: `gradle/libs.versions.toml`; every other module: the Spring Boot BOM |
| OpenAPI Generator | 7.25.0 in every module that generates from a contract, with `useSpringBoot4` and JSpecify `@Nullable` (`useJspecify`) | individuals-api: `gradle/libs.versions.toml`; the others: their `build.gradle.kts` |
| Build tool | Gradle Kotlin DSL only | — |
| Keycloak image | 26.7.2 | `.env` |
| Testcontainers | 2.0.5, inherited from the Boot BOM | the artifacts are `testcontainers-junit-jupiter`, `testcontainers-postgresql`: the names of 1.x do not resolve |
| PostgreSQL | 18 | `.env`; the volume is mounted at `/var/lib/postgresql`: with the older `/var/lib/postgresql/data` PostgreSQL 18 refuses to start |

The Gradle toolchain provisions JDK 25 itself, so whatever `JAVA_HOME` points
at is irrelevant to the build and must not be "fixed" to make it work.

### Version policy

**One version of each tool across all modules.** Nobody should have to work out
which module runs which Gradle, Boot or generator.

| File | Holds |
|---|---|
| `gradle/libs.versions.toml` | every version of individuals-api |
| `build.gradle.kts` of every other module | its plugin versions; library versions come from the Spring Boot BOM, so most dependency lines carry none |
| `gradle.properties` | coordinates, toolchain, Nexus URLs |
| `.env` | image tags, ports and credentials for docker-compose |

---

## 3. Architectural rules

0. **The web stack is chosen per module.** individuals-api is reactive
   (Spring WebFlux), see its CONTEXT; every other service is Spring MVC.

1. **Contract first, always.** The OpenAPI spec is written before the code.
   Nothing is hand-written that a generator can produce.
   - `<service>/openapi/<service>.yaml` is the contract of a service. The server
     interfaces are generated from it and the controllers *implement* them, so the
     code cannot drift from the contract; the published client of the service is
     generated from the same file.
   - One exception: webhook-service has a contract and a hand-written controller,
     because the body must stay the exact signed bytes (its §1).
   - A published contract only grows: fields are added, and only as optional ones; a
     published field is never renamed, removed or retyped; a breaking change is a
     new version (`/api/v2/...`). Schema Registry enforces the same for the events.

2. **No hand-written DTOs.** Every DTO comes out of a generator. The Java classes
   carry the suffix `Dto` (`modelNameSuffix`), the schemas do not:
   `WalletResponse` in the contract, `WalletResponseDto` next to `WalletEntity` in
   the code.

3. **No `project(":...")` dependencies between modules.** Cross-module
   contracts travel as artifacts published to Nexus, addressed by Maven
   coordinates. There is no root build: each module is built from its own folder.

4. **Platform clients = Spring HTTP Service Clients + WebClient.** No Feign.
   Every published client (`person-service-client`, `transaction-service-client`,
   `currency-rate-service-client`, `payment-service-client`,
   `notification-service-client`, `fake-payment-provider-client`) is generated with
   `library = spring-http-interface`; individuals-api builds the proxies with
   `WebClientAdapter`, so every call returns a `Mono` and never blocks the event
   loop. Spring Cloud OpenFeign is rejected: blocking, and feature-complete (no
   new features).

   The inner services make no calls to each other. Their only outbound calls go
   to foreign systems: currency-rate-service to the rate provider and
   payment-service to the payment provider, both with a blocking `RestClient`,
   because the services are Spring MVC; notification-service to the mail server
   over SMTP.

5. **Every build validates the contracts** — `openApiValidate` runs before
   `openApiGenerate`, and `check` depends on it. A broken contract fails the
   build, not the runtime.

6. **Request rules are declared in the contract, not written by hand.** The
   build sets `useBeanValidation = true`, so `@NotNull`, `@Size`, `@Email` and
   the rest are generated straight out of the schema keywords and nobody
   maintains them. OpenAPI has no keyword for "this field equals that one", and
   two rules need that: the password confirmation (individuals-api) and two
   different wallets of a transfer (transaction-service). Each is written as a
   class-level constraint in `validation` and attached to the generated model
   through `x-class-extra-annotation` on the schema. The rule therefore still
   lives in the contract — only its body is in Java — and it is applied by the
   same `@Valid` as everything else, with no call a controller must remember to
   make. Nothing above validates a request a second time.

   **Error texts are always English**, whatever the client's `Accept-Language` or the
   locale of the machine: `spring.web.locale: en` with `locale-resolver: fixed`. An
   API returns stable texts and codes, the user interface translates.

7. **An internal service lets in only a platform service.** person-service,
   transaction-service, currency-rate-service, payment-service and notification-service are internal: their caller is
   individuals-api, never a user. Every request except the infrastructure endpoints
   (`/actuator/health/**`, `info`, `prometheus`, `metrics/**`, the OpenAPI
   documents and Swagger UI) must carry a Keycloak access token with the realm
   role `SERVICE`. The Spring Security resource server checks the signature by
   the realm keys (JWKS, JSON Web Key Set) and then the role: no token or a token
   Keycloak did not sign → `401 AUTHENTICATION_REQUIRED`; a valid token without
   `SERVICE`, e.g. a user's → `403 ACCESS_DENIED`. Both go through the
   service's own `GlobalExceptionHandler`, the usual error shape. individuals-api
   sends the token of its service account (`client_credentials`, the token it
   already obtains and caches for the Admin API) through a `WebClient` filter on
   the clients of these five services.

   Why: the ports 8082, 8084, 8088, 8089 and 8090 are published, so without the check anyone
   on the host could skip individuals-api: read an individual's passport by
   email, hard-delete one through `/compensate-registration/{id}`, or confirm a
   transaction under any `X-User-Uid`. person-service still knows nothing about
   Keycloak *users*, `user_uid` stays a domain identifier; it only checks who is
   calling. `X-User-Uid` is trusted only from a caller that proved it is a
   platform service.

   Rejected:
   - trusting the Docker network alone - the published ports bypass it;
   - `azp` (the calling client id) - every service would hold a list of client
     ids, and a new caller means a config change in each of them; a role is
     granted once, in Keycloak;
   - an audience mapper (`aud`) - one more mapper per target service, and it
     still does not tell a service from a user;
   - a shared secret in a header - a second secret to rotate in every service,
     with no expiry and no signature, while Keycloak already issues signed
     5-minute tokens.

   Keycloak keeps one entity: the existing client `individuals-api` and its
   service account, which got the role in `realm-export.json`. individuals-api is
   the only Keycloak client and the only caller of the internal services; they
   never call each other, so none of them has a client or a secret of its own.

   **The `iss` trap.** The services validate by `jwk-set-uri`, not
   `issuer-uri`. `iss` is the address the caller used to reach Keycloak:
   individuals-api in compose asks `http://keycloak:8080`, Postman on the host
   asks `http://localhost:8080`. With `issuer-uri` one of the two always gets
   `401`. The signature by the realm keys is what proves Keycloak issued the
   token; the issuer check would add only this mismatch.

   Tests need no Keycloak: `TestTokens` in each service signs tokens with a test
   RSA key and binds the `JwtDecoder` to it; `ServiceAuthIT` covers 401, 403, a
   token signed by another key, a refused call that changes no row and moves no
   money, and the open actuator. The ports themselves stay published: Postman and
   the checks use them.

8. **Each service owns its data.** Every service keeps only its own data and
   secrets, and services are linked only where a flow needs it. A breach of one
   service exposes only that service's data:
   - person-service - personal data (name, passport, address);
   - transaction-service - wallets and balances;
   - payment-service - the merchant key and the payment records;
   - webhook-service - the provider's webhook secret and the notifications;
   - currency-rate-service - the rates and the key of the rate provider;
   - notification-service - the texts of the notifications and the email addresses of its queue.

   Fewer links between services means less data and fewer secrets reachable
   from one breach.

   **The external provider boundary.** Only payment-service talks to the bank
   (fake-payment-provider); inside it, only the adapter knows the bank's API and
   its generated classes. transaction-service never calls the bank.

   Why:
   1. Data and secrets: a breach of transaction-service does not give the right
      to create payments; a breach of payment-service does not give the balances.
   2. Provider change: a new bank is a new adapter in payment-service; the
      balance code is not changed or redeployed.
   3. Foreign failures: a slow or unavailable bank holds only payment-service
      resources; balance reads and own transfers keep working.

   Price: one more network call and one more failure branch (payment-service
   unavailable → the transaction is cancelled).

   Rejected: the bank as a package inside transaction-service (a modular
   monolith) - it keeps reasons 1 and 3 open.

   **The id of a payment.** A payment is known everywhere by the `uid` of its
   transaction. payment-service knows nothing else about transactions and never
   calls transaction-service. The id is called `transactionUid` in
   payment-service (`payments.transaction_uid`), webhook-service
   (`provider_callbacks.transaction_uid`), the event, the provider's JSON and its
   tables (`transaction_uid`). transaction-service calls its own id
   `transactionId`.
   The provider's id of the same payment is `uid` at the provider and
   `externalId` (`external_id`) in payment-service, webhook-service,
   transaction-service and the event. It stands next to the transaction's id and
   never replaces it.
   - A repeated confirm, the recovery and a repeated `POST /api/v1/payments`
     carry the same id and find the same payment
     (`uk_payments_transaction_uid`): no second charge.
   - The transaction is committed before payment-service is called, so the event
     always finds it and no "attach the payment id" call exists.
   - `paymentId` (column `payments.payment_id`) is the payment's own id, created by
     payment-service and returned in its answer; nobody looks a payment up by it.
   - The offerToken stays inside transaction-service: it guards the expiry and the
     fee and carries nothing to other services.

   **External means: came from outside the platform.** The rule for every
   service:
   - an id created by a system that is not ours - a payment provider, a bank, a
     shop, any other - is always `externalId` / `external_id` here. The adapter
     that receives it translates the name on entry (`FakePaymentProviderAdapter`
     in payment-service and webhook-service: `uid` → `externalId`), so the name
     shows that the id is not ours;
   - an id created by a service of the platform is never external: `uid` at its
     owner, `transactionUid`, `userUid` and so on at everybody else, also in a
     request to an external system.

   Rejected: one word for both ids (the provider's API taking our id as
   `externalId`) - a reader cannot tell which of the two a row holds.

   Rejected: a separate payment key next to the transaction id (two ids of one
   thing, support has to map one to the other); the payment id created by
   payment-service plus a later attach call (a repeat creates a second charge, a
   crash before the attach leaves the event without its transaction).

9. **No shared code between the services.** `SecurityConfig`, `ErrorCode`,
   `GlobalExceptionHandler`, `TestTokens` are each service's own files, even where
   the text is the same: they are settings of different applications and may
   diverge, and another open path in one must not open it in the others. What
   travels between modules is a contract only: the generated clients and
   `event-contracts`. Rejected: a common library - one change in it touches and
   redeploys every service at once.

10. **One error shape per audience**, always with a stable machine-readable code:

    | Who answers | Body |
    |---|---|
    | individuals-api, to the user's client | `ErrorResponse`: `timestamp`, `path`, `status`, `error`, `message`, `traceId`, `details` |
    | the inner services, to individuals-api | RFC 9457 `application/problem+json` (`type`, `title`, `status`, `detail`, `instance`) plus `timestamp`, `error`, `traceId`, `details` |
    | webhook-service, to a provider | the same RFC 9457 body with the code in `code` instead of `error`: its contract faces callers outside the platform |
    | fake-payment-provider | its own `{error, message}`: a foreign system |

    individuals-api translates a foreign error by its code, never passes the body
    on. Logging: a 5xx at ERROR, a refused request at WARN, business events at INFO.

11. **Databases.** Every service with data has its own PostgreSQL, the schema
    comes from Flyway only (`ddl-auto: validate`). Times are UTC. Rows are kept:
    a DELETE of an API is a soft delete; the one hard delete is the compensation of
    an unfinished registration (person-service §3). A migration that is in `main`
    is never edited: Flyway compares checksums, and a service on an existing
    database would not start. A change is the next `V00N`, and it has to work on
    tables that already hold rows (`SchemaUpgradeIT` of a service checks it).
    Only a migration of a branch not merged yet may be edited in place.

### Observability

**Metrics.** Actuator plus Prometheus. Only `health` is exposed over HTTP by
default, so the Prometheus endpoint is turned on explicitly:

```yaml
management:
  endpoints:
    web:
      exposure:
        include: "health,info,prometheus"
  endpoint:
    health:
      probes:
        enabled: true
```

`prometheus.yml` must point at `metrics_path: /actuator/prometheus`. The push of
metrics over OTLP is off (`management.otlp.metrics.export.enabled: false`): the
OpenTelemetry starter brings that registry along, nobody receives it, and every
minute would end in a stack trace.

Every service lists its meters and alerts in its CONTEXT and has a dashboard of its
own in `infra/grafana/dashboards/`; the alerts are in `infra/prometheus/alerts.yml`,
grouped by service.

Named in Micrometer's dotted convention, **without** a `_total` suffix.
Prometheus appends `_total` to counters itself, so a meter registered as
`auth_registration_total` would be scraped as `auth_registration_total_total`.
The code registers `auth.registration`; Prometheus shows `auth_registration_total`.
`.created`, `.info` and `.bucket` are reserved endings too: Micrometer cuts them
off (`payment.created` would be scraped as `payment_total`).

**A counter an alert reads is registered at startup with 0**, for every tag
value known in advance. The alerts compare through `increase()`, and a counter
that first appears with 1 in it has nothing to be compared with: the first dead
letter after a start would fire nothing.

**Histogram buckets are switched on for `http.server.requests`.** Boot
publishes `count`, `sum` and `max` for its built-in HTTP timer and nothing
else, which is enough for an average and useless for a percentile:
`histogram_quantile` has no buckets to read, and the panel stays empty without an
error anywhere. An average is no substitute: nine fast requests and one slow one
average out to "fine". Enabled for that one meter rather than globally - each
bucket is its own line in the scrape.

**Tracing.** Micrometer Tracing over OpenTelemetry, exported by OTLP:

```yaml
management:
  tracing:
    sampling:
      probability: 1.0
  opentelemetry:
    tracing:
      export:
        otlp:
          endpoint: http://alloy:4318/v1/traces
```

The namespace of Boot 4 is `management.opentelemetry.tracing.export.otlp.*`, not
`management.otlp.tracing.*`. The services push to Alloy, Alloy passes the traces on
to Tempo; the OTLP receiver in `tempo.yml` names its address `0.0.0.0:4318`, because
the default listens only inside its own container. Trace context propagates across
the network only when the HTTP client is built from Spring's autoconfigured
builders, which is another reason the gateways must not construct their own.

Every service with a `@Scheduled` job sets
`management.observations.enable.tasks.scheduled: false`. Spring observes each
scheduler run, and runs every second would bury the request traces in Tempo
under empty ones. The outbox publishers do not need that span: each event
continues the trace of the request that stored it, from the `traceparent`
column. A scheduler call that does real work (webhook delivery, the check of a
payment at the provider) starts its own trace. The price is the
`tasks_scheduled_execution_seconds` metric, which no panel or alert uses.

The traces of `/actuator` requests (health checks, Prometheus scrapes) are
dropped in Alloy: `otelcol.processor.tail_sampling` in `config.alloy` waits 10
seconds for the spans of a trace and drops the whole trace when a span has an
`http.url` under `/actuator`; every other trace is kept. A trace therefore
reaches Tempo about 10 seconds late. Rejected: an `ObservationPredicate` per
service - seven copies of code, it also removes the metrics of those requests,
and the Spring Security spans inside them carry no url, so they would stay in
Tempo as traces without a root.

**Logs.** JSON (ECS, Elastic Common Schema) to stdout, collected by Alloy into Loki.
Every record carries the service name, `traceId` and `spanId`. individuals-api adds
the request path, method, status, the error code and `user_uid`; person-service adds
`user_uid`. No token, secret or signature is ever logged.

---

## 4. Port map

Host ports of the whole stack. Values live in `.env`, never in
`docker-compose.yml`.

| Service | Host | Container |
|---|---|---|
| keycloak | 8080 | 8080 |
| individuals-api | 8081 | 8081 |
| keycloak-postgres | 5433 | 5432 |
| person-postgres | 5434 | 5432 |
| person-service | 8082 | 8082 |
| transaction-service | 8084 | 8084 |
| transaction-postgres-0 | 5435 | 5432 |
| transaction-postgres-1 | 5436 | 5432 |
| kafka | 9092 | 9092 (19092 inside the network) |
| schema-registry | 8085 | 8081 |
| fake-payment-provider | 8086 | 8086 |
| kafka-ui | 8091 | 8080 |
| nexus | 8083 | 8081 |
| currency-rate-service | 8088 | 8088 |
| currency-postgres | 5437 | 5432 |
| provider-postgres | 5438 | 5432 |
| webhook-postgres | 5439 | 5432 |
| webhook-service | 8087 | 8087 |
| payment-service | 8090 | 8090 |
| payment-postgres | 5440 | 5432 |
| notification-service | 8089 | 8089 |
| notification-postgres | 5441 | 5432 |
| mailpit | 1025 (SMTP), 8025 (the received emails in the browser) | 1025, 8025 |
| transaction-postgres-0-exporter, -1-exporter | - | 9187 |
| prometheus | 9090 | 9090 |
| tempo | 3200, 4318 | 3200, 4318 |
| loki | 3100 | 3100 |
| alloy | - | - |
| grafana | 3000 | 3000 |

Each service takes the next free port on the host; the OpenAPI `servers`
entries follow this table. Two images keep their own default inside the
network and get another port on the host, because 8081 on the host is
individuals-api: `schema-registry` (8081 → 8085) and Nexus (8081 → 8083).

**Nexus is on 8083.** The Nexus URLs live in `gradle.properties` of every
module that publishes or resolves the clients; images reach it through
`host.docker.internal:8083`.

Three facts about this Nexus:

- an unauthenticated read it refuses is answered with 403, not 401, and Gradle
  sends the credentials only after a 401: the repositories set
  `authentication { create<BasicAuthentication>("basic") }`, so they go at once;
- the Community Edition serves nothing until its EULA is accepted, once, in the
  browser; the answer lives in the volume `nexus-data`;
- credentials are attached only when `NEXUS_USERNAME` and `NEXUS_PASSWORD` are both
  set: Gradle treats empty ones as a hard error, not as an unreachable repository.

---

## 5. Module layout

```
payment-platform/              a Git root, NOT a Gradle project
├── gradle/libs.versions.toml  the versions of individuals-api; the other modules keep theirs in build.gradle.kts
├── docker-compose.yml
├── .env                       image tags, ports, credentials (not in git)
├── infra/                     prometheus, tempo, loki, alloy, grafana provisioning
├── .github/workflows/         CI: web-image.yml builds the k3s site image into GHCR
├── deploy/k3s-server/         the k3s server: its own CONTEXT, manifests, site image, charts and values, Makefile
├── postman/                   one collection per service: every endpoint and its failures
├── docs/
│   ├── diagrams/              C4 diagrams: one folder per service (container, component, its sequences);
│   │                          sequences that cross several services lie in diagrams/ itself
│   ├── ai/usage.md            how the AI assistant was used
│   └── quests/30-problems-map.ru.md   problems and their solutions, per service
├── individuals-api/           the orchestrator
├── person-service/            the individual aggregate; also publishes person-service-client -> Nexus
├── transaction-service/       wallets and transactions; also publishes transaction-service-client -> Nexus
├── currency-rate-service/     exchange rates; also publishes currency-rate-service-client -> Nexus
├── fake-payment-provider/     the payment gateway imitation, its own PostgreSQL; also publishes
│                              fake-payment-provider-client -> Nexus
├── payment-service/           payment methods and payments at the gateway, its own PostgreSQL; also publishes
│                              payment-service-client -> Nexus
├── notification-service/      events -> notifications and the welcome email, its own PostgreSQL; also publishes
│                              notification-service-client -> Nexus
├── event-contracts/           the shared Avro events (PaymentStatusUpdated, TransactionStatusChanged,
│                              UserRegistered) -> Nexus
└── webhook-service/           the gateway's webhooks -> Kafka events, its own PostgreSQL (inbox and outbox)
```

Each module is an independent Gradle build: its own `settings.gradle.kts`,
`gradle.properties`, wrapper and conventions. The root is not a Gradle project,
only the Git root, and every cross-module dependency travels as a published
artifact: a module can be built, versioned and deployed without the others.

individuals-api reads `gradle/libs.versions.toml` as
`from(files("../gradle/libs.versions.toml"))`. The other modules read nothing from outside their
folder: their versions are in their own `build.gradle.kts`.

---

## 6. Build order

`make` does all of it: `make` alone starts Nexus, builds the image and starts
the stack, and `make help` lists the rest. The `Makefile` exists because there
is no root build to hang the order on. `make verify` runs the whole order from
scratch (event-contracts `clean build`; person-service, transaction-service,
currency-rate-service, fake-payment-provider, payment-service and notification-service `clean check`,
their clients and the events into Nexus,
individuals-api and webhook-service `clean build`, images `--no-cache`, stack up);
`make verify-down` stops the stack first, because the integration tests need
its memory.

The `Makefile` is one file in blocks: the platform (stack, `verify`), all
modules (`build`, `test`, `it`, `check`, `publish`, `clean`), then one block per
module with the same commands under its prefix - `events-`, `person-`, `individuals-`,
`transaction-`, `provider-`, `currency-`, `payment-`, `webhook-`, `notification-` - so one module is checked on its own, e.g.
`make transaction-publish-local`. `make provider-db` starts only the gateway database
(for SQL from the IDE), `make provider-reset-db` wipes only it.

What it runs, for when it is not installed:

The order follows who needs whose artifact; there is no root build to do it, so each
module is built from its own folder:

| Order | Module | Publishes | Needs |
|---|---|---|---|
| 1 | event-contracts | `event-contracts` | - |
| 2 | currency-rate-service, fake-payment-provider | its client | - |
| 2 | person-service, transaction-service, notification-service | its client | `event-contracts` |
| 3 | payment-service | its client | `event-contracts`, `fake-payment-provider-client` |
| 4 | individuals-api | - | the clients of person, transaction, currency, payment and notification |
| 4 | webhook-service | - | `event-contracts`, `fake-payment-provider-client` |

While the artifacts change or Nexus is down, `mavenLocal()` covers the hand-over:

```bash
cd event-contracts && ./gradlew publishToMavenLocal
cd person-service  && ./gradlew publishClientPublicationToMavenLocal   # the same in every service with a client
cd person-service  && ./gradlew check      # contract, unit + integration tests, the coverage gate
cd individuals-api && ./gradlew build
```

currency-rate-service starts once `currency-postgres` is healthy and takes the
first rates right after the start (it needs `OXR_APP_ID` in `.env`).

transaction-service starts once both of its PostgreSQL shards are healthy.

Into Nexus: `make publish` (`publishClientPublicationToNexusRepository`;
`NEXUS_USERNAME` / `NEXUS_PASSWORD` default to `NEXUS_ADMIN_USER` /
`NEXUS_ADMIN_PASSWORD` from `.env`).

**Every image builds its service itself**: a JDK stage runs `bootJar`, a JRE
stage runs the jar, so a clean clone needs only Docker, not a local JDK. The build
context is the folder of the service; only for individuals-api it is the repository
root, because it reads `gradle/libs.versions.toml` from there. Each image has its own
Gradle cache id: images built in parallel must not share one lock. The clients and
the events are downloaded from Nexus through
`host.docker.internal:8083` - a docker build runs outside the compose network,
so it reaches Nexus through the host's port. That is why Nexus must be up and
hold the artifacts first:

```bash
docker compose up -d --wait nexus     # healthcheck on /service/rest/v1/status
docker compose up -d --build
```

`make build-step-by-step` builds the images one by one, the other targets build them in parallel.

Nexus allows anonymous reads, so no password enters the image. Tests do not
run in the image - `make test` and `make it` do that.

---

## 7. Running and checking

- `make` starts Nexus, builds the images and brings up the stack; `make help`
  lists the rest (build order: section 6).
- `make verify` checks everything from scratch; `make verify-down` stops the
  stack first, because the integration tests need its memory.
- Every service answers `/actuator/health` on its port (section 4).
  Healthchecks of Keycloak, Kafka, Schema Registry and every application have
  `start_period: 300s`: when the whole stack starts at once the CPU is shared
  and the first answer can take minutes; failed checks inside that window are
  not counted and the service is healthy at the first passing one, so a fast
  start is not slowed down. With 20–30 s `docker compose up --wait` gave up on
  a starting Keycloak or Kafka. The Kafka check runs a JVM tool, so its timeout
  is 30 s.
- `postman/` holds one collection per service; run it on a fresh stack
  (`make reset-db`). The first call of a service after a start is slow (keys of
  Keycloak, the first database connection, the JIT) while individuals-api waits
  only seconds for a neighbour, so the individuals-api collection first calls
  every service directly once (warm-up); status polling waits up to about a
  minute for the payment provider, whose first Kafka round trip is slow too.

### Every test of the platform

| Level | What it proves | Run |
|---|---|---|
| contract | the OpenAPI file of a service is valid; code, clients and Swagger come from it | inside `make check` |
| unit | the rules of one class, neighbours mocked | `make test` |
| integration | one whole service against real PostgreSQL, Kafka, Keycloak or Mailpit (Testcontainers), one class per interaction | `make it` (stops the stack first) |
| Postman | all services together on the running stack, each called through its real neighbours | `postman/`, one collection per service |
| failure checks | the running stack with one part stopped, by hand | below |

No integration test starts two of our services: a neighbour is a stub or an event put into Kafka by the test (the
Schema Registry is `mock://`). That the services really understand each other is proved by the Postman collections.

| Service | Unit | Integration | Real in the integration tests | What each class checks |
|---|---|---|---|---|
| individuals-api | 162 | 92 | Keycloak and PostgreSQL; the other services are HTTP stubs | [`individuals-api/CONTEXT.md`](individuals-api/CONTEXT.md) §9 |
| person-service | 48 | 37 | PostgreSQL, Kafka | [`person-service/CONTEXT.md`](person-service/CONTEXT.md) §7 |
| transaction-service | 133 | 137 | two PostgreSQL shards, Kafka | [`transaction-service/CONTEXT.md`](transaction-service/CONTEXT.md) §5 |
| currency-rate-service | 27 | 30 | PostgreSQL; a stub of the rate provider | [`currency-rate-service/CONTEXT.md`](currency-rate-service/CONTEXT.md) §9 |
| fake-payment-provider | 50 | 80 | PostgreSQL; a stub that receives its webhooks | [`fake-payment-provider/CONTEXT.md`](fake-payment-provider/CONTEXT.md) §12 |
| payment-service | 42 | 33 | PostgreSQL, Kafka; the provider faked over HTTP | [`payment-service/CONTEXT.md`](payment-service/CONTEXT.md) §7 |
| webhook-service | 32 | 29 | PostgreSQL, Kafka | [`webhook-service/CONTEXT.md`](webhook-service/CONTEXT.md) §9 |
| notification-service | 18 | 16 | PostgreSQL, Kafka, Mailpit | [`notification-service/CONTEXT.md`](notification-service/CONTEXT.md) §9 |
| **All, 966** | **512** | **454** | | |

Every service fails `check` below 80 % of line coverage, unit and integration tests together, generated code excluded
(individuals-api: its package `service`).

| Service | Integration classes | Unit classes |
|---|---|---|
| individuals-api | `AuthControllerIT`, `CurrencyRateIT`, `ErrorContractIT`, `KeycloakAccountRecoveryIT`, `NotificationIT`, `ObservabilityIT`, `PaymentMethodIT`, `PaymentRecoveryIT`, `PaymentSagaIT`, `PersonSchemaMigrationIT`, `RegistrationConfirmIT`, `WalletTransactionIT` | `CurrencyRateServiceClientTest`, `CurrentUserTest`, `DependencyFailurePredicateTest`, `KeycloakClaimsTest`, `KeycloakClientTest`, `NotificationClientTest`, `NotificationServiceTest`, `PasswordsMatchValidatorTest`, `PaymentClientTest`, `PersonClientTest`, `PropertiesValidationTest`, `TokenServiceTest`, `TransactionClientTest`, `TransactionServiceTest`, `UserServiceTest`, `WalletServiceTest` |
| person-service | `AuditIT`, `IndividualRestControllerV1IT`, `ObservabilityIT`, `RegistrationConfirmIT`, `SchemaIT`, `ServiceAuthIT`, `TransactionRollbackIT` | `DateTimeUtilTest`, `GlobalExceptionHandlerTest`, `IndividualMapperTest`, `IndividualServiceTest`, `OutboxEventPublisherTest`, `RegistrationMetricsTest`, `UserUidLogFilterTest` |
| transaction-service | `PendingTransactionIT`, `ProviderPaymentIT`, `SchemaUpgradeIT`, `ServiceAuthIT`, `ShardingIT`, `StatusChangedPublishIT`, `TransactionConversionIT`, `TransactionDepositFeeIT`, `TransactionKafkaIT`, `TransactionMetricsIT`, `TransactionRestControllerV1IT`, `TransactionStatusSearchIT`, `TransactionTransferIT`, `TransactionWithdrawalIT`, `WalletRestControllerV1IT` | `DateRangeValidatorTest`, `DifferentWalletsValidatorTest`, `GlobalExceptionHandlerTest`, `OfferTokenSignerTest`, `OfferTokenValidatorTest`, `TransactionKafkaConsumerTest`, `TransactionMapperTest`, `TransactionMetricsTest`, `TransactionServiceFinalizeTest`, `TransactionServiceQueryTest`, `TransactionServiceTest`, `TransactionServiceTransferTest`, `TransactionServiceWithdrawalTest`, `WalletMapperTest`, `WalletServiceTest` |
| currency-rate-service | `CurrencyRateRestIT`, `RateUpdateIT` | `CurrencyRateMapperTest`, `CurrencyRateRestControllerV1Test`, `ExchangeRateServiceTest`, `ExchangeRateServiceUpdateTest`, `ExternalRateProviderClientTest`, `RateMetricsTest`, `RateUpdateSchedulerTest` |
| fake-payment-provider | `DatabaseConstraintsIT`, `IncomingWebhookIT`, `MerchantRegistrationIT`, `PayoutRestIT`, `QueryPlanIT`, `SchemaUpgradeIT`, `SimulatorIT`, `TransactionRestIT`, `WebhookDeliveryIT` | `AuthServiceTest`, `NotificationUrlValidatorTest`, `OperationOutcomeServiceTest`, `OperationTest`, `PaymentMethodRulesTest`, `ProviderMetricsTest`, `TransactionServiceTest`, `WebhookDeliverySchedulerTest`, `WebhookSecretEncryptorTest`, `WebhookSignerTest` |
| payment-service | `PaymentMethodsIT`, `PaymentProviderIT`, `PaymentReconciliationIT`, `PaymentStatusUpdatedIT`, `SchemaUpgradeIT`, `ServiceAuthIT` | `FakePaymentProviderAdapterTest`, `PaymentMetricsTest`, `PaymentServiceTest` |
| webhook-service | `OutboxPublishIT`, `SchemaUpgradeIT`, `WebhookReceiveIT` | `FakePaymentProviderAdapterTest`, `OutboxEventPublisherTest`, `ProviderCallbackServiceTest`, `SignatureVerifierTest`, `WebhookMetricsTest`, `WebhookReceiverPropertiesTest`, `WebhookSignatureFilterTest` |
| notification-service | `EmailSendIT`, `NotificationEventsIT`, `NotificationRestControllerV1IT` | `EmailSenderTest`, `NotificationMapperTest`, `NotificationMetricsTest`, `NotificationServiceTest` |

**A flow that crosses services** is covered piece by piece, each service on its own side:

| Flow | Tests, in the order of the flow |
|---|---|
| registration → the welcome email | individuals-api `AuthControllerIT`, `KeycloakAccountRecoveryIT`, `RegistrationConfirmIT` → person-service `RegistrationConfirmIT` (the outbox → `user.registered`) → notification-service `NotificationEventsIT`, `EmailSendIT` |
| a deposit or a withdrawal is created | individuals-api `PaymentSagaIT`, `PaymentRecoveryIT` → transaction-service `TransactionRestControllerV1IT`, `TransactionWithdrawalIT`, `ProviderPaymentIT`, `PendingTransactionIT` → payment-service `PaymentProviderIT`, `PaymentReconciliationIT` → fake-payment-provider `TransactionRestIT`, `PayoutRestIT` |
| the outcome of a payment comes back | fake-payment-provider `SimulatorIT`, `WebhookDeliveryIT` → webhook-service `WebhookReceiveIT`, `OutboxPublishIT` (`payment.status.updated`) → payment-service `PaymentStatusUpdatedIT` and transaction-service `TransactionKafkaIT`, `StatusChangedPublishIT` (`transaction.status.changed`) → notification-service `NotificationEventsIT` |
| a transfer between currencies | currency-rate-service `RateUpdateIT`, `CurrencyRateRestIT` → individuals-api `CurrencyRateIT` → transaction-service `TransactionConversionIT` |
| the user reads the notifications | individuals-api `NotificationIT` → notification-service `NotificationRestControllerV1IT` |
| only a platform service gets in | `ServiceAuthIT` of person-service, transaction-service and payment-service, `CurrencyRateRestIT`, `NotificationRestControllerV1IT` |

**Failure checks on the running stack**: stop one container, register a user, start it again.

| Stopped | Expected while it is down | Expected after the start |
|---|---|---|
| `mailpit` | 201, the notification is visible, alert `NotificationEmailsNotSent` | exactly one email |
| `notification-service` | 201, `/me` works, the list of notifications answers 503 | one notification, one email |
| `kafka` | 201, `/me` works, the event waits in the outbox of person-service, alert `PersonOutboxNotDrained` | the outbox is empty, one notification, one email |

---

## 8. Configuration map

The C4 diagrams live in `docs/diagrams/`: one folder per service named like the
service (container, component and its own sequences), and the sequences that cross
several services in `docs/diagrams/` itself. PlantUML only, in English; no rendered
pictures are kept. The
Mermaid below is the copy that renders on GitHub without a plugin.

The files here work at two different times and mostly do not know about each
other. What binds them is a handful of values that must agree - and those are
exactly the places that break silently.

### Build time - no containers exist yet

```mermaid
flowchart TB
    SG["settings.gradle.kts<br/>which modules exist"]
    GP["gradle.properties<br/>coordinates, toolchain, Nexus"]
    LV["libs.versions.toml<br/>every version"]
    PSY["person-service.yaml"]
    IAY["individuals-api.yaml"]
    PCJ["person-service-client.jar<br/>DTOs plus HttpExchange"]
    APIJ["individuals-api.jar"]

    SG --> APIJ
    GP --> APIJ
    LV --> APIJ
    PSY -->|openApiGenerate| PCJ
    IAY -->|openApiGenerate| APIJ
    PCJ -->|Maven coordinates<br/>through mavenLocal or Nexus| APIJ
```

The OpenAPI specs live only here. At runtime nothing reads them - the code was
already generated from them.

### Run time - who reads what

```mermaid
flowchart TB
    ENV[".env"]
    DC["docker-compose.yml"]
    RE["realm-export.json"]
    PY["prometheus.yml"]
    TY["tempo.yml"]
    AY["application.yml"]
    ADY["application-docker.yml"]
    LB["logback-spring.xml"]

    ENV -->|substitution| DC
    DC -->|mount| RE
    DC -->|mount| PY
    DC -->|mount| TY
    DC -->|environment block| APP["individuals-api process"]
    AY --> APP
    ADY -->|overrides addresses| APP
    LB --> APP
    RE -->|import-realm at startup| KC["Keycloak"]
    PY --> PROM["Prometheus"]
    TY --> TEMPO["Tempo"]
```

`.env` is substituted into the compose file itself. It does **not** reach the
container - only the `environment:` block does. That is why individuals-api
lists `KEYCLOAK_REALM`, `KEYCLOAK_CLIENT_ID` and `KEYCLOAK_CLIENT_SECRET`
explicitly, transaction-service its `TRANSACTION_OFFER_SECRET`, the key
that signs the offers of init, and currency-rate-service its `OXR_APP_ID`, the
key of the rate provider; payment-service and webhook-service get the merchant's
values (`PROVIDER_*`, the table below).

### Run time - who talks to whom

```mermaid
flowchart LR
    CL(["client"]) -->|8081| API["individuals-api"]
    API -->|8080| KC["keycloak"]
    API -->|8082 service token| PS["person-service"]
    API -->|8084 service token + X-User-Uid| TS
    PS -->|8080 JWKS| KC
    TS -->|8080 JWKS| KC
    KC -->|5432| KCDB[("keycloak-postgres")]
    PS -->|5432| PSDB[("person-postgres")]
    API & PS & TS & CRS & FPP & PAY & WS -->|4318 OTLP push| ALLOY["alloy"]
    ALLOY -->|4318| TEMPO["tempo"]
    ALLOY -->|logs| LOKI["loki"]
    PROM -->|scrape 8082| PS
    PROM["prometheus"] -->|scrape 8081| API
    GRAF["grafana"] --> PROM
    GRAF --> TEMPO
    GRAF --> LOKI
    TS["transaction-service"] -->|5432| TSDB[("transaction-postgres-0 / -1")]
    TS -->|19092| KAFKA["kafka"]
    WS["webhook-service"] -->|19092| KAFKA
    TS -->|8081| SR["schema-registry"]
    WS -->|8081| SR
    API -->|8090 service token| PAY["payment-service"]
    PAY -->|8080 JWKS| KC
    PAY -->|8086 Basic Auth| FPP["fake-payment-provider"]
    PAY -->|5432| PAYDB[("payment-postgres")]
    PAY -->|19092| KAFKA
    PAY -->|8081| SR
    PROM -->|scrape 8090| PAY
    FPP -->|8087 signed webhook| WS
    FPP -->|5432| FPPDB[("provider-postgres")]
    WS -->|5432| WSDB[("webhook-postgres")]
    PROM -->|scrape 8084| TS
    PROM -->|scrape 8086| FPP
    PROM -->|scrape 8087| WS
    API -->|8089 service token + X-User-Uid| NS["notification-service"]
    PS -->|19092| KAFKA
    PS -->|8081| SR
    KAFKA -->|19092| NS
    NS -->|8081| SR
    NS -->|8080 JWKS| KC
    NS -->|5432| NSDB[("notification-postgres")]
    NS -->|1025 SMTP| MAIL["mailpit"]
    NS -->|4318 OTLP push| ALLOY
    PROM -->|scrape 8089| NS
    API -->|8088 service token| CRS["currency-rate-service"]
    CRS -->|8080 JWKS| KC
    CRS -->|5432| CRSDB[("currency-postgres")]
    CRS -->|HTTPS, hourly| OXR(["Open Exchange Rates"])
    PROM -->|scrape 8088| CRS
```

currency-rate-service is called only by individuals-api, with the
service token: for a transfer between currencies individuals-api reads the
wallet currencies from transaction-service, asks currency-rate-service for the
rates and passes them to transaction-service in `transfer/init`. Inner services
never call each other; currency-rate-service calls nobody but the rate provider.

payment-service is called only by individuals-api, with the service token, and is
the only service that calls the payment provider (Basic Auth). webhook-service only
receives the provider's HMAC-signed notifications, publishes the outcome to Kafka and
calls nobody.

notification-service reads its events from Kafka and is called only by individuals-api, with the
service token and the user from the token in `X-User-Uid`. Nobody waits for it: while it is down the registrations and
the money go on, and the events wait in Kafka.

transaction-service is called by individuals-api on 8084 with the
service token (rule 7 of §3) and the user from the token in `X-User-Uid`; the `offerToken` of init travels through
individuals-api untouched and back in confirm, only transaction-service can
check it. transaction-service never talks to the payment provider: it reads the
outcome of a payment from Kafka.

Two opposite mechanics, and they are easy to confuse. **Prometheus pulls** -
it walks to the application on a schedule, so the application's address lives
in `prometheus.yml`. **The application pushes** traces to Alloy, which
forwards them to Tempo, so Alloy's address lives in the application config
(`OTLP_TRACES_ENDPOINT`). One arrow points each way.

### Values that must agree

Every row is a place where a mismatch breaks something without raising an
error anywhere.

| Coupling | One side | Other side | What must match |
|---|---|---|---|
| metrics scrape | `prometheus.yml` target `individuals-api:8081` | compose service name plus `server.port` | name and port |
| metrics path | `prometheus.yml` `metrics_path` | `application.yml` `exposure.include` | prometheus is exposed |
| traces | compose `OTLP_TRACES_ENDPOINT` (individuals-api: `application-docker.yml`) `alloy:4318/v1/traces` | `config.alloy` OTLP receiver on 4318, exporter to `tempo:4318`; `tempo.yml` OTLP http receiver | host, port, path |
| Tempo storage | `tempo.yml` `/var/tempo/...` | compose `tempo-data:/var/tempo` | the path |
| realm name | `.env` `KEYCLOAK_REALM` | `realm-export.json` `realm` | the value |
| client id | `.env` `KEYCLOAK_CLIENT_ID` | `realm-export.json` `clientId` | the value |
| client secret | `.env` `KEYCLOAK_CLIENT_SECRET` | `realm-export.json` `secret` | the value |
| service token check | compose `KEYCLOAK_URL`, `KEYCLOAK_REALM` of person-service, transaction-service, currency-rate-service, payment-service and notification-service → `jwk-set-uri` | the Keycloak and realm that issue the token | host and realm |
| service role | `realm-export.json` `SERVICE` on `service-account-individuals-api` | `SecurityConfig` `hasRole("SERVICE")` | the name |
| app port | `application.yml` `server.port` | compose `8081:8081` | the right-hand side |
| transaction-service scrape | `prometheus.yml` target `transaction-service:8084` | compose service names plus `server.port` | name and port |
| currency-rate-service scrape | `prometheus.yml` target `currency-rate-service:8088` | compose service name plus `server.port` | name and port |
| Kafka inside compose | compose `KAFKA_BOOTSTRAP_SERVERS: kafka:19092` of person-service, transaction-service, payment-service, webhook-service and notification-service | `KAFKA_ADVERTISED_LISTENERS` `PLAINTEXT://kafka:19092` | host and port |
| Schema Registry | compose `SCHEMA_REGISTRY_URL: http://schema-registry:8081` of person-service, transaction-service, payment-service, webhook-service and notification-service | `SCHEMA_REGISTRY_LISTENERS` | the port |
| notification-service scrape | `prometheus.yml` target `notification-service:8089` | compose service name plus `server.port` | name and port |
| mail server | compose `MAIL_HOST: mailpit`, `MAIL_PORT: 1025` of notification-service | the service `mailpit` and its SMTP port | name and port |
| gateway merchant | `.env` `PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY` (payment-service), `PROVIDER_WEBHOOK_SECRET` (webhook-service) | the row in `merchants` of `provider-postgres`, issued by `POST /api/v1/merchants` | all three; after a wipe of the gateway database register again, unless the stand keeps the local seed `db/seed-local` of fake-payment-provider |
| gateway scrape | `prometheus.yml` targets `fake-payment-provider:8086`, `webhook-service:8087`, `payment-service:8090` | compose service names plus `server.port` | name and port |

How this bites: change `server.port` to 8080 and forget `prometheus.yml`. The
application starts, `/actuator/prometheus` answers, and Prometheus quietly
scrapes a refused connection. No error in the application log - just an empty
graph in Grafana.

---

## 9. Build notes

### Known noise, not defects

- `Ignoring complex example on request body` — the generator does not carry
  multi-example blocks into code. The examples stay in the contract, where
  Swagger UI shows them.

### Why Gradle 9.5.1 and not the latest

The build also works on Gradle 9.7, but IntelliJ IDEA 2025.2 does not read its build
scripts: every `build.gradle.kts` shows as unresolved in the editor while
`./gradlew build` stays green. The version is one line in each module's
`gradle/wrapper/gradle-wrapper.properties`; nothing in the build depends on it.

---

## 10. Rules for a change

- Before a change, read this file and the context of the service; a decision recorded there is kept, its reason and the
  rejected options stand next to it.
- A change that touches a contract, a port, a rule or a flow updates the context of the service in the same change, and
  this file too when more than one service is affected.
- A context describes the current state: decisions with their reasons and the rejected options, no history of changes.
