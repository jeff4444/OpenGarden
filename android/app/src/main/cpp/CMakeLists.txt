cmake_minimum_required(VERSION 3.22.1)

project("opengarden")
set(CMAKE_CXX_STANDARD 23)

add_library(hiddenapi SHARED
        hiddenapi.cpp
)

target_compile_options(hiddenapi PRIVATE
        -O2
        -fvisibility=hidden
)

target_link_options(hiddenapi PRIVATE
        -Wl,--strip-all
        -Wl,--gc-sections
)

target_link_libraries(hiddenapi
        android
        log
)
