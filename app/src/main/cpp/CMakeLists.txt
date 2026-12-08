cmake_minimum_required(VERSION 3.22)
project(gdv2 C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ROOT ${CMAKE_CURRENT_LIST_DIR}/../../../..)
set(LLAMA_DIR ${ROOT}/third_party/llama.cpp)

# llama.cpp: build only the libraries this app calls (llama, mtmd, ggml and its backends).
set(BUILD_SHARED_LIBS     ON  CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD      ON  CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL         OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO            OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE           OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE        OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)   # backends are separate .so files, loaded at run time
set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)   # one CPU build per ISA level; the best one is picked on the device

if (ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    set(GGML_OPENMP       ON CACHE BOOL "" FORCE)

    # Adreno GPU backend. Linked against the Khronos ICD loader built here; the APK leaves that library out
    # (see packaging.jniLibs.excludes) so the phone's /vendor libOpenCL.so is used instead.
    set(GGML_OPENCL                  ON  CACHE BOOL "" FORCE)
    set(GGML_OPENCL_EMBED_KERNELS    ON  CACHE BOOL "" FORCE)
    set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
    set(OPENCL_ICD_LOADER_HEADERS_DIR ${ROOT}/third_party/OpenCL-Headers CACHE PATH "" FORCE)
    set(OPENCL_ICD_LOADER_BUILD_TESTING OFF CACHE BOOL "" FORCE)
    set(ENABLE_OPENCL_LAYERS OFF CACHE BOOL "" FORCE)
    add_subdirectory(${ROOT}/third_party/OpenCL-ICD-Loader opencl-icd-loader EXCLUDE_FROM_ALL)
    set(OpenCL_INCLUDE_DIR ${ROOT}/third_party/OpenCL-Headers CACHE PATH "" FORCE)
    set(OpenCL_LIBRARY OpenCL CACHE STRING "" FORCE)
else()
    set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP       OFF CACHE BOOL "" FORCE)
    set(GGML_OPENCL       OFF CACHE BOOL "" FORCE)
endif()

add_subdirectory(${LLAMA_DIR} llama.cpp)

add_library(gdv2 SHARED docling_jni.cpp docling_engine.cpp)
target_include_directories(gdv2 PRIVATE ${CMAKE_CURRENT_LIST_DIR} ${LLAMA_DIR}/tools/mtmd)
target_link_libraries(gdv2 PRIVATE llama mtmd ggml android log jnigraphics)
