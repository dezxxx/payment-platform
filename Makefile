# on Windows: winget install ezwinports.make; recipes avoid shell built-ins and pipes, since make runs them through cmd

ifeq ($(OS),Windows_NT)
    WRAPPER := gradlew.bat
else
    WRAPPER := gradlew
endif

# absolute paths with forward slashes - the only form both cmd and sh accept
API         := $(CURDIR)/individuals-api
PERSON      := $(CURDIR)/person-service
TRANSACTION := $(CURDIR)/transaction-service
PROVIDER    := $(CURDIR)/fake-payment-provider
CURRENCY    := $(CURDIR)/currency-rate-service
WEBHOOK     := $(CURDIR)/webhook-service
EVENTS      := $(CURDIR)/event-contracts
PAYMENT     := $(CURDIR)/payment-service
NOTIFICATION := $(CURDIR)/notification-service

DOCKER_COMPOSE := docker compose

# compose names volumes <folder>_<volume>
PROJECT := $(notdir $(CURDIR))

# Nexus credentials from .env, so publishing needs no exports typed by hand
-include .env
export NEXUS_USERNAME ?= $(NEXUS_ADMIN_USER)
export NEXUS_PASSWORD ?= $(NEXUS_ADMIN_PASSWORD)

.DEFAULT_GOAL := all
.PHONY: all help verify verify-down up up-stack down restart rebuild build-step-by-step reset-db logs ps status \
        build jar publish-local publish test it check clean \
        person-build person-jar person-test person-it person-check person-publish-local person-publish person-clean \
        individuals-build individuals-jar individuals-test individuals-it individuals-clean \
        transaction-build transaction-jar transaction-test transaction-it transaction-check transaction-publish-local transaction-publish transaction-clean \
        provider-build provider-jar provider-test provider-it provider-check provider-publish-local provider-publish provider-clean \
        provider-db provider-reset-db \
        currency-build currency-jar currency-test currency-it currency-check currency-publish-local currency-publish currency-clean \
        webhook-build webhook-jar webhook-test webhook-it webhook-check webhook-clean \
        events-build events-publish-local events-publish events-clean \
        payment-build payment-jar payment-test payment-it payment-check payment-publish-local payment-publish payment-clean \
        notification-build notification-jar notification-test notification-it notification-check notification-publish-local notification-publish notification-clean

all: up

help:
	@echo == platform ==
	@echo   make              start the stack - the images build the services inside Docker
	@echo   make verify       everything in order: event-contracts, person-service, transaction-service, currency-rate-service, fake-payment-provider, payment-service and notification-service tests, their clients and events to Nexus, individuals-api and webhook-service tests, images from scratch, stack up
	@echo   make verify-down  stop the stack first, then verify
	@echo   make up           start Nexus, wait for it, then build the images and start the stack
	@echo   make up-stack     start the stack without Nexus on the images already built
	@echo   make down         stop the stack, keep the volumes
	@echo   make restart      down, then up
	@echo   make rebuild      rebuild the images from scratch, then start
	@echo   make build-step-by-step   rebuild the images from scratch one by one
	@echo   make reset-db     wipe every database - Keycloak users, persons, wallets and transactions, exchange rates, the gateway merchants and operations, the payments, the journal of provider webhooks and the notifications - and the Kafka messages, then up-stack
	@echo   make logs         follow the application logs
	@echo   make ps           what is running
	@echo   make status       each container: service, state - healthy or not, published ports
	@echo == all modules ==
	@echo   make build        publish the clients and events locally, then build every module with tests
	@echo   make jar          publish the clients and events locally, then package every jar
	@echo   make publish-local   every client and the events into the local Maven repository
	@echo   make publish      every client and the events into Nexus - needs NEXUS_USERNAME and NEXUS_PASSWORD
	@echo   make test         unit tests of every module - needs nothing running
	@echo   make it           integration tests of every module - stops the stack first
	@echo   make check        every module: contract where it has one, tests and coverage
	@echo   make clean        remove build output of every module
	@echo == person-service ==
	@echo   make person-build person-jar person-test person-it person-check
	@echo   make person-publish-local person-publish person-clean
	@echo == individuals-api ==
	@echo   make individuals-build individuals-jar individuals-test individuals-it individuals-clean
	@echo == transaction-service ==
	@echo   make transaction-build transaction-jar transaction-test transaction-it transaction-check
	@echo   make transaction-publish-local transaction-publish transaction-clean
	@echo == fake-payment-provider ==
	@echo   make provider-build provider-jar provider-test provider-it provider-check
	@echo   make provider-publish-local provider-publish provider-clean
	@echo   make provider-db provider-reset-db
	@echo == webhook-service ==
	@echo   make webhook-build webhook-jar webhook-test webhook-it webhook-check webhook-clean
	@echo == event-contracts ==
	@echo   make events-build events-publish-local events-publish events-clean
	@echo == payment-service ==
	@echo   make payment-build payment-jar payment-test payment-it payment-check
	@echo   make payment-publish-local payment-publish payment-clean
	@echo == notification-service ==
	@echo   make notification-build notification-jar notification-test notification-it notification-check
	@echo   make notification-publish-local notification-publish notification-clean
	@echo == currency-rate-service ==
	@echo   make currency-build currency-jar currency-test currency-it currency-check
	@echo   make currency-publish-local currency-publish currency-clean

# ---------------------------------------------------------------- platform

# the same, after stopping the stack: integration tests need the memory it holds
verify-down: down
	$(MAKE) verify

# integration tests need memory: stop the stack yourself before this if it is up
verify:
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) clean build publishToMavenLocal
	cd $(PERSON) && $(PERSON)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) clean check publishToMavenLocal
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	$(DOCKER_COMPOSE) up -d --wait nexus
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) publishAllPublicationsToNexusRepository
	cd $(PERSON) && $(PERSON)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) publishAllPublicationsToNexusRepository
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(API) && $(API)/$(WRAPPER) clean build --refresh-dependencies
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) clean build --refresh-dependencies
	$(DOCKER_COMPOSE) build --no-cache person-service transaction-service currency-rate-service individuals-api fake-payment-provider payment-service webhook-service notification-service
	$(DOCKER_COMPOSE) up -d --wait

# Nexus first: the image builds download the clients and the events from it
up:
	$(DOCKER_COMPOSE) up -d --wait nexus
	$(DOCKER_COMPOSE) up -d --build --wait

# the running services never call Nexus: it is started only to build the images or to publish
up-stack:
	$(DOCKER_COMPOSE) up -d --wait $(filter-out nexus,$(shell $(DOCKER_COMPOSE) config --services))

down:
	$(DOCKER_COMPOSE) down

restart: down up

rebuild:
	@$(DOCKER_COMPOSE) up -d --wait nexus
	@$(DOCKER_COMPOSE) build --no-cache person-service transaction-service currency-rate-service individuals-api fake-payment-provider payment-service webhook-service notification-service
	@$(DOCKER_COMPOSE) up -d

build-step-by-step:
	$(DOCKER_COMPOSE) up -d --wait nexus
	$(DOCKER_COMPOSE) build --no-cache person-service
	$(DOCKER_COMPOSE) build --no-cache transaction-service
	$(DOCKER_COMPOSE) build --no-cache currency-rate-service
	$(DOCKER_COMPOSE) build --no-cache fake-payment-provider
	$(DOCKER_COMPOSE) build --no-cache payment-service
	$(DOCKER_COMPOSE) build --no-cache webhook-service
	$(DOCKER_COMPOSE) build --no-cache notification-service
	$(DOCKER_COMPOSE) build --no-cache individuals-api
	$(DOCKER_COMPOSE) stop nexus

reset-db: down
	docker volume rm -f $(PROJECT)_keycloak-postgres-data $(PROJECT)_person-postgres-data \
		$(PROJECT)_transaction-postgres-0-data $(PROJECT)_transaction-postgres-1-data \
		$(PROJECT)_currency-postgres-data $(PROJECT)_provider-postgres-data \
		$(PROJECT)_webhook-postgres-data $(PROJECT)_payment-postgres-data \
		$(PROJECT)_notification-postgres-data $(PROJECT)_kafka-data
	$(MAKE) up-stack

logs:
	$(DOCKER_COMPOSE) logs -f person-service transaction-service currency-rate-service individuals-api fake-payment-provider payment-service webhook-service notification-service

ps:
	$(DOCKER_COMPOSE) ps

status:
	@$(DOCKER_COMPOSE) ps --format "table {{.Service}}\t{{.Status}}\t{{.Ports}}"

# ---------------------------------------------------------------- all modules

# the clients and the events go first: individuals-api, webhook-service and payment-service resolve them as artifacts
build: publish-local person-build transaction-build currency-build provider-build payment-build notification-build individuals-build webhook-build

jar: publish-local person-jar transaction-jar currency-jar provider-jar payment-jar notification-jar individuals-jar webhook-jar

publish-local: events-publish-local person-publish-local transaction-publish-local currency-publish-local provider-publish-local payment-publish-local notification-publish-local

publish: events-publish person-publish transaction-publish currency-publish provider-publish payment-publish notification-publish

test: person-test transaction-test currency-test provider-test payment-test notification-test individuals-test webhook-test

it: down person-it transaction-it currency-it provider-it payment-it notification-it individuals-it webhook-it

check: person-check transaction-check currency-check provider-check payment-check notification-check webhook-check

clean: events-clean person-clean transaction-clean currency-clean provider-clean payment-clean notification-clean individuals-clean webhook-clean

# ---------------------------------------------------------------- person-service

person-build:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) build

person-jar:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) bootJar

person-test:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) test

person-it:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) integrationTest

# contract, unit and integration tests, the 80% coverage gate
person-check:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) check

person-publish-local:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) publishClientPublicationToMavenLocal

person-publish:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) publishClientPublicationToNexusRepository

person-clean:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) clean

# ---------------------------------------------------------------- individuals-api

individuals-build:
	cd $(API) && $(API)/$(WRAPPER) build

individuals-jar:
	cd $(API) && $(API)/$(WRAPPER) bootJar

individuals-test:
	cd $(API) && $(API)/$(WRAPPER) test

individuals-it:
	cd $(API) && $(API)/$(WRAPPER) integrationTest

individuals-clean:
	cd $(API) && $(API)/$(WRAPPER) clean

# ---------------------------------------------------------------- transaction-service

transaction-build:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) build

transaction-jar:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) bootJar

transaction-test:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) test

transaction-it:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) integrationTest

# contract, unit and integration tests, the 80% coverage gate
transaction-check:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) check

transaction-publish-local:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) publishToMavenLocal

transaction-publish:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) publishAllPublicationsToNexusRepository

transaction-clean:
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) clean

# ---------------------------------------------------------------- fake-payment-provider

provider-build:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) build

provider-jar:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) bootJar

provider-test:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) test

provider-it:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) integrationTest

# contract, unit and integration tests, the 80% coverage gate
provider-check:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) check

provider-publish-local:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) publishClientPublicationToMavenLocal

provider-publish:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) publishClientPublicationToNexusRepository

provider-clean:
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) clean

# only the gateway database, for queries from the IDE and for running the provider from it
provider-db:
	$(DOCKER_COMPOSE) up -d --wait provider-postgres

# wipe only the gateway database - merchants, operations, webhooks - and start it empty; Flyway creates the tables on the provider's next start
provider-reset-db:
	$(DOCKER_COMPOSE) rm -s -f provider-postgres
	docker volume rm -f $(PROJECT)_provider-postgres-data
	$(DOCKER_COMPOSE) up -d --wait provider-postgres

# ---------------------------------------------------------------- currency-rate-service

currency-build:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) build

currency-jar:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) bootJar

currency-test:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) test

currency-it:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) integrationTest

currency-check:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) check

currency-publish-local:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) publishClientPublicationToMavenLocal

currency-publish:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) publishClientPublicationToNexusRepository

currency-clean:
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) clean

# ---------------------------------------------------------------- webhook-service

webhook-build:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) build

webhook-jar:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) bootJar

webhook-test:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) test

webhook-it:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) integrationTest

# unit and integration tests, the 80% coverage gate
webhook-check:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) check

webhook-clean:
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) clean

# ---------------------------------------------------------------- event-contracts

events-build:
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) build

events-publish-local:
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) publishToMavenLocal

events-publish:
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) publishAllPublicationsToNexusRepository

events-clean:
	cd $(EVENTS) && $(EVENTS)/$(WRAPPER) clean

# ---------------------------------------------------------------- payment-service

payment-build:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) build

payment-jar:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) bootJar

payment-test:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) test

payment-it:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) integrationTest

# contract, unit and integration tests, the 80% coverage gate
payment-check:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) check

payment-publish-local:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) publishClientPublicationToMavenLocal

payment-publish:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) publishClientPublicationToNexusRepository

payment-clean:
	cd $(PAYMENT) && $(PAYMENT)/$(WRAPPER) clean

# ---------------------------------------------------------------- notification-service

notification-build:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) build

notification-jar:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) bootJar

notification-test:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) test

notification-it:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) integrationTest

# contract, unit and integration tests, the 80% coverage gate
notification-check:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) check

notification-publish-local:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) publishClientPublicationToMavenLocal

notification-publish:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) publishClientPublicationToNexusRepository

notification-clean:
	cd $(NOTIFICATION) && $(NOTIFICATION)/$(WRAPPER) clean
