# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

cmake_minimum_required(VERSION 3.22)
project(shelf C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_VISIBILITY_PRESET hidden)
add_compile_definitions(_GNU_SOURCE)

# CMake ignores these variables when it builds for another system.
separate_arguments(COMPILER_FLAGS NATIVE_COMMAND "$ENV{CFLAGS}")
separate_arguments(LINKER_FLAGS NATIVE_COMMAND "$ENV{LDFLAGS}")
add_compile_options(-O2 -g0 ${COMPILER_FLAGS})
add_link_options(${LINKER_FLAGS})

# No engine uses every helper in engine.h.
set(STRICT -Wall -Wextra -Werror -Wno-unused-function)

add_library(shelf SHARED jni.c dispatch.c)
target_compile_options(shelf PRIVATE ${STRICT})
target_link_libraries(shelf PRIVATE m)
target_link_options(shelf PRIVATE -Wl,--gc-sections)
if(NOT COMPILER_FLAGS MATCHES "(^|;)-g")
    target_link_options(shelf PRIVATE -s)
endif()

file(GLOB ARCHIVE_SOURCES libarchive/*.c)
add_library(archive STATIC ${ARCHIVE_SOURCES})
target_include_directories(archive PUBLIC libarchive)
target_compile_definitions(archive PRIVATE
    __LIBARCHIVE_BUILD PLATFORM_CONFIG_H="android.h")
target_compile_options(archive PRIVATE -w -ffunction-sections -fdata-sections)
target_link_libraries(archive PRIVATE z)
target_link_libraries(shelf PRIVATE archive)

function(engine_variant prefix)
    add_library(engine_${prefix} OBJECT speaker.c pocket.c whisper.c translator.c)
    target_compile_definitions(engine_${prefix} PRIVATE VARIANT=${prefix}_)
    target_compile_options(engine_${prefix} PRIVATE ${STRICT} ${ARGN})
    target_link_libraries(shelf PRIVATE engine_${prefix})
endfunction()

engine_variant(base)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    engine_variant(dot -march=armv8.2-a+dotprod)
endif()
