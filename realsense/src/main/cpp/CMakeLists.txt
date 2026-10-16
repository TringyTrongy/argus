# libsago_realsense: Intel's librealsense 2.50 (built here from third_party/librealsense, fetched by
# scripts/fetch-deps.ps1) linked statically into one small JNI library for Sago.
cmake_minimum_required(VERSION 3.22)
project(sago_realsense LANGUAGES C CXX)

# Optimised even in debug builds: unpacking, colourising and aligning frames at -O0 can't keep up
# with 30 frames a second. Compile options come after the per-config flags, so -O2 wins over -O0.
add_compile_options(-O2)
# NDEBUG also silences librealsense's debug logging, which on Android writes several lines to logcat
# for every frame (src/easyloggingpp.h): at 30 frames a second it crowded out Sago's own log.
add_compile_definitions(NDEBUG)

# The Android USB backend: librealsense talks to the camera over the file descriptor Android's
# UsbManager hands Sago, so no root and no kernel driver.
set(FORCE_RSUSB_BACKEND ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_GRAPHICAL_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_GLSL_EXTENSIONS OFF CACHE BOOL "" FORCE)
set(BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(BUILD_UNIT_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_WITH_TM2 OFF CACHE BOOL "" FORCE)
set(BUILD_WITH_OPENMP OFF CACHE BOOL "" FORCE)
set(BUILD_NETWORK_DEVICE OFF CACHE BOOL "" FORCE)
set(IMPORT_DEPTH_CAM_FW OFF CACHE BOOL "" FORCE)
set(CHECK_FOR_UPDATES OFF CACHE BOOL "" FORCE)
set(ENABLE_CCACHE OFF CACHE BOOL "" FORCE)

add_subdirectory(${LIBREALSENSE_DIR} librealsense)

add_library(sago_realsense SHARED realsense.cpp)
target_compile_features(sago_realsense PRIVATE cxx_std_17)
target_compile_options(sago_realsense PRIVATE -Wall -fexceptions -frtti)
target_link_libraries(sago_realsense PRIVATE realsense2 android log)
