cmake_minimum_required(VERSION 3.22.1)
project(linx_engine LANGUAGES C CXX)

add_library(linx_engine SHARED
    linx_probe.cpp
    linx_pty.cpp
    linx_surface.cpp
    linx_audio.cpp
)

target_include_directories(linx_engine PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/linx-audio
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/linx-surface
)
target_compile_options(linx_engine PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
target_link_options(linx_engine PRIVATE -Wl,-z,max-page-size=16384)

find_library(log-lib log)
find_library(android-lib android)
find_library(aaudio-lib aaudio)
find_library(jnigraphics-lib jnigraphics)
find_library(egl-lib EGL)
find_library(gles3-lib GLESv3)

target_link_libraries(linx_engine
    ${log-lib}
    ${android-lib}
    ${aaudio-lib}
    ${jnigraphics-lib}
    ${egl-lib}
    ${gles3-lib}
    dl
)
