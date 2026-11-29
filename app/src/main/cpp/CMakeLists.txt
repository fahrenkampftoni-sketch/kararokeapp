cmake_minimum_required(VERSION 3.22.1)
project(goldkehle CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(goldkehle SHARED engine.cpp)
target_compile_options(goldkehle PRIVATE -O2 -Wall)
target_link_libraries(goldkehle aaudio log)
# 16-KB-Seitengröße (Android 15+)
target_link_options(goldkehle PRIVATE "-Wl,-z,max-page-size=16384")
