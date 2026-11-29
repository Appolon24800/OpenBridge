// OpenBridge — standalone Wear OS companion (data-layer) app for GrapheneOS / no Play Services.
// Module layout: docs/porting/port-inventory.md §4.
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "OpenBridge"

include(":app")
include(":core:transport-bt")
include(":core:datalayer")
include(":core:bridges")
include(":core:proxy")

// ---------------------------------------------------------------------------------------------------
// :core:transport — wired in as a COMPOSITE BUILD (S1.4).
//
// core/transport/ is a complete standalone Gradle project (S1.2: pure-JVM Kotlin + Wire, its own
// settings.gradle.kts, gradle.properties and wrapper). includeBuild() keeps that project authoritative:
//   * its own settings.gradle.kts (Maven-Central-only plugin resolution for kotlin("jvm") 2.4.21 and
//     wire 6.4.7) is still used, so no plugin has to become resolvable from this root build's
//     pluginManagement (a plain include(":core:transport") would ignore its settings file);
//   * `cd core/transport && ./gradlew --no-daemon build` keeps working unchanged (nothing here edits it);
//   * consumers declare the published coordinates "org.openbridge:transport:0.1.0" (group/version from
//     core/transport/build.gradle.kts), which Gradle substitutes with the included build's jar.
// Consumers: :core:datalayer (api — SessionManager exposes transport types) and :app.
// Note: root `./gradlew build` builds the transport jar but does not run core/transport's own tests;
// run those from core/transport (see its README). Rejected alternative: include(":core:transport").
// ---------------------------------------------------------------------------------------------------
includeBuild("core/transport")
