plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableVulkan = (project.findProperty("enableVulkan")?.toString() ?: "false").toBoolean()
val vulkanGlslc = project.findProperty("vulkanGlslc")?.toString()?.takeIf { it.isNotBlank() }
val vulkanIncludeDir = project.findProperty("vulkanIncludeDir")?.toString()?.takeIf { it.isNotBlank() }
// Directory holding SPIRV-HeadersConfig.cmake. ggml-vulkan (llama.cpp v1.1.1)
// calls find_package(SPIRV-Headers CONFIG REQUIRED); without this it fails at
// configure time before a single file compiles.
val vulkanSpirvDir = project.findProperty("vulkanSpirvDir")?.toString()?.takeIf { it.isNotBlank() }
// vkGetPhysicalDeviceFeatures2 is Vulkan 1.1 core, exported by the NDK's
// libvulkan.so stub only from API 29. The API-26 stub lacks it, which caused
// "ld.lld: error: undefined symbol: vkGetPhysicalDeviceFeatures2".
val vulkanLibrary = project.findProperty("vulkanLibrary")?.toString()?.takeIf { it.isNotBlank() }
val abisProp = project.findProperty("abis")?.toString()?.takeIf { it.isNotBlank() }
    ?: if (enableVulkan) "arm64-v8a" else "arm64-v8a,x86_64"
val abiList = abisProp.split(",").map { it.trim() }.filter { it.isNotEmpty() }

// CPU APK: Android 8+ (API 26).
// GPU APK: Android 10+ (API 29). It links Vulkan 1.1 symbols that Android 8/9
// do not export, so a lower minSdk would let it install and then crash at
// System.loadLibrary. ggml-vulkan also requires Vulkan 1.2 at runtime.
val appMinSdk = if (enableVulkan) 29 else 26

android {
    namespace = "com.localmind.app"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.localmind.app"
        minSdk = appMinSdk
        targetSdk = 35
        versionCode = 200
        versionName = "2.0.0"

        buildConfigField("boolean", "VULKAN_COMPILED", enableVulkan.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters.clear(); abiFilters += abiList }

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
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release"
                )
                if (enableVulkan && vulkanGlslc != null)
                    args += "-DVulkan_GLSLC_EXECUTABLE=$vulkanGlslc"
                if (enableVulkan && vulkanIncludeDir != null)
                    args += "-DVulkan_INCLUDE_DIR=$vulkanIncludeDir"
                if (enableVulkan && vulkanSpirvDir != null)
                    args += "-DSPIRV-Headers_DIR=$vulkanSpirvDir"
                // Explicit API-29 stub, so FindVulkan cannot pick a stale
                // cached API-26 path.
                if (enableVulkan && vulkanLibrary != null)
                    args += "-DVulkan_LIBRARY=$vulkanLibrary"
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
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
