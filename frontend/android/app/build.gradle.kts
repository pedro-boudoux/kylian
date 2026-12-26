plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.kylian.dictation"
    compileSdk = 37
    ndkVersion = "28.0.13004108"

    val requestedAbis = (findProperty("kylianAbis") as String?)
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?: listOf("arm64-v8a", "x86_64")

    defaultConfig {
        applicationId = "com.kylian.dictation"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += requestedAbis
        }

        externalNativeBuild {
            cmake {
                targets += "kylian_parakeet"
                val cmakeArgs = mutableListOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
                val localWhisperDir = (findProperty("kylianWhisperCppDir") as String?)
                    ?: System.getenv("KYLIAN_WHISPER_CPP_DIR")
                if (!localWhisperDir.isNullOrBlank()) {
                    cmakeArgs += "-DKYLIAN_WHISPER_CPP_DIR=$localWhisperDir"
                }
                arguments += cmakeArgs
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        compose = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // There is no store listing or release key yet. Signing with the local debug key keeps
            // the optimized build installable for development; replace it before distributing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        abortOnError = true
    }
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.litertlm) {
        // Kylian only uses the processor.
        exclude(group = "com.google.ai.edge.litert", module = "litert-gpu")
    }

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
