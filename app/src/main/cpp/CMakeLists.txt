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

add_library(llamajni SHARED llama-jni.cpp)

find_library(log-lib log)

target_link_libraries(llamajni llama ggml android ${log-lib})
