plugins {
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20"
    application
    id("com.gradleup.shadow") version "8.3.6"
    // Retries a failed test once on CI (tasks.test below). Applied always, so the online and offline Gradle runs
    // of the sandbox job resolve the same plugins (Apache-2.0).
    id("org.gradle.test-retry") version "1.6.6"
}

group = "dk.egernet.factory"
// Release version: ./gradlew -Pversion=1.2.3 ... (reported by /api/health)
if (version.toString() == "unspecified") version = "0.0.0-dev"

repositories {
    mavenCentral()
}

val ktorVersion = "3.1.3"

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")

    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.zaxxer:HikariCP:6.3.0")
    implementation("org.flywaydb:flyway-core:11.8.2")
    implementation("org.flywaydb:flyway-database-postgresql:11.8.2")

    implementation("com.unboundid:unboundid-ldapsdk:7.0.2")
    implementation("org.kohsuke:libpam4j:1.11")
    // libpam4j depends on an old JNA without arm64 (Apple silicon) binaries
    implementation("net.java.dev.jna:jna:5.17.0")

    implementation("ch.qos.logback:logback-classic:1.5.38")

    // YAML for `.agern/sandbox.yml` (Apache-2.0; pulls in snakeyaml-engine-kmp and okio, both Apache-2.0)
    implementation("com.charleskorn.kaml:kaml:0.67.0")

    // SSH client for deploy targets, in process so the private key never leaves the JVM (Apache-2.0). Bouncy Castle
    // (MIT-style Bouncy Castle licence) is the provider MINA SSHD uses for ed25519 keys.
    implementation("org.apache.sshd:sshd-core:2.20.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")

    // Newer than what Ktor (Netty) and Flyway (Jackson) ask for, for their security fixes. Drop a line once the library
    // above asks for the same or a newer version.
    implementation(platform("io.netty:netty-bom:4.1.142.Final"))
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.18.13"))

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-websockets:$ktorVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // The embedded SSH server's SCP side in MinaDeployTransportTest (Apache-2.0); the client speaks SCP itself.
    testImplementation("org.apache.sshd:sshd-scp:2.20.1")
    // Checks flows/flow.schema.json and what the flow validator accepts against it in FlowSchemaTest (Apache-2.0).
    testImplementation("com.networknt:json-schema-validator:1.5.9")
    testImplementation("io.zonky.test:embedded-postgres:2.1.0")
    testImplementation(enforcedPlatform("io.zonky.test.postgres:embedded-postgres-binaries-bom:16.6.0"))
    // Linux on arm64 is not among embedded-postgres' default binaries (e.g. Agern's own sandbox on an arm64 host).
    testImplementation("io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8")
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("dk.egernet.factory.MainKt")
}

tasks.processResources {
    val v = project.version.toString()
    inputs.property("version", v)
    filesMatching("agern-version.txt") { expand("version" to v) }
    // Embed a pre-built frontend: ./gradlew :server:shadowJar -PwebDist=../web/dist
    // (the Gradle build never runs npm itself).
    val webDist = findProperty("webDist")?.toString()
    if (webDist != null) {
        val dir = file(webDist)
        require(dir.resolve("index.html").isFile) { "-PwebDist=$webDist does not contain index.html (build the frontend first)" }
        inputs.dir(dir)
        from(dir) { into("web") }
    }
}

// The same commit and version give the same archive, byte for byte, wherever and whenever it is built: the owner's own
// build of a release is compared with the one from CI before it is signed (scripts/control-build.sh).
tasks.withType<Jar>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    dirPermissions { unix("rwxr-xr-x") }
    filePermissions { unix("rw-r--r--") }
}

tasks.shadowJar {
    archiveFileName.set("agern.jar")
    archiveClassifier.set("")
    mergeServiceFiles()
    manifest { attributes("Main-Class" to "dk.egernet.factory.MainKt", "Implementation-Version" to project.version.toString()) }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    // CI only (issue #187): one retry for a one-off flake; scripts/flaky-report.mjs reports every retry-pass.
    // maxFailures: a regression that breaks more than a handful of tests is not retried at all.
    val ci = providers.environmentVariable("CI").orNull == "true"
    retry {
        maxRetries.set(if (ci) 1 else 0)
        maxFailures.set(5)
        failOnPassedAfterRetry.set(false)
    }
    // One <testcase> per test with <flakyFailure> children for a retry-pass (what the flaky report reads).
    reports.junitXml.mergeReruns.set(ci)
}

tasks.processTestResources {
    // keep the fake CLI executable when copied into build/resources
    filesMatching(listOf("fake-claude", "fake-codex")) { permissions { unix("rwxr-xr-x") } }
}
