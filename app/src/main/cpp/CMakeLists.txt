# CMakeLists.txt —— 软解兜底库（2026-12-14 第二版）
#
# 把 ffmpeg 的静态库链成一个 .so，并只保留 JNI 真正调用的符号。
# 关键：-Wl,--gc-sections + --exclude-libs 能把 13MB 静态库裁到 1MB 量级。
#
# 第二版相对第一版：
#   · 加了 h264 解码器（原来只有 hevc，H.264 片源报 code=-3）
#   · 加了 swscale（原来禁用，YUV→RGB 用手工 BT.709；现由 swscale 做完整
#     色彩转换，认 BT.601/709/2020 与 ICtCp，DoVi P5 不再整片绿）

cmake_minimum_required(VERSION 3.22.1)
project(mppffmpeg LANGUAGES C CXX)

# 路径：本文件在 app/src/main/cpp/，向上四级才到项目根
set(FFMPEG_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.tmp/ffmpeg-build/ffmpeg-6.1.1")

add_library(mppffmpeg SHARED
        ffmpeg_hevc_jni.cpp)

# **libavcodec 不能进 include path**（2026-12-12 最关键的坑）：
# ffmpeg 自带一个 `libavcodec/jni.h`（它自己的 Android JNI 工具头），
# 一旦 libavcodec 在搜索路径里，`#include <jni.h>` 会**命中它而不是 NDK 的 jni.h**，
# 于是 `JNIEnv` / `JNIEXPORT` / `jobject` 全部未定义，
# 报 `error: unknown type name 'JNIEXPORT'`。
# 头文件改用 "libavcodec/avcodec.h" 这类全路径（根目录在路径里，照样能找到）。
target_include_directories(mppffmpeg PRIVATE
        "${FFMPEG_ROOT}"
        "${FFMPEG_ROOT}/libavformat"
        "${FFMPEG_ROOT}/libavutil")

target_link_libraries(mppffmpeg
        "${FFMPEG_ROOT}/libavformat/libavformat.a"
        "${FFMPEG_ROOT}/libavcodec/libavcodec.a"
        "${FFMPEG_ROOT}/libavutil/libavutil.a"
        "${FFMPEG_ROOT}/libswscale/libswscale.a"
        z
        m
        log
        android)

target_compile_options(mppffmpeg PRIVATE
        -Os
        -fvisibility=hidden
        -ffunction-sections
        -fdata-sections)

# --gc-sections：丢掉没被引用的段（ffmpeg 静态库里 90% 以上的代码与此无关）
# --exclude-libs,ALL：把静态库里的符号隐藏，进一步利于裁剪
# -Wl,--hash-style=both：兼容老加载器
# **-Wl,-z,max-page-size=16384：16KB 页对齐**（2026-12-14，Android 16KB 页设备要求）
#
# 不加这一条时 LOAD 段对齐是 0x1000（4KB），装机后系统会弹：
#   「此应用不符合 16 KB 对齐要求。ELF 文件对齐检查失败」
#   并明确点名 libmppffmpeg.so: LOAD 区段未对齐。
#
# 这不是警告而已：16KB 页的 Android 15+ 设备（以及部分 OEM 的 14）在 4KB 对齐的
# .so 上会**加载失败或运行时崩溃**，属于必须修的问题。
# AGP 的 useLegacyPackaging=false 只保证 APK 内压缩方式，不保证 ELF 段对齐 ——
# 段对齐必须由链接器参数决定，所以写在这里。
target_link_options(mppffmpeg PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,--hash-style=both
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined)
