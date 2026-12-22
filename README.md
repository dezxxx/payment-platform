# payment-platform

A payment platform built from independent Spring Boot services. **individuals-api**
is the only external entry point: registration, login, the current user, wallets,
deposit, withdrawal and transfer. Behind it, Keycloak holds the accounts,
person-service the individuals, transaction-service the wallets and transactions,
payment-service the payment methods and the payments at the payment gateway
(fake-payment-provider), webhook-service turns the gateway's signed notifications
into Kafka events that finish deposits and withdrawals, currency-rate-service
keeps hourly exchange rates for transfers between currencies, and
notification-service turns finished registrations, deposits and withdrawals into
the user's notifications and sends the welcome email.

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
| Email | Spring Mail over SMTP, Mailpit 1.35 as the local mail server |
| Messaging | Apache Kafka 4.3 (KRaft), Avro 1.12, Confluent Schema Registry 8.3, dead letter topics |
| Observability | Micrometer, Prometheus 3, Grafana 12, Loki 3 (JSON logs), Tempo 2 (OpenTelemetry traces), Grafana Alloy |
| Artifacts | Sonatype Nexus 3: generated clients and event schemas |
| Tests | JUnit 5, Mockito, Testcontainers (PostgreSQL, Keycloak, Kafka, Mailpit), Awaitility, JaCoCo, Postman + newman |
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
                                                       webhook-service :8087 ◀──────────────────────────┘
                                                       (own PostgreSQL; the event goes to
                                                        transaction-service and payment-service)

   person-service ────── Kafka: user.registered ────────────┐
                                                            ▼
                                                 notification-service :8089 ── SMTP ──▶ Mailpit :8025
                                                 (own PostgreSQL; its REST API         (the welcome email)
                                                  is called by individuals-api)
                                                            ▲
   transaction-service ─ Kafka: transaction.status.changed ─┘
```

| Service | Port | What it does | Storage |
|---|---|---|---|
| `individuals-api` | 8081 | Reactive orchestrator. Calls Keycloak, person-service, transaction-service, payment-service and currency-rate-service, owns no domain data; a circuit breaker on each platform service; cancels the transaction when its payment is refused, leaves it PENDING when the outcome is unknown, keeps the provider's id with it; every 30 seconds takes the PENDING transactions without an outcome and repeats their payment step | — |
| `person-service` | 8082 | The individual aggregate: individual, user, address. Soft delete, audit history, compensation of a failed registration; a confirmed registration is published to `user.registered` through an outbox | PostgreSQL, Envers history schema `person_history` |
| `transaction-service` | 8084 | Wallets and transactions: deposit, withdrawal, transfer, status, search, cancel. Gives the PENDING transactions to the recovery, keeps the provider's id of the operation, applies the payment outcome from Kafka idempotently, publishes each final status to `transaction.status.changed` through an outbox | PostgreSQL, two shards by `user_uid` |
| `payment-service` | 8090 | Payments: the payment methods by currency and country, a payment or payout at the gateway created once per transaction, its status finished by the outcome event; a payment without a final status is checked at the gateway until it has one; the only service that calls the gateway | PostgreSQL |
| `fake-payment-provider` | 8086 | The payment gateway imitation, an external system with its own API: merchants with Basic Auth, deposits and payouts accepted as `PENDING`, refused over the limit of the payment method, finished with `SUCCESS` after the method's delay or with `FAILED` from the payment network; the outcome goes to the merchant as a signed webhook, repeated until delivered | PostgreSQL |
| `webhook-service` | 8087 | Receives the gateway's signed webhooks (HMAC over timestamp and body), stores each one with its event in one database transaction and answers 200; publishes the events from its outbox to Kafka (`payment.status.updated`); a body it does not understand and an event it cannot decode are kept for support; calls nobody | PostgreSQL |
| `currency-rate-service` | 8088 | Exchange rates. Takes the rates from Open Exchange Rates once an hour (ShedLock: one instance at a time), computes every pair of the active currencies through USD, answers the rate of a pair valid now or at a given moment; called only by individuals-api | PostgreSQL |
| `notification-service` | 8089 | Notifications: one for each registration, finished deposit and finished withdrawal, taken from Kafka once per event; the list and "mark as read" for individuals-api; the welcome email from its own queue, repeated every minute for 24 hours while the mail server is down; calls no other service | PostgreSQL |

**Identifiers.** `user_uid` is issued by person-service and is the only user
identifier the business layer uses. `sub` is the Keycloak account of a token.

**Service access.** person-service, transaction-service, payment-service, currency-rate-service and notification-service accept only a Keycloak
token with the realm role `SERVICE`, held by the service account of
individuals-api: no token gives **401**, a user's token **403**. transaction-service
and notification-service take the user from the `X-User-Uid` header.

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
| `GET` | `/api/v1/notifications/{userUid}?page=&size=` | `Bearer` | **200** with the user's notifications, newest first; another user's `userUid` **404** |
| `PATCH` | `/api/v1/notifications/{id}/status` | `Bearer` | **200** with the notification, read (`{"status": "COMPLETED"}`); another user's notification **404** |

**Errors.** Every failure has one body (`ErrorResponse`) with an `error` code.
**401** carries `INVALID_CREDENTIALS` (wrong password), `AUTHENTICATION_REQUIRED`
(no usable token) or `REFRESH_TOKEN_INVALID` (spent refresh token).

**Registration.** individuals-api creates the individual in person-service, then
the account in Keycloak. When the Keycloak part fails, the account and the
individual are deleted and the caller gets the original error. Then it confirms the
registration in person-service and logs the user in.

**Notifications.** The confirmation puts `UserRegistered` into the outbox of
person-service; through Kafka it becomes the notification `Welcome!` and an email. A
deposit or a withdrawal that gets its final status becomes a notification without an
email; transfers between the user's own wallets give none. A new notification is
`NEW`, a read one `COMPLETED`.

| Event | Subject | Email |
|---|---|---|
| registration | `Welcome!` | yes |
| deposit `COMPLETED` / `FAILED` | `Wallet topped up` / `Deposit failed` | no |
| withdrawal `COMPLETED` / `FAILED` | `Withdrawal completed` / `Withdrawal failed` | no |

**Money operations.** `init` stores nothing and returns an `offerToken` signed with
`TRANSACTION_OFFER_SECRET`, valid 5 minutes. `confirm` takes only that token and
carries out exactly its terms; a repeated `confirm` with the same token returns
the same transaction. A transfer is finished at once. A deposit takes a payment
method that fits the currency, the user's country and the amount (**409**
`PAYMENT_METHOD_NOT_APPLICABLE` otherwise). After `confirm` individuals-api creates
the payment in payment-service by the transaction's id; when the payment
is refused, the transaction is cancelled (`FAILED`, the reserve returned) and
the client gets it with **200** and that status; a cancel that fails gives **503**
`PAYMENT_NOT_COMPENSATED`. A created payment stays `PENDING` until the gateway's
outcome comes back through webhook-service and Kafka; then it becomes `COMPLETED`
or `FAILED`, and a failed withdrawal returns the reserved money.

**Recovery.** The transaction stays `PENDING` when the outcome of its payment is
unknown: payment-service was down, the gateway did not answer, a cancel failed, a
notification was lost. One minute after `confirm`, then with pauses up to 10
minutes, individuals-api repeats the payment step with the same id: a payment never
created is created, a refused one cancels the transaction, a paid one completes it.
Meanwhile payment-service asks the gateway about each payment without a final
status. The client does nothing, the money moves once.

**When a part of the notifications is down.**

| Down | Meanwhile | After the start |
|---|---|---|
| Kafka | registrations and money go on, the events wait in the outboxes with `sent_at` empty | they are sent, nothing is lost or doubled |
| notification-service | registrations and money go on, the events wait in Kafka; the list answers **503** | it reads the events from its last offset |
| its database | the event is tried again every 30 seconds, 20 times, then goes to the dead letter topic | the alert `NotificationDeadLetters`: the event is published again from that topic |
| the mail server | the notification is in the list, the email waits in `email_outbox` | within 24 hours of the registration the email is sent within a minute after the start. Later the retries are over: `failed_at` is set, the alert `NotificationEmailFailed`, support puts the email back into the queue, [`notification-service/CONTEXT.md` §5](notification-service/CONTEXT.md#5-the-email-step-by-step). An email can come twice when notification-service stops between the mail server's answer and its own COMMIT |
| person-service at the confirmation | the call is made 3 times, then the registration goes on without it | the alert `RegistrationUnconfirmed` after 10 minutes, the recovery below |

**Recovery of an unconfirmed registration.** Alert `RegistrationUnconfirmed`: `registration_completed_at` is empty for over
10 minutes. In this order:

1. find the users. The last condition leaves out those who are registering right now, their role may not be there yet:

   ```sql
   SELECT id FROM person.individuals
   WHERE registration_completed_at IS NULL AND status <> 'ARCHIVED'
     AND created < now() AT TIME ZONE 'UTC' - interval '10 minutes';
   ```

2. find the Keycloak account by its attribute `user_uid`, look at its password and the realm role `USER`;
3. both are there: `POST /api/v1/individuals/confirm-registration/{id}`, the event and the email go out; a repeat changes nothing.
   **404** `INDIVIDUAL_NOT_FOUND`: the registration was rolled back in the meantime, no event and no email;
4. one is missing: delete the account first, then `DELETE /api/v1/individuals/compensate-registration/{id}`; the email
   address is free again. There is no account: only the second call. A confirmed registration is not deleted: **409**
   `REGISTRATION_ALREADY_CONFIRMED`.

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
`payment-service/openapi/payment-service.yaml`,
`currency-rate-service/openapi/currency-rate-service.yaml` and
`notification-service/openapi/notification-service.yaml`, with Swagger UI on
ports 8082, 8084, 8090, 8088 and 8089.

### Internal endpoints of transaction-service

Called only by individuals-api with its service token, to keep a transaction in step with its payment. The contract is
`transaction-service/openapi/transaction-service.yaml`.

| Method | Path | Called when | Answers |
|---|---|---|---|
| `POST` | `/api/v1/transactions/{transactionId}/provider-payment` | the payment is created: the gateway's id of it is kept in the transaction | **200**; another id is already kept: **409** `PROVIDER_PAYMENT_MISMATCH` |
| `POST` | `/api/v1/transactions/{transactionId}/cancel` | the payment is refused | **200** `FAILED`, a withdrawal gets its money back; already finished: **409** `TRANSACTION_NOT_CANCELLABLE` |
| `POST` | `/api/v1/transactions/pending/claim` | every 30 seconds: the recovery takes the `PENDING` transactions whose payment has to be checked | **200** with the list, empty when there are none |
| `POST` | `/api/v1/transactions/{transactionId}/complete` | the recovery finds the payment paid, its event did not arrive | **200** with the transaction; a finished one is not changed |

### Payment gateway

The contract is `fake-payment-provider/openapi/fake-payment-provider.yaml`, Swagger UI at
http://localhost:8086/swagger-ui.html.

| Method | Path | Auth | Answers |
|---|---|---|---|
| `POST` | `/api/v1/merchants` | admin | **201** with `merchantId`, `secretKey` and `webhookSecret`, shown once |
| `POST` | `/api/v1/transactions`, `/api/v1/payouts` | merchant | **201** `PENDING`; **200** with the same operation for a repeated `transactionUid` |
| `GET` | `/api/v1/transactions`, `/api/v1/payouts` | merchant | **200** with the merchant's own operations, newest first; optional `start_date`, `end_date`, `page`, `size` |
| `GET` | `/api/v1/transactions/{uid}`, `/api/v1/payouts/{uid}` | merchant | **200**; another merchant's operation **404** |
| `POST` | `/webhook/transaction`, `/webhook/payout` | `X-Signature` | the outcome from the payment network: **200** |

Merchants log in with Basic Auth: `merchantId` and `secretKey`. The admin is configured by
`PROVIDER_ADMIN_USER` / `PROVIDER_ADMIN_PASSWORD`.

| Method | Limit | Outcome |
|---|---|---|
| `CARD` | 10000 | `SUCCESS` after 3 s |
| `BANK_TRANSFER` (every payout) | 100000 | `SUCCESS` after 15 s |

Over the limit: **400** `LIMIT_EXCEEDED`; a repeated `transactionUid` with other terms: **400**
`IDEMPOTENCY_CONFLICT`; an invalid request, a zero or negative amount: **400** `VALIDATION_ERROR`;
no or wrong credentials: **401**; a wrong role: **403**. Every outcome is sent to the operation's
`notificationUrl` with two headers: `X-Webhook-Timestamp` (the send time, seconds since the epoch) and
`X-Webhook-Signature` (hex HMAC-SHA256 of `timestamp.body` with the merchant's `webhookSecret`). It is
repeated until the merchant answers 2xx: at most 5 attempts, with pauses of 10, 20, 40 and 80 seconds between
them; each attempt carries its own timestamp and signature, the body and its `eventId` stay the same.
Incoming `/webhook/*` bodies of the payment network carry one header, `X-Signature`: hex HMAC-SHA256 of the
body with `PROVIDER_NETWORK_SECRET`.

### Webhook receiver

The contract is `webhook-service/openapi/webhook-service.yaml`.

| Method | Path | Auth | Answers |
|---|---|---|---|
| `POST` | `/api/v1/webhooks/fake-payment-provider` | `X-Webhook-Timestamp`, `X-Webhook-Signature` | **200** with an empty body: stored, a repeat of a stored `eventId`, or signed but not understood (kept in `unknown_callbacks`) |

Refused: an unknown provider **404** `PROVIDER_NOT_FOUND`, a body over 64 KB **413** `PAYLOAD_TOO_LARGE`, a missing
or wrong signature **401** `SIGNATURE_INVALID`, a timestamp more than 5 minutes off **401** `TIMESTAMP_OUT_OF_RANGE`,
the database unavailable **503** `SERVICE_UNAVAILABLE`. The body is RFC 9457 `application/problem+json` with `code`
and `traceId`.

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
| `make reset-db` | stop, wipe Keycloak, person-service, both transaction shards, currency-rate-service, the payment gateway, payment-service, webhook-service, notification-service and Kafka, start without Nexus on the images already built |
| `make provider-db`, `make provider-reset-db` | start only the gateway database (SQL from the IDE on `localhost:5438`) / wipe only it |
| `make rebuild` | rebuild the images without cache, start |
| `make build-step-by-step` | rebuild the images without cache one by one |
| `make logs`, `make ps` | follow the application logs, list the containers |
| `make status` | each container: service, state (healthy or not), published ports |
| `make test` | unit tests of every service, nothing needs to run |
| `make it` | integration tests of every service; stops the stack first |
| `make verify-down` | stop the stack, run every test, publish the clients and events to Nexus, rebuild the images, start |
| `make person-test`, `make transaction-it`, … | the same per service: `events-`, `person-`, `individuals-`, `transaction-`, `currency-`, `provider-`, `payment-`, `webhook-`, `notification-` + `build`, `jar`, `test`, `it`, `clean` |

Integration tests need Docker running and the stack down.

**3. Build by hand.** Each service is a separate Gradle build with its own
wrapper. event-contracts publishes the shared events (`PaymentStatusUpdated`,
`TransactionStatusChanged`, `UserRegistered`),
person-service publishes `person-service-client`, transaction-service publishes
`transaction-service-client`, currency-rate-service publishes
`currency-rate-service-client`, fake-payment-provider publishes
`fake-payment-provider-client`, payment-service publishes `payment-service-client`, notification-service publishes
`notification-service-client`;
the services resolve them by coordinates from Nexus or the local Maven repository:

```bash
cd event-contracts     && ./gradlew publishToMavenLocal build && cd ..
cd person-service      && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd transaction-service && ./gradlew publishToMavenLocal build && cd ..
cd currency-rate-service && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd fake-payment-provider && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd payment-service     && ./gradlew publishClientPublicationToMavenLocal build && cd ..
cd notification-service && ./gradlew publishClientPublicationToMavenLocal build && cd ..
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
| notification-service, Swagger UI | http://localhost:8089, http://localhost:8089/swagger-ui.html |
| Mailpit: the emails the platform sent | http://localhost:8025 |
| Keycloak | http://localhost:8080 |
| Grafana: a dashboard per service | http://localhost:3000 |
| Prometheus, alerts on `/alerts` | http://localhost:9090 |
| Kafka UI: topics, consumer groups, messages | http://localhost:8091 |

The full port map is in §4 of `CONTEXT.md`.

## Checking it

| Collection | Requests | Assertions | Covers |
|---|---|---|---|
| `postman/individuals-api.postman_collection.json` | 103 | 254 | a warm-up of every service first (the first call after a start is slow), two users through every endpoint, wallets and money through the gateway (a deposit over the card limit refused by it), transfers between currencies at the live rate from USD and from UAH (two rates, the 1.00 USD minimum through UAH → USD), the notifications read and marked as read, every failure, Swagger, metrics; run it on a fresh stack (`make reset-db`) |
| `postman/person-service.postman_collection.json` | 36 | 135 | all seven operations, every RFC 9457 failure, soft delete, compensation, a confirmed registration that is not rolled back; a fresh email on each run |
| `postman/transaction-service.postman_collection.json` | 97 | 238 | wallets, a deposit completed and one refused over the card limit and cancelled, withdrawal, transfer, status, every search filter, every error; fresh users on each run |
| `postman/currency-rate-service.postman_collection.json` | 24 | 51 | live rates and how they relate (reverse pair, cross rate through USD), currencies, providers, every RFC 9457 failure, metrics, a direct call without the service token refused |
| `postman/payment-service.postman_collection.json` | 36 | 88 | the payment methods by country (the country's rule wins), a deposit and a withdrawal created for real transactions of transaction-service, a repeat with the same id, the id with another amount, the outcome through the gateway and webhook-service, a refused payment and the cancel of its transaction, every failure, a direct call without the service token refused |
| `postman/fake-payment-provider.postman_collection.json` | 43 | 96 | two fresh merchants on each run, deposits and payouts with every refusal (limit, negative amount, conflict, 401, 403), own and foreign operations, lists, the simulator's `SUCCESS`, the network's signed `FAILED`, metrics |
| `postman/webhook-service.postman_collection.json` | 16 | 44 | the platform's merchant registered at the gateway once (skipped when `webhookSecret` is set), every refused notification: another secret, no signature, a body changed after signing, signed 10 minutes ago, over 64 KB, an unknown provider, a closed path; signed notifications that are not understood, kept for support; the metrics of both |
| `postman/notification-service.postman_collection.json` | 25 | 61 | a registration that gives one notification and one email in Mailpit, a repeated confirm that gives no second one, mark as read and its repeat, every failure, a direct call without the service token refused, metrics |

**End to end through individuals-api.** Bash (Git Bash on Windows), from the repository root, the stack up. The helpers go
first; the scenarios run in the same shell in this order, so the balances below add up.

```bash
API=http://localhost:8081/api/v1
EMAIL="user-$(date +%s)@example.com"
PASSWORD='Str0ngPass!'

field() { node -pe "JSON.parse(require('fs').readFileSync(0,'utf8')).$1"; }
env_value() { grep "^$1=" .env | cut -d= -f2- | tr -d '\r'; }
hmac() { openssl dgst -sha256 -hmac "$1" | sed 's/^.*= *//'; }
db() { docker compose exec -T "$1-postgres" psql -U "$1" -d "$1" -tAc "$2" | tr -d '\r'; }

login() { TOKEN=$(curl -s "$API/auth/login" -H 'Content-Type: application/json' \
  -d '{"email":"'$EMAIL'","password":"'$PASSWORD'"}' | field accessToken); }
get() { curl -s "$API$1" -H "Authorization: Bearer $TOKEN"; }
post() { curl -s "$API$1" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "$2"; }

# deposit <amount> <CARD|BANK_TRANSFER>, withdrawal <amount>: init and confirm, the id goes to TRANSACTION_UID
confirm() { local answer; answer=$(post "/transactions/$1/confirm" '{"offerToken":"'$2'"}'); echo "$answer"
  TRANSACTION_UID=$(echo "$answer" | field transactionId); }
deposit() { login; local method
  method=$(get '/payment-methods?currency=USD' | field "find(m => m.code === '$2').uid")
  confirm deposit "$(post /transactions/deposit/init \
    '{"walletUid":"'$WALLET'","amount":'$1',"paymentMethodId":"'$method'"}' | field offerToken)"; }
withdrawal() { login
  confirm withdrawal "$(post /transactions/withdrawal/init '{"walletUid":"'$WALLET'","amount":'$1'}' | field offerToken)"; }

# the payment network refuses the operation (FAILED) before the gateway finishes it: refuse <transaction|payout>
refuse() { local body
  body='{"uid":"'$(db payment "SELECT external_id FROM payments WHERE transaction_uid = '$TRANSACTION_UID'")'","status":"FAILED","reason":"Refused by the network"}'
  curl -s -o /dev/null -w 'network: %{http_code}\n' "http://localhost:8086/webhook/$1" -H 'Content-Type: application/json' \
    -H "X-Signature: $(printf '%s' "$body" | hmac "$(env_value PROVIDER_NETWORK_SECRET)")" -d "$body"; }

balance() { login; echo "balance: $(get "/wallets/$WALLET" | field balance)"; }
result() { balance
  echo "transaction: $(get "/transactions/$TRANSACTION_UID/status" | field status)"
  echo "payment: $(db payment "SELECT status FROM payments WHERE transaction_uid = '$TRANSACTION_UID'")"
  echo "gateway delivered: $(db provider "SELECT delivered FROM webhooks WHERE direction = 'OUTBOUND' AND payload ->> 'transactionUid' = '$TRANSACTION_UID'")"
  echo "notifications stored: $(db webhook "SELECT count(*) FROM provider_callbacks WHERE transaction_uid = '$TRANSACTION_UID'")"; }

curl -s "$API/auth/registration" -H 'Content-Type: application/json' -d '{"email":"'$EMAIL'","password":"'$PASSWORD'",
  "confirmPassword":"'$PASSWORD'","firstName":"Ivan","lastName":"Petrov",
  "address":{"countryAlpha3":"UKR","city":"Kyiv","zipCode":"01001","addressLine":"1 Example St."},
  "individual":{"passportNumber":"123456789","phoneNumber":"+380441234567"}}' > /dev/null
login
WALLET=$(post /wallets '{"name":"Main USD","walletTypeUid":"00000000-0000-0000-0000-000000000840"}' | field uid)
```

The first calls after a start are slow and can answer 503: when `echo $WALLET` shows `undefined`, run the block again.

A signed notification is also sent without the gateway: `notify <eventId>`, the same `eventId` is the same notification.

```bash
notify() { local body timestamp
  body='{"eventId":"'$1'","type":"PAYMENT","uid":"'$(db payment "SELECT external_id FROM payments WHERE transaction_uid = '$TRANSACTION_UID'")'","transactionUid":"'$TRANSACTION_UID'","status":"SUCCESS","occurredAt":"'$(date -u +%Y-%m-%dT%H:%M:%SZ)'"}'
  timestamp=$(date +%s)
  curl -s -o /dev/null -w 'notification: %{http_code}\n' http://localhost:8087/api/v1/webhooks/fake-payment-provider \
    -H 'Content-Type: application/json' -H "X-Webhook-Timestamp: $timestamp" \
    -H "X-Webhook-Signature: $(printf '%s' "$timestamp.$body" | hmac "$(env_value PROVIDER_WEBHOOK_SECRET)")" \
    --data-binary "$body"; }
```

`CARD` is finished by the gateway after 3 seconds, `BANK_TRANSFER` and every withdrawal after 15, always with `SUCCESS`;
a refusal comes from the payment network (`refuse`). A withdrawal has a fee of 1%.

| # | Scenario | Commands | Expected |
|---|---|---|---|
| 1 | Deposit | `deposit 100 CARD; sleep 15; result` | confirm `PENDING`, then the transaction `COMPLETED`, balance 0 → 100, the payment `SUCCESS`, the gateway's notification delivered |
| 2 | Refused deposit | `deposit 50 BANK_TRANSFER; refuse transaction; sleep 10; result` | the transaction `FAILED`, balance still 100, the payment `FAILED` |
| 3 | Withdrawal | `withdrawal 10; balance; sleep 25; result` | 10.10 taken at once, balance 89.90; then the transaction `COMPLETED`, the payment `SUCCESS` |
| 4 | Refused withdrawal | `withdrawal 20; balance; refuse payout; sleep 10; result` | balance 69.70 at once; then the transaction `FAILED`, the amount with the fee returned: 89.90, the payment `FAILED` |
| 5 | webhook-service is down during the payment | `docker compose stop webhook-service; deposit 10 BANK_TRANSFER; sleep 30; result; docker compose start webhook-service; sleep 180; result` | meanwhile `PENDING`, balance 89.90, not delivered; after the start the gateway's next attempt (10, 20, 40, 80 s apart) brings the outcome: `COMPLETED`, balance 99.90, one notification stored |
| 6 | Kafka is down when the notification comes | `docker compose stop kafka; deposit 10 BANK_TRANSFER; sleep 30; result; docker compose start kafka; sleep 90; result` | meanwhile the gateway already has its **200** (delivered), the transaction `PENDING`, the event waits in `outbox_events` with `sent_at` empty; after the start `COMPLETED`, balance 109.90 |
| 7 | One signed notification is sent twice | `deposit 10 BANK_TRANSFER; docker compose stop fake-payment-provider; EVENT_ID=$(db payment "SELECT gen_random_uuid()"); notify $EVENT_ID; notify $EVENT_ID; sleep 10; result; docker compose start fake-payment-provider` | **200** both times, one row in `provider_callbacks`, balance changed once: 119.90, the transaction `COMPLETED` |
| 8 | payment-service is down at confirm | `docker compose stop payment-service; withdrawal 10; balance; docker compose start payment-service; sleep 240; result` | confirm answers **200** `PENDING`, 10.10 taken, no payment; after the start the recovery creates the payment without the client: `COMPLETED`, balance 109.80 |

The notifications and the email of the same user, after the scenarios above:

```bash
login; USER_UID=$(get /auth/me | field userUid)
get "/notifications/$USER_UID?page=0&size=20"; echo
curl -s "http://localhost:8025/api/v1/search?query=to:$EMAIL" | field "messages.map(m => m.Subject)"

NOTIFICATION_ID=$(get "/notifications/$USER_UID" | field "[0].id")
curl -s -X PATCH "$API/notifications/$NOTIFICATION_ID/status" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"status":"COMPLETED"}'
```

A notification for the registration and for each finished deposit and withdrawal, one email `Welcome!`; the last call
marks the newest notification as read.

The outbox of webhook-service:

```bash
docker compose exec webhook-postgres psql -U webhook -d webhook \
  -c "SELECT uid, event_key, created_at, sent_at, failed_at, failure_reason FROM outbox_events ORDER BY created_at DESC LIMIT 10"
```

A row with `failed_at` could not be decoded and was set aside, the events behind it go on. After the cause is fixed it is
sent again: `UPDATE outbox_events SET failed_at = NULL, failure_reason = NULL WHERE uid = '<uid>'`.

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
| individuals-api | 254 | 162 | 92, real Keycloak and PostgreSQL |
| person-service | 85 | 48 | 37, real Kafka and PostgreSQL |
| transaction-service | 270 | 133 | 137, two real PostgreSQL shards and Kafka |
| currency-rate-service | 57 | 27 | 30, real PostgreSQL, a stub of the rate provider |
| fake-payment-provider | 130 | 50 | 80, real PostgreSQL |
| payment-service | 75 | 42 | 33, real Kafka and PostgreSQL, the gateway faked over HTTP |
| webhook-service | 61 | 32 | 29, real Kafka and PostgreSQL |
| notification-service | 34 | 18 | 16, real Kafka, PostgreSQL and Mailpit |

Every service fails the build below 80% line coverage.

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
├── notification-service/   events → notifications and the welcome email; publishes notification-service-client
├── event-contracts/        the shared Avro events (PaymentStatusUpdated, TransactionStatusChanged, UserRegistered)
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
(`KeycloakClient`, `PersonClient`, `TransactionClient`, `PaymentClient`, `CurrencyRateServiceClient`, `NotificationClient`) and is the only package
that talks to the outside; `service` (`UserService`, `TokenService`,
`WalletService`, `PaymentMethodService`, `TransactionService`, `NotificationService`) holds the
business flow, including the transfer between currencies (wallet currencies → rates → transfer init).

## AI usage

Built with Claude Code in agent mode; every change needs the developer's confirmation.
What had to be fixed in the assistant's work, module by module, and the problems met
with their solutions: [docs/ai/usage.md](docs/ai/usage.md).

### Module 7, section 13 - the AI task: getting around the webhook signature

The task of module 7 (webhook-service): give the assistant the signature check and the controller and ask for ways to
make the service accept a notification the provider did not send, or sent long ago. The answers to its questions:

- **Ways named:** 13.
- **Worked before the fix:** one, number 13. `Content-Type` is not signed, and for a form Spring builds the body again
  from the parameters: the controller got an empty body instead of the signed one, answered 200, the notification was
  lost. No payment could be forged. The controller now reads the request's `InputStream`, the bytes the filter checked.
- **Required checks not named by the assistant:** a missing field, an unknown value, an unknown extra field, a body that
  is not JSON, the mapping of a notification to the event, a payout notification, a body over 64 KB, a failure between
  the COMMIT and Kafka. All of them have tests.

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

### Module 8 - notification-service and the registration event

- **Assistant:** Claude Code in agent mode.
- **Done with it:** the design and the diagrams, notification-service, the confirmation of a registration and the outbox
  in person-service, the notifications in individuals-api, tests, dashboards, alerts, Postman collections, documents.
- **Checked on the running stack:** the mail server, notification-service and Kafka stopped one at a time. Every
  registration went through, and after the start the user got one notification and one email.

What had to be fixed in its work:

| # | What was wrong | Fixed | Test |
|---|---|---|---|
| 1 | the event was sent when the individual was created: a registration rolled back later would still welcome the user | the event goes out only after the confirmation | person-service `RegistrationConfirmIT.keepsSilentBeforeConfirmation` |
| 2 | a confirmed registration could still be rolled back, its welcome email would go out anyway | the row is locked, the roll-back gets 409 | person-service `RegistrationConfirmIT.confirmedRegistrationIsNotRolledBack` |
| 3 | a login that fails right after the registration had no test | the registration stays confirmed, a later login sends nothing again | `KeycloakAccountRecoveryIT.keepsConfirmationWhenTheLoginFails` |
| 4 | the standard Kafka error logger printed the whole event with the email address | the log has no content of the event | - |
| 5 | `/me` gave out the Keycloak id and `emailVerified` and asked Keycloak on every call | the profile comes from person-service alone, both fields are gone | `UserServiceTest.answersWhoTheCallerIs`, `AuthControllerIT.meShowsTheProfileAsPersonServiceHoldsIt` |
| 6 | the build of transaction-service did not check the test coverage | it fails below 80% like every other service | `make transaction-check` |
| 7 | private methods were moved to utility classes without asking | they are back in the classes that use them | - |
| 8 | a confirmation that came while the registration was being rolled back answered 204 though the profile was gone: it read the row without a lock, then took the 0 updated rows for "confirmed already" | the confirmation locks the row at its first read, like the roll-back; the one that comes second gets 404 | person-service `RegistrationConfirmIT.confirmationDuringRollBackIsRefused` |
| 9 | the recovery query also returned users who were registering at that moment, support could delete their accounts | only registrations older than 10 minutes, the same limit as the alert | person-service `RegistrationConfirmIT.recoveryQueryLeavesOutRegistrationInProgress` |
| 10 | the documents promised every email after the mail server is back, the retries end after 24 hours | the limit and the way back into the queue are described | - |
