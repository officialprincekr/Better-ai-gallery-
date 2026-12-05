plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableVulkan = (project.findProperty("enableVulkan")?.toString() ?: "false").toBoolean()
val vulkanGlslc = project.findProperty("vulkanGlslc")?.toString()?.takeIf { it.isNotBlank() }
val vulkanIncludeDir = project.findProperty("vulkanIncludeDir")?.toString()?.takeIf { it.isNotBlank() }

android {
    namespace = "com.orimind.gguflite"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.orimind.gguflite"
        minSdk = 26
        // Android 15 edge-to-edge enforcement interferes with adjustResize. Target 34
        // until the UI migrates to edge-to-edge insets; Android 8+ still installs it.
        targetSdk = 34
        versionCode = 5
        versionName = "1.1.0"
        buildConfigField("boolean", "VULKAN_COMPILED", enableVulkan.toString())

        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake {
                val args = mutableListOf(
                    "-DGGML_VULKAN=${if (enableVulkan) "ON" else "OFF"}",
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_OPENMP=OFF",
                    "-DGGML_BACKEND_DL=OFF",
                    "-DBUILD_SHARED_LIBS=OFF",
                    "-DCMAKE_POSITION_INDEPENDENT_CODE=ON",
                    "-DLLAMA_CURL=OFF",
                    "-DLLAMA_BUILD_COMMON=OFF",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_SERVER=OFF",
                    // Static STL removes a common Android linker failure:
                    // libgguflite.so no longer depends on libc++_shared.so.
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release"
                )
                if (enableVulkan && vulkanGlslc != null)
                    args += "-DVulkan_GLSLC_EXECUTABLE=$vulkanGlslc"
                if (enableVulkan && vulkanIncludeDir != null)
                    args += "-DVulkan_INCLUDE_DIR=$vulkanIncludeDir"
                arguments += args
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
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true; buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
