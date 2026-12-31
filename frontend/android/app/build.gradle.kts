import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val liteRtLm: Configuration by configurations.creating
val liteRtLmDir = layout.buildDirectory.dir("litert-lm")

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
                targets += listOf("kylian_parakeet", "kylian_writer")
                val cmakeArgs = mutableListOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DKYLIAN_LITERT_LM_DIR=${liteRtLmDir.get().asFile.path}",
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
    liteRtLm(libs.litertlm) {
        artifact {
            name = "litert_lm_c_api"
            classifier = "1.2.0"
            type = "zip"
        }
    }

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
}

/** Checks the download, because it does not come from Maven, and picks the libraries for Android. */
val unpackLiteRtLm by tasks.registering(Sync::class) {
    val zip = files(liteRtLm)
    from(zip.elements.map { it.map(::zipTree) })
    include("include/*.h", "lib/android_*/*.so", "LICENSE")
    eachFile { path = path.replace("android_arm64", "arm64-v8a").replace("android_x86_64", "x86_64") }
    includeEmptyDirs = false
    into(liteRtLmDir)
    doFirst {
        val digest = MessageDigest.getInstance("SHA-256")
        zip.singleFile.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            generateSequence { input.read(buffer).takeIf { it > 0 } }.forEach { digest.update(buffer, 0, it) }
        }
        val found = digest.digest().joinToString("") { "%02x".format(it) }
        check(found == "798d425d570e70a2d505e64e22658cd7791cbc449259e2b40b15c0268faf03b7") {
            "The LiteRT-LM download is damaged or was replaced: $found"
        }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake")) dependsOn(unpackLiteRtLm)
}
