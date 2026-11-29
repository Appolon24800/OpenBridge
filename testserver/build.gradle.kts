plugins {
    kotlin("jvm") version "2.3.0"
    application
}

group = "org.openbridge"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":wearable"))

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(kotlin("test-junit5"))
}

application {
    mainClass.set("org.openbridge.testserver.MainKt")
    applicationName = "testserver"
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.named<JavaExec>("run") {
    // Run from the project dir so relative --dump-dir/--replay paths behave as documented.
    workingDir = projectDir
    standardInput = System.`in`
}
