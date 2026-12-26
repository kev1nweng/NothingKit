import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing from local.properties (release.storeFile / storePassword / keyAlias); without it
// release builds fall back to the debug key.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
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
        versionCode = 10
        versionName = "0.6.1"
        // DexKit's native library: Nothing phones are arm64 only.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        localProps.getProperty("release.storeFile")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = localProps.getProperty("release.storePassword")
                keyAlias = localProps.getProperty("release.keyAlias")
                keyPassword = localProps.getProperty("release.storePassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    // The transition director's core (docs/launcher-director.md); only the launcher trace's shadow mode uses it so far.
    implementation(project(":director-core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
}
