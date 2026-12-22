import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
    java
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.openapi.generator") version "7.25.0"
    jacoco
    `maven-publish`
}

java {
    toolchain {
        languageVersion.set(
            JavaLanguageVersion.of(providers.gradleProperty("javaToolchainVersion").get().toInt())
        )
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Xlint:-processing"))
}

// its BOM 5.5.3 points at a parent pom that was never published, so every module names the version
val shardingsphereVersion = "5.5.3"
// Spring Boot does not manage Avro
val avroVersion = "1.12.2"
// the serializer and Schema Registry come from one Confluent release
val confluentVersion = "8.3.2"

fun artifact(prefix: String) = providers.gradleProperty("${prefix}Group").get() + ":" +
        providers.gradleProperty("${prefix}Artifact").get() + ":" +
        providers.gradleProperty("${prefix}Version").get()

dependencies {
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    testCompileOnly("org.projectlombok:lombok")
    testAnnotationProcessor("org.projectlombok:lombok")

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    // @Observed on the services: an aspect wraps the method in an observation - a timer and a span
    implementation("org.springframework.boot:spring-boot-starter-aspectj")

    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.0")

    implementation("org.apache.avro:avro:$avroVersion")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("io.confluent:kafka-avro-serializer:$confluentVersion")
    // the outcome event of a payment, published by webhook-service
    implementation(artifact("eventContracts"))

    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // no Flyway starter: Spring Boot would migrate the ShardingSphere DataSource, each shard is migrated on its own
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    // implementation, not runtimeOnly: ShardPoolMetrics reads the shard pools through ShardingSphereConnection
    implementation("org.apache.shardingsphere:shardingsphere-jdbc:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-sharding-core:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-broadcast-core:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-parser-sql-engine-postgresql:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-database-connector-postgresql:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-infra-data-source-pool-hikari:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-infra-url-classpath:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-standalone-mode-repository-memory:$shardingsphereVersion")
    runtimeOnly("org.apache.shardingsphere:shardingsphere-authority-simple:$shardingsphereVersion")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation("org.springframework.boot:spring-boot-micrometer-tracing-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.awaitility:awaitility")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

jacoco {
    toolVersion = "0.8.14"
}

tasks.test {
    filter { includeTestsMatching("com.dezxxx.transaction.unit.*") }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Runs Testcontainers-backed integration tests."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("com.dezxxx.transaction.integration.*") }
    shouldRunAfter(tasks.test)
}

tasks.check { dependsOn(integrationTest) }

val coveredClasses = { classes: FileCollection ->
    files(classes.files.map {
        fileTree(it) {
            exclude("com/dezxxx/transaction/api/**", "com/dezxxx/transaction/TransactionServiceApplication.class")
        }
    })
}

tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.test, integrationTest)
    executionData(fileTree(layout.buildDirectory).include("jacoco/*.exec"))
    classDirectories.setFrom(coveredClasses(classDirectories))
    reports {
        html.required.set(true)
        xml.required.set(true)
    }
}

tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn(tasks.named("jacocoTestReport"))
    executionData(fileTree(layout.buildDirectory).include("jacoco/*.exec"))
    classDirectories.setFrom(coveredClasses(classDirectories))
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.check { dependsOn(tasks.named("jacocoTestCoverageVerification")) }

val contract = layout.projectDirectory.file("openapi/transaction-service.yaml")
val generatedDir = layout.buildDirectory.dir("generated/openapi")

tasks.processResources {
    from(contract) { into("static/openapi") }
}

openApiValidate {
    inputSpec.set(contract.asFile.absolutePath)
    recommend.set(true)
}

tasks.named("check") { dependsOn("openApiValidate") }

openApiGenerate {
    generatorName.set("spring")
    inputSpec.set(contract.asFile.absolutePath)
    outputDir.set(generatedDir)
    // wipe the folder first: a renamed schema would otherwise leave its old class behind
    cleanupOutput.set(true)

    apiPackage.set("com.dezxxx.transaction.api")
    modelPackage.set("com.dezxxx.transaction.api.model")
    modelNameSuffix.set("Dto")
    invokerPackage.set("com.dezxxx.transaction.api")

    // EnumConverterConfiguration: ?type=deposit becomes TransactionTypeDto by the contract value,
    // not by Enum.valueOf, which knows only DEPOSIT. configPackage puts it under the component scan
    globalProperties.set(mapOf("apis" to "", "models" to "", "supportingFiles" to "ApiUtil.java,EnumConverterConfiguration.java"))

    configOptions.set(
        mapOf(
            "interfaceOnly" to "true",
            "configPackage" to "com.dezxxx.transaction.api.configuration",
            "delegatePattern" to "true",
            "useSpringBoot4" to "true",
            "useJspecify" to "true",
            "useBeanValidation" to "true",
            "useTags" to "true",
            "openApiNullable" to "false",
            "documentationProvider" to "none",
            "annotationLibrary" to "none",
            "dateLibrary" to "java8"
        )
    )
}

tasks.named("openApiGenerate") { dependsOn("openApiValidate") }

val generatedClientDir = layout.buildDirectory.dir("generated/client")

val openApiGenerateClient = tasks.register<GenerateTask>("openApiGenerateClient") {
    dependsOn("openApiValidate")
    generatorName.set("spring")
    library.set("spring-http-interface")
    inputSpec.set(contract.asFile.absolutePath)
    outputDir.set(generatedClientDir)
    cleanupOutput.set(true)

    apiPackage.set("com.dezxxx.transaction.client.api")
    modelPackage.set("com.dezxxx.transaction.client.model")
    modelNameSuffix.set("Dto")
    invokerPackage.set("com.dezxxx.transaction.client")

    globalProperties.set(mapOf("apis" to "", "models" to ""))

    configOptions.set(
        mapOf(
            "reactive" to "true",
            "useSpringBoot4" to "true",
            "useJspecify" to "true",
            "useBeanValidation" to "true",
            "useTags" to "true",
            "openApiNullable" to "false",
            "documentationProvider" to "none",
            "annotationLibrary" to "none",
            "dateLibrary" to "java8"
        )
    )
}

sourceSets {
    main {
        // as a task output: compileJava then runs openApiGenerate first by itself
        java.srcDir(tasks.named("openApiGenerate").map { generatedDir.get().dir("src/main/java") })
    }
    create("client") {
        java.srcDir(openApiGenerateClient.map { generatedClientDir.get().dir("src/main/java") })
        // the client models carry @DifferentWallets, so it travels with them
        java.srcDir("src/main/java")
        // client/api and client/model only
        // Only the files of @DifferentWallets: the rest of validation needs the service's own classes
        java.include("com/dezxxx/transaction/client/api/**", "com/dezxxx/transaction/client/model/**",
            "com/dezxxx/transaction/validation/DifferentWallets.java",
            "com/dezxxx/transaction/validation/DifferentWalletsValidator.java",
            "com/dezxxx/transaction/validation/TransferWallets.java")
    }
}

dependencies {
    "clientImplementation"("org.springframework:spring-web")
    "clientImplementation"("org.springframework:spring-context")
    "clientImplementation"("io.projectreactor:reactor-core")
    "clientImplementation"("jakarta.validation:jakarta.validation-api")
    "clientImplementation"("com.fasterxml.jackson.core:jackson-annotations")
    "clientCompileOnly"("jakarta.annotation:jakarta.annotation-api")
}

val clientJar = tasks.register<Jar>("clientJar") {
    archiveBaseName.set("transaction-service-client")
    from(sourceSets["client"].output)
}

tasks.named("assemble") { dependsOn(clientJar) }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("transaction-service.jar")
}

// io.spring.dependency-management hooks every pom with objects the configuration cache cannot store
tasks.withType<GenerateMavenPom>().configureEach {
    notCompatibleWithConfigurationCache("io.spring.dependency-management edits every generated pom")
}

// a published jar's own dependencies, with the versions Spring Boot picked
fun runtimeDependencies(configuration: String) =
    configurations[configuration].incoming.resolutionResult.rootComponent.map { root ->
        root.dependencies
            .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
            .mapNotNull { it.selected.moduleVersion }
            .map { Triple(it.group, it.name, it.version) }
    }

// a jar built by hand has no pom dependencies of its own, so they are written in
fun MavenPom.compileDependencies(dependencyList: Provider<List<Triple<String, String, String>>>) {
    withXml {
        val dependencies = asNode().appendNode("dependencies")
        dependencyList.get().forEach { (group, name, version) ->
            dependencies.appendNode("dependency").apply {
                appendNode("groupId", group)
                appendNode("artifactId", name)
                appendNode("version", version)
                appendNode("scope", "compile")
            }
        }
    }
}

val clientDependencies = runtimeDependencies("clientRuntimeClasspath")

publishing {
    publications {
        create<MavenPublication>("client") {
            artifact(clientJar)
            groupId = project.group.toString()
            artifactId = "transaction-service-client"
            version = project.version.toString()
            pom {
                name.set("transaction-service-client")
                description.set("Generated DTOs and HTTP service client of transaction-service")
                compileDependencies(clientDependencies)
            }
        }
    }
    repositories {
        maven {
            name = "nexus"
            val releases = providers.gradleProperty("nexusReleasesUrl").get()
            val snapshots = providers.gradleProperty("nexusSnapshotsUrl").get()
            url = uri(if (version.toString().endsWith("SNAPSHOT")) snapshots else releases)
            isAllowInsecureProtocol = providers.gradleProperty("nexusAllowInsecureProtocol").get().toBoolean()
            val user = providers.environmentVariable("NEXUS_USERNAME").orNull
            val pass = providers.environmentVariable("NEXUS_PASSWORD").orNull
            if (user != null && pass != null) {
                credentials {
                    username = user
                    password = pass
                }
                // Nexus answers an anonymous request with 403, and Gradle sends credentials only after a 401
                authentication { create<BasicAuthentication>("basic") }
            }
        }
    }
}
