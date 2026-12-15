cmake_minimum_required(VERSION 3.22.1)
project("facedetectdemo")

# 1. 暴力指定头文件所在路径（解决代码标红）
include_directories(${CMAKE_SOURCE_DIR}/../jni/ncnn-20261020-android-vulkan/${ANDROID_ABI}/include)

# 2. 使用官方脚本寻找静态库并自动处理依赖
set(ncnn_DIR "${CMAKE_SOURCE_DIR}/../jni/ncnn-20261020-android-vulkan/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

# 3. 编译原生库
add_library(native-lib SHARED
        native-lib.cpp
        scrfd.cpp        # <--- 加上这一行
        liveness.cpp
        facerec.cpp
        jni_liveness.cpp
)

# 4. 链接库
target_link_libraries(
        native-lib
        ncnn
        android
        log
        jnigraphics
)

# 强制使用 C++17 标准编译
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -std=c++17")