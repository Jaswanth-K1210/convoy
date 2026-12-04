plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jaswanth.convoy"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jaswanth.convoy"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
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
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("convoy")
        }
    }

    compileOptions {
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

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.osmdroid:osmdroid-android:6.1.18")
}
