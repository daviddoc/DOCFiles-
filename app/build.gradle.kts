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
        // Sube en cada compilación para que Android la acepte como actualización.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "0.1.$build"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        // Clave fija: si cambia, Android obliga a desinstalar la versión anterior.
        create("release") {
            storeFile = file("docfilesplus.keystore")
            storePassword = "docfilesplus"
            keyAlias = "docfilesplus"
            keyPassword = "docfilesplus"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
