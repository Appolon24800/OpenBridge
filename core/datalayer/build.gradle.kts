// :core:datalayer — the Wear data-layer engine (port-inventory.md §2.2, §4).
// S1.4: the session layer (org.openbridge.datalayer.session: NodeIdentity, HandshakeConfig, SessionManager,
// frame tap). Its sources import no android.* classes, so the unit tests run on the plain JVM.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.openbridge.datalayer"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            // Memory-constrained build host: one small test JVM.
            it.maxHeapSize = "256m"
            it.maxParallelForks = 1
            it.jvmArgs("-XX:MaxMetaspaceSize=160m", "-XX:+UseSerialGC")
            // Integration test: the S1.3 fake watch, if it has been installed with
            // `cd testserver && ./gradlew --no-daemon installDist` (the test is skipped otherwise).
            it.systemProperty(
                "openbridge.testserver.bin",
                rootProject.file("testserver/build/install/testserver/bin/testserver").absolutePath,
            )
            it.testLogging {
                events("passed", "skipped", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStandardStreams = false
            }
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    // core/transport is a composite build (see settings.gradle.kts); these coordinates are substituted.
    api("org.openbridge:transport:0.1.0")
    // StateFlow only (JVM artifact; no Android dispatcher needed here).
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:${libs.versions.coroutines.get()}")

    // JSON trees: the messages of Samsung Health's phone sync are JSON (docs/health/samsung-health-sync.md).
    implementation(libs.gson)

    testImplementation(libs.junit)
}
