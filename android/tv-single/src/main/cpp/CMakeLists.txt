cmake_minimum_required(VERSION 3.22)
project("mpvbridge" LANGUAGES C CXX)

# mpv/client.h 与 libavcodec/jni.h 位于 cpp/include/
set(MPV_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/include" CACHE PATH "mpv/jni header dir")

# libmpv.so 及其 FFmpeg 共享库依赖由 GitHub Actions workflow 从 mpv 开源源码
# 编译后放入 jniLibs/<abi>/；av_jni_set_java_vm 由 libavcodec.so 提供。
set(MPV_LIB_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
set(MPV_LIB "${MPV_LIB_DIR}/libmpv.so")
set(AVCODEC_LIB "${MPV_LIB_DIR}/libavcodec.so")

add_library(mpvbridge SHARED
    mpv_bridge.cpp
)

target_include_directories(mpvbridge PRIVATE
    ${MPV_INCLUDE_DIR}
)

add_library(libmpv SHARED IMPORTED)
set_target_properties(libmpv PROPERTIES IMPORTED_LOCATION ${MPV_LIB})

add_library(libavcodec SHARED IMPORTED)
set_target_properties(libavcodec PROPERTIES IMPORTED_LOCATION ${AVCODEC_LIB})

target_link_libraries(mpvbridge
    libmpv
    libavcodec
    android
    log
)
