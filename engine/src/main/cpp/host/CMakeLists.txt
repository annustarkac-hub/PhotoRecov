# Host (desktop Linux/macOS) build of the native engine: CLI for benchmarking + native unit tests.
#   cmake -S engine/src/main/cpp/host -B build/native -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo
#   cmake --build build/native && ctest --test-dir build/native --output-on-failure
cmake_minimum_required(VERSION 3.18)
project(phoenix_host CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
option(PHOENIX_SANITIZE "Build with ASan + UBSan" OFF)

set(ENGINE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../phoenix)
file(GLOB ENGINE_SOURCES CONFIGURE_DEPENDS ${ENGINE_DIR}/*.cpp)
add_library(phoenix_engine STATIC ${ENGINE_SOURCES})
target_include_directories(phoenix_engine PUBLIC ${ENGINE_DIR})
target_compile_options(phoenix_engine PRIVATE -Wall -Wextra -Wno-unused-parameter)
find_package(Threads REQUIRED)
target_link_libraries(phoenix_engine PUBLIC Threads::Threads)

if (PHOENIX_SANITIZE)
  add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer)
  add_link_options(-fsanitize=address,undefined)
  target_compile_options(phoenix_engine PRIVATE -fsanitize=address,undefined -fno-omit-frame-pointer)
  target_link_options(phoenix_engine PUBLIC -fsanitize=address,undefined)
endif()

add_executable(phoenix-cli cli.cpp)
target_link_libraries(phoenix-cli phoenix_engine)

add_executable(phoenix-tests ${CMAKE_CURRENT_SOURCE_DIR}/../../../test/native/tests.cpp)
target_link_libraries(phoenix-tests phoenix_engine)
target_compile_definitions(phoenix-tests PRIVATE
  FIXTURE_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../../../test/fixtures")

enable_testing()
add_test(NAME validators COMMAND phoenix-tests)
add_test(NAME filesystems COMMAND bash ${CMAKE_CURRENT_SOURCE_DIR}/../../../test/native/fs_test.sh
         $<TARGET_FILE:phoenix-cli> ${CMAKE_CURRENT_SOURCE_DIR}/../../../test/fixtures)
