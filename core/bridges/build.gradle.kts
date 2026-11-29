// :core:bridges — notification and media/volume bridges.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.openbridge.bridges"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
}

dependencies {
    implementation(project(":core:datalayer"))
    implementation(libs.androidx.annotation)
    testImplementation(libs.junit)
}

tasks.withType<Test>().configureEach {
    System.getProperty("openbridge.testserver.bin")?.let {
        systemProperty("openbridge.testserver.bin", it)
    }
}
