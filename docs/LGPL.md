# LGPL 合规说明

本应用包含以 **GNU 宽通用公共许可证第 2.1 版（LGPL-2.1+）** 授权的组件。本文件说明这些组件是什么、它们如何被集成，以及你如何修改并重新链接它们。

适用对象：下载 APK 的用户、二次分发的第三方、以及想自行构建的同学。

---

## 一、包含哪些 LGPL 组件

| 组件 | 版本 | 许可证 | 在 APK 中的形态 |
|---|---|---|---|
| FFmpeg 音频解码 | 6.1.1 | LGPL-2.1+（未启用任何 GPL 组件） | 静态链接进 `lib/arm64-v8a/libffmpegJNI.so` |
| FFmpeg 缩略图取帧 | 6.1.1 | LGPL-2.1+（未启用任何 GPL 组件） | 静态链接进 `lib/arm64-v8a/libmppffmpeg.so` |

两份 FFmpeg 独立编译、互不复用：前者为系统缺少解码器的音轨（AAC / AC3 / E-AC3 / DTS / TrueHD / MLP / FLAC）兜底，后者为系统取不出画面的片源兜底解码一帧缩略图（不参与视频播放解码）。configure 均未启用 `--enable-gpl`，也未引入任何 GPL 组件，因此 APK 整体仍可按 MIT 分发。

libass 采用 **ISC** 许可（见 `assets/licenses/libass-ISC.txt`），不属于 LGPL 组件；其用途是 ASS / SSA 字幕排版与渲染，随 `ass-media` 提供。**本项目未修改 FFmpeg 与 libass 的源代码。**

---

## 二、LGPL 要求我们做什么

分发包含 LGPL 库的二进制程序时，需要保证接收者能够：

1. 获得该库的**完整源代码**（含本项目使用的版本与任何修改）；
2. 用修改后的库**重新链接**出可运行的等价程序。

我们通过以下方式满足：

- **源码公开**：本仓库即为完整源码，版本与发行 APK 的 tag 一一对应（见 [Releases](https://github.com/yaoahos/MyPurePlayer/releases)）。
- **原始库源码**：FFmpeg 6.1.1 见 <https://ffmpeg.org/releases/ffmpeg-6.1.1.tar.xz>；libass（ISC，非 LGPL）见 <https://github.com/libass/libass>。
- **可重新链接**：见下方第三节，提供源码级与二进制级两种替换方式。
- **构建参数公开**：FFmpeg 的编译参数记录在 `app/build.gradle.kts` 对应依赖的注释里，并摘录于本文附录。

---

## 三、如何替换库并重新构建

### 方式 A：从源码构建（推荐）

1. 克隆本仓库，检出与你的 APK 对应的 tag。
2. 用你自己的构建替换目标库：
   - **FFmpeg 音频解码**：按附录参数编译 `libffmpegJNI.so`，替换 `app/libs/media3-ffmpeg-decoder-min.aar` 中 `jni/arm64-v8a/libffmpegJNI.so`，或用你的 AAR 覆盖整个文件。
   - **FFmpeg 缩略图取帧**：按附录参数编译 `libmppffmpeg.so`，用 CMake 产物 `libmppffmpeg.so` 替换构建产物中的同名文件（工程未把该 `.so` 单独入库，由 `app/src/main/cpp/CMakeLists.txt` 在构建时静态链接生成）。
   - **libass（ISC，非 LGPL 要求）**：`ass-media` 依赖内已含 `libass.so`，可用同架构同名库替换 AAR 内对应文件。
3. 执行 `./gradlew :app:assembleRelease`，用你自己的签名安装。

> 只保留 `arm64-v8a` 一个 ABI（见 `app/build.gradle.kts` 的 `splits.abi`）。替身库必须同为 arm64、且与 16KB 页对齐（`-Wl,-z,max-page-size=16384`），否则在 Android 15+ 的部分设备上加载失败。

### 方式 B：直接替换 APK 内的 .so（无需完整构建环境）

1. 用 `apktool d` 或任意 zip 工具解包 APK（`.so` 未压缩，可直接从 zip 中取出替换）。
2. 将你编译的 `libffmpegJNI.so` / `libmppffmpeg.so`（及可选的 `libass.so`）放入 `lib/arm64-v8a/`，保持文件名不变。
3. 重新打包、`zipalign`、用 `apksigner` 重新签名后安装。

注意：替换后 APK 的签名与官方不同，无法直接覆盖安装官方版本，需要先卸载（会丢失应用内数据，建议先在设置里导出配置备份）。

---

## 四、许可证文本

- LGPL-2.1：<https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html>
- MIT（slf4j-nop）与 ISC（libass）全文随 APK 放在 `assets/licenses/`。
- FFmpeg 的许可证说明见 <https://ffmpeg.org/legal.html>。

---

## 附录：FFmpeg 编译参数（本项目的实际配置）

两份产物均为 FFmpeg 6.1.1、`arm64-v8a`、静态链接 libc++、按 16KB 页对齐，源码均取自
<https://ffmpeg.org/releases/ffmpeg-6.1.1.tar.xz>，未修改源码、未启用 GPL 组件。

### 音频解码（libffmpegJNI.so）

JNI 胶水取自 Media3 的 `ffmpeg_jni.cc`（Apache-2.0）。参数：

```
--disable-everything --disable-network --disable-avformat --disable-avdevice
--disable-swresample --disable-postproc --disable-programs --disable-doc --disable-debug
--enable-decoder=aac,ac3,eac3,dca,truehd,mlp,flac
CFLAGS="-Oz"
```

对应 `app/libs/media3-ffmpeg-decoder-min.aar`（约 1.10 MB，JNI 导出符号 9 个）。

### 缩略图取帧（libmppffmpeg.so）

JNI 胶水 `app/src/main/cpp/ffmpeg_hevc_jni.cpp` 为本项目原创，以 MIT 随项目开源。参数：

```
--target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile
--enable-static --disable-shared --disable-programs --disable-doc --disable-avdevice --disable-avfilter
--disable-swresample --disable-postproc --disable-network --disable-everything --disable-autodetect
--enable-demuxer=matroska,mov --enable-parser=hevc,h264 --enable-decoder=hevc,h264
--enable-protocol=file --enable-swscale --enable-small CFLAGS="-Os -fPIC"
```

编译前需把 FFmpeg 源码树根目录下内容为版本号的无扩展名文件 `version` 改名，否则它会被当作头文件参与编译；这不影响库本身的行为。

---

## 联系方式

对合规有疑问、或需要本文未覆盖的材料，请在本仓库开 issue。
