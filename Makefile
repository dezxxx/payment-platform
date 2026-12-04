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

DOCKER_COMPOSE := docker compose

# compose names volumes <folder>_<volume>
PROJECT := $(notdir $(CURDIR))

# Nexus credentials from .env, so publishing needs no exports typed by hand
-include .env
export NEXUS_USERNAME ?= $(NEXUS_ADMIN_USER)
export NEXUS_PASSWORD ?= $(NEXUS_ADMIN_PASSWORD)

.DEFAULT_GOAL := all
.PHONY: all help verify verify-down up down restart rebuild reset-db logs ps status \
        build jar publish-local publish test it check clean \
        person-build person-jar person-test person-it person-check person-publish-local person-publish person-clean \
        individuals-build individuals-jar individuals-test individuals-it individuals-clean \
        transaction-build transaction-jar transaction-test transaction-it transaction-check transaction-publish-local transaction-publish transaction-clean \
        provider-build provider-jar provider-test provider-it provider-check provider-publish-local provider-publish provider-clean \
        provider-db provider-reset-db \
        currency-build currency-jar currency-test currency-it currency-check currency-publish-local currency-publish currency-clean \
        webhook-build webhook-jar webhook-test webhook-it webhook-check webhook-clean

all: up

help:
	@echo == platform ==
	@echo   make              start the stack - the images build the services inside Docker
	@echo   make verify       everything in order: person-service, transaction-service, currency-rate-service and fake-payment-provider tests, their clients and events to Nexus, individuals-api and webhook-service tests, images from scratch, stack up
	@echo   make verify-down  stop the stack first, then verify
	@echo   make up           start Nexus, wait for it, then build the images and start the stack
	@echo   make down         stop the stack, keep the volumes
	@echo   make restart      down, then up
	@echo   make rebuild      rebuild the images from scratch, then start
	@echo   make reset-db     wipe every database - Keycloak users, persons, wallets and transactions, exchange rates, the gateway merchants and operations, the journal of provider calls and webhooks - and the Kafka messages, then start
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
	@echo == currency-rate-service ==
	@echo   make currency-build currency-jar currency-test currency-it currency-check
	@echo   make currency-publish-local currency-publish currency-clean

# ---------------------------------------------------------------- platform

# the same, after stopping the stack: integration tests need the memory it holds
verify-down: down
	$(MAKE) verify

# integration tests need memory: stop the stack yourself before this if it is up
verify:
	cd $(PERSON) && $(PERSON)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) clean check publishToMavenLocal
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) clean check publishClientPublicationToMavenLocal
	$(DOCKER_COMPOSE) up -d --wait nexus
	cd $(PERSON) && $(PERSON)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(TRANSACTION) && $(TRANSACTION)/$(WRAPPER) publishAllPublicationsToNexusRepository
	cd $(CURRENCY) && $(CURRENCY)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(PROVIDER) && $(PROVIDER)/$(WRAPPER) publishClientPublicationToNexusRepository
	cd $(API) && $(API)/$(WRAPPER) clean build --refresh-dependencies
	cd $(WEBHOOK) && $(WEBHOOK)/$(WRAPPER) clean build --refresh-dependencies
	$(DOCKER_COMPOSE) build --no-cache person-service transaction-service currency-rate-service individuals-api fake-payment-provider webhook-service
	$(DOCKER_COMPOSE) up -d --wait

# Nexus first: the image builds download the clients and the events from it
up:
	$(DOCKER_COMPOSE) up -d --wait nexus
	$(DOCKER_COMPOSE) up -d --build --wait

down:
	$(DOCKER_COMPOSE) down

restart: down up

rebuild:
	@$(DOCKER_COMPOSE) up -d --wait nexus
	@$(DOCKER_COMPOSE) build --no-cache person-service transaction-service currency-rate-service individuals-api fake-payment-provider webhook-service
	@$(DOCKER_COMPOSE) up -d

reset-db: down
	docker volume rm -f $(PROJECT)_keycloak-postgres-data $(PROJECT)_person-postgres-data \
		$(PROJECT)_transaction-postgres-0-data $(PROJECT)_transaction-postgres-1-data \
		$(PROJECT)_currency-postgres-data $(PROJECT)_provider-postgres-data \
		$(PROJECT)_webhook-postgres-data $(PROJECT)_kafka-data
	$(MAKE) up

logs:
	$(DOCKER_COMPOSE) logs -f person-service transaction-service currency-rate-service individuals-api fake-payment-provider webhook-service

ps:
	$(DOCKER_COMPOSE) ps

status:
	@$(DOCKER_COMPOSE) ps --format "table {{.Service}}\t{{.Status}}\t{{.Ports}}"

# ---------------------------------------------------------------- all modules

# the clients and the events go first: individuals-api and webhook-service resolve them as artifacts
build: publish-local person-build transaction-build currency-build provider-build individuals-build webhook-build

jar: publish-local person-jar transaction-jar currency-jar provider-jar individuals-jar webhook-jar

publish-local: person-publish-local transaction-publish-local currency-publish-local provider-publish-local

publish: person-publish transaction-publish currency-publish provider-publish

test: person-test transaction-test currency-test provider-test individuals-test webhook-test

it: down person-it transaction-it currency-it provider-it individuals-it webhook-it

check: person-check transaction-check currency-check provider-check webhook-check

clean: person-clean transaction-clean currency-clean provider-clean individuals-clean webhook-clean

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

# contract, unit and integration tests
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
