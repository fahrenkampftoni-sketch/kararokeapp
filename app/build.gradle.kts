plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "de.essound.goldkehle"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.essound.goldkehle"
        minSdk = 28
        targetSdk = 35
        versionCode = 14
        versionName = "2.5"

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    // Fester Schlüssel im Repository: jede neue APK lässt sich über die alte installieren
    // (adb install -r), Einstellungen und Overlay-Erlaubnis bleiben erhalten.
    // Hinweis: Der Schlüssel ist öffentlich, solange das Repository öffentlich ist.
    signingConfigs {
        create("goldkehle") {
            storeFile = file("goldkehle.jks")
            storePassword = "goldkehle"
            keyAlias = "goldkehle"
            keyPassword = "goldkehle"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("goldkehle")
        }
        debug {
            signingConfig = signingConfigs.getByName("goldkehle")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
}
