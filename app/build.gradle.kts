plugins { id("com.android.application") }

// Google Play app signing certificate of com.starpilot.galaxy (verified from the installed Play APK).
val playPrimarySignerSha256 = "7E2DF51AD6C0CB8FD25F10C829BBDB60D3DF2771E36763D0D750E0601A852685"
val primarySignerSha256 = (System.getenv("AA_PRIMARY_CERT_SHA256") ?: playPrimarySignerSha256).uppercase()
require(primarySignerSha256.isEmpty() || primarySignerSha256.matches(Regex("[0-9A-F]{64}")))

android {
    namespace = "com.starpilot.auto"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.starpilot.auto"
        minSdk = 26
        targetSdk = 36
        versionCode = 41
        versionName = "7.1.0.0"
        buildConfigField("String", "PRIMARY_SIGNER_SHA256", "\"$primarySignerSha256\"")
        // People, cyclists and light colours from the comma's camera object detector; off in release so the car screen
        // shows only map and driving data (Android Auto NF-2).
        buildConfigField("boolean", "DETECTED_OBJECTS", "false")
    }
    signingConfigs {
        create("upload") {
            storeFile = file(System.getenv("COMPANION_UPLOAD_KEYSTORE") ?: "${System.getProperty("user.home")}/.starpilot/companion-upload.jks")
            storePassword = System.getenv("COMPANION_UPLOAD_KEY_PASSWORD")
            keyAlias = "upload"
            keyPassword = System.getenv("COMPANION_UPLOAD_KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "DETECTED_OBJECTS", "true")
        }
        getByName("release") {
            if (System.getenv("COMPANION_UPLOAD_KEY_PASSWORD") != null) signingConfig = signingConfigs.getByName("upload")
        }
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.car.app:app-testing:1.7.0")
}
