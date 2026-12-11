plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    signingConfigs {
        getByName("debug") {
            storeFile = file("pgps4_debug.keystore")
            storePassword = "pgps4debug"
            keyAlias = "pgps4debug"
            keyPassword = "pgps4debug"
        }
    }
    namespace = "com.ggtech.pgps4"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ggtech.pgps4"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=gnu++20"
            }
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        noCompress += listOf("zbin", "sha256", "so", "zip")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += setOf("**/libc++_shared.so")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.collection:collection:1.4.5")
    compileOnly(fileTree(mapOf("dir" to "compile-libs", "include" to listOf("*.jar"))))
}
