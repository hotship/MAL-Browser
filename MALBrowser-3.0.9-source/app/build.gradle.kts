plugins {
    id("com.android.application")
    id("com.cefrium")
}

val malKeystoreFile = System.getenv("MAL_KEYSTORE_FILE")
val malKeystorePassword = System.getenv("MAL_KEYSTORE_PASSWORD")
val malKeyAlias = System.getenv("MAL_KEY_ALIAS")
val malKeyPassword = System.getenv("MAL_KEY_PASSWORD")
val malReleaseSigningReady = listOf(
    malKeystoreFile,
    malKeystorePassword,
    malKeyAlias,
    malKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "com.shixu.minibrowser"
    compileSdk = 37

    defaultConfig {
        // IMPORTANT: Keep this applicationId forever if you want Android updates to retain app/WebView data.
        applicationId = "com.shixu.minibrowser"
        minSdk = 29
        targetSdk = 36
        versionCode = 31
        versionName = "3.0.13"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        // Public GitHub repository used by the in-app updater.
        buildConfigField("String", "UPDATE_REPOSITORY", "\"hotship/MAL-Browser\"")
    }

    if (malReleaseSigningReady) {
        signingConfigs {
            create("malRelease") {
                storeFile = file(malKeystoreFile!!)
                storePassword = malKeystorePassword
                keyAlias = malKeyAlias
                keyPassword = malKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (malReleaseSigningReady) {
                signingConfig = signingConfigs.getByName("malRelease")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("com.google.guava:guava:33.3.1-android")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.webkit:webkit:1.17.1")
    implementation("androidx.mediarouter:mediarouter:1.7.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("com.caverock:androidsvg-aar:1.4")

    // Cefrium 0.23.0: ARM64-only, royalty-free Chromium engine. H.264/AAC codecs are not bundled.
    implementation("com.cefrium:cefrium-sdk-core:0.23.0")
    implementation("com.cefrium:cefrium-native-libre-arm64-v8a:0.23.0")

    // Chromium registers its Cast provider when a tab resumes its media session.
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")

    // Cefrium core does not package the Play services classes used by WebAuthn credential reports.
    implementation("com.google.android.gms:play-services-identity-credentials:16.0.0-alpha12")

    testImplementation("junit:junit:4.13.2")
    // Use a real JSON implementation in local JVM tests; android.jar's org.json methods are stubs.
    testImplementation("org.json:json:20240303")
}
