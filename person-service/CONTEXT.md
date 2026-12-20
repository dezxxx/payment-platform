# CONTEXT - person-service

**Read the root [`CONTEXT.md`](../CONTEXT.md) first.** It holds what every service shares: the architectural rules (§3),
ports (§4), build and run (§6, §7), values that must agree between files (§8). This file holds only person-service.

| Linked with | How | Details |
|---|---|---|
| individuals-api | the only caller: registration, its confirmation and its compensation, `/me`, the user's country for payments; service token with the role `SERVICE` | [`individuals-api/CONTEXT.md`](../individuals-api/CONTEXT.md) §2, §3, §6 |
| notification-service | no call: it reads `UserRegistered` from the topic `user.registered`, which this service creates and writes | §4; [`notification-service/CONTEXT.md`](../notification-service/CONTEXT.md) §3 |
| Keycloak | only its public keys (JWKS, JSON Web Key Set), to check the service token; it knows nothing about Keycloak users | root, rule 7 of §3 |
| the other services | no link: they know a user only by `user_uid`, which is this service's `individuals.id` | root, rule 8 of §3 |

Diagrams: `docs/diagrams/person-service/` (container, component, sequences).

---

## 1. What it is

The source of truth about an individual: passport and phone, the user account (email, name) and the address. It issues
the platform's user id: `individuals.id` (UUID) is what the whole platform calls `user_uid`.

The platform description in §1 of the root `CONTEXT.md` calls it **Users Service**: one service, two names. The folder,
the contract, the client artifact, the database schema and the properties all use `person-service` / `person`.

| Item | Value |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring MVC (blocking), Spring Data JPA, Hibernate Envers, Spring Kafka, Avro, Flyway, PostgreSQL 18, Gradle per module |
| Port | 8082; from the IDE next to a running stack 8092 (`SERVER_PORT=8092 ./gradlew bootRun`) |
| Database | `person-postgres`, 5434 on the host; schemas `person` and `person_history` |
| Package | `com.dezxxx.person`: `config`, `entity`, `exception`, `kafka`, `logging`, `mapper`, `metrics`, `repository`, `rest`, `service`, `util` |
| Contract | `openapi/person-service.yaml`: the server interface `IndividualsApi` (`interfaceOnly`) and the reactive client `person-service-client` (its own task, source set and jar), published to Nexus by `make person-publish` |

---

## 2. Data

**The individual is the root of the aggregate.** A user is the account that an individual - and later a legal entity -
holds, never the other way round. `IndividualEntity` owns `user` (`individuals.user_id`), `UserEntity` owns `address`
(`users.address_id`), both `@OneToOne` with cascade ALL, so the aggregate is saved and deleted through the individual;
`UserEntity` knows nothing of the individual. All associations are LAZY. Rejected: the user as the root with the
individual inside - a legal entity could not hold an account without a passport next to it.

| Table | Holds | Rules |
|---|---|---|
| `individuals` | `user_id`, `passport_number`, `phone_number`, `status`, `verified_at`, `archived_at`, `registration_completed_at` | `registration_completed_at` NULL: the registration is not confirmed yet, partial index on those rows; `user_id` unique; `status` `NEW`, `VERIFIED`, `ARCHIVED` (CHECK, enum `IndividualStatus`, enum in the contract): create sets `NEW`, the soft delete `ARCHIVED`, `VERIFIED` is the base for verification |
| `users` | `email`, `first_name`, `last_name`, `filled`, `address_id` | email unique regardless of case: `uk_users_email_lower` on `lower(email)`; `address_id` unique - two users at one address have a row each, so moving one never moves the other |
| `addresses` | `country_id`, `city`, `address`, `state`, `zip_code`, `archived` | index on `country_id` |
| `outbox_events` | `uid` (= the `eventId` of the event), `user_uid`, `event_type`, `payload` (JSONB), `traceparent`, `created_at`, `sent_at`, `failed_at` + `failure_reason` | one row per event to send; partial indexes on the rows to send and on the rows set aside |
| `countries` | ISO 3166-1: `name` (64: seven ISO names are longer than 32), `alpha2`, `alpha3` | filled by a migration, never changed by the API |

| Decision | Why | Rejected |
|---|---|---|
| Every link and the passport, phone, address and country are NOT NULL | the aggregate is born whole in one transaction; PATCH only changes what exists | nullable columns: half an individual, and a null check in every reader |
| No secrets of other systems in `users` | a breach of this database gives no access to Keycloak | - |
| An index only where a query or a foreign key needs one | a UNIQUE constraint already is an index, a second one only slows the writes | separate indexes on `user_id` and `address_id` |
| Entities hold `Instant`; `TIMESTAMP` columns hold UTC (`hibernate.jdbc.time_zone`, `preferred_instant_jdbc_type`) | a point in time, the same wherever the server runs; the JSON carries a `Z` | `LocalDateTime`: `@CreationTimestamp` fills it with the server's local clock |
| `spring.flyway.default-schema: person` | the database user is also called `person`, so `search_path` (`"$user"`) means `public` before V001 and `person` after it: the history table would move and the second start fail | leaving it to `search_path` |

Migrations: V001 schema → V002 tables → V003 constraints and indexes → V004 countries → V005 audit tables → V006 the
confirmation and the outbox (the individuals that exist already count as confirmed: they get no late welcome email).

**Audit.** Hibernate Envers writes the history into `person_history` (`individuals_history`, `users_history`,
`addresses_history`, `revinfo` with our own `RevisionInfoEntity`); Spring Data Envers reads it (`RevisionRepository`).
`@Audited(withModifiedFlag = true)` on all three entities: a `*_mod` flag per column tells what a revision changed - the
address too, PATCH changes it most. `store_data_at_delete`: the last revision of a deleted row keeps its data. Countries
are not audited. `version` is not copied: Envers skips the optimistic lock field.

---

## 3. API

`/api/v1/individuals`, implemented by `IndividualRestControllerV1`. The body has the individual on top
(`passportNumber`, `phoneNumber`, `status`), its `user` inside, the `address` inside the user. Schemas:
`CreateIndividualRequest`, `UpdateIndividualRequest`, `IndividualResponse`, `ProblemResponse`.

| Method | Path | Answer | Does |
|---|---|---|---|
| POST | `/` | 201 | creates the whole aggregate, status `NEW` |
| GET | `/{id}` | 200 | an active individual |
| GET | `/by-email?email=` | 200 | the same, the email in any letter case |
| PATCH | `/{id}` | 200 | changes only the fields sent, in one transaction and one audit revision; a null field means "leave as is" |
| DELETE | `/{id}` | 204 | soft delete: `ARCHIVED` and `archived_at`, every row stays |
| POST | `/confirm-registration/{id}` | 204 | the registration is complete in Keycloak too: §4; a repeat changes nothing |
| DELETE | `/compensate-registration/{id}` | 204 | hard delete of the whole aggregate, for individuals-api only; a confirmed registration → 409, nothing is deleted |

| Decision | Why | Rejected |
|---|---|---|
| Two deletes | `DELETE /{id}` is a client's delete, data is kept. The compensation undoes a registration that never completed: such data must not stay, and the email must be free again | one DELETE for both: either the client's delete destroys data or a failed registration blocks the email |
| An archived individual keeps its email taken | registering it again answers 409; freeing it is a deliberate support action | freeing it by the API |
| Reads, PATCH and DELETE find active individuals only | an archived one answers 404 everywhere | - |
| Required at create: passport, phone, user, address, `countryAlpha3` | see "born whole" in §2. The country is looked up by alpha3, then alpha2; an unknown code → 400 | - |
| The email is not changed by PATCH | it is the login in Keycloak; changing only one of the two would break the login | - |

### Errors

The shared body (root, rule 10 of §3), from one `GlobalExceptionHandler` that extends `ResponseEntityExceptionHandler`,
so Spring's own failures (bad JSON, 405, 415, `@Valid`) have the same body and keep their headers (`Allow` on 405). One
`PersonException` carries an `ErrorCode` (status and message).

| Status | `error` | When |
|---|---|---|
| 400 (the request is wrong) | `VALIDATION_ERROR`, `MALFORMED_REQUEST`, `COUNTRY_NOT_FOUND` | a missing or empty field, named in `details`; unreadable JSON; an unknown country. Nothing is stored |
| 401 (we do not know who you are) | `AUTHENTICATION_REQUIRED` | no token or a foreign signature |
| 403 (we know you, but you may not) | `ACCESS_DENIED` | a token without the role `SERVICE` |
| 404 (not found) | `INDIVIDUAL_NOT_FOUND`, `NOT_FOUND` | an unknown id, an archived individual; an unknown path |
| 405, 415 | `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE` | - |
| 409 (conflict) | `EMAIL_ALREADY_EXISTS` | the email is taken, in any letter case; a second create racing past the check is stopped by `uk_users_email_lower` and answers the same |
| 409 (conflict) | `CONCURRENT_MODIFICATION` | two PATCHes of one individual at once: the optimistic lock lets one through |
| 409 (conflict) | `REGISTRATION_ALREADY_CONFIRMED` | the compensation of a confirmed registration |
| 500 | `INTERNAL_ERROR` | anything unexpected |

---

## 4. The confirmation of a registration and its event

A row in `individuals` does not prove a registration: the Keycloak account comes after it and may fail. individuals-api
calls `POST /confirm-registration/{id}` once the account has its password and role.

1. One DB transaction. `SELECT … FOR UPDATE` of the active individual (`findActiveByIdLocked`); none → 404. Then
   `UPDATE individuals SET registration_completed_at = now WHERE id AND it is NULL`.
   - 1 row: `INSERT outbox_events` with `UserRegistered` {`eventId`, `userUid`, `email`, `occurredAt`}, the trace of the
     request in `traceparent`.
   - 0 rows: confirmed by an earlier call, nothing is written. A lost answer and two calls at once give one event.
   404: the individual is unknown, archived or just rolled back.
2. `OutboxEventPublisher`, every second, in one DB transaction: up to 100 unsent rows under `FOR UPDATE SKIP LOCKED`, the
   key is `userUid`, `acks: all`, an idempotent producer, up to 10 s for the ack, then `sent_at`.

| Failure | What happens |
|---|---|
| Kafka is down | `sent_at` stays NULL, the batch stops, the next run sends the same `eventId`; alert `PersonOutboxNotDrained` after 2 minutes |
| a crash after the ack and before the COMMIT | the event is sent again with the same `eventId`, notification-service drops the repeat |
| the payload cannot be read | `failed_at`, `failure_reason`, ERROR, the next events go on; alert `PersonOutboxEventFailed`. Support fixes the cause and clears both columns |
| the confirmation never arrived | `registration_completed_at` stays NULL; after 10 minutes the alert `RegistrationUnconfirmed`. Support takes only individuals older than those 10 minutes (the query is in README, "Recovery of an unconfirmed registration"): a younger one may be registering right now. It looks at the Keycloak account by `user_uid`: the password and the role `USER` are there → repeat `confirm-registration`; otherwise delete the account and call `compensate-registration` |

| Decision | Why | Rejected |
|---|---|---|
| The event after the confirmation, not at the create | a registration that is rolled back must not welcome anybody | publishing at the create |
| Published here through an outbox | the mark and the event are one COMMIT | individuals-api sending to Kafka: it has no database, so a crash between Keycloak and Kafka loses the event without a trace |
| The confirmation and the compensation both lock the row (`FOR UPDATE`) at their first read; the compensation refuses a confirmed registration | support can roll back a user who is still registering. The second call waits for the COMMIT of the first and sees its result: 409 for the compensation, 404 for the confirmation. With a plain read the confirmation sees a profile that is being deleted, updates 0 rows and answers 204 as if confirmed | trusting the caller never to mix the two calls; `REPEATABLE READ`: the loser fails with a serialization error and needs a retry |
| A column of its own, not `status` | `status` is about the individual (`NEW`, `VERIFIED`, `ARCHIVED`), the confirmation about the registration | a fourth status |
| `registration_completed_at` is not audited | it changes once and keeps its own time | - |

The topic `user.registered` (4 partitions) is created here: it belongs to its publisher.

---

## 5. Code

| Decision | Why | Rejected |
|---|---|---|
| Spring MVC over JPA | JDBC blocks, a reactive web layer over it gains nothing | WebFlux as in individuals-api, which has no database |
| Mappers by hand, one per entity (`IndividualMapper`, `UserMapper`, `AddressMapper`) | entity ↔ DTO only: no database calls, no decisions; the service looks the country up and hands it in. The UTC conversion lives in `util/DateTimeUtil` | MapStruct |
| A repository per entity; the email by `lower(email) = lower(:email)` | uses `uk_users_email_lower` | the derived `…IgnoreCase`: it writes `upper()`, which cannot use that index |
| `IndividualService` is `@Transactional(readOnly = true)`, the writing methods open their own transaction | the answer is built inside the transaction, so nothing lazy leaves the service | `open-in-view` (off): queries from the controller |
| `saveAndFlush` / `flush` before the answer | `created`, `updated` and `version` are set at the INSERT or UPDATE, the answer must carry them | - |
| `SecurityConfig` and the error classes are this service's own | root, rule 9 of §3 | a shared jar |

Access: root, rule 7 of §3. Without it anyone on the host could read a passport by email or hard-delete an individual
through `/compensate-registration/{id}`.

---

## 6. Observability

The shared part is in the root, §3 "Observability". Here:

- `individual.operations` (`individual_operations_seconds`), tag `operation`: an `@Observed` timer and a span
  (`individualService.create` …) on every method of `IndividualService`;
- `user_uid` on every log record and on the `individualService.*` span (`UserUidLog`, `UserUidLogFilter`), so Tempo finds
  the requests of one individual: `{span.user_uid="…"}`. Never a metric label: one series per user would sink
  Prometheus. The name is `user_uid`, not OpenTelemetry's `user.id`: the same name finds the user in individuals-api, in
  the token and here;
- gauges `person.registration.unconfirmed` (older than 10 minutes), `outbox.unsent`, `outbox.failed`; alerts
  `RegistrationUnconfirmed`, `PersonOutboxNotDrained`, `PersonOutboxEventFailed`;
- dashboard `infra/grafana/dashboards/person-service.json`.

---

## 7. Tests

`make person-test` (unit), `make person-it` (integration: PostgreSQL and Kafka in Testcontainers), `./gradlew check` - both, the
contract and line coverage of at least 80 %.

| Class | Checks |
|---|---|
| `IndividualServiceTest`, `IndividualMapperTest`, `GlobalExceptionHandlerTest`, `DateTimeUtilTest`, `UserUidLogFilterTest`, `OutboxEventPublisherTest`, `RegistrationMetricsTest` | the rules of the service, the mapping, every error body, UTC, `user_uid` in the logs, the outbox, the gauges |
| `RegistrationConfirmIT` | confirm → outbox → Kafka: one event for a lost answer and for two calls at once, Kafka down, an unknown and an archived individual, a confirmed registration that cannot be compensated, a confirmation during a compensation → 404, the recovery query of README skips a registration in progress |
| `IndividualRestControllerV1IT` | every endpoint: create, a repeated email, reads, PATCH, the soft delete, the compensation that leaves no row and frees the email |
| `TransactionRollbackIT` | a failure in the middle changes nothing |
| `AuditIT` | the revisions and the modified flags of the changed fields |
| `SchemaIT` | the migrations and the constraints |
| `ServiceAuthIT` | 401, 403, a foreign signature on the hard delete (the rows stay), the open actuator |
| `ObservabilityIT` | health, metrics |

Postman: `postman/person-service.postman_collection.json` - every endpoint, every failure with its body, the refused
requests without a service token.
