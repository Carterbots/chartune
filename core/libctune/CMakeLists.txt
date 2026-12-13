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
        URL https://github.com/mackron/miniaudio/archive/refs/heads/master.tar.gz
    )
    FetchContent_MakeAvailable(miniaudio)
    target_sources(ctune PRIVATE src/audio/stem_source_miniaudio.cpp)
    target_include_directories(ctune PRIVATE ${miniaudio_SOURCE_DIR})
    if(CTUNE_WITH_OBOE)
        FetchContent_Declare(oboe
            URL https://github.com/google/oboe/archive/refs/tags/1.9.3.tar.gz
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
    target_link_libraries(ctune_tests PRIVATE ctune)
    add_test(NAME ctune_tests COMMAND ctune_tests)
endif()
