cmake_minimum_required(VERSION 3.22)
project(ctune_jni LANGUAGES C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)

# Shared core: apps/walk-android/src/main/cpp -> repository root is
# five levels up. Android playback goes through Oboe while miniaudio
# still decodes .ogg/.wav stems (SPEC section 2).
set(CTUNE_WITH_MINIAUDIO ON CACHE BOOL "" FORCE)
set(CTUNE_WITH_OBOE ON CACHE BOOL "" FORCE)
set(CTUNE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory(
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/libctune
    ${CMAKE_CURRENT_BINARY_DIR}/libctune
)

add_library(ctune_jni SHARED jni_bridge.c)
target_include_directories(ctune_jni PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/libctune/include
)
target_compile_options(ctune_jni PRIVATE -Wall -Wextra)
target_link_libraries(ctune_jni PRIVATE ctune android log)
