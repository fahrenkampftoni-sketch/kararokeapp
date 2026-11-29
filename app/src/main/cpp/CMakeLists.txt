cmake_minimum_required(VERSION 3.22.1)
project(karaokemic CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(karaokemic SHARED engine.cpp)
target_compile_options(karaokemic PRIVATE -O2 -Wall)
target_link_libraries(karaokemic aaudio log)
# 16-KB-Seitengröße (Android 15+)
target_link_options(karaokemic PRIVATE "-Wl,-z,max-page-size=16384")
