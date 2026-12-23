cmake_minimum_required(VERSION 3.22.1)
project(nova_llama_jni LANGUAGES C CXX)

include(FetchContent)

# Pinned upstream revision for reproducible builds. Model weights are never vendored.
set(NOVA_LLAMA_CPP_REV "5fa6accd3629373f178852be484939ba7358c306")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG ${NOVA_LLAMA_CPP_REV}
    GIT_SHALLOW FALSE
)
FetchContent_MakeAvailable(llama_cpp)

add_library(nova_llama SHARED llama_jni.cpp)
target_compile_features(nova_llama PRIVATE cxx_std_17)
target_compile_options(nova_llama PRIVATE -O3 -fno-exceptions)
target_link_libraries(nova_llama PRIVATE llama android log)
