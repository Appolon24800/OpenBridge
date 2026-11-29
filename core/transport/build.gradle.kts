// OpenBridge core/transport: Wear OS data-layer transport (pure JVM, also consumable from Android).
plugins {
    kotlin("jvm") version "2.4.21"
    id("com.squareup.wire") version "6.4.7"
    `java-library`
}

group = "org.openbridge"
version = "0.1.0"

// Bytecode/API level 17 keeps the library loadable by Android (AGP 9 desugars Java 17) and by the JVM
// testserver. We compile with whatever JDK (17+) runs Gradle instead of a toolchain, so no JDK has to be
// auto-provisioned.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

// The schema in src/main/proto is based on microg/Wearable's wearable.proto.
// Code is generated from a build-time copy whose `java_package` option is rewritten, so our generated
// classes cannot collide with the Wire 1.x classes of org.microg:wearable (same FQNs, other API),
// which other modules (e.g. testserver/vendor) may still have on their classpath.
val upstreamJavaPackage = "option java_package = \"org.microg.wearable.proto\";"
val generatedJavaPackage = "option java_package = \"org.openbridge.transport.proto\";"
val wireSourceDir = layout.buildDirectory.dir("wire-src")

val prepareProtoSources = tasks.register<Sync>("prepareProtoSources") {
    description = "Copies the vendored wearable.proto and rewrites its java_package for code generation."
    from("src/main/proto")
    into(wireSourceDir)
    filter { line -> if (line.trim() == upstreamJavaPackage) generatedJavaPackage else line }
    doLast {
        val text = wireSourceDir.get().file("wearable.proto").asFile.readText()
        check(generatedJavaPackage in text) {
            "wearable.proto no longer contains `$upstreamJavaPackage`; update the rewrite in build.gradle.kts"
        }
    }
}

wire {
    sourcePath {
        srcDir(wireSourceDir.get().asFile.path)
    }
    kotlin {}
}

tasks.matching { it.name.startsWith("generate") && it.name.endsWith("Protos") }.configureEach {
    dependsOn(prepareProtoSources)
}

dependencies {
    api("com.squareup.wire:wire-runtime:6.4.7")

    testImplementation(platform("org.junit:junit-bom:5.14.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
    // Memory-constrained build host: one small test JVM, no parallel forks.
    maxHeapSize = "256m"
    maxParallelForks = 1
    jvmArgs("-XX:MaxMetaspaceSize=128m", "-XX:+UseSerialGC")
    systemProperty("junit.jupiter.execution.timeout.default", "30s")
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
