// OpenBridge build file for the vendored microg/Wearable `wearable` module.
// This file is NOT part of upstream; upstream's own build.gradle in this directory is kept
// unchanged for provenance and is ignored (settings.gradle.kts selects this file instead).
// Mirrors upstream: plain Java library, sources in src/main/java + src/main/protos-java,
// runtime dependency on Wire 1.6.1 (the version upstream builds against).

plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

sourceSets {
    main {
        java.srcDirs("src/main/java", "src/main/protos-java")
    }
}

dependencies {
    api("com.squareup.wire:wire-runtime:1.6.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Upstream code is compiled unchanged; silence its legacy-API warnings.
    options.compilerArgs.add("-Xlint:none")
    options.compilerArgs.add("-nowarn")
}
