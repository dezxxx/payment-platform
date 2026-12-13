# payment-platform

A payment platform built from independent Spring Boot services. **individuals-api**
is the only external entry point: registration, login, the current user, wallets,
deposit, withdrawal and transfer. Behind it, Keycloak holds the accounts,
person-service the individuals, transaction-service the wallets and transactions,
payment-service the payment methods and the payments at the payment gateway
(fake-payment-provider), webhook-service turns the gateway's signed notifications
into Kafka events that finish deposits and withdrawals, and currency-rate-service
keeps hourly exchange rates for transfers between currencies.

---

## Stack

| | |
|---|---|
| Language, build | Java 25, Gradle 9.5.1 (Kotlin DSL), one build per service |
| Framework | Spring Boot 4.1: WebFlux in individuals-api, Web MVC in the other services |
| API | OpenAPI 3 contract first, OpenAPI Generator 7.25.0: server interfaces, DTOs, Spring HTTP Service clients |
| Identity | Keycloak 26.7 (OIDC, Admin REST API), OAuth2 resource server with JWT; at the payment gateway Basic Auth, BCrypt, HMAC-SHA256 webhook signatures, AES-GCM for stored secrets |
| Data | PostgreSQL 18, Spring Data JPA, Flyway, Hibernate Envers + Spring Data Envers, ShardingSphere-JDBC 5.5 (two shards) |
| Resilience | Resilience4j circuit breakers |
| Messaging | Apache Kafka 4.3 (KRaft), Avro 1.12, Confluent Schema Registry 8.3, dead letter topics |
| Observability | Micrometer, Prometheus 3, Grafana 12, Loki 3 (JSON logs), Tempo 2 (OpenTelemetry traces), Grafana Alloy |
| Artifacts | Sonatype Nexus 3: generated clients and event schemas |
| Tests | JUnit 5, Mockito, Testcontainers (PostgreSQL, Keycloak, Kafka), Awaitility, JaCoCo, Postman + newman |
| Runtime | Docker, Docker Compose, Make |

## Services

```
             ┌────────────────────────────────────────────────────────────────────────────────────────────────────┐
  client ──▶ │  individuals-api      :8081                                                                        │
             │  registration · login · refresh · /me · wallets · payment methods · money                          │
             └────────┬───────────────────┬───────────────────┬─────────────────────┬───────────────────┬─────────┘
                      │                   │                   │                     │                   │
              accounts & tokens     the individual   wallets & transactions   exchange rates        payments
                      ▼                   ▼                   ▼                     ▼                   ▼
             Keycloak  :8080      person-service :8082  transaction-service currency-rate-service payment-service :8090
             (OIDC + Admin REST)  (the individual with  :8084               :8088                 (methods, payments,
                                   its address and      (two PostgreSQL     (hourly from Open      own PostgreSQL)
                                   personal data)        shards)             Exchange Rates)            │ REST
                                                              ▲                                         ▼
                                                              │ Kafka                         fake-payment-provider :8086
                                                              │ payment.status.updated        (the payment gateway,
                                                              │                                own PostgreSQL)
                                                              │                                         │ signed webhook
                                                       webhook-service :8089 ◀──────────────────────────┘
                                                       (own PostgreSQL; the event goes to
                                                        transaction-service and payment-service)
```

| Service | Port | What it does | Storage |
|---|---|---|---|
| `individuals-api` | 8081 | Reactive orchestrator. Calls Keycloak, person-service, transaction-service, payment-service and currency-rate-service, owns no domain data; a circuit breaker on each platform service; cancels the transaction when its payment is refused, leaves it PENDING when the outcome is unknown, keeps the provider's id with it | — |
| `person-service` | 8082 | The individual aggregate: individual, user, address. Soft delete, audit history, compensation of a failed registration | PostgreSQL, Envers history schema `person_history` |
| `transaction-service` | 8084 | Wallets and transactions: deposit, withdrawal, transfer, status, search, cancel. Creates the payment key of a deposit or withdrawal, keeps the provider's id of the operation, applies the payment outcome from Kafka idempotently, publishes each final status to `transaction.status.changed` through an outbox | PostgreSQL, two shards by `user_uid` |
| `payment-service` | 8090 | Payments: the payment methods by currency and country, a payment or payout at the gateway created once per payment key, its status finished by the outcome event; a payment whose outcome is unknown is checked at the gateway again; the only service that calls the gateway | PostgreSQL |
| `fake-payment-provider` | 8086 | The payment gateway imitation, an external system with its own API: merchants with Basic Auth, deposits and payouts accepted as `PENDING`, refused over the limit of the payment method, finished with `SUCCESS` after the method's delay or with `FAILED` from the payment network; the outcome goes to the merchant as a signed webhook, repeated until delivered | PostgreSQL |
| `webhook-service` | 8089 | Receives the gateway's signed webhooks (HMAC over timestamp and body), stores each one with its event in one database transaction and answers 200; publishes the events from its outbox to Kafka (`payment.status.updated`); a body it does not understand is kept for support; calls nobody | PostgreSQL |
| `currency-rate-service` | 8088 | Exchange rates. Takes the rates from Open Exchange Rates once an hour (ShedLock: one instance at a time), computes every pair of the active currencies through USD, answers the rate of a pair valid now or at a given moment; called only by individuals-api | PostgreSQL |

**Identifiers.** `user_uid` is issued by person-service and is the only user
identifier the business layer uses. `sub` is the Keycloak account of a token.

**Service access.** person-service, transaction-service, payment-service and currency-rate-service accept only a Keycloak
token with the realm role `SERVICE`, held by the service account of
individuals-api: no token gives **401**, a user's token **403**. transaction-service
takes the user from the `X-User-Uid` header.

## API

The contract is `individuals-api/openapi/individuals-api.yaml`; Swagger UI at
http://localhost:8081/swagger-ui.html.

| Method | Path | Auth | Answers |
|---|---|---|---|
| `POST` | `/api/v1/auth/registration` | — | **201** with a token pair |
| `POST` | `/api/v1/auth/login` | — | **200** with a token pair |
| `POST` | `/api/v1/auth/refresh-token` | — | **200** with a fresh token pair |
| `GET` | `/api/v1/auth/me` | `Bearer` | **200** with the current user |
| `POST` | `/api/v1/wallets` | `Bearer` | **201** with the new wallet |
| `GET` | `/api/v1/wallets` | `Bearer` | **200** with the user's wallets |
| `GET` | `/api/v1/wallets/{walletUid}` | `Bearer` | **200** with the wallet |
| `GET` | `/api/v1/payment-methods?currency=&country=` | `Bearer` | **200** with the deposit methods and their limits |
| `POST` | `/api/v1/transactions/{deposit,withdrawal,transfer}/init` | `Bearer` | **200** with amount, fee, total, `expiresAt` and a signed `offerToken`; a transfer between currencies adds `rate` and `targetAmount` |
| `POST` | `/api/v1/transactions/{deposit,withdrawal,transfer}/confirm` | `Bearer` | **200** with `transactionId` and status |
| `GET` | `/api/v1/transactions/{transactionId}/status` | `Bearer` | **200** with the transaction |
| `GET` | `/api/v1/transactions` | `Bearer` | **200** with a page of transactions, filtered by wallet, type, status and period |

**Errors.** Every failure has one body (`ErrorResponse`) with an `error` code.
**401** carries `INVALID_CREDENTIALS` (wrong password), `AUTHENTICATION_REQUIRED`
(no usable token) or `REFRESH_TOKEN_INVALID` (spent refresh token).

**Registration.** individuals-api creates the individual in person-service, then
the account in Keycloak. When the Keycloak part fails, the account and the
individual are deleted and the caller gets the original error.

**Money operations.** `init` stores nothing and returns an `offerToken` signed with
`TRANSACTION_OFFER_SECRET`, valid 5 minutes. `confirm` takes only that token and
carries out exactly its terms; a repeated `confirm` with the same token returns
the same transaction. A transfer is finished at once. A deposit takes a payment
method that fits the currency, the user's country and the amount (**409**
`PAYMENT_METHOD_NOT_APPLICABLE` otherwise). After `confirm` individuals-api creates
the payment in payment-service with the transaction's payment key; when the payment
is not created, the transaction is cancelled (`FAILED`, the reserve returned) and
the client gets it with **200** and that status; a cancel that fails gives **503**
`PAYMENT_NOT_COMPENSATED`. A created payment stays `PENDING` until the gateway's
outcome comes back through webhook-service and Kafka; then it becomes `COMPLETED`
or `FAILED`, and a failed withdrawal returns the reserved money.

**Transfer between currencies.** The user's two wallets have different
currencies: individuals-api takes the current rate from currency-rate-service,
the client never sends one. The target wallet gets `targetAmount` = amount × rate,
rounded half-up to cents; the fee is charged in the source currency. The rate and
`targetAmount` are frozen in the `offerToken`. A conversion below 1.00 USD is
refused with **400** `AMOUNT_TOO_SMALL`; no valid rate for the pair gives **422**
`RATE_NOT_FOUND`.

**Unavailable services.** A platform service that times out, answers 5xx or is
unreachable gives **503** `DEPENDENCY_UNAVAILABLE`. When at least half of its last
10 calls failed (5 calls at least), its circuit breaker answers 503 at once for
30 seconds, then lets one trial call through.

The internal contracts are `person-service/openapi/person-service.yaml`,
`transaction-service/openapi/transaction-service.yaml`,
`payment-service/openapi/payment-service.yaml` and
`currency-rate-service/openapi/currency-rate-service.yaml`, with Swagger UI on
ports 8082, 8084, 8090 and 8088.

### Payment gateway

The contract is `fake-payment-provider/openapi/fake-payment-provider.yaml`, Swagger UI at
http://localhost:8086/swagger-ui.html.

| Method | Path | Auth | Answers |
|---|---|---|---|
| `POST` | `/api/v1/merchants` | admin | **201** with `merchantId`, `secretKey` and `webhookSecret`, shown once |
| `POST` | `/api/v1/transactions`, `/api/v1/payouts` | merchant | **201** `PENDING`; **200** with the same operation for a repeated `externalId` |
| `GET` | `/api/v1/transactions`, `/api/v1/payouts` | merchant | **200** with the merchant's own operations, newest first; optional `start_date`, `end_date`, `page`, `size` |
| `GET` | `/api/v1/transactions/{id}`, `/api/v1/payouts/{id}` | merchant | **200**; another merchant's operation **404** |
| `POST` | `/webhook/transaction`, `/webhook/payout` | `X-Signature` | the outcome from the payment network: **200** |

Merchants log in with Basic Auth: `merchantId` and `secretKey`. The admin is configured by
`PROVIDER_ADMIN_USER` / `PROVIDER_ADMIN_PASSWORD`.

| Method | Limit | Outcome |
|---|---|---|
| `CARD` | 10000 | `SUCCESS` after 3 s |
| `BANK_TRANSFER` (every payout) | 100000 | `SUCCESS` after 15 s |

Over the limit: **400** `LIMIT_EXCEEDED`; a repeated `externalId` with other terms: **400**
`IDEMPOTENCY_CONFLICT`; an invalid request, a zero or negative amount: **400** `VALIDATION_ERROR`;
no or wrong credentials: **401**; a wrong role: **403**. Every outcome is sent to the operation's
`notificationUrl`, signed with HMAC-SHA256 of the body by the merchant's `webhookSecret`
(`X-Signature`, hex), and repeated until the merchant answers 2xx: at most 5 attempts, with pauses of
10, 20, 40 and 80 seconds between them. Incoming `/webhook/*` bodies are signed the same way with
`PROVIDER_NETWORK_SECRET`.

## Running it

**Requirements:** Docker with Compose, Make (Linux and macOS have it; on Windows
`winget install ezwinports.make`, run from Git Bash, PowerShell or the IDE),
Node.js for newman.

**1. Environment.** `.env` is never committed.

```bash
cp .env.example .env
```

| Variable | Value |
|---|---|
| `KEYCLOAK_CLIENT_SECRET` | the client secret from `individuals-api/src/main/resources/realm/realm-export.json` |
| `TRANSACTION_OFFER_SECRET` | any long random string, e.g. `openssl rand -base64 32`; transaction-service does not start without it |
| `OXR_APP_ID` | the App ID of a free Open Exchange Rates account (https://openexchangerates.org/signup/free); without it currency-rate-service gets no rates |
| `NEXUS_USERNAME`, `NEXUS_PASSWORD` | Nexus credentials for `make publish` |
| `PROVIDER_ADMIN_PASSWORD` | the password of the payment gateway's admin; the gateway does not start without it |
| `PROVIDER_ENCRYPTION_PASSWORD`, `PROVIDER_ENCRYPTION_SALT` | the key of the merchants' webhook secrets in the gateway database; the salt is hex, at least 16 characters; never change them on a filled database |
| `PROVIDER_NETWORK_SECRET` | the key of the signature on incoming `/webhook/*` of the gateway |
| `PROVIDER_MERCHANT_ID`, `PROVIDER_SECRET_KEY`, `PROVIDER_WEBHOOK_SECRET` | the platform's merchant at the gateway: the answer of `POST /api/v1/merchants` by the gateway admin on an empty gateway database (a local seed in `fake-payment-provider/src/main/resources/db/seed-local`, outside the repository, can create it again after every wipe); payment-service takes the id and the key, webhook-service the webhook secret |

Image versions and host ports are set in `.env` too.

**2. Start.**

```bash
make            # Nexus, then the images (built inside Docker), then the whole stack
make help       # every command
```

| Command | Does |
|---|---|
| `make up` / `make down` | start / stop the stack, volumes kept |
| `make up-stack` | start the stack without Nexus on the images already built |
| `make reset-db` | stop, wipe Keycloak, person-service, both transaction shards, currency-rate-service, the payment gateway, payment-service, webhook-service and Kafka, start without Nexus on the images already built |
| `make provider-db`, `make provider-reset-db` | start only the gateway database (SQL from the IDE on `localhost:5438`) / wipe only it |
| `make rebuild` | rebuild the images without cache, start |
| `make logs`, `make ps` | follow the application logs, list the containers |
| `make status` | each container: service, state (healthy or not), published ports |
| `make test` | unit tests of every service, nothing needs to run |
| `make it` | integration tests of every service; stops the stack first |
| `make verify-down` | stop the stack, run every test, publish the clients and events to Nexus, rebuild the images, start |
| `make person-test`, `make transaction-it`, … | the same per service: `events-`, `person-`, `individuals-`, `transaction-`, `currency-`, `provider-`, `payment-`, `webhook-` + `build`, `jar`, `test`, `it`, `clean` |

Integration tests need Docker running and the stack down.

**3. Build by hand.** Each service is a separate Gradle build with its own
wrapper. event-contracts publishes the shared events (`PaymentStatusUpdated`),
person-service publishes `person-service-client`, transaction-service publishes
`transaction-service-client`, currency-rate-service publishes
`currency-rate-service-client`, fake-payment-provider publishes
`fake-payment-provider-client`, payment-service publishes `payment-service-client`;
the services resolve them by coordinates from Nexus or the local Maven repository:

```bash
cd event-contracts     && ./gradlew publishToMavenLocal build && cd ..
cd person-service      && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd transaction-service && ./gradlew publishToMavenLocal build && cd ..
cd currency-rate-service && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd fake-payment-provider && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd payment-service     && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd individuals-api     && ./gradlew build && cd ..
cd webhook-service     && ./gradlew build && cd ..
```

`./gradlew test` runs the unit tests only.

**4. Start by hand.** The images download the clients from Nexus, so Nexus goes
first and must hold them (`make publish`):

```bash
docker compose up -d --wait nexus
docker compose up -d --build
```

| | URL |
|---|---|
| individuals-api, Swagger UI | http://localhost:8081, http://localhost:8081/swagger-ui.html |
| person-service, Swagger UI | http://localhost:8082, http://localhost:8082/swagger-ui.html |
| transaction-service, Swagger UI | http://localhost:8084, http://localhost:8084/swagger-ui.html |
| currency-rate-service, Swagger UI | http://localhost:8088, http://localhost:8088/swagger-ui.html |
| payment-service, Swagger UI | http://localhost:8090, http://localhost:8090/swagger-ui.html |
| fake-payment-provider, Swagger UI | http://localhost:8086, http://localhost:8086/swagger-ui.html |
| Keycloak | http://localhost:8080 |
| Grafana: a dashboard per service | http://localhost:3000 |
| Prometheus, alerts on `/alerts` | http://localhost:9090 |
| Kafka UI: topics, consumer groups, messages | http://localhost:8087 |

The full port map is in §4 of `CONTEXT.md`.

## Checking it

| Collection | Requests | Assertions | Covers |
|---|---|---|---|
| `postman/individuals-api.postman_collection.json` | 89 | 215 | a warm-up of every service first (the first call after a start is slow), two users through every endpoint, wallets and money through the gateway (a deposit over the card limit refused by it), transfers between currencies at the live rate from USD and from UAH (two rates, the 1.00 USD minimum through UAH → USD), every failure, Swagger, metrics; run it on a fresh stack (`make reset-db`) |
| `postman/person-service.postman_collection.json` | 31 | 124 | all six operations, every RFC 9457 failure, soft delete, compensation; a fresh email on each run |
| `postman/transaction-service.postman_collection.json` | 94 | 232 | wallets, a deposit completed and one refused over the card limit and cancelled, withdrawal, transfer, status, every search filter, every error; fresh users on each run |
| `postman/currency-rate-service.postman_collection.json` | 24 | 51 | live rates and how they relate (reverse pair, cross rate through USD), currencies, providers, every RFC 9457 failure, metrics, a direct call without the service token refused |
| `postman/payment-service.postman_collection.json` | 36 | 88 | the payment methods by country (the country's rule wins), a deposit and a withdrawal created for real transactions of transaction-service, a repeat with the same key, the key with another amount, the outcome through the gateway and webhook-service, a refused payment and the cancel of its transaction, every failure, a direct call without the service token refused |
| `postman/fake-payment-provider.postman_collection.json` | 43 | 96 | two fresh merchants on each run, deposits and payouts with every refusal (limit, negative amount, conflict, 401, 403), own and foreign operations, lists, the simulator's `SUCCESS`, the network's signed `FAILED`, metrics |
| `postman/webhook-service.postman_collection.json` | 16 | 44 | the platform's merchant registered at the gateway once (skipped when `webhookSecret` is set), every refused notification: another secret, no signature, a body changed after signing, signed 10 minutes ago, over 64 KB, an unknown provider, a closed path; signed notifications that are not understood, kept for support; the metrics of both |

A status poll repeats its request until the payment provider answers, so a run may count more.

Every collection takes the service token first (individuals-api for its warm-up): set its
`clientSecret` variable to `KEYCLOAK_CLIENT_SECRET`. The gateway collection needs no token:
set `adminPassword` to `PROVIDER_ADMIN_PASSWORD` and `networkSecret` to `PROVIDER_NETWORK_SECRET`.
The webhook-service collection takes `adminPassword` and `webhookSecret` (`PROVIDER_WEBHOOK_SECRET`);
with `webhookSecret` empty it registers the platform's merchant and prints the three `.env` lines:
webhook-service does not start without them.

```bash
npx newman run postman/transaction-service.postman_collection.json --env-var clientSecret=<KEYCLOAK_CLIENT_SECRET>
```

| Service | Tests | Unit | Integration |
|---|---|---|---|
| individuals-api | 220 | 145 | 75, real Keycloak and PostgreSQL |
| person-service | 65 | 38 | 27, real PostgreSQL |
| transaction-service | 260 | 133 | 127, two real PostgreSQL shards and Kafka |
| currency-rate-service | 57 | 27 | 30, real PostgreSQL, a stub of the rate provider |
| fake-payment-provider | 128 | 50 | 78, real PostgreSQL |
| payment-service | 65 | 38 | 27, real Kafka and PostgreSQL, the gateway faked over HTTP |
| webhook-service | 35 | 23 | 12, real Kafka and PostgreSQL |

individuals-api, person-service, currency-rate-service, fake-payment-provider, payment-service and webhook-service fail the build below 80% line coverage.

## Layout

```
payment-platform/
├── individuals-api/        the orchestrator, the only external entry point
├── person-service/         the individual aggregate; publishes person-service-client
├── transaction-service/    wallets and transactions; publishes transaction-service-client
├── currency-rate-service/  hourly exchange rates; publishes currency-rate-service-client
├── fake-payment-provider/  the payment gateway imitation; publishes fake-payment-provider-client
├── payment-service/        payment methods and payments at the gateway; publishes payment-service-client
├── webhook-service/        the gateway's webhooks → Kafka events
├── event-contracts/        the shared Avro events (PaymentStatusUpdated, TransactionStatusChanged)
├── infra/                  Prometheus, Tempo, Loki, Alloy, Grafana provisioning
├── docs/                   C4 diagrams (diagrams/), AI usage (ai/), the problems map (quests/)
├── postman/                Postman collections
├── docker-compose.yml
└── Makefile
```

Each service has `openapi/` (its contract) and `CONTEXT.md` (its design).
The C4 container, component and sequence diagrams (PlantUML) are in
`docs/diagrams/<service>/`; the flows that cross several services are in `docs/diagrams/`.

In `individuals-api`, `gateway` holds one client per external system
(`KeycloakClient`, `PersonClient`, `TransactionClient`, `PaymentClient`, `CurrencyRateServiceClient`) and is the only package
that talks to the outside; `service` (`UserService`, `TokenService`) holds the
business flow, including the transfer between currencies (wallet currencies → rates → transfer init).

## AI usage

Built with Claude Code in agent mode; every change needs the developer's confirmation.
What had to be fixed in the assistant's work, module by module, and the problems met
with their solutions: [docs/ai/usage.md](docs/ai/usage.md).
