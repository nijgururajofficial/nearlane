import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Protocol, pairing, TLS and reconnect logic. Plain JVM code, so it can be tested against the real Mac host
// without an emulator.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    api(libs.coroutines.core)
    api(libs.serialization.json)
    testImplementation(libs.junit)
}

tasks.test {
    // One process per test class. The slow ones wait more than they work.
    maxParallelForks = 4
    val protocolDir = rootDir.resolve("../protocol")
    inputs.dir(protocolDir)
    systemProperty("protocolDir", protocolDir.path)
    // Set by scripts/test-interop.sh. The interop test is skipped without it.
    val host = System.getenv("NEARLANE_TEST_HOST")
    inputs.property("testHost", host ?: "")
    if (host != null) {
        systemProperty("testHost", host)
        outputs.upToDateWhen { false }
    }
    testLogging {
        events("passed", "failed", "skipped"); showStandardStreams = host != null
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
