plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "es.doc.docfilesplus"
    compileSdk = 35

    defaultConfig {
        applicationId = "es.doc.docfilesplus"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Fase 0: firma de pruebas. La definitiva se decide antes de la fase 1.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { disable += "ExpiredTargetSdkVersion" }
    // Comprime el motor para que el APK pese menos.
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    // Lo genera gomobile a partir de engine/ (ver README).
    implementation(files("libs/engine.aar"))
}
