import java.io.File

// The thin Android shell around libopenbridge.so (docs/rust/contracts.md). scripts/build-android.sh
// builds the library into src/main/jniLibs first. Kotlin comes built into the Android Gradle plugin.
plugins {
    alias(libs.plugins.android.application)
}

// The version comes from the Cargo workspace, so the APK and the library carry the same number.
val workspaceVersion: String = Regex("""(?m)^version = "([^"]+)"""")
    .find(providers.fileContents(rootProject.layout.projectDirectory.file("../Cargo.toml")).asText.get())!!
    .groupValues[1]

class ReleaseKey(val store: File, val storePassword: String, val alias: String, val keyPassword: String)

/** The keystore that CI gives through the environment, or null when it gives none. */
fun releaseKeyFromEnvironment(): ReleaseKey? {
    fun value(name: String): String? = providers.environmentVariable(name).orNull?.takeIf { it.isNotEmpty() }
    fun required(name: String): String = value(name) ?: error("OPENBRIDGE_KEYSTORE_FILE is set, but $name is not")
    val store = value("OPENBRIDGE_KEYSTORE_FILE") ?: return null
    return ReleaseKey(
        store = rootProject.file(store),
        storePassword = required("OPENBRIDGE_KEYSTORE_PASSWORD"),
        alias = required("OPENBRIDGE_KEYSTORE_ALIAS"),
        keyPassword = required("OPENBRIDGE_KEY_PASSWORD"),
    )
}

val releaseKey = releaseKeyFromEnvironment()

android {
    namespace = "org.openbridge.app"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        // The user's apps are dev.appolon.<app> (user rule of 2026-12-21). Until 0.3.0 this was
        // org.openbridge; Android treats the new ID as a separate app with its own data. The Kotlin
        // packages and the namespace keep org.openbridge, and the watch never sees this ID.
        applicationId = "dev.appolon.openbridge"
        minSdk = 29
        targetSdk = 36
        versionCode = 11
        versionName = workspaceVersion
    }

    signingConfigs {
        releaseKey?.let { key ->
            create("release") {
                storeFile = key.store
                storePassword = key.storePassword
                keyAlias = key.alias
                keyPassword = key.keyPassword
            }
        }
    }

    buildTypes {
        release {
            // Signed with the debug key of the machine that builds it (the Ubuntu VM for the GitHub
            // releases), so that a release installs over the debug builds on the Pixel without an
            // uninstall. User decision of 2026-12-13. CI gives the same key through the environment.
            signingConfig = signingConfigs.getByName(if (releaseKey != null) "release" else "debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The ABIs scripts/build-android.sh built. A library left in jniLibs by an earlier build with other
// ABIs stays out of the APK.
val knownAbis = listOf("arm64-v8a", "x86_64")
val packagedAbis = providers.gradleProperty("openbridge.abis").getOrElse(knownAbis.joinToString(","))
    .split(',')
    .map(String::trim)
    .filter(String::isNotEmpty)
require(packagedAbis.isNotEmpty() && knownAbis.containsAll(packagedAbis)) {
    "openbridge.abis takes $knownAbis, not $packagedAbis"
}

androidComponents {
    onVariants { variant ->
        for (abi in knownAbis - packagedAbis.toSet()) variant.packaging.jniLibs.excludes.add("lib/$abi/*.so")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // The permission request of Health Connect is an ActivityResultContract, which is in this library.
    implementation(libs.androidx.activity)
    implementation(libs.kotlinx.coroutines.android)
    // The watch's health data goes into Health Connect (docs/health/samsung-health-sync.md).
    implementation(libs.health.connect)
}
