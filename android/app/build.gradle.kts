plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.amlouwu7.toff"
    compileSdk = 34
    // NDK para la librería nativa (dr_flac + motor USB isócrono). Debe coincidir
    // con el instalado en .github/workflows/build-apk-private.yml.
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.amlouwu7.toff"
        minSdk = 26
        targetSdk = 34
        // 143 > 142 (preview anterior) para poder instalar encima sin
        // INSTALL_FAILED_VERSION_DOWNGRADE. Con la firma persistente de CI
        // (ANDROID_KEYSTORE_* en build-apk-private.yml) el "dirty update"
        // ya no exige desinstalar.
        versionCode = 143
        versionName = "1.1-preview"
        ndk {
            // Solo arm64: el motor usa atomics de 64 bits (atomic_long) que en
            // 32-bit requerirían libatomic; los DAC USB objetivo son arm64.
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Firma PERSISTENTE para CI: si ANDROID_KEYSTORE_PATH apunta a un keystore
    // existente y llegan las 4 variables (ANDROID_KEYSTORE_PASSWORD,
    // ANDROID_KEY_ALIAS, ANDROID_KEY_PASSWORD), el build debug se firma con
    // ÉSE keystore (GitHub Secrets en build-apk-private.yml) y todos los APK
    // comparten fingerprint => installs encima sin desinstalar (nada de
    // INSTALL_FAILED_UPDATE_INCOMPATIBLE en runners efímeros).
    // Sin esas variables (build local), se conserva el fallback por defecto
    // de debug del SDK. NUNCA se agregan .jks/.keystore ni contraseñas al repo.
    signingConfigs {
        val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
        val ksPass = System.getenv("ANDROID_KEYSTORE_PASSWORD")
        val ksAlias = System.getenv("ANDROID_KEY_ALIAS")
        val ksKeyPass = System.getenv("ANDROID_KEY_PASSWORD")
        if (!ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() &&
            !ksAlias.isNullOrBlank() && !ksKeyPass.isNullOrBlank() &&
            file(ksPath).exists()
        ) {
            create("persistentDebug") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        debug {
            // Si existe persistentDebug (CI con keystore fijo), úsalo; si no,
            // signingConfig queda null => AGP firma con el debug keystore
            // por defecto (comportamiento local de siempre).
            signingConfigs.findByName("persistentDebug")?.let {
                signingConfig = it
            }
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // Librería nativa toff_usb_audio: decodificador FLAC bit-exacto (dr_flac) +
    // motor USB audio exclusivo (usbdevfs isócrono UAC1/UAC2).
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.media:media:1.7.0")
    // Cola editable [Sig]: RecyclerView + ItemTouchHelper (drag & drop y swipe).
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
