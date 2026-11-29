// :core:bridges — the Android side of the feature bridges: the notification bridge (AndroidBridger) and
// the phone's media sessions (AndroidMediaSessionSource). The wire formats are in core/datalayer.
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
