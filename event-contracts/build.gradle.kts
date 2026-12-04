plugins {
    `java-library`
    `maven-publish`
}

java {
    toolchain {
        languageVersion.set(
            JavaLanguageVersion.of(providers.gradleProperty("javaToolchainVersion").get().toInt())
        )
    }
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all"))
}

// the runtime and the code generator must be the same version
val avroVersion = "1.12.2"

// avro-tools is one jar with its dependencies inside, so nothing else is pulled
val avroTools by configurations.creating { isTransitive = false }

dependencies {
    // api: the generated classes extend Avro types, so every consumer compiles against them
    api("org.apache.avro:avro:$avroVersion")
    avroTools("org.apache.avro:avro-tools:$avroVersion")
}

val eventSchemas = layout.projectDirectory.dir("avro")
val generatedAvroDir = layout.buildDirectory.dir("generated/avro")

// the event classes from the Kafka contract avro/*.avsc, by the official Avro compiler
val avroGenerate = tasks.register<JavaExec>("avroGenerate") {
    description = "Generates the Java classes of the events from avro/*.avsc."
    group = "build"
    inputs.dir(eventSchemas)
    outputs.dir(generatedAvroDir)
    classpath = avroTools
    mainClass.set("org.apache.avro.tool.Main")
    val outputDir = generatedAvroDir.get().asFile
    // strings become String, not CharSequence; decimal fields become BigDecimal, not ByteBuffer
    args("compile", "-string", "-bigDecimal", "schema", eventSchemas.asFile.absolutePath, outputDir.absolutePath)
    // wipe the folder first: a renamed schema would otherwise leave its old class behind
    doFirst { outputDir.deleteRecursively() }
}

sourceSets {
    main {
        java.srcDir(avroGenerate.map { generatedAvroDir.get() })
    }
}

publishing {
    publications {
        create<MavenPublication>("events") {
            from(components["java"])
            artifactId = "event-contracts"
            pom {
                name.set("event-contracts")
                description.set("Avro event classes and topic names of the platform, generated from avro/*.avsc")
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
