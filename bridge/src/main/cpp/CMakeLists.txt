cmake_minimum_required(VERSION 3.22.1)
project(nyawitersmbg_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ADRENOTOOLS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/libadrenotools")
add_subdirectory("${ADRENOTOOLS_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/adrenotools_build")

find_package(bytehook REQUIRED CONFIG)
find_package(shadowhook REQUIRED CONFIG)

add_library(nyawitersmbg_bridge SHARED
    bridge.cpp
    hooks.cpp
    plt_hook.cpp
)

target_include_directories(nyawitersmbg_bridge PRIVATE
    "${ADRENOTOOLS_DIR}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_options(nyawitersmbg_bridge PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(nyawitersmbg_bridge PRIVATE
    adrenotools
    bytehook::bytehook
    shadowhook::shadowhook
    android
    log
    dl
)

# Zygisk module is a separate shared object; it does not link app-only hook libraries.
add_library(nyawitersmbg_zygisk SHARED
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../zygisk/native/zygisk_module.cpp
)
target_include_directories(nyawitersmbg_zygisk PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../zygisk/include
)
target_compile_options(nyawitersmbg_zygisk PRIVATE -fvisibility=hidden)
target_link_options(nyawitersmbg_zygisk PRIVATE "-Wl,-z,max-page-size=16384")
target_include_directories(nyawitersmbg_zygisk PRIVATE "${ADRENOTOOLS_DIR}/include")
target_link_libraries(nyawitersmbg_zygisk PRIVATE adrenotools android log dl)
