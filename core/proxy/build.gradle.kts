plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.openbridge.proxy"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            it.maxHeapSize = "256m"
            it.maxParallelForks = 1
            it.jvmArgs("-XX:MaxMetaspaceSize=128m", "-XX:+UseSerialGC")
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    implementation(project(":core:transport-bt"))
    implementation(libs.androidx.annotation)
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
