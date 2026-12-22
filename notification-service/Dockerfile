FROM eclipse-temurin:25-jdk AS build

ARG NEXUS_PUBLIC_URL=http://host.docker.internal:8083/repository/maven-public/

WORKDIR /workspace

COPY . .

RUN --mount=type=cache,id=notification-service-gradle,target=/root/.gradle \
    ./gradlew bootJar --no-daemon -PnexusPublicUrl=${NEXUS_PUBLIC_URL}

FROM eclipse-temurin:25-jre AS runtime

WORKDIR /app

RUN useradd --system --create-home --shell /usr/sbin/nologin app
USER app

COPY --from=build --chown=app:app /workspace/build/libs/notification-service.jar app.jar

EXPOSE 8089

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
