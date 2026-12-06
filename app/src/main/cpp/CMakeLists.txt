cmake_minimum_required(VERSION 3.22.1)
project(llamajni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp is fetched into this directory by scripts/fetch_llama_cpp.sh.
if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp is missing. Run scripts/fetch_llama_cpp.sh before building.")
endif()

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp build-llama)

set(LLAMAJNI_SOURCES llama-jni.cpp)
if(GGML_VULKAN)
    # This safe Vulkan 1.0/1.1 probe is compiled only into the GPU APK. The CPU
    # APK neither ships Vulkan code nor needs Vulkan headers.
    list(APPEND LLAMAJNI_SOURCES vulkan-probe.cpp)
endif()

add_library(llamajni SHARED ${LLAMAJNI_SOURCES})

find_library(log-lib log)
target_link_libraries(llamajni llama ggml android ${log-lib})

if(GGML_VULKAN)
    find_library(dl-lib dl)
    target_include_directories(llamajni PRIVATE ${Vulkan_INCLUDE_DIR})
    target_link_libraries(llamajni ${dl-lib})
endif()
