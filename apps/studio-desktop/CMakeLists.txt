cmake_minimum_required(VERSION 3.22)
project(chartune-studio LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_AUTOMOC ON)

# MapLibre Native is the locked map stack (SPEC section 2), but it is
# an optional build-time dependency: with this OFF (the default) the
# built-in vector canvas adapter renders the map, so Studio compiles
# and runs without a MapLibre SDK install. Business code only ever
# talks to the MapAdapter interface either way.
option(CTUNE_STUDIO_WITH_MAPLIBRE
       "Render the map with MapLibre Native instead of the built-in canvas"
       OFF)
option(CTUNE_STUDIO_DEPLOY_QT "Deploy the Qt runtime and QML imports" OFF)

find_package(Qt6 6.5 REQUIRED COMPONENTS Quick QuickControls2)

# Shared core engine; Studio includes ctune_api.h directly (SPEC 2).
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../core/libctune
                 ${CMAKE_CURRENT_BINARY_DIR}/libctune)

qt_add_executable(chartune-studio
    src/main.cpp
    src/CanvasMapAdapter.cpp
    src/DemoProject.cpp
    src/DemoStems.cpp
    src/PackageExporter.cpp
    src/ScoreLint.cpp
    src/ScoreRouteGeometry.h
    src/StudioController.cpp
)

qt_add_resources(chartune-studio "demo_score"
    PREFIX "/"
    FILES demo/score.json
)

qt_add_qml_module(chartune-studio
    URI Chartune.Studio
    VERSION 1.0
    RESOURCE_PREFIX /qt/qml
    QML_FILES qml/Main.qml qml/TriggerConditionsDialog.qml
)

# The editor uses libctune's order-preserving JSON parser for legacy scores.
target_include_directories(chartune-studio PRIVATE src ../../core/libctune/src)
target_link_libraries(chartune-studio PRIVATE
    Qt6::Quick
    Qt6::QuickControls2
    ctune
)

include(GNUInstallDirs)
install(TARGETS chartune-studio RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR})
if(CTUNE_STUDIO_DEPLOY_QT)
    if(NOT CMAKE_SYSTEM_NAME STREQUAL "Linux" OR Qt6_VERSION VERSION_LESS 6.8)
        message(FATAL_ERROR "Studio runtime deployment requires Qt 6.8+ on Linux")
    endif()
    set_target_properties(chartune-studio PROPERTIES
        INSTALL_RPATH "$ORIGIN/../${CMAKE_INSTALL_LIBDIR}"
    )
    qt_generate_deploy_qml_app_script(
        TARGET chartune-studio
        OUTPUT_SCRIPT studio_deploy_script
    )
    install(SCRIPT "${studio_deploy_script}")
endif()

if(CTUNE_STUDIO_WITH_MAPLIBRE)
    # Requires the MapLibre Native Qt bindings (QMapLibre) on
    # CMAKE_PREFIX_PATH. Only MapLibreMapAdapter (added with that
    # build) may include MapLibre headers; nothing else changes.
    find_package(QMapLibre REQUIRED)
    target_compile_definitions(chartune-studio
                               PRIVATE CTUNE_STUDIO_WITH_MAPLIBRE=1)
    target_link_libraries(chartune-studio PRIVATE QMapLibre::QMapLibre)
endif()

if(MSVC)
    target_compile_options(chartune-studio PRIVATE /W4)
else()
    target_compile_options(chartune-studio PRIVATE -Wall -Wextra)
endif()
