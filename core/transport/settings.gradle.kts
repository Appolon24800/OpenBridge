// OpenBridge core/transport — standalone build (S1.2).
// Build from this directory with `./gradlew build`. The root OpenBridge build can later pull it in
// with `include(":core:transport")` (this settings file is then ignored) or
// `includeBuild("core/transport")` (substitutes org.openbridge:transport).
// Everything resolves from Maven Central only.
pluginManagement {
    repositories {
        mavenCentral()
    }
    resolutionStrategy {
        eachPlugin {
            // Map plugin ids to their Maven Central implementation artifacts so no Gradle Plugin
            // Portal lookup of the plugin marker is needed.
            when (requested.id.id) {
                "org.jetbrains.kotlin.jvm" ->
                    useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
                "com.squareup.wire" ->
                    useModule("com.squareup.wire:wire-gradle-plugin:${requested.version}")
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

rootProject.name = "transport"
