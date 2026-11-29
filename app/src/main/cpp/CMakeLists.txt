cmake_minimum_required(VERSION 3.22.1)
project(livesing)

find_package(oboe REQUIRED CONFIG)

add_library(livesing SHARED engine.cpp)
target_link_libraries(livesing oboe::oboe log)
