# Desktop harness: runs the app's native engine (app/src/main/cpp/docling_engine.cpp) on a PNG page.
cmake_minimum_required(VERSION 3.22)
project(gdv2-desktop CXX C)
set(CMAKE_CXX_STANDARD 17)

set(LLAMA_DIR ${CMAKE_CURRENT_LIST_DIR}/../../third_party/llama.cpp)
set(ENGINE_DIR ${CMAKE_CURRENT_LIST_DIR}/../../app/src/main/cpp)

# Build only the libraries the engine links against.
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD     ON  CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO           OFF CACHE BOOL "" FORCE)
add_subdirectory(${LLAMA_DIR} llama.cpp)

add_executable(gdv2-convert main.cpp ${ENGINE_DIR}/docling_engine.cpp)
target_include_directories(gdv2-convert PRIVATE ${ENGINE_DIR} ${LLAMA_DIR}/tools/mtmd ${LLAMA_DIR}/vendor)
target_link_libraries(gdv2-convert PRIVATE llama mtmd)
