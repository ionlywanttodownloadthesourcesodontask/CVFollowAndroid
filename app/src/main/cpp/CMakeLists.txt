cmake_minimum_required(VERSION 3.22)
project(robofollow_native C)

file(GLOB APRILTAG_SRC
        ${CMAKE_CURRENT_SOURCE_DIR}/apriltag/*.c
        ${CMAKE_CURRENT_SOURCE_DIR}/apriltag/common/*.c)

add_library(robofollow_native SHARED apriltag_jni.c ${APRILTAG_SRC})
target_include_directories(robofollow_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/apriltag)

# Always optimise, even in debug builds: debug APKs are what get installed on the phone, and
# unoptimised AprilTag runs several times slower. -w silences warnings in the vendored code.
target_compile_options(robofollow_native PRIVATE -O3 -w)
target_link_libraries(robofollow_native log m)
