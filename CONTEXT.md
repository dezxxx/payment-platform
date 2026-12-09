# CONTEXT

Project context for humans and LLMs. Read this first before touching anything.

---

## How to read this project

1. This file: the rules every module must follow, and how the platform is
   built, started and checked.
2. The context of the module you work on: how it is built, what was decided,
   what is next.

| Module | Context |
|---|---|
| 1 - individuals-api | [`individuals-api/CONTEXT.md`](individuals-api/CONTEXT.md) |
| 2 - person-service | [`person-service/CONTEXT.md`](person-service/CONTEXT.md) |
| 3 - transaction-service | [`transaction-service/CONTEXT.md`](transaction-service/CONTEXT.md) |
| 4 - currency-rate-service | [`currency-rate-service/CONTEXT.md`](currency-rate-service/CONTEXT.md) |
| 5 - fake-payment-provider | [`fake-payment-provider/CONTEXT.md`](fake-payment-provider/CONTEXT.md) |
| 5 - webhook-service | [`webhook-service/CONTEXT.md`](webhook-service/CONTEXT.md) |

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
`/me` in section 3 of `individuals-api/CONTEXT.md` for where module 1 does exactly that, and why.

The root is deliberately named after the platform, not after one service:
`transaction-service`, `payment-service`, `webhook-service` and
`notification-service` land here in later modules.

### The whole platform, for later modules

The system the platform grows into. Built: Individuals API (individuals-api),
Keycloak, Users Service (person-service), Wallets and Transactions (both in
transaction-service), Payment Service (payment-service), Currency Service
(currency-rate-service), Fake Payment Provider (fake-payment-provider), Webhook
Service (webhook-service). Not built yet: Notification Service.

| Service | Type | Owns | Talks to |
|---|---|---|---|
| **Individuals API** | orchestrator | nothing, no database | Keycloak (Admin + Token API), every domain service |
| **Keycloak** | external IAM | credentials, roles, JWT issuing and validation | - |
| **Users Service** | domain | the business profile: name, country, address | called only through Individuals API |
| **Wallets Service** | domain | wallets and balances, internal transfers | Kafka consumer |
| **Transactions** (transaction-service) | domain | deposit, transfer and withdrawal transactions, the payment key | called only by Individuals API; reads the outcome from Kafka; gets the rates from Individuals API |
| **Payment Service** | domain | payment methods and payments at the provider | called only by Individuals API; calls the provider over REST; reads the outcome from Kafka |
| **Currency Service** | utility | exchange rates from an external provider | called only by Individuals API |
| **Webhook Service** | integration | the provider's signed notification → the event `PaymentStatusUpdated` in Kafka | Kafka, its own PostgreSQL (a journal of every notification); calls nobody, processes no money |
| **Notification Service** | infrastructure | user notifications, plus a REST API to read them | Kafka consumer |
| **Fake Payment Provider** | external stub | imitates a real payment gateway: merchants, operations, outcome after a delay, signed webhooks; its own PostgreSQL | called by Payment Service; sends webhooks to the merchant's address (webhook-service) |

How money moves today (details: `transaction-service/CONTEXT.md`):

- **`/init` writes nothing to the database.** It returns the terms and a signed
  `offerToken`; a transaction is persisted only in `/confirm`.
- **Transfer** (one currency or two): `/confirm` debits the source and credits
  the target in one database transaction and answers `COMPLETED`. No Kafka.
- **Deposit**: the user picks a payment method (payment-service, by currency and
  country); `/confirm` writes a `PENDING` transaction with a new `paymentKey`;
  individuals-api then creates the payment in payment-service with that key. The
  balance grows only on `PaymentStatusUpdated SUCCESS` from Kafka; `FAILED` leaves
  it unchanged.
- **Withdrawal**: `/confirm` debits `amount + fee` as a reserve and writes a
  `PENDING` transaction with a `paymentKey` in one database transaction; then the
  payout is created the same way. `SUCCESS` keeps the reserve, `FAILED` returns it.
- **The payment not created** (a refused method, a provider refusal, no answer):
  individuals-api cancels the transaction (`/cancel`: `FAILED`, reason
  `CANCELLED`, the reserve returned) - the compensation of the saga. A failed
  cancel answers `503 PAYMENT_NOT_COMPENSATED` and is counted and alerted.

One link for the whole chain: `externalId = paymentKey`. payment-service sends the
key to the provider as `externalId`; the provider's signed notification reaches
webhook-service, which publishes `PaymentStatusUpdated` keyed by `paymentKey` to
`payment.status.updated`; payment-service and transaction-service each read it in
their own consumer group and finish their row only from a non-final status. Details:
`payment-service/CONTEXT.md`, `webhook-service/CONTEXT.md`.

Two integration styles coexist on purpose: synchronous REST where an answer is
needed now, Kafka where the work can finish later. Compensation exists because
of the first style - see "Compensation policy" in `individuals-api/CONTEXT.md`.

---

## 2. Fixed technical decisions

These are settled. Do not change them without an explicit decision.

| Decision | Value | Where it lives |
|---|---|---|
| Build layout | one independent Gradle build per module, no root project | each module's `settings.gradle.kts` |
| Base package | `com.dezxxx.<module>`: `individuals`, `person`, `transaction` | each module's `src/main/java` |
| Maven group | `com.dezxxx` | each module's `gradle.properties` |
| Java | 25 (Gradle toolchain, ignores `JAVA_HOME`) | each module's `gradle.properties` |
| Spring Boot | 4.1.0 | `gradle/libs.versions.toml`; person-service: its `build.gradle.kts` |
| Gradle | 9.5.1 via Wrapper | `gradle/wrapper/` |
| Lombok | yes — 1.18.46 | individuals-api: `gradle/libs.versions.toml`; person-service: the Spring Boot BOM |
| OpenAPI Generator | 7.25.0 in both modules, with `useSpringBoot4` and JSpecify `@Nullable` (`useJspecify`) | person-service: its `build.gradle.kts`; individuals-api: `gradle/libs.versions.toml` |
| Build tool | Gradle Kotlin DSL only | — |
| Keycloak image | 26.7.2 | `.env` |
| Testcontainers | 2.0.5, inherited from the Boot BOM | artifact ids differ from 1.x — see section 5 of `individuals-api/CONTEXT.md` |

The Gradle toolchain provisions JDK 25 itself, so whatever `JAVA_HOME` points
at is irrelevant to the build and must not be "fixed" to make it work.

### Version policy

**One version of each tool across all modules.** Nobody should have to work out
which module runs which Gradle, Boot or generator.

| File | Holds |
|---|---|
| person-service `build.gradle.kts` | its three plugin versions; library versions come from the Spring Boot BOM, so no dependency line carries one |
| `gradle/libs.versions.toml` | the same for individuals-api, until it follows person-service - then the file goes |
| `gradle.properties` | coordinates, toolchain, Nexus URLs |
| `.env` | image tags, ports and credentials for docker-compose |

---

## 3. Architectural rules

0. **The web stack is chosen per module.** individuals-api is reactive
   (Spring WebFlux), see its CONTEXT; person-service and transaction-service
   are Spring MVC.

1. **Contract first, always.** The OpenAPI spec is written before the code.
   Nothing is hand-written that a generator can produce.
   - `individuals-api/openapi/individuals-api.yaml` — server interfaces are
     generated from it; controllers *implement* them, so the code cannot drift
     from the contract.
   - `person-service/openapi/person-service.yaml` — `person-service-client` generates
     DTOs and `@HttpExchange` clients from it.

2. **No hand-written DTOs.** Every DTO comes out of a generator.

3. **No `project(":...")` dependencies between modules.** Cross-module
   contracts travel as artifacts published to Nexus, addressed by Maven
   coordinates. There is no root build: each module is built from its own folder.

4. **Platform clients = Spring HTTP Service Clients + WebClient.** No Feign.
   Every published client (`person-service-client`, `transaction-service-client`,
   `currency-rate-service-client`) is generated with
   `library = spring-http-interface`; individuals-api builds the proxies with
   `WebClientAdapter`, so every call returns a `Mono` and never blocks the event
   loop. Spring Cloud OpenFeign is rejected: blocking, and feature-complete (no
   new features).

   The inner services make no calls to each other. The only outbound call of an
   inner service is currency-rate-service to the rate provider: a blocking
   `RestClient`, because the service is Spring MVC.

5. **Every build validates the contracts** — `openApiValidate` runs before
   `openApiGenerate`, and `check` depends on it. A broken contract fails the
   build, not the runtime.

6. **Request rules are declared in the contract, not written by hand.** The
   build sets `useBeanValidation = true`, so `@NotNull`, `@Size`, `@Email` and
   the rest are generated straight out of the schema keywords and nobody
   maintains them. OpenAPI has no keyword for "this field equals that one", and
   the confirmation rule is the only place where that matters: it is written as
   a class-level constraint in `validation` and attached to the generated model
   through `x-class-extra-annotation` on the schema. The rule therefore still
   lives in the contract — only its body is in Java — and it is applied by the
   same `@Valid` as everything else, with no call a controller must remember to
   make. Nothing above validates a request a second time.

   **The language of a validation message is left to the machine.** The
   generated constraints answer from Hibernate Validator's own bundles, chosen
   by the JVM default locale, so this service replies in Russian on a Russian
   Windows and in English inside a container — and `must match password`, being
   ours and hard-coded, stays English either way, so one `details` array can
   carry both. Deliberate for module 1: there is one deployment, a local
   machine, and its owner sets its rules. Pinning the language later is a bean
   — a message interpolator fixed to one locale, or one reading the request's
   `Accept-Language` if real localisation is ever wanted — and no other code
   moves.

7. **An internal service lets in only a platform service.** person-service,
   transaction-service and currency-rate-service are internal: their caller is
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
   the person-service, transaction-service and currency-rate-service clients.

   Why: the ports 8082, 8084 and 8088 are published, so without the check anyone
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
   money, and the open actuator. Still open: the ports themselves stay published,
   Postman and the checks use them.

8. **Each service owns its data.** Every service keeps only its own data and
   secrets, and services are linked only where a flow needs it. A breach of one
   service exposes only that service's data:
   - person-service - personal data (name, passport, address);
   - transaction-service - wallets and balances;
   - payment-service - the merchant key and the payment records.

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

   **The payment key.** payment-service knows nothing about transactions: no
   transaction id is stored or looked up there. A payment is found by
   `paymentKey`, a random UUID that transaction-service creates at the deposit
   or withdrawal confirm and stores in `transactions.payment_key`, in the same
   DB transaction as the transaction itself. It leaves transaction-service only
   as a field of the confirm answer; individuals-api maps it into the
   payment-service request. The offerToken stays inside transaction-service: it
   guards the expiry and the fee and carries nothing to other services.
   - A repeated confirm finds the same row and returns the same `paymentKey`,
     so a repeated `POST /api/v1/payments` finds the same payment
     (`uk_payments_payment_key`): no second charge.
   - The provider gets `paymentKey` as `externalId`; the outcome event
     `payment.status.updated` carries it and is keyed by it. payment-service and
     transaction-service, each with its own consumer group, find their row by it.
   - The key is committed before payment-service is called, so the event always
     finds the transaction and no "attach the payment id" call exists.
   - `paymentId` (column `payments.payment_id`) is the payment's own id, created by
     payment-service and returned in its answer; nobody looks a payment up by it.

   Rejected: the transaction id as the key (payment-service would know the
   transactions); the payment id created by payment-service plus a later attach
   call (a repeat creates a second charge, a crash before the attach leaves the
   event without its transaction); the key inside the offerToken (the token
   would carry data to other services).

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

`prometheus.yml` must point at `metrics_path: /actuator/prometheus`.

Each module lists its own application meters in its CONTEXT.

Named in Micrometer's dotted convention, **without** a `_total` suffix.
Prometheus appends `_total` to counters itself, so a meter registered as
`auth_registration_total` would be scraped as `auth_registration_total_total`.
The code registers `auth.registration`; Prometheus shows `auth_registration_total`.

**Histogram buckets are switched on for `http.server.requests`.** Boot
publishes `count`, `sum` and `max` for its built-in HTTP timer and nothing
else, which is enough for an average and useless for a percentile -
`histogram_quantile` has no buckets to read. The dashboard's 95th percentile
panel had been drawing from data nobody had enabled, and showed an empty graph
without an error anywhere.

An average would have been the wrong fix: nine fast requests and one slow one
average out to "fine", and the slow one is the whole reason the panel exists.
Enabled for that one meter rather than globally - each bucket is its own line
in the scrape, and the built-in HTTP timer is the only place a percentile is
worth that.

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

The `management.opentelemetry.tracing.export.otlp.*` namespace is the Boot 4
one - Boot 3 used `management.otlp.tracing.*`. Trace context propagates across
the network only when the HTTP client is built from Spring's autoconfigured
builders, which is another reason the gateways must not construct their own.

**Logs.** JSON to stdout, every record carrying: service name, `traceId`,
`spanId`, request path, HTTP method, response status, business error code, and
the domain `user_uid` when known.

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
| kafka-ui | 8087 | 8080 |
| nexus | 8083 | 8081 |
| currency-rate-service | 8088 | 8088 |
| currency-postgres | 5437 | 5432 |
| provider-postgres | 5438 | 5432 |
| webhook-postgres | 5439 | 5432 |
| webhook-service | 8089 | 8089 |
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
`host.docker.internal:8083`. Until Nexus is up, that unreachable repository is also why
IntelliJ reports `Sources were not downloaded for ...`: an ordinary build finds
the jar in Maven Central and never reaches the third repository, but the IDE
asks every repository for sources and reports the whole lookup as failed.

---

## 5. Module layout

```
payment-platform/              a Git root, NOT a Gradle project
├── gradle/libs.versions.toml  every version - a plain file each module reads
├── docker-compose.yml
├── .env                       image tags, ports, credentials (not in git)
├── infra/                     prometheus, tempo, loki, alloy, grafana provisioning
├── postman/                   one collection per service: every endpoint and its failures
├── docs/
│   ├── diagrams/              C4 diagrams: one folder per service (container, component, its sequences);
│   │                          sequences that cross several services lie in diagrams/ itself
│   ├── ai/usage.md            how the AI assistant was used
│   └── quests/30-problems-map.ru.md   the problems map for the reviewer (the one Russian file)
├── individuals-api/           the orchestrator
├── person-service/            the individual aggregate; also publishes person-service-client -> Nexus
├── transaction-service/       wallets and transactions (module 3); also publishes transaction-service-client -> Nexus
├── currency-rate-service/     exchange rates (module 4); also publishes currency-rate-service-client -> Nexus
├── fake-payment-provider/     the payment gateway imitation (module 5), its own PostgreSQL; also publishes
│                              fake-payment-provider-client -> Nexus
├── payment-service/           payment methods and payments at the gateway (module 6), its own PostgreSQL; also publishes
│                              payment-service-client -> Nexus
├── event-contracts/           the shared Avro events (PaymentStatusUpdated) -> Nexus
└── webhook-service/           the gateway's webhooks -> Kafka events (module 6), its own PostgreSQL journal
```

Each module is an independent Gradle build: its own `settings.gradle.kts`,
`gradle.properties`, wrapper and conventions. The root is not a Gradle project,
only the Git root, and every cross-module dependency travels as a published
artifact: a module can be built, versioned and deployed without the others.

individuals-api reads `gradle/libs.versions.toml` as
`from(files("../gradle/libs.versions.toml"))`. person-service, transaction-service,
currency-rate-service, fake-payment-provider and webhook-service read nothing from outside their
folder: their versions are in their own `build.gradle.kts`.

---

## 6. Build order

`make` does all of it: `make` alone starts Nexus, builds the image and starts
the stack, and `make help` lists the rest. The `Makefile` exists because there
is no root build to hang the order on. `make verify` runs the whole order from
scratch (person-service, transaction-service, currency-rate-service and
fake-payment-provider `clean check`, their clients and the events into Nexus,
individuals-api and webhook-service `clean build`, images `--no-cache`, stack up);
`make verify-down` stops the stack first, because the integration tests need
its memory.

The `Makefile` is one file in blocks: the platform (stack, `verify`), all
modules (`build`, `test`, `it`, `check`, `publish`, `clean`), then one block per
module with the same commands under its prefix - `person-`, `individuals-`,
`transaction-`, `provider-`, `currency-`, `webhook-` - so one module is checked on its own, e.g.
`make transaction-publish-local`. `make provider-db` starts only the gateway database
(for SQL from the IDE), `make provider-reset-db` wipes only it.

What it runs, for when it is not installed:

`person-service-client` must exist as an artifact before `individuals-api`
resolves. person-service builds and publishes it; there is no root build to do
both, so each module is built from its own folder. Until Nexus is up,
`mavenLocal()` covers the hand-over:

```bash
cd person-service  && ./gradlew publishClientPublicationToMavenLocal
cd person-service  && ./gradlew check      # contract, unit + integration tests, 80% coverage gate
cd transaction-service && ./gradlew publishClientPublicationToMavenLocal
cd transaction-service && ./gradlew check  # contract, unit + integration tests
cd currency-rate-service && ./gradlew publishClientPublicationToMavenLocal
cd currency-rate-service && ./gradlew check  # contract, unit + integration tests
cd individuals-api && ./gradlew build
```

currency-rate-service starts once `currency-postgres` is healthy and takes the
first rates right after the start (it needs `OXR_APP_ID` in `.env`).

transaction-service builds its image itself, like person-service, and starts
once both of its PostgreSQL shards are healthy.

Into Nexus: `make publish` (`publishClientPublicationToNexusRepository`;
`NEXUS_USERNAME` / `NEXUS_PASSWORD` default to `NEXUS_ADMIN_USER` /
`NEXUS_ADMIN_PASSWORD` from `.env`).

**The image builds individuals-api itself**: a JDK stage runs `bootJar`, a JRE
stage runs the jar, so a clean clone needs only Docker, not a local JDK. The build context is the
repository root, because the module reads `gradle/libs.versions.toml` from
there. `person-service-client` is downloaded from Nexus through
`host.docker.internal:8083` - a docker build runs outside the compose network,
so it reaches Nexus through the host's port. That is why Nexus must be up and
hold the artifact first:

```bash
docker compose up -d --wait nexus     # healthcheck on /service/rest/v1/status
docker compose up -d --build
```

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
key of the rate provider.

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
    API & PS & TS & CRS & FPP -->|4318 OTLP push| ALLOY["alloy"]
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
    WS -->|8086 Basic Auth| FPP["fake-payment-provider"]
    FPP -->|8089 signed webhook| WS
    FPP -->|5432| FPPDB[("provider-postgres")]
    WS -->|5432| WSDB[("webhook-postgres")]
    PROM -->|scrape 8084| TS
    PROM -->|scrape 8086| FPP
    PROM -->|scrape 8089| WS
    API -->|8088 service token| CRS["currency-rate-service"]
    CRS -->|8080 JWKS| KC
    CRS -->|5432| CRSDB[("currency-postgres")]
    CRS -->|HTTPS, hourly| OXR(["Open Exchange Rates"])
    PROM -->|scrape 8088| CRS
```

currency-rate-service (module 4) is called only by individuals-api, with the
service token: for a transfer between currencies individuals-api reads the
wallet currencies from transaction-service, asks currency-rate-service for the
rates and passes them to transaction-service in `transfer/init`. Inner services
never call each other; currency-rate-service calls nobody but the rate provider.

transaction-service (module 3) is called by individuals-api on 8084 with the
service token (rule 7 of §3) and the user from the token in `X-User-Uid`; the `offerToken` of init travels through
individuals-api untouched and back in confirm, only transaction-service can
check it. transaction-service talks to the payment provider only through Kafka; on
the other side of Kafka webhook-service is the only service that knows the gateway
(Basic Auth to it, an HMAC signature on its webhooks).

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
| service token check | compose `KEYCLOAK_URL`, `KEYCLOAK_REALM` of person-service, transaction-service and currency-rate-service → `jwk-set-uri` | the Keycloak and realm that issue the token | host and realm |
| service role | `realm-export.json` `SERVICE` on `service-account-individuals-api` | `SecurityConfig` `hasRole("SERVICE")` | the name |
| app port | `application.yml` `server.port` | compose `8081:8081` | the right-hand side |
| transaction-service scrape | `prometheus.yml` target `transaction-service:8084` | compose service names plus `server.port` | name and port |
| currency-rate-service scrape | `prometheus.yml` target `currency-rate-service:8088` | compose service name plus `server.port` | name and port |
| Kafka inside compose | compose `KAFKA_BOOTSTRAP_SERVERS: kafka:19092` of transaction-service and webhook-service | `KAFKA_ADVERTISED_LISTENERS` `PLAINTEXT://kafka:19092` | host and port |
| Schema Registry | compose `SCHEMA_REGISTRY_URL: http://schema-registry:8081` of transaction-service and webhook-service | `SCHEMA_REGISTRY_LISTENERS` | the port |
| gateway merchant | `.env` `PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY`, `PROVIDER_WEBHOOK_SECRET` (webhook-service) | the row in `merchants` of `provider-postgres`, issued by `POST /api/v1/merchants` | all three; after a wipe of the gateway database register again, unless the stand keeps the local seed `db/seed-local` of fake-payment-provider |
| gateway scrape | `prometheus.yml` targets `fake-payment-provider:8086`, `webhook-service:8089` | compose service names plus `server.port` | name and port |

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

The wrapper was originally pinned to 9.7.1, which is the current Gradle
release. The build works on it. IntelliJ IDEA 2025.2.6 does not: its Kotlin
plugin loads the script *templates* from the Gradle distribution but never
produces the per-script model, so every `build.gradle.kts` shows as fully
unresolved in the editor — down to `mapOf` and `to` from the Kotlin standard
library — while `./gradlew build` stays green.

The build files are not at fault and were not changed: dropping the wrapper to
9.5.1 and re-syncing cleared the editor on its own.

Revisit when IDEA ships support for Gradle 9.7. Moving back is one line in
`gradle/wrapper/gradle-wrapper.properties` — nothing in the build depends on
the version.

---

## 10. Working agreements

- No commit or push without explicit approval, every time.
- Commit author is always `Sergey Zatulsky <web7tudio@gmail.com>`.
- Commit messages in English, `type: short description`.
- Communication in Russian, code and comments in English.
- `CONTEXT.md` and `CONTEXT.ru.md` are edited together; English is the source
  of truth if the two ever disagree.
