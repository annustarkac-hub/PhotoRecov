# Android (NDK) build of the native recovery engine: libphoenix.so
cmake_minimum_required(VERSION 3.22.1)
project(phoenix CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

file(GLOB ENGINE_SOURCES CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/phoenix/*.cpp)
add_library(phoenix SHARED ${ENGINE_SOURCES} ${CMAKE_CURRENT_SOURCE_DIR}/jni/jni_bridge.cpp)
target_include_directories(phoenix PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/phoenix)
target_compile_options(phoenix PRIVATE -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden
        $<$<CONFIG:Release>:-O2>)
# 16 KB page-size compatibility (required for Android 15+ devices with 16 KB pages).
target_link_options(phoenix PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--gc-sections")
find_library(log-lib log)
target_link_libraries(phoenix ${log-lib})
