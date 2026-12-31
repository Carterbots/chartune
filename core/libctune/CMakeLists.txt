cmake_minimum_required(VERSION 3.22)
project(libctune LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(CTUNE_WITH_MINIAUDIO "Decode stems and play back via miniaudio" ON)
option(CTUNE_WITH_OBOE "Use Oboe for Android playback (miniaudio still decodes)" OFF)
option(CTUNE_BUILD_TESTS "Build libctune unit tests" OFF)

add_library(ctune STATIC
    src/ctune_api.cpp
    src/astro/suncalc.cpp
    src/scheduler/json.cpp
    src/scheduler/scene.cpp
    src/scheduler/scheduler.cpp
    src/scheduler/route_guidance.cpp
    src/scheduler/package.cpp
    src/audio/bounce.cpp
)
target_include_directories(ctune
    PUBLIC include
    PRIVATE src
)
if(MSVC)
    target_compile_options(ctune PRIVATE /W4)
else()
    target_compile_options(ctune PRIVATE -Wall -Wextra)
endif()

if(CTUNE_WITH_MINIAUDIO)
    include(FetchContent)
    FetchContent_Declare(miniaudio
        URL https://codeload.github.com/mackron/miniaudio/tar.gz/refs/tags/0.11.22
        URL_HASH SHA256=bcb07bfb27e6fa94d34da73ba2d5642d4940b208ec2a660dbf4e52e6b7cd492f
        SOURCE_SUBDIR extras
    )
    FetchContent_MakeAvailable(miniaudio)
    target_sources(ctune PRIVATE src/audio/miniaudio_impl.c src/audio/stem_source_miniaudio.cpp)
    target_include_directories(ctune SYSTEM PRIVATE ${miniaudio_SOURCE_DIR})
    if(CTUNE_WITH_OBOE)
        target_compile_definitions(ctune PRIVATE MA_NO_DEVICE_IO)
        FetchContent_Declare(oboe
            URL https://codeload.github.com/google/oboe/tar.gz/refs/tags/1.9.3
            URL_HASH SHA256=9d2486b74bd396d9d9112625077d5eb656fd6942392dc25ebf222b184ff4eb61
        )
        FetchContent_MakeAvailable(oboe)
        target_sources(ctune PRIVATE src/audio/device_oboe.cpp)
        target_link_libraries(ctune PUBLIC oboe)
    else()
        target_sources(ctune PRIVATE src/audio/device_miniaudio.cpp)
    endif()
    if(APPLE)
        target_link_libraries(ctune PUBLIC
            "-framework CoreAudio" "-framework AudioToolbox"
            "-framework CoreFoundation")
    elseif(UNIX AND NOT ANDROID)
        target_link_libraries(ctune PUBLIC dl pthread m)
    endif()
else()
    target_sources(ctune PRIVATE src/audio/audio_stub.cpp)
endif()

if(CTUNE_BUILD_TESTS)
    enable_testing()
    add_executable(ctune_tests
        tests/test_main.cpp
        tests/test_suncalc.cpp
        tests/test_scene.cpp
        tests/test_package.cpp
    )
    target_include_directories(ctune_tests PRIVATE src)
    if(CTUNE_WITH_MINIAUDIO)
        target_compile_definitions(ctune_tests PRIVATE
            CTUNE_TEST_VORBIS_FILE="${miniaudio_SOURCE_DIR}/data/48000-stereo.ogg")
    endif()
    target_link_libraries(ctune_tests PRIVATE ctune)
    add_test(NAME ctune_tests COMMAND ctune_tests)
endif()
