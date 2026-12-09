plugins {
    id("com.android.application")
}

android {
    namespace = "com.artemis.ondevice"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.artemis.ondevice"
        // AccessibilityService.takeScreenshot needs Android 11 (API 30).
        minSdk = 30
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"
        // sherpa-onnx ships native libs for four ABIs; phones are arm64, the emulator x86_64.
        // -Partemis.abi=arm64-v8a builds for one ABI only (smaller APK for quick installs on a device).
        val onlyAbi = providers.gradleProperty("artemis.abi").orNull
        ndk { abiFilters += if (onlyAbi != null) listOf(onlyAbi) else listOf("arm64-v8a", "x86_64") }
    }

    // Release signing comes from ~/.gradle/gradle.properties (never from the repo); without
    // it, assembleRelease builds an unsigned APK.
    val releaseStore = providers.gradleProperty("ARTEMIS_RELEASE_STORE_FILE").orNull
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = providers.gradleProperty("ARTEMIS_RELEASE_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("ARTEMIS_RELEASE_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("ARTEMIS_RELEASE_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Local unit tests cover plain logic; Android calls in it return defaults instead of throwing.
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    // UI toolkit only. The agent core (accessibility, Keystore, HttpURLConnection, org.json)
    // stays on platform APIs. Material 3 components need AppCompat; RecyclerView comes with it.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Offline wake word, speech recognition and speech synthesis (VoiceService).
    // Fetched with scripts/fetch-voice.sh together with the models in assets/voice/.
    implementation(files("libs/sherpa-onnx-1.13.8.aar"))

    // Tests only (./gradlew testDebugUnitTest); the platform's org.json is a stub off the phone.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
