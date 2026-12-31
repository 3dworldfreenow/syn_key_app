plugins {
    id("com.android.application")
}

android {
    namespace = "com.keypresser.touch"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aistudio.keypresser.mkrqzp"
        minSdk = 24
        targetSdk = 36
        // the GitHub build number, so every new APK is newer (needed to update)
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "2").toInt()
        versionCode = run
        versionName = "2.$run"
    }

    signingConfigs {
        create("debugConfig") {
            // KeyPresser's own fixed key (GitHub secret) - the same key every
            // build, or phones refuse the update. Without it: a test key.
            val ks = System.getenv("KP_KEYSTORE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("KP_KEYSTORE_PASS")
                keyAlias = "keypresser"
                keyPassword = System.getenv("KP_KEYSTORE_PASS")
            } else {
                storeFile = file("${rootDir}/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
}
