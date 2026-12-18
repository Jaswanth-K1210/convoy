import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jaswanth.convoy"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jaswanth.convoy"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // Real phones only: drops x86 emulator libs of the Navigation SDK (APK ~half the size).
        resourceConfigurations += listOf("en") // SDK translations we don't show (~4 MB)
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

        // Google Maps / Places key: GitHub secret MAPS_API_KEY in CI, or MAPS_API_KEY=... in local.properties.
        // Never committed. Without it the app still builds, but the map stays blank.
        val localProps = Properties().apply {
            rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
        }
        val mapsKey = System.getenv("MAPS_API_KEY") ?: localProps.getProperty("MAPS_API_KEY") ?: ""
        manifestPlaceholders["MAPS_API_KEY"] = mapsKey
        buildConfigField("String", "MAPS_API_KEY", "\"$mapsKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // One fixed keystore (committed) so every build has the same signature:
    // friends can install updates over the old version without uninstalling.
    signingConfigs {
        create("convoy") {
            storeFile = file("convoy.keystore")
            storePassword = "convoy123"
            keyAlias = "convoy"
            keyPassword = "convoy123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("convoy")
        }
        release {
            // R8 strips the unused parts of the Navigation/Maps SDKs (they ship their own keep rules).
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("convoy")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true // Navigation SDK needs it
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

configurations.all {
    exclude(group = "com.google.android.gms", module = "play-services-maps")
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Navigation SDK bundles the Maps SDK (same com.google.android.gms.maps classes); the two can't coexist,
    // so play-services-maps is excluded everywhere (Places pulls it in). 7.6.x is the last line on Gradle 8.11.
    implementation("com.google.android.libraries.navigation:navigation:7.6.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.3")
    implementation("com.google.android.libraries.places:places:4.1.0")
    testImplementation("junit:junit:4.13.2")
}
