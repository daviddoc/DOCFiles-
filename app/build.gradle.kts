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
        // Solo la da el flujo que publica. Sube en cada compilación para que Android la acepte como actualización.
        // Las demás, también las del emulador, son locales y no se actualizan.
        val base = "1.2"
        val build = System.getenv("COMPILACION")?.toIntOrNull()
        versionCode = build ?: 1
        versionName = if (build == null) "$base · compilación local"
        else "$base · compilación $build · ${System.getenv("GITHUB_SHA").orEmpty().take(7)}"
        // Dónde se publica. Las pruebas ponen su propio servidor.
        resValue("string", "update_base", System.getenv("ACTUALIZAR_DESDE") ?: "https://github.com/daviddoc/DOCFiles-/releases/download/ultima/")
        ndk { abiFilters += System.getenv("ABI") ?: "arm64-v8a" }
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
    // El servidor de las pruebas no va cifrado. En lo publicado, Android solo admite conexiones cifradas.
    if (System.getenv("ACTUALIZAR_DESDE") != null) sourceSets["release"].manifest.srcFile("../tests/emulador/sin-cifrar.xml")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { disable += "ExpiredTargetSdkVersion" }
    // Comprime el motor para que el APK pese menos.
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("META-INF/**", "org/apache/commons/**/*.properties", "**/*.txt") }
    }
}

// Bibliotecas de los comprimidos, para probarlos sin Android.
val pruebas: Configuration by configurations.creating
val pruebasLibs by tasks.registering(Copy::class) {
    from(pruebas)
    into(layout.buildDirectory.dir("pruebas"))
}

dependencies {
    pruebas("net.lingala.zip4j:zip4j:2.11.5")
    pruebas("org.apache.commons:commons-compress:1.27.1")
    pruebas("org.tukaani:xz:1.10")

    // Lo genera gomobile a partir de engine/ (ver README).
    implementation(files("libs/engine.aar"))
    // ZIP con contraseña y 7Z.
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
}
