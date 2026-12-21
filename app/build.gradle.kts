// :app — OpenBridge companion app: foreground connection service, notification listener, CDM association
// and a Compose debug UI. Kotlin is built in to AGP 9 (no org.jetbrains.kotlin.android plugin).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.openbridge.app"
    compileSdk = 37

    defaultConfig {
        // The user's apps are dev.appolon.<app> (user rule of 2026-12-21). Until 0.3.0 this was
        // org.openbridge; Android treats the new ID as a separate app with its own data. The Kotlin
        // packages and the namespace keep org.openbridge, and the watch never sees this ID.
        applicationId = "dev.appolon.openbridge"
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "0.3.1"
    }

    buildTypes {
        release {
            // Signed with the debug key of the machine that builds it (the Ubuntu VM for the GitHub
            // releases), so that a release installs over the debug builds on the Pixel without an
            // uninstall. User decision of 2026-12-13.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core:transport-bt"))
    implementation(project(":core:datalayer"))
    implementation(project(":core:bridges"))
    implementation(project(":core:proxy"))
    // core/transport is a composite build (settings.gradle.kts: includeBuild("core/transport")).
    implementation("org.openbridge:transport:0.1.0")

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    // The watch's health data goes into Health Connect (docs/health/samsung-health-sync.md).
    implementation(libs.health.connect)
    // The bodies of the sync's chunks, read by core/datalayer's HealthRows.
    implementation(libs.gson)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
