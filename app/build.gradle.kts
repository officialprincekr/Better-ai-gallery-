plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableVulkan: Boolean = (project.findProperty("enableVulkan")?.toString() ?: "true").toBoolean()
val vulkanGlslc: String? = project.findProperty("vulkanGlslc")?.toString()?.takeIf { it.isNotBlank() }
val vulkanIncludeDir: String? = project.findProperty("vulkanIncludeDir")?.toString()?.takeIf { it.isNotBlank() }

android {
    namespace = "com.orimind.gguflite"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.orimind.gguflite"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.0.1"
        buildConfigField("boolean", "VULKAN_COMPILED", enableVulkan.toString())
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake {
                val args = mutableListOf(
                    "-DGGML_VULKAN=${if (enableVulkan) "ON" else "OFF"}",
                    // Portable arm64 build: runs on every 64-bit Android 8+ phone
                    "-DGGML_NATIVE=OFF",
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
                if (enableVulkan && vulkanGlslc != null) args += "-DVulkan_GLSLC_EXECUTABLE=$vulkanGlslc"
                if (enableVulkan && vulkanIncludeDir != null) args += "-DVulkan_INCLUDE_DIR=$vulkanIncludeDir"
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
    packaging { jniLibs { useLegacyPackaging = false } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
