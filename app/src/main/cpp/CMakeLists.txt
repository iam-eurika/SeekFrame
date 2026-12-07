# Lite search's native code, one library so the two share a C++ runtime:
#  - the JNI bridge to Cactus's runtime, for Mirage (the small vision model). libcactus.a and
#    cactus.h are fetched and checksummed by the downloadCactusRuntime Gradle task. Cactus ships
#    Android binaries for arm64 only, so other ABIs get a stub that reports "unavailable".
#  - the text encoder (int8 MiniLM), run straight from its ONNX file: see minilm/minilm.cpp.
cmake_minimum_required(VERSION 3.22.1)
project(seekframe_lite CXX)

add_library(seekframe_lite SHARED cactus_jni.cpp minilm_jni.cpp minilm/minilm.cpp)
target_compile_features(seekframe_lite PRIVATE cxx_std_17)
target_link_libraries(seekframe_lite log)
# Only the JNI entry points exported; unused code dropped.
target_compile_options(seekframe_lite PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
# The encoder is always optimised: a debug build's -O0 would make every search several times slower.
set_source_files_properties(minilm/minilm.cpp PROPERTIES COMPILE_OPTIONS "-O3")
# 16 KB pages (Android 15+), no executable stack.
target_link_options(seekframe_lite PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,noexecstack" "-Wl,--gc-sections")

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(CACTUS_DIR ${CMAKE_CURRENT_SOURCE_DIR}/cactus/arm64-v8a)
    add_library(cactus STATIC IMPORTED)
    set_target_properties(cactus PROPERTIES IMPORTED_LOCATION ${CACTUS_DIR}/libcactus.a)
    target_include_directories(seekframe_lite PRIVATE ${CACTUS_DIR})
    target_compile_definitions(seekframe_lite PRIVATE SEEKFRAME_HAS_CACTUS=1)
    # The runtime uses C++ threads, exceptions and libm; keep its symbols out of our exports.
    target_link_libraries(seekframe_lite cactus m)
    target_link_options(seekframe_lite PRIVATE "-Wl,--exclude-libs,ALL")
endif()
