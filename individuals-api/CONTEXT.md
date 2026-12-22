# CONTEXT - individuals-api

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the platform and its money
flows (§1), the architectural rules (§3), ports (§4), build and run (§6, §7), values that must agree between files (§8).
This file holds only individuals-api.

The single entry to the platform: registration, login, wallets, transactions and payments for the user. It is the
orchestrator - the only service that calls the others, the only Keycloak client and the only holder of the service
token. It has no database and is the source of truth for nothing.

| Linked with | How | Details |
|---|---|---|
| Keycloak | accounts (Admin API), tokens, the users' JWT check | §1 "Keycloak realm", §2 |
| person-service | `person-service-client`: creates an individual, confirms or compensates its registration, the profile for `/me`, the user's country | [`person-service/CONTEXT.md`](../person-service/CONTEXT.md) §3; here §2, §3, §6 |
| transaction-service | `transaction-service-client`: wallets, transactions, the cancel, the provider's payment id | [`transaction-service/CONTEXT.md`](../transaction-service/CONTEXT.md) §1-§4; here §4-§6 |
| currency-rate-service | `currency-rate-service-client`: the rate of a pair | [`currency-rate-service/CONTEXT.md`](../currency-rate-service/CONTEXT.md) §4; here §5 |
| payment-service | `payment-service-client`: payment methods, the payment by `transactionUid` | [`payment-service/CONTEXT.md`](../payment-service/CONTEXT.md) §3, §5; here §6 |
| notification-service | `notification-service-client`: the user's notifications | [`notification-service/CONTEXT.md`](../notification-service/CONTEXT.md) §4; here §7 |
| webhook-service, fake-payment-provider, Kafka | no link: the outcome of a payment reaches the user through the transaction's status | root, §1 |

Diagrams: `docs/diagrams/individuals-api/`, the cross-service `docs/diagrams/sequence-registration.puml`,
`sequence-deposit.puml` and `sequence-withdrawal.puml`.

---

## 1. Architecture

### Reactive stack - Spring WebFlux

Netty, `Mono`/`Flux`, `WebClient`, `SecurityWebFilterChain`. The service computes almost nothing and waits for other
systems, and one event loop thread serves hundreds of waiting requests. Nothing may block it: no `.block()`, no JDBC, no
blocking HTTP client. The server contract and the platform clients are generated with `reactive = true`, so they are
`Mono`-typed and a blocking implementation does not compile.

The generated clients are `@HttpExchange` interfaces over `WebClientAdapter`. Rejected: `RestClient` - its adapter
cannot return a `Mono`, every call would need `Mono.fromCallable(...).subscribeOn(boundedElastic())`, and one forgotten
wrapper parks an event loop thread.

### Layers

Mandatory chain, one direction only:

```
rest -> service -> gateway -> external system
```

The first package is `rest`, not `controller`: this service speaks REST and
nothing else - no view layer, no server-rendered page, no message consumer - so
the package is named after the protocol it serves rather than after the Spring
stereotype inside it. `api` was not available, that name belongs to the
generated code.

| Layer | Holds | Never does |
|---|---|---|
| `rest` | accepts and returns DTOs, implements the generated interfaces (`AuthApi`, `WalletsApi`, `TransactionsApi`, `PaymentMethodsApi`) | business logic; direct calls to a gateway |
| `service` | orchestration: registration, login, wallets, transfers, the payment saga | HTTP, JSON, Keycloak payloads |
| `gateway` | every outbound call, one client per external system | domain decisions |
| `validation`, `error`, `config`, `metrics`, `logging`, `mapper`, `util` | validation rules, error mapping, wiring, meters, log fields, request mapping, helpers | anything belonging to another layer |

Each external system has exactly one client:

- `KeycloakClient` — everything Keycloak: the token endpoint (login, refresh,
  the service-account token, cached) and the Admin API (account, password,
  role, rollback, registration date). The same cached service-account token
  goes as `Authorization: Bearer` on every call to person-service,
  transaction-service, currency-rate-service and payment-service:
  `HttpClientsConfig.serviceToken`, an `ExchangeFilterFunction` on the four `WebClient`s, so no client and no
  service method has to remember it
- `PersonClient` - create and compensate an individual, the profile, the country
- `TransactionClient` — wallets and transactions (§4)
- `CurrencyRateServiceClient` — the rate of a currency pair (§5)
- `PaymentClient` - payment methods and the payment (§6)

The services behind the controllers: `UserService` (registration, `/me`; its last
registration step takes the tokens through `TokenService.issueTokens`), `TokenService`
(login, refresh), `WalletService`, `TransactionService` (transactions, rates, the
payment saga and its recovery, started by `scheduler/PaymentRecoveryScheduler`), `PaymentMethodService`.

Each client turns the other side's errors into our `ApiException` itself, in a
private `translate` method - there are no separate translator classes.
`util/GatewayErrors` is shared by all of them: "the other side did not answer at
all" becomes **503 (temporarily unavailable)**, and the body and `error` code of a
refusal are read there.

**Identifiers.** The business layer knows only the domain `user_uid`. The
Keycloak `sub` is stored as a technical link (`keycloak_user_id`) and never
becomes the platform's primary identifier. Nothing above the gateway layer is
allowed to address a user by it.

**Why clients rather than repositories.** individuals-api owns no data, so it
has no repository. The client takes that seat in the layer chain and is
injected into the service through the constructor. The rule that Service and
Controller never get invented interfaces of their own still holds.

Patterns in play: every client is an **Adapter** - it
translates the other side's types and errors into ours, so nothing above them
holds a foreign payload. `KeycloakClient` is also a **Facade** over Keycloak's
two APIs.

### Compensation policy

The order - the individual first, the Keycloak account second - guarantees no
Keycloak account is ever left without an individual. The inverse case is real:
if the Keycloak steps fail, the individual already exists in person-service.

When that happens the service:

- deletes the half-made Keycloak account if the password or the role failed
  (`UserService.removeHalfMadeAccount` through `KeycloakClient.deleteAccount`); if that
  delete fails, keeps the individual and answers `503 REGISTRATION_INCONSISTENT` with the
  `user_uid` in the log - the account with a password and no role must not stay silently;
- if the create itself got no clear answer (no answer, a lost connection, a 5xx,
  a 201 without an id in `Location`), looks the account up by its `user_uid`
  attribute and deletes it when found (`UserService.removeAccountIfCreated`);
  Keycloak has no idempotency key, and `user_uid`, unlike the email, never changes;
- if that lookup or delete fails, keeps the individual and answers
  `503 REGISTRATION_INCONSISTENT` with the `user_uid` in the log: the account may
  still hold the email, and support removes both halves by `user_uid`;
- removes the whole individual through
  `DELETE /api/v1/individuals/compensate-registration/{id}` (`UserService.compensate`),
  so the same email can register again;
- returns the original error to the client;
- if that delete fails too, answers `503 REGISTRATION_INCONSISTENT` and logs the
  `user_uid` for a manual clean-up - the partial failure is never hidden;
- if the client closes the connection during the Keycloak steps, rolls the same way
  back in the background (`UserService.rollBackCancelledRegistration`): the account
  found by `user_uid` and the individual are deleted, a failed roll-back is logged at
  ERROR with the `user_uid`.

Nothing here silently retries or pretends the registration succeeded. person-service refuses to delete a confirmed
registration (409), so a roll-back never removes a user who may already have the welcome email.

### Keycloak realm

`src/main/resources/realm/realm-export.json` defines:

- the realm `payment-platform`, access tokens live 5 minutes
- a confidential client for individuals-api
- a service account on that client for the Admin REST API
- a mapper putting `user_uid` into the token
- the realm role `USER` for every user account and `SERVICE` for the service
  account (root, rule 7 of §3)
- the service account's `realm-management` roles: `view-users`, `query-users`,
  `manage-users`, and `view-realm` - without it the role `USER` cannot be read and
  a registration answers 503
- `upConfig` declaring `user_uid` as a user profile attribute - see below

The client secret is a credential: it lives in `.env`, never in the export
committed to git.

JSON carries no comments, so the file is described block by block in
`README.md` next to it, together with the facts it repeats elsewhere in the project.

#### Why `upConfig` is not optional

Since Keycloak 24 the declarative user profile is always on, and unmanaged
attributes are **disabled** by default. An attribute that the profile does not
declare is dropped silently: `POST /admin/realms/{realm}/users` still answers
`201`, the account is created, and the attribute is simply not there. No error,
no warning. The protocol mapper then has nothing to map and the claim never
appears in the token.

So `user_uid` is declared in `upConfig`. Declaring `upConfig`
replaces the whole default profile, so `username`, `email`, `firstName` and
`lastName` have to be listed again with their original validations.

Editing the user profile needs `manage-realm`, which our service account
deliberately does **not** have — it is configuration, not runtime work, so it
belongs in `realm-export.json` and nowhere else.

#### What Keycloak answers

| Request | Answer |
|---|---|
| create user | `201`, an empty body, the id only in the `Location` header |
| password grant with a password set as `"temporary": true` | `400 invalid_grant`, `Account is not fully set up` |
| `realmRoles` in the create-user body | `201`, the roles silently ignored |
| create a second user with an existing email | `409`, `User exists with same email` |
| password grant with a wrong password | `400 invalid_grant`, `Invalid user credentials` |

Consequences for the gateway code:

- Keycloak answers a bad password with **400**, not 401. `KeycloakClient`
  translates it: our contract says 401, and the client must never see 400 here.
- `400 invalid_grant` covers both a wrong password and a not-fully-set-up
  account. The status code alone cannot tell them apart — only
  `error_description` can. Log the description, return 401.
- The role `USER` is granted by a call of its own (`KeycloakClient.assignPlatformRole`):
  read the role, then map it by its id. Rejected: a default role in the export -
  Keycloak builds its own `default-roles-<realm>` first and keeps that one.

---

## 2. Registration flow (the core scenario)

Ten steps, in this order. The order **is** the design, not an implementation
detail: person-service goes first because it issues the identity, and a refusal
from it leaves nothing to undo anywhere.

1. `individuals-api` accepts the registration request
2. validates format, required fields and password confirmation
3. `POST /api/v1/individuals` — person-service creates the individual with its
   user and address
4. it answers with the individual's id - the `user_uid` the whole platform will use
5. obtains a service-account token (`client_credentials`)
6. `POST /admin/realms/{realm}/users` — creates the account, **without a
   password**, carrying `user_uid` as a user attribute
7. `PUT /admin/realms/{realm}/users/{id}/reset-password` — sets the password
8. assigns the realm role `USER` (Keycloak gives no role on its own)
9. `POST /api/v1/individuals/confirm-registration/{id}` - person-service marks the registration complete and
   queues `UserRegistered`: the notification and the welcome email come from it
10. logs in via `/realms/{realm}/protocol/openid-connect/token` (`password`) and
   returns access token, refresh token, lifetime and `user_uid`

Step 6 body — note what is *not* in it:

```json
{
  "username": "user@dezxxx.com",
  "email": "user@dezxxx.com",
  "firstName": "Ivan",
  "lastName": "Ivanov",
  "enabled": true,
  "emailVerified": false,
  "attributes": { "user_uid": ["6f1d2a4e-8c3b-4a7f-9e2d-1b5c7a9f0e33"] }
}
```

The account is created with **201** and an empty body; the new id exists only in
the `Location` header, and parsing it out is `KeycloakClient`'s job.

Step 7 body:

```json
{ "type": "password", "value": "Str0ngP@ssw0rd", "temporary": false }
```

`temporary: false` is mandatory. A temporary password makes Keycloak attach the
`UPDATE_PASSWORD` required action, and step 10 then fails with
`400 invalid_grant: Account is not fully set up` — after everything else looked
successful.

**The password goes in a call of its own**, `reset-password`, with its own span and
its own error. Keycloak also accepts it inside step 6, in a `credentials[]` array,
which saves a round trip. The price of two calls is an account without a password
when the second one fails; the compensation below removes it.

### Where it can break, and what the client is told

| Where | Client sees | Created so far |
|---|---|---|
| `@Valid` | **400** `VALIDATION_ERROR`, one `details[]` line per bad field | nothing |
| person-service `409` | **409** `USER_ALREADY_EXISTS` | nothing |
| person-service `5xx` | **503** `DEPENDENCY_UNAVAILABLE` | nothing |
| person-service gives no answer within 30 s (`individuals.person-service.response-timeout`; the default 5 s is too short for its first request after a cold start) | **503** `DEPENDENCY_UNAVAILABLE` | the individual, if person-service finishes after we stopped waiting |
| person-service `400` | **500** `INTERNAL_ERROR` — their validation and ours disagree, which is our bug | nothing |
| *— `user_uid` issued; from here a failure is compensated —* | | |
| Keycloak create refused (`409`, other `4xx`) or the admin token not issued | the Keycloak error as is (**409** `USER_ALREADY_EXISTS`, **503** `DEPENDENCY_UNAVAILABLE`) | nothing — Keycloak stored nothing, the individual is removed |
| Keycloak create with no clear answer (no answer, lost connection, `5xx`, `201` without an id) | **503** `DEPENDENCY_UNAVAILABLE` (**500** `INTERNAL_ERROR` for the missing id) | nothing — the account found by `user_uid` and the individual are removed |
| the lookup by `user_uid` or the delete of the found account | **503** `REGISTRATION_INCONSISTENT` | the individual and maybe the account; `user_uid` in the log for a manual clean-up |
| Keycloak reset-password or role | the same | nothing — the account and the individual are removed |
| the delete of that half-made account | **503** `REGISTRATION_INCONSISTENT` | the individual and the account; `user_uid` in the log for a manual clean-up |
| the client closes the connection during the Keycloak steps | nothing — the connection is gone | nothing — the account found by `user_uid` and the individual are removed in the background |
| the client closes the connection while person-service creates the individual, or individuals-api stops mid-registration | nothing | the individual; no `user_uid` is known to us, support finds it by the email |
| the compensation itself | **503** `REGISTRATION_INCONSISTENT` | the individual; `user_uid` in the log for a manual clean-up |
| the confirmation, after all its repeats | **201**, the registration goes on | everything; ERROR with `user_uid`, then the alert `RegistrationUnconfirmed` of person-service if the request never arrived |
| login | **503** `DEPENDENCY_UNAVAILABLE` | everything, confirmed — **not** an inconsistency: the client logs in later, the welcome email goes out |

The last row is the subtle one. If only the login failed, the individual and the
account both exist and work; we merely failed to hand tokens over, and the caller
can log in normally. So the login is outside the compensation.

**The confirmation.** `PersonClient.confirmRegistration`: 3 s for an answer, 2 repeats with a pause of 1 s, only on
`DEPENDENCY_UNAVAILABLE` (`individuals.person-service.confirm-timeout`, `confirm-retries`, `confirm-retry-pause`). The call
is idempotent, so a lost answer is simply repeated. Its failure is logged and does not fail the registration: the user and
the account are complete, only the welcome email is late, and support repeats the call (person-service §4). A client that
leaves at this step does not stop it (`UserService.finishEvenIfClientLeaves`: `cache()` keeps the work running without its
subscriber). It stands before the login, so a failed login does not cost the user the email. Rejected: sending the event from
here - this service has no database, a crash between Keycloak and Kafka would lose it without a trace; rolling the
registration back because of an email.

**Compensation.** A failure at step 7 or 8 leaves an account that can never be
logged into while its email stays taken, so `UserService.removeHalfMadeAccount`
deletes it first; a failed delete is reported, never swallowed. Then, for any Keycloak failure, `UserService.compensate` calls
`DELETE /api/v1/individuals/compensate-registration/{id}`: person-service removes
the whole aggregate (a hard delete, unlike the soft `DELETE /api/v1/individuals/{id}`),
so a registration that never completed leaves no data and the email is free again.
The client gets the original error. Only if that delete fails too do the systems
disagree, and that is `REGISTRATION_INCONSISTENT` with the `user_uid` in the log.

**A lost answer to the create.** Keycloak may have written the account before the
answer was lost, and the id comes only in that answer. `KeycloakClient.createAccount`
throws `KeycloakAccountOutcomeUnknownException` for errors of the create request
itself; a failed admin token stays `DEPENDENCY_UNAVAILABLE`, because the create was
never sent, so a Keycloak outage still compensates cleanly instead of reaching support.
`UserService` then calls `KeycloakClient.findAccountIdByUserUid`
(`GET .../users?q=user_uid:{id}`, filtered by the attribute) and `deleteAccount`,
then the usual compensation. Repeating the create is no way to learn the outcome:
an existing account only answers 409. Rejected: looking up on every
`DEPENDENCY_UNAVAILABLE` — with Keycloak down, the lookup fails too and every
registration would end in support. Known limit: an account Keycloak writes after
our lookup (the create still running past the timeout) stays; support finds it by
`user_uid`.

**A client that leaves.** A closed connection cancels the chain; a cancel is not an
error, so no `onErrorResume` runs and the half-made registration would stay with the
email taken. `doOnCancel` around the Keycloak steps starts the roll-back on its own
subscription (`subscribe()`): nobody waits for its answer, its outcome is only logged.
It reuses the lookup by `user_uid`, since the cut-off step may have written the account
before its answer. A cancel during the final login rolls nothing back: the account is
complete and the user can log in. Rejected: finishing the registration in the
background regardless of the client - the user sees no answer either way, and a
registration nobody confirmed should leave no data.

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Ctl as AuthController
    participant Svc as UserService
    participant PGw as PersonClient
    participant AGw as KeycloakClient
    participant Ps as person-service
    participant Kc as Keycloak

    Client->>Ctl: POST /api/v1/auth/registration
    Ctl->>Svc: register
    Note over Svc: format and password confirmation
    Svc->>PGw: create the individual
    PGw->>Ps: POST /api/v1/individuals
    Ps-->>PGw: 201, individual id
    PGw-->>Svc: user_uid = individual id
    Svc->>AGw: create account
    AGw->>Kc: POST token client_credentials<br/>(cached until 10 s before expiry)
    Kc-->>AGw: access token
    AGw->>Kc: POST /admin/realms/REALM/users<br/>user_uid attribute, no password
    Kc-->>AGw: 201 Location header
    AGw-->>Svc: keycloak user id
    Svc->>AGw: set password
    AGw->>Kc: PUT /admin/realms/REALM/users/ID/reset-password
    Kc-->>AGw: 204
    Svc->>AGw: assign role USER
    AGw->>Kc: POST .../role-mappings/realm
    Kc-->>AGw: 204
    Svc->>PGw: confirm the registration
    PGw->>Ps: POST .../confirm-registration/ID<br/>3 s, up to 2 repeats
    Ps-->>PGw: 204, UserRegistered is in the outbox
    Svc->>AGw: log in (through TokenService.issueTokens)
    AGw->>Kc: POST token grant_type=password
    Kc-->>AGw: access, refresh, expiresIn
    AGw-->>Svc: tokens, user_uid read from the token
    Svc-->>Ctl: TokenResponse plus user_uid
    Ctl-->>Client: 201
```

---

## 3. External API

| Method | Path | Auth |
|---|---|---|
| POST | `/api/v1/auth/registration` | none |
| POST | `/api/v1/auth/login` | none |
| POST | `/api/v1/auth/refresh-token` | none |
| GET | `/api/v1/auth/me` | Bearer |
| POST, GET | `/api/v1/wallets`, GET `/api/v1/wallets/{walletUid}` | Bearer, §4 |
| POST | `/api/v1/transactions/{deposit,withdrawal,transfer}/{init,confirm}` | Bearer, §4-§6 |
| GET | `/api/v1/transactions`, `/api/v1/transactions/{transactionId}/status` | Bearer, §4 |
| GET | `/api/v1/payment-methods?currency=` | Bearer, §6 |
| GET, PATCH | `/api/v1/notifications/{userUid}`, `/api/v1/notifications/{id}/status` | Bearer, §7 |

The contract is `openapi/individuals-api.yaml`; Swagger UI shows this file itself,
copied into the jar, not a spec guessed from the code.

### What each auth endpoint does

**`POST /registration`** — creates the individual, then the Keycloak account,
then logs in on the caller's behalf so the client never has to send a second
request. Answers `201` with `TokenResponse`. A duplicate email is a `409`, and
it can be raised by either side: `person-service` may already hold that email,
and Keycloak answers `User exists with same email` with its own `409`. Both map
to the same `409` outward — the client does not care which store objected.

**`POST /login`** — no database of ours is touched. Email and password go
straight to Keycloak as `grant_type=password`; on success `200` with
`TokenResponse`. Bad credentials come back from Keycloak as `400 invalid_grant`
and are translated to `401`.

**`POST /refresh-token`** — a thin wrapper over `grant_type=refresh_token`.
Keycloak normally rotates the refresh token too, so both tokens in the response
are fresh. `200` on success; an expired or revoked token is `401`.

**`GET /auth/me`** — protected. Spring Security validates the JWT against the
realm's JWKS, then the service makes one call: the profile from person-service
by the token's `user_uid` (`PersonClient.findProfile` →
`GET /api/v1/individuals/{id}`). A bad or expired token is `401`.

Keycloak is not asked: it issues the tokens, the profile belongs to
person-service, so `/me` answers while Keycloak is down. The price: an account
deleted in Keycloak itself still gets `/me` until its access token expires
(300 s), the same as every other endpoint. Rejected: an Admin API call on every
`/me` - one more dependency for a check nothing else makes.

The roles in `CurrentUserResponse` are read from the token's `realm_access`, not
from the Admin API - they are already there and cost nothing. Keycloak's
own roles (`default-roles-*`, `offline_access`, `uma_authorization`) are filtered
out: they say what an account may do inside Keycloak, the client asks a business
question.

**`email`, `firstName`, `lastName` and `registeredAt` (the profile's `createdAt`)
come from person-service, the owner of the profile.** individuals-api still writes a copy of the names into Keycloak at
registration, and nothing keeps that copy in step: a PATCH in person-service
changes only the original, and every new token is built from the stale copy.
So nothing on the platform reads the names from the token. The token gives only
what is genuinely about the account: `user_uid` and `roles`. An individual person-service no longer finds - archived by the
soft delete - answers `404` on `/me`, even with a valid token.

Not in the answer: Keycloak's `sub`, an internal id no client needs, and
`emailVerified`: the platform does not verify addresses, the flag would always be
`false`. The account keeps Keycloak's default `emailVerified: false`, which is
true, and the login does not depend on it. Rejected: `true` at the registration -
nobody checked the address; a verification link before the login - the
registration answers with the tokens at once. The price: a mistyped address gets
the welcome email. The email is the login and cannot be changed; everything on
the platform is linked by `user_uid`, not by the email.

### The error body

`ErrorResponse`: `timestamp`, `path`, `status`, `error` (the stable code), `message`, `traceId`, `details` - always an
array, empty when there is nothing to report, so a client reads every error the same way. One line per bad field:
`"confirmPassword: must match password"`. Errors of the security filters have the same body: `ApiAuthenticationEntryPoint`
is set on `oauth2ResourceServer` too, otherwise a broken token gets Spring's empty 401.

Three codes share **401 (we do not know who you are)**, and the code tells them apart:

| `error` | When | What the client does |
|---|---|---|
| `AUTHENTICATION_REQUIRED` | no usable token: none, expired, a foreign signature, or an unknown path | gets a token |
| `INVALID_CREDENTIALS` | login: the password was compared and did not match. Never says which of the two was wrong, or anyone could probe registered emails | asks for the password again |
| `REFRESH_TOKEN_INVALID` | the refresh token is expired, used or revoked. Keycloak answers `invalid_grant` to this and to a wrong password alike, so `TokenService.refresh` decides, not `KeycloakClient` | shows the login form |

**An unknown path answers 401, not 404**, to a caller without a token: a 404 would map out the API for anyone who asks.

The users' tokens are checked with `issuer-uri`, unlike the inner services (root, rule 7 of §3, "The `iss` trap"): every
user token is issued through this service, which asks Keycloak at the same address it checks against.

---

## 4. Wallets and transactions

The client works with wallets and money only through individuals-api. It is
the single place where the token is checked, so it is also the single place
`user_uid` may come from. Diagrams: `docs/diagrams/individuals-api/container.puml`,
`component.puml`, `sequence-wallets-transactions.puml`.

### Decisions

| Topic | Decision | Why |
|---|---|---|
| Where `user_uid` comes from | only from the verified token (`KeycloakClaims.requireUserUid`); individuals-api sets it as `X-User-Uid` on every call | it is the same `user_uid` person-service issued at registration and Keycloak carries in the token; taken from the client, anyone could read another user's wallets |
| Trust boundary | transaction-service lets in only a caller with the service token and trusts `X-User-Uid` only from such a caller. | with the port published and no check, anyone could call transaction-service with any `X-User-Uid`; the decision and the rejected options are rule 7 in §3 of the root `CONTEXT.md` |
| Endpoints | transaction-service's operations for the user under the same paths; own wallets are `GET /api/v1/wallets` (→ `/api/v1/wallets/user/{user_uid}`), search takes no `userUid` (added from the token) | the client never names a user |
| Client | `TransactionClient` in `gateway/transaction`, an adapter over the generated `transaction-service-client` (`WalletsApi`, `TransactionsApi` beans on `transactionWebClient`), like `PersonClient`; it sets `X-User-Uid` and translates errors | one client per external system |
| Models | the endpoints take and return the client's classes (`com.dezxxx.transaction.client.model`, `com.dezxxx.payment.client.model`): the contract keeps the schemas for Swagger, `schemaMappings` in `build.gradle.kts` stops the generator from copying them; `@Valid` checks their annotations, `@DifferentWallets` included | the bodies are the same on both sides: copies would only be moved field by field; a new client version must be compared with the schemas in `individuals-api.yaml`. Our own classes where the client must not send or see a field: `TransferInitUserRequest` (no rate, §5), `DepositInitRequest` (no country, §6), `TransactionInitResponse` and `TransactionConfirmResponse` (no wallet currency); `TransactionMapper` fills them |
| Classes | `WalletController`, `TransactionController` → `WalletService`, `TransactionService` → `TransactionClient` | `rest -> service -> gateway`, as in §1 |
| Configuration | `individuals.transaction-service.base-url` from `TRANSACTION_SERVICE_URL` (`http://localhost:8084` locally, `http://transaction-service:8084` in Docker), `response-timeout` 5 s by default | only the address differs between environments; paths come from the contract |
| Error body | our `ErrorResponse`, not transaction-service's RFC 9457 problem details; the `error` code is kept | one error format on every individuals-api endpoint |
| Offer token | passed through as is: the `offerToken` of init goes to the client, the client sends it back in confirm, individuals-api forwards it. It holds no key and checks nothing in it | the token is transaction-service's promise to itself; only transaction-service can verify its signature |
| Retries | individuals-api never repeats a call | confirm is idempotent by the `offerToken`, the client repeats it |

### What the client is told

| Where | Client sees | transaction-service called |
|---|---|---|
| no token, expired or bad signature | **401** `AUTHENTICATION_REQUIRED` | no |
| `@Valid` | **400** `VALIDATION_ERROR` | no |
| the token has no `user_uid` (realm mapper broken) | **500** `INTERNAL_ERROR` | no |
| 2xx | the same status and body (the client's class) | yes |
| 400 `INSUFFICIENT_FUNDS`, `AMOUNT_TOO_SMALL`, `WALLET_NOT_ACTIVE`, `WALLET_TYPE_NOT_ACTIVE` | **400**, the same code — a business refusal the client must see | yes |
| 400 `CURRENCY_MISMATCH` | **500** `INTERNAL_ERROR`, their body only in the log — individuals-api sent wrong currency codes or rates, our bug (§5) | yes |
| 400 `OFFER_TOKEN_INVALID`, `OFFER_EXPIRED` | **400**, the same code — a forged, foreign or other-operation token, or one older than 5 minutes: the client calls init again | yes |
| 400 `VALIDATION_ERROR` (their rules caught what ours let through) | **400** `VALIDATION_ERROR` with their `details` | yes |
| 400 `MALFORMED_REQUEST` or an unknown code | **500** `INTERNAL_ERROR`, their body only in the log — we sent it, our bug | yes |
| 404 `WALLET_NOT_FOUND`, `WALLET_TYPE_NOT_FOUND`, `TRANSACTION_NOT_FOUND` | **404**, the same code; another user's wallet is 404 too | yes |
| 401 or 403 (our service token refused) | **500** `INTERNAL_ERROR`, their body only in the log - the realm role or the Keycloak address is misconfigured, our bug, not the client's; the same for person-service | yes |
| 5xx | **503** `DEPENDENCY_UNAVAILABLE` | yes |
| the circuit breaker is open | **503** `DEPENDENCY_UNAVAILABLE` at once (§5) | no |
| no connection or no answer within 5 s | **503** `DEPENDENCY_UNAVAILABLE` (`GatewayErrors.transportFailures`) | yes |

Unlike person-service, a 400 from transaction-service is passed through: there
it is usually the client's business mistake, not ours.

**Timeout on confirm.** The operation may already be committed when the answer
is lost. The client repeats confirm with the same `offerToken`;
transaction-service answers `200` with the transaction it already made and
never charges twice, even after the offer expired.

### Known limits

- No endpoint lists the wallet types: their uids come only from the seed `V003__seed_wallet_types.sql` of
  transaction-service.

---

## 5. Transfers between currencies and circuit breakers

A user moves money between two of their own wallets of different currencies.
individuals-api is the only caller of currency-rate-service: it takes the rate
and hands it to transaction-service, which computes and freezes the terms.
Diagrams: `docs/diagrams/currency-rate-service/sequence-transfer-between-currencies.puml`,
`docs/diagrams/transaction-service/sequence-transfer.puml`.

### Transfer init, step by step

1. `TransactionController.initTransfer` takes our own `TransferInitUserRequest`
   (`walletUid`, `targetWalletUid`, `amount`). A field the client adds, `rate`
   included, is dropped by the JSON reader.
2. `TransactionService.initTransfer` reads the user's wallets:
   `TransactionClient.getWalletsByUserUid` (HTTP `GET /api/v1/wallets/user/{user_uid}`).
3. A wallet not among them, or both wallets in one currency: no rate is asked,
   the request goes to transaction-service as the client sent it, and
   transaction-service gives the exact refusal (`WALLET_NOT_FOUND`) or the terms.
4. Different currencies: `CurrencyRateServiceClient.getRate(source, target)`
   (HTTP `GET /api/v1/rates?from=&to=`) and `rateToUsd`, the rate of the source
   currency to USD, for the minimum of 1.00 USD:
   - source is USD: `rateToUsd` = 1, one call;
   - otherwise a second call `getRate(source, USD)`, also when the target is USD
     (the same rate is asked twice: one rule, no special branch); both calls run
     in parallel (`Mono.zip`).
5. `TransactionClient.initTransfer` sends transaction-service's
   `TransferInitRequest` with `sourceCode`, `destinationCode`, `rate`,
   `rateToUsd`. transaction-service checks the codes against the wallets,
   computes `targetAmount` and puts the rate into the signed `offerToken`.
6. Confirm is unchanged: the token is passed through, the rate is not asked again.

### Decisions

| Topic | Decision | Why | Rejected |
|---|---|---|---|
| Who asks for the rate | individuals-api | the orchestrator drives every synchronous flow and is the only Keycloak client; inner services never call each other | transaction-service calling currency-rate-service: a second caller with its own token and a new failure path inside the money service |
| Request model | `TransferInitUserRequest` is generated from our contract (left out of `schemaMappings`); `TransactionService` builds transaction-service's `TransferInitRequest` from it; the different names let both be imported | the client must not be able to send a rate; with the shared class it could | the shared class with `rate` dropped by hand: the contract would show fields the client must not send; the same schema name on both sides: one of the two classes written with its full package |
| Two equal wallets | our `TransferInitUserRequest` carries `x-class-extra-annotation: @DifferentWallets` and `x-implements: TransferWallets`; the annotation and its validator come in `transaction-service-client` | without them the own class loses the check the shared class had, and two equal wallets would reach transaction-service (`WalletTransactionIT.sameWalletStopsHere` catches it) | a copy of the validator in individuals-api: the same rule in two places |
| Where the currencies come from | the user's wallet list, one call | the list holds `currencyCode` of both wallets; two `getWalletById` calls cost more and give the same | a currency in the request: the client could lie |
| Missing wallet, one currency | no rates, transaction-service decides | its checks and error codes stay in one place | refusing in individuals-api: a copy of transaction-service's rules |
| `CURRENCY_MISMATCH` | **500** `INTERNAL_ERROR`, body only in the log | the codes and rates are ours; a mismatch is an individuals-api bug, not the client's | passing it through as 400: tells the client to fix what they never sent |
| `AMOUNT_TOO_SMALL` | passed through as **400** | below 1.00 USD, or a target amount that rounds to 0.00, is the client's choice of amount | — |
| No valid rate | currency-rate-service 404 → **422** `RATE_NOT_FOUND` | the request is valid, the platform has no current rate for the pair | 404: the client named no missing resource; 503: the service works |

### What the client is told (currency-rate-service)

| currency-rate-service answer | Client sees |
|---|---|
| 200 | nothing yet, the flow goes on with the rate |
| 404 | **422** `RATE_NOT_FOUND`; transaction-service is not asked for terms |
| other 4xx | **500** `INTERNAL_ERROR`, their body only in the log — our request is wrong |
| 5xx, no connection, no answer in 5 s, or the breaker is open | **503** `DEPENDENCY_UNAVAILABLE` |

Configuration: `individuals.currency-rate-service.base-url` from
`CURRENCY_RATE_SERVICE_URL` (`http://localhost:8088` locally,
`http://currency-rate-service:8088` in Docker), `response-timeout` 5 s by
default. Client: `currency-rate-service-client` from Nexus (`gradle.properties`:
`currencyClient*`), bean `CurrencyRateApi` on `currencyRateWebClient` with the
service token.

### Circuit breakers

One Resilience4j breaker per platform service: `person-service`,
`transaction-service`, `currency-rate-service`, `payment-service`, `notification-service`. Each client wraps its call with
`.transformDeferred(CircuitBreakerOperator.of(breakers.circuitBreaker(name)))`
right after the timer and before the error translation, so the breaker sees the
raw `WebClientResponseException`.

| Setting (`resilience4j.circuitbreaker.configs.default`) | Value | Meaning |
|---|---|---|
| `sliding-window-size` | 10 | the last 10 calls are judged |
| `minimum-number-of-calls` | 5 | fewer calls never open it |
| `failure-rate-threshold` | 50 | 50 % failures open it |
| `wait-duration-in-open-state` | 30s | calls are refused at once for 30 s |
| `permitted-number-of-calls-in-half-open-state` | 1 | then one trial call closes it or opens it again |
| `record-failure-predicate` | `config.DependencyFailurePredicate` | a 4xx is a working service's answer and counts as a success; so is a 502 `PROVIDER_REJECTED` / 503 `PROVIDER_UNAVAILABLE` of payment-service: the provider refused, payment-service works |

An open breaker throws `CallNotPermittedException`; `GatewayErrors.transportFailures`
turns it into **503** `DEPENDENCY_UNAVAILABLE`, and the request never leaves.

| Decision | Why | Rejected |
|---|---|---|
| On the five platform services only | they are ours and fail as a whole; the breaker spares the user a 5 s wait per request while one is down | Keycloak: an open breaker on it would block every login and the service token itself; Kafka: individuals-api does not use it |
| No retries, except the confirmation of a registration (§2) | init and confirm are repeated by the client; a retry inside would double the wait. Nobody repeats the confirmation of a registration: the client already has its answer | Resilience4j `Retry` |
| The compensation call goes through the breaker too | person-service down means the compensation fails either way; the open breaker answers at once | a breaker-less path for one call: more code for the same outcome |

Observability: Micrometer publishes `resilience4j_circuitbreaker_state`
(`name`, `state`) and `resilience4j_circuitbreaker_not_permitted_calls_total`;
the Grafana panel "Circuit breakers" on the individuals-api dashboard; the alert
`DependencyCircuitBreakerOpen` (open for a minute, critical) in
`infra/prometheus/alerts.yml`.

---

## 6. Payments through payment-service

individuals-api is the orchestrator of the payment saga: transaction-service keeps the money, payment-service talks to
the provider, and only individuals-api calls both (`PaymentClient` in `gateway/payment`, the `payment-service` breaker,
`PAYMENT_SERVICE_URL`). Diagrams: `docs/diagrams/sequence-deposit.puml`, `docs/diagrams/sequence-withdrawal.puml`.

### Step by step

1. **Payment methods** - `GET /api/v1/payment-methods?currency=` (`PaymentMethodController` →
   `PaymentMethodService`): the country from person-service (`PersonClient.findCountry`, the address), the list from
   payment-service for the currency and that country. The client never sends a country.
2. **Deposit init** - the country from person-service; transaction-service seals `paymentMethodId` and the country into
   the `offerToken`; then `requireApplicableMethod` asks payment-service for the methods and checks that the chosen one
   takes the total with the fee (`isMethodAvailableFor`) → else **409** `PAYMENT_METHOD_NOT_APPLICABLE`. Nothing is
   stored at init, so a refusal here needs no compensation.
3. **Confirm** (deposit or withdrawal) - transaction-service writes `PENDING` and commits.
4. **`createPaymentOrCancel`** - a transaction that is not `PENDING` (a repeated confirm of a finished one) is returned
   as it is, payment-service is not called. Otherwise `CreatePaymentRequest` (`transactionUid` = the confirm's `transactionId`, `userUid`, the type, the
   amount to pay: a deposit `amount + fee`, a withdrawal `amount`, the currency, for a deposit the method and the
   country). `PaymentClient.createPayment` never fails: it returns `PaymentCreationResult` with one of three outcomes,
   decided by payment-service's answer:

   | payment-service answers | Outcome | The saga |
   |---|---|---|
   | 201 / 200 with the payment PENDING | `CREATED` | `keepProviderPayment`, **200** `PENDING` |
   | 200 with the payment SUCCESS (a repeat) | `CREATED` | `complete`: `POST /transactions/{id}/complete`, **200** `COMPLETED`; a failure is an ERROR and **200** `PENDING`, the recovery completes it |
   | 200 with the payment FAILED (a repeat), 409 `PAYMENT_METHOD_NOT_APPLICABLE`, 502 `PROVIDER_REJECTED`, 503 `PROVIDER_UNAVAILABLE` (the provider did not handle the request, the payment is FAILED) | `REFUSED` | `cancel` (step 5) |
   | everything else: 202 (the payment stays NEW, payment-service checks it later), 400, 401, 403 or 409 `TRANSACTION_UID_REUSED` (ERROR), any 5xx, no answer in 8 s, a connection not made, the breaker open | `OUTCOME_UNKNOWN` | WARN, nothing cancelled, **200** `PENDING` |

   Why a list of refusals and not "any 4xx": a 400, 401 or 403 is answered before payment-service looks for the payment; on
   a repeat the payment may exist, and a cancel would return the money of a payout that goes on.
   Why the unknown outcome is not cancelled: the payment may exist at the provider; a cancel would return the money of
   a withdrawal that is paid out after all. The event, the reconciliation of payment-service or the recovery (step 8)
   finishes it, a repeated confirm by the client carries the same id (no second payment).
   **`keepProviderPayment`** - `POST /transactions/{id}/provider-payment` with `externalId`, once, no retries:
   a failure is a WARN, `409 PROVIDER_PAYMENT_MISMATCH` an ERROR, and the client still gets **200** `PENDING`; the
   outcome event fills the empty column in transaction-service, so nothing is lost. `PROVIDER_PAYMENT_MISMATCH` is in
   `ErrorCode` only to recognise the answer, the client never gets it.
5. **The payment refused** - `cancel`: `POST /transactions/{id}/cancel` once, no retries. Cancelled → **200** with the
   transaction `FAILED` (reason `CANCELLED`), the counter `individuals_payment_compensation_total{result="done"}`.
   - The cancel answers **409** `TRANSACTION_NOT_CANCELLABLE` → the outcome event came first: the status is read and
     returned.
   - The cancel fails → **503** `PAYMENT_NOT_COMPENSATED`, ERROR with the transaction id, the counter
     `{result="failed"}`, the alert `PaymentCompensationFailed` (critical); the transaction stays `PENDING` and the
     recovery cancels it again.
6. **The client left mid-way** - a closed connection cancels the subscription, and no error handler runs on a cancel.
   The whole confirm of a deposit or a withdrawal therefore runs under `finishEvenIfClientLeaves` (`Mono.cache()`): the
   work keeps its own subscription and goes on to the end - the payment created and its provider id kept, or the
   transaction cancelled - and the request's context (trace, MDC) goes with it. The client learns the result by the
   status or by a repeated confirm. Rejected: `doOnCancel` that only starts a cancel - it cannot know whether the
   payment exists, so a refusal that comes after the client left would leave the money reserved.
7. **The outcome** comes later: the provider's notification through webhook-service, or the reconciliation of
   payment-service, then Kafka to transaction-service and payment-service; the client polls the status.
8. **The recovery** - `PaymentRecoveryScheduler`, every `individuals.payment-recovery.interval` (30 s):
   `claimPendingTransactions` gives the `PENDING` deposits and withdrawals without an outcome (a minute after the confirm,
   then with growing pauses, transaction-service §3), and `createPaymentOrCancel` runs for each with the same data, 4
   at once. Each result is handled as in the confirm: never created → created now, refused → cancelled, SUCCESS →
   completed, unknown → left for the next time. An error of one transaction is a WARN and does not stop the others.
   The run returns a `Mono`, and with `fixedDelay` Spring starts the next one only after it ends. Two instances are
   safe: the claim is a lease in the database. Diagram: `docs/diagrams/sequence-payment-recovery.puml`.
   Rejected: ShedLock or a queue in this service - it has no database, and the lease already lives with the rows.

Why a saga in the orchestrator and not a call from transaction-service to payment-service: inner services never call
each other (only the orchestrator holds a token), and payment-service must not know transactions. Rejected: retrying
the cancel in a loop - the request would hang; the recovery repeats the whole step.

### What the client is told

| Case | Answer |
|---|---|
| the method does not fit the total, the currency or the country | **409** `PAYMENT_METHOD_NOT_APPLICABLE` at init |
| the payment created | **200** `PENDING` |
| the payment already paid (a repeated confirm) | **200** `COMPLETED` |
| the outcome of the payment unknown | **200** `PENDING` |
| the payment refused, the cancel done | **200** `FAILED` |
| the payment refused, the cancel failed | **503** `PAYMENT_NOT_COMPENSATED` |
| payment-service down at init or for the methods | **503** `DEPENDENCY_UNAVAILABLE` |

---

## 7. Notifications

The notifications belong to notification-service; here the owner is checked and the request is passed on.

| Endpoint | What this service does |
|---|---|
| `GET /api/v1/notifications/{userUid}?page&size` | `userUid` must be the `user_uid` of the token, otherwise **404 (not found or not yours)** `NOT_FOUND` without a call; then the list, newest first, `size` 1-100 |
| `PATCH /api/v1/notifications/{id}/status` `{"status": "COMPLETED"}` | sends the `user_uid` of the token in `X-User-Uid`; notification-service finds the row by both |

| Answer of notification-service | The client gets |
|---|---|
| 404 | **404 (not found or not yours)** `NOTIFICATION_NOT_FOUND`: an unknown id and a foreign one look the same |
| 400, 401, 403 | **500** `INTERNAL_ERROR`: this service has checked the request already, so it is our bug or our token |
| 5xx, a timeout, an open breaker | **503** `DEPENDENCY_UNAVAILABLE`; registration and money do not depend on it |

Rejected: 403 for a foreign `userUid` - it would tell that such a user exists.

---

## 8. Observability

The shared part is in the root, §3 "Observability". Dashboard `infra/grafana/dashboards/individuals-api.json`.

| Meter | Type | Meaning |
|---|---|---|
| `auth.registration` | counter | registration attempts |
| `auth.registration.success` | counter | successful registrations |
| `auth.registration.failure` | counter | failed registrations |
| `auth.login` | counter | logins |
| `auth.login.failure` | counter | failed logins |
| `auth.refresh` | counter | token refreshes |
| `external.keycloak.requests` | timer | Keycloak call duration |
| `external.person_service.requests` | timer | person-service call duration |
| `external.transaction_service.requests` | timer | transaction-service call duration |
| `external.currency_rate_service.requests` | timer | currency-rate-service call duration |
| `external.payment_service.requests` | timer | payment-service call duration |
| `external.notification_service.requests` | timer | notification-service call duration |
| `individuals.payment.compensation{result}` | counter | the cancel of a transaction whose payment was refused: `done`, or `failed` (alert `PaymentCompensationFailed`) |
| `resilience4j.circuitbreaker.*` | gauges, counters | breaker state and refused calls per platform service (§5) |

**Every step of the auth scenarios is a named span**, so a trace reads as the scenario and not as bare `http post`:
`registration` → `registration.createPerson`, `.createAccount`, `.resetPassword`, `.assignRole`, `.confirmRegistration`, `.login` (on a failure
`.rollbackAccount`, `.removeAccountIfCreated`, `.compensateRegistration`); `login` → `login.getToken`,
`login.readUserUid`; the same for `refresh`; `me` → `me.findProfile`. Named in the services: only a
service knows which scenario a call belongs to. Done with `util/Spans`:
`mono.name(step).tap(Micrometer.observation(registry))`. Rejected: `@Observed` - a method returning a `Mono` returns before
the work starts, the span would close at once; `@WithSpan` - it needs the OpenTelemetry instrumentation starter, a
second tracing system next to Boot's.

**Log fields.** Every record of a request carries `http.method`, `http.path`, `http.status`, `error.code` and `user_uid`
next to the trace ids. The MDC (Mapped Diagnostic Context, the per-thread fields of a log record) is thread-local and a
reactive chain changes threads, so `RequestLog` travels in the Reactor Context and is copied into the MDC on every
signal. That works only with `spring.reactor.context-propagation: auto` - on the default the records come out without a
trace id.

---

## 9. Build and tests

- Versions come from `gradle/libs.versions.toml`, the clients from Nexus by the coordinates in `gradle.properties`; the
  image is built from the repository root (root, §2 and §6).
- Two Gradle tasks filter by package: `test` runs `com.dezxxx.individuals.unit.*`, `integrationTest` runs
  `com.dezxxx.individuals.integration.*`. A test class anywhere else runs in neither and fails silently.
- JaCoCo: at least 80 % of lines in `com.dezxxx.individuals.service`, from both suites (the gateways are exercised only by
  the integration tests), generated code excluded. Not one number for the whole service: an average would hide a bare
  `UserService` behind a well covered `config`.
- The other services are Reactor Netty stubs over real HTTP (`integration/support`), Keycloak is a real container with
  the production realm export. `IntegrationTest` resets every breaker before each test: the Spring context is shared, and
  a stubbed failure must not leave a breaker open for the next test.

| Integration class | Interaction |
|---|---|
| `AuthControllerIT` | registration, login and `/me` against a real Keycloak: the account, its `user_uid`, the service token sent to person-service |
| `KeycloakAccountRecoveryIT` | §2 "Where it can break": a lost answer, a half-made account, a failed roll-back, a client that leaves, a login that fails after the confirmation |
| `RegistrationConfirmIT` | §2 "The confirmation": one confirmation and the tokens, person-service that does not confirm (3 calls, the registration stays), no confirmation of a refused registration |
| `NotificationIT` | §7: the token's user, a foreign list without a call, a foreign notification, 400, 401, 503 |
| `ErrorContractIT` | the error body, the three 401 codes, an unknown path, 405 |
| `ObservabilityIT` | the meters, the pushed traces and their step names, the log fields |
| `PersonSchemaMigrationIT` | the migrations of person-service run on an empty PostgreSQL, twice |
| `WalletTransactionIT` | wallets and transactions: the token's user, the service token, every error of §4 |
| `CurrencyRateIT` | §5: which rates are asked, a client's `rate` ignored, 422, 503, the breaker opens |
| `PaymentMethodIT` | the country from person-service, an empty list, 401 and 400 without a call to payment-service |
| `PaymentRecoveryIT` | §6 step 8: a payment never created, a late refusal, a failed cancel repeated, a paid payment, an unknown outcome |
| `PaymentSagaIT` | §6: every outcome of a payment, one cancel, the provider's id kept once, a cancel that fails, a client that leaves |

Unit: one class per client (every answer mapped to its error or outcome, the breaker with the production settings), the
services, `DependencyFailurePredicate`, the properties, the claims, `PasswordsMatchValidator` through a real
`Validator`, so a rule that no longer reaches the generated class is noticed.

Postman: `postman/individuals-api.postman_collection.json` - two users through every scenario, transfers at the live
rate, deposits by card, a deposit refused by the method's limit, every failure.
