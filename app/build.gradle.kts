plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// The release workflow passes the tag as -PversionName=X.Y.Z. versionCode is derived from it
// so it always grows with the version (the updater relies on that).
val appVersion = (project.findProperty("versionName") as String?) ?: "0.3.0"
val appVersionCode = appVersion.split(".").let {
    it[0].toInt() * 10000 + it[1].toInt() * 100 + it[2].toInt()
}

android {
    namespace = "com.kherio.aduana"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kherio.aduana"
        minSdk = 29
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersion
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Release signing comes from the environment (GitHub secrets). Without it the release
    // build is simply left unsigned, which is enough for CI compile checks.
    val keystorePath: String? = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            // The NFLOG helper is an executable shipped as libnflogger.so; it must be
            // extracted to disk so root can exec it.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("com.github.topjohnwu.libsu:core:6.0.0")
}
