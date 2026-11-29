// :core:transport-bt — Bluetooth plumbing under the data-layer transport (port-inventory.md §4):
// RFCOMM client, BluetoothSocket -> java.net.Socket adapter, Samsung BLE advertisement parser.
// Later: implementation(project(":core:transport")) once core/transport is wired into the root build.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.openbridge.transport.bt"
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
    implementation(libs.androidx.annotation)
    testImplementation(libs.junit)
}
