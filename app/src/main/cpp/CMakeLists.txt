cmake_minimum_required(VERSION 3.22.1)
project("clonespace" LANGUAGES C CXX)

add_library(
    clonespace
    SHARED
    plt_hook.cpp
    io_redirect.cpp
    fault_monitor.cpp
    jni_bridge.cpp
)

target_compile_features(clonespace PRIVATE cxx_std_17)
target_compile_options(clonespace PRIVATE
    -O2
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)
target_link_options(clonespace PRIVATE -Wl,-z,max-page-size=16384)

find_library(log-lib log)
target_link_libraries(clonespace PRIVATE ${log-lib} dl)
