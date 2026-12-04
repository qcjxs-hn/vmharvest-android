cmake_minimum_required(VERSION 3.22.1)

project(vmharvest_native LANGUAGES C)

add_library(uinput_touch SHARED uinput_touch.c)

target_compile_options(uinput_touch PRIVATE -Wall -Wextra -O2)

# Only the NDK libc and liblog are needed; no STL, no exceptions.
find_library(log-lib log)
target_link_libraries(uinput_touch ${log-lib})
