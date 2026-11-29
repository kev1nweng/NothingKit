plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.kev1nweng.nothingkit"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.kev1nweng.nothingkit"
        // Nothing OS 4.x is Android 16; keep a little headroom below that.
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // DexKit's native library: Nothing phones are arm64 only.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // TODO: replace with a real release signing config.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // English by default, Chinese for zh; the generated locale config lists both in the system's
    // per-app language setting.
    androidResources { generateLocaleConfig = true }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The SkSL that ksu-rackdefocus patches into SurfaceFlinger and the stock shaders it replaces,
    // for Blur Lab's "SF" mode and benchmark.
    sourceSets.getByName("debug").assets.srcDirs("../ksu-rackdefocus/sksl", "../ksu-rackdefocus/stock")

    packaging {
        resources {
            // Keep META-INF/xposed/*, drop the usual noise.
            excludes += listOf("META-INF/*.version", "META-INF/**/LICENSE*", "kotlin/**", "DebugProbesKt.bin")
        }
    }
}

dependencies {
    // Provided by the framework (LSPosed 2 / Vector) at runtime — never bundle it.
    compileOnly(libs.libxposed.api)
    // Lets the settings UI talk to the framework (scope, remote preferences).
    implementation(libs.libxposed.service)
    // Finds obfuscated classes / members in the hooked apps by content (strings, calls, signatures).
    implementation(libs.dexkit)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
}
