cmake_minimum_required(VERSION 3.22.1)
project(voicemorph LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

add_library(voicemorph SHARED engine.cpp)
target_compile_options(voicemorph PRIVATE -O3 -fvisibility=hidden -Wall)
target_link_libraries(voicemorph PRIVATE oboe::oboe log)
# Android 15+ devices may use 16 KB memory pages.
target_link_options(voicemorph PRIVATE -Wl,-z,max-page-size=16384)
