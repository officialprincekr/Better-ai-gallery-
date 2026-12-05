plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableVulkan: Boolean = (project.findProperty("enableVulkan")?.toString() ?: "true").toBoolean()
val vulkanGlslc: String? = project.findProperty("vulkanGlslc")?.toString()?.takeIf { it.isNotBlank() }
val vulkanIncludeDir: String? = project.findProperty("vulkanIncludeDir")?.toString()?.takeIf { it.isNotBlank() }
val includeX86_64: Boolean = (project.findProperty("includeX86_64")?.toString() ?: "false").toBoolean()

android {
    namespace = "com.orimind.gguflite"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.orimind.gguflite"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("boolean", "VULKAN_COMPILED", enableVulkan.toString())

        ndk {
            abiFilters += buildList {
                add("arm64-v8a")
                if (includeX86_64) add("x86_64")
            }
        }

        externalNativeBuild {
            cmake {
                val cmakeArgs = mutableListOf(
                    "-DGGML_VULKAN=${if (enableVulkan) "ON" else "OFF"}",
                    "-DGGML_OPENMP=OFF",
                    "-DGGML_BACKEND_DL=OFF",
                    "-DBUILD_SHARED_LIBS=OFF",
                    "-DLLAMA_CURL=OFF",
                    "-DLLAMA_BUILD_COMMON=OFF",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_SERVER=OFF",
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release"
                )
                if (enableVulkan && vulkanGlslc != null) {
                    cmakeArgs += "-DVulkan_GLSLC_EXECUTABLE=$vulkanGlslc"
                }
                if (enableVulkan && vulkanIncludeDir != null) {
                    cmakeArgs += "-DVulkan_INCLUDE_DIR=$vulkanIncludeDir"
                }
                arguments += cmakeArgs
                cppFlags += listOf("-std=c++17", "-fexceptions", "-frtti")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // Debug-signed for direct sideloading; replace with your keystore for Play Store release.
            signingConfig = signingConfigs.getByName("debug")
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
        viewBinding = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
