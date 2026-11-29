// OpenBridge S1.3 fake-watch test server.
// Dependencies and plugins resolve from Maven Central only.
pluginManagement {
    repositories {
        mavenCentral()
    }
    resolutionStrategy {
        eachPlugin {
            // Resolve the Kotlin plugin straight from its Maven Central coordinates, so no
            // Gradle Plugin Portal lookup is needed for the plugin marker.
            if (requested.id.namespace == "org.jetbrains.kotlin") {
                useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "openbridge-testserver"

// Vendored microg/Wearable `wearable` module (Apache-2.0), copied byte-for-byte from
// repos/Wearable @137a0991. Its upstream build.gradle is kept as-is but not used (it needs
// the removed `compile` configuration and jcenter); our build file sits next to it.
include(":wearable")
project(":wearable").projectDir = file("vendor/wearable")
project(":wearable").buildFileName = "openbridge-vendor.gradle.kts"
