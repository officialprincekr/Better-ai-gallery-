cmake_minimum_required(VERSION 3.22.1)
project(gguflite LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp is cloned into this folder by the CI workflow.
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp build-llama)

add_library(gguflite SHARED llama-jni.cpp)
find_library(log-lib log)

target_link_libraries(gguflite llama ggml android ${log-lib})
