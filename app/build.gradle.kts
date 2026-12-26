plugins { id("com.android.application") }

android {
    namespace = "com.hoverpdf.reader"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hoverpdf.reader"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("release") {
            // Personal side-loading key. Keep the file: updates must be signed with the same key.
            storeFile = rootProject.file("signing/hoverpdf.jks")
            storePassword = "hoverpdf"
            keyAlias = "hoverpdf"
            keyPassword = "hoverpdf"
        }
    }
    buildTypes {
        release {
            // R8 removes constructors that ML Kit calls by reflection (crash at launch) and would save only a few MB.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            // Phones are ARM, 32 or 64 bit. Debug builds also contain the emulator's x86.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    androidResources { noCompress += "bin" }          // the dictionaries are memory-mapped straight from the APK
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("io.legere:pdfiumandroid:1.0.35")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
}
