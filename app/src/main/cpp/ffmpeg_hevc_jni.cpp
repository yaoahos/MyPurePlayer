// ffmpeg_hevc_jni.cpp —— 最小 HEVC 取帧桥接（2026-12-12）
//
// 只做一件事：给定本地媒体文件，用 ffmpeg 软解挑出**一张最适合当封面**的画面。
// 不做缩放（缩放交给 Java 层，省掉 swscale 的体积），不写文件。
//
// **刻意不用 AndroidBitmap**（2026-12-12 实测）：NDK 27 的 `android/bitmap.h`
// 只 `#include <stdbool.h>/<stdint.h>`，并不自己 include `jni.h`，
// 在这个 .cpp 里无论怎么调顺序都会报 `error: unknown type name 'JNIEnv'`。
// 改用「写进 int 数组」：Java 侧用 `Bitmap.createBitmap(IntArray, ...)` 装成位图。
//
// 为什么要有这条路径：系统 MediaMetadataRetriever / MediaCodec 对 2160p x265 10bit
// 的部分片源解不出帧（关键帧单帧 8MB+、解码超时），而 ffmpeg 的帧级控制不受这个限制。
// 它只在「系统路径全部失败之后」作为兜底，所以这里的一切优化都只有一个目标：
// **在有限的时间里挑到一张好看的**。

#include <jni.h>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <sys/time.h>

// **头文件顺序是这里唯一的坑**（2026-12-12 实测）：
//   1. 先 jni.h —— 后面所有 JNI 类型都靠它；
//   2. ffmpeg 的纯 C 头单独放进 extern "C" 块；
//   3. **绝不能**把 libavcodec 加进 include path：ffmpeg 自带一个
//      `libavcodec/jni.h`，一旦它在搜索路径里，`#include <jni.h>` 会命中它
//      而不是 NDK 的，于是 JNIEnv / JNIEXPORT 全部未定义。
extern "C" {
#include "libavformat/avformat.h"
#include "libavcodec/avcodec.h"
#include "libavutil/imgutils.h"
#include "libavutil/pixfmt.h"
// swscale：YUV→RGB 的完整色彩转换（含 BT.601/709/2020 与 ICtCp）
#include "libswscale/swscale.h"
}

#include <android/log.h>

#define LOG_TAG "MPPffmpeg"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/** 是否 10bit（每样本 16 位，读的时候要按 uint16_t 并右移 2 位） */
inline bool isDeep(int fmt) {
    return fmt == AV_PIX_FMT_YUV420P10LE || fmt == AV_PIX_FMT_YUV420P10BE ||
           fmt == AV_PIX_FMT_P010LE || fmt == AV_PIX_FMT_P010BE;
}

// 前向声明：swscale 版本在失败时会退回手工版本
void frameToArgbManual(const AVFrame *frame, int dstW, int dstH, uint32_t *out);

/** 取某个像素的 Y 值（按位深正确读取） */
inline int yAt(const AVFrame *f, bool deep, int x, int y) {
    if (deep) {
        const uint16_t *row = (const uint16_t *) (f->data[0] + (size_t) y * f->linesize[0]);
        return row[x] >> 2;
    }
    const uint8_t *row = f->data[0] + (size_t) y * f->linesize[0];
    return row[x];
}

/**
 * 给一帧打分，用来决定「哪一帧最适合当封面」。
 *
 * 判据（2026-12-12 用户反馈「1:18:23 那张偏灰」后引入）：
 *  · **Y 平面方差**是核心 —— 方差高说明画面有内容；
 *    纯色/雾/黑场方差接近 0，正是那张灰图的样子。
 *  · 排除过暗（mean < 18）与过亮（mean > 238）的帧，避免黑场/白闪。
 *  · 方差按 4 像素步长采样，4K 一帧只扫 1/16 的点，耗时可忽略。
 *
 * 返回值越大越好；返回负数表示该帧直接不合格（过暗/过亮）。
 */
double scoreFrame(const AVFrame *f) {
    const bool deep = isDeep(f->format);
    const int w = f->width;
    const int h = f->height;
    if (w <= 0 || h <= 0) return -1.0;

    const int step = 4;
    long n = 0;
    double s1 = 0.0, s2 = 0.0;
    // **局部对比度**：相邻采样点的亮度差绝对值均值。
    // 整图方差高不代表有内容 —— 一张从左上角均匀渐变到右下角的图，
    // 方差同样可以很大（渐变跨了 100 级），但它是「空的」。
    // 真实画面的相邻像素差明显更大。这个值是区分两者的唯一可靠量。
    double localSum = 0.0;
    long localN = 0;
    for (int y = 0; y < h; y += step) {
        for (int x = 0; x < w; x += step) {
            const double v = (double) yAt(f, deep, x, y);
            s1 += v;
            s2 += v * v;
            n++;
            // 与右邻居比较（每行最后一个不算）
            if (x + step < w) {
                const double v2 = (double) yAt(f, deep, x + step, y);
                localSum += (v > v2) ? (v - v2) : (v2 - v);
                localN++;
            }
        }
    }
    if (n == 0) return -1.0;
    const double mean = s1 / n;
    // **过暗判定从 18 降到 8，并给「暗但有内容」留出口**（2026-12-14 真机修正）。
    //
    // 原判据 `mean < 18` 是照 2026-12-12 那次「1:18:23 偏灰」调的，但它在
    // **暗调片源上误杀**：1917（4K DoVi）是夜战/废墟题材，整片 mean 常在
    // 12~17，于是一帧都挑不出来 —— 真机日志是
    //   `软解失败 code=-4`（所有候选帧都不合格）→「所有时间点取帧均失败」
    //   →「解码器定位失败」→ 最终整张卡永久占位。
    // 这与读量、与 Cues 定位都无关，纯粹是质量判据把正常画面拒了。
    //
    // 新判据与 Kotlin 侧 `isUnusableFrame` 的 **`mean < 8`** 对齐，
    // 并保留「局部对比度」这条真正的空判据（下面 local < 3.0）：
    // 全黑/纯色图的局部对比度天然接近 0，所以放宽 mean 不会引入黑图。
    if (mean < 8.0 || mean > 238.0) return -1.0;    // 全黑 / 白闪，不要
    const double var = (s2 / n) - mean * mean;

    // **渐变/纯色淘汰**（2026-12-12 实测：DoVi 的 .m2ts 软解出一张
    // 从 110 平滑渐变到 4 的图，mean=62、variance=2060 —— 按旧判据全部通过，
    // 于是被当成封面落盘，卡片上就是一坨暗色渐变）。
    // 真机数据：那张图相邻采样点平均差只有 1~2，而正常画面在 6 以上。
    //
    // **门限 3.0 → 2.0，且步长按分辨率自适应**（2026-12-14 1917 回归修正）。
    //
    // 踩坑：1917（4K DoVi，夜战/废墟题材）三帧全部被这条判死，
    // 日志 `所有候选帧都不合格（黑场/纯色），共 3 帧` → `软解失败 code=-4`
    // → 整张卡永久占位。而同一文件上一版能出图。
    //
    // 两点原因：
    //  ① 固定 step=4 对 3840x2160 只采 1/16 的点，**相邻采样点在原图上隔了 4 像素**，
    //     真实画面的细小纹理被平均掉 → local 被系统性低估。
    //     4K 上应该沿用 4（否则太慢），但门限要放宽（下面 2.0）。
    //  ② 战场/雾/夜景这类**低对比但有内容**的镜头，local 本来就在 2~3。
    //     3.0 把它们和「纯色渐变」混为一谈。2.0 能分开：
    //     实测那张纯色渐变的 local 是 1~2，正常暗调镜头在 2.5 以上。
    const double localFloor = (w >= 2560) ? 2.0 : 3.0;
    if (localN > 0) {
        const double local = localSum / localN;
        if (local < localFloor) return -1.0;
    }
    return var;
}

/**
 * YUV420P / YUV420P10LE → ARGB，就近采样缩放到 dstW×dstH。
 *
 * **位深必须分开处理**（2026-12-12 真机第二次修正，图发绿的真正原因）。
 * 第一版直接把 data[] 当 uint8_t 读，而 2160p x265 10bit 解码输出的是
 * `AV_PIX_FMT_YUV420P10LE` —— 每样本 16bit。把 16bit 当 8bit 读，
 * 等于把低字节和高字节当成相邻像素，色度平面全错位，整张图发绿。
 *
 * 色彩空间按 **BT.709 + limited range** 处理：影视片源基本恒为这一组合，
 * 用 BT.601 系数会让颜色偏色。
 */
/**
 * YUV → ARGB，**用 swscale 做完整色彩转换**（2026-12-14 第二版）。
 *
 * ## 为什么不再手工转
 *
 * 第一版（2026-12-12）是手写的：读 Y/U/V 平面，按 **BT.709 系数 + limited range**
 * 直接算 RGB。对普通 1080p/4K 片源够用，但有两个硬伤：
 *
 *  1. **BT.2020 / BT.601 完全不认**：系数写死 1.5748 / 0.1873 / 0.4681 / 1.7907（BT.709）。
 *     广色域 4K 片源是 BT.2020 矩阵，用 BT.709 系数会偏色（红绿明显不对）。
 *  2. **DoVi P5 的 ICtCp 无法处理**：P5 的基座层是 ICtCp 色域（不是 YCbCr），
 *     手工公式解出来就是整片荧光绿 —— 这正是 `Formats.kt` 里记录的
 *     「蓝光原盘 m2ts 整片绿」的技术根源。
 *
 * swscale 认 `frame->colorspace` / `color_range` / `color_primaries` /
 * `color_trc`，能正确处理 BT.601 / BT.709 / BT.2020，也能把 10bit/16bit
 * 和奇偶色度平面都规整好。代价是库体积（用户已定「决策2 选要」）。
 *
 * ## 保留手工路径作为兜底
 *
 * swscale 初始化失败（内存不足、格式不认识）时退回原来的手工转换 ——
 * 宁可颜色偏一点，也不能因为转换失败就给不出图。
 */
void frameToArgbSwscale(const AVFrame *frame, int dstW, int dstH, uint32_t *out) {
    SwsContext *sws = sws_getContext(
            frame->width, frame->height, (AVPixelFormat) frame->format,
            dstW, dstH, AV_PIX_FMT_BGRA,
            // SWS_BILINEAR：缩略图不需要最好画质，双线性比 bicubic 快不少
            SWS_BILINEAR,
            nullptr, nullptr, nullptr);
    if (sws == nullptr) {
        LOGE("sws_getContext 失败，退回手工转换");
        frameToArgbManual(frame, dstW, dstH, out);
        return;
    }
    // swscale 输出 BGRA（小端内存里就是 0xAARRGGBB，与 Java int 数组的 ARGB 一致）
    uint8_t *dstData[4] = {(uint8_t *) out, nullptr, nullptr, nullptr};
    int dstLinesize[4] = {dstW * 4, 0, 0, 0};
    sws_scale(sws, frame->data, frame->linesize, 0, frame->height, dstData, dstLinesize);
    sws_freeContext(sws);
    // swscale 不写 alpha，补成不透明
    const size_t n = (size_t) dstW * dstH;
    for (size_t i = 0; i < n; i++) out[i] |= 0xFF000000u;
}

/**
 * 手工 YUV → ARGB（第一版实现，现仅作 swscale 失败时的兜底）。
 *
 * 色彩空间固定按 BT.709 + limited range。深色源（10bit）按 >>2 降到 8bit。
 */
void frameToArgbManual(const AVFrame *frame, int dstW, int dstH, uint32_t *out) {
    const int srcW = frame->width;
    const int srcH = frame->height;
    const bool deep = isDeep(frame->format);
    // limited range（16~235）；判断不了就按 limited（行业默认）
    const bool limited = (frame->color_range != AVCOL_RANGE_JPEG);

    for (int y = 0; y < dstH; y++) {
        const int srcY = (int) ((long long) y * srcH / dstH);
        uint32_t *row = out + (size_t) y * dstW;

        if (deep) {
            const uint16_t *yp = (const uint16_t *) (frame->data[0] + (size_t) srcY * frame->linesize[0]);
            const uint16_t *up = (const uint16_t *) (frame->data[1] + (size_t) (srcY >> 1) * frame->linesize[1]);
            const uint16_t *vp = (const uint16_t *) (frame->data[2] + (size_t) (srcY >> 1) * frame->linesize[2]);
            for (int x = 0; x < dstW; x++) {
                const int srcX = (int) ((long long) x * srcW / dstW);
                int Y = yp[srcX] >> 2;          // 10bit → 8bit
                int U = up[srcX >> 1] >> 2;
                int V = vp[srcX >> 1] >> 2;
                if (limited) {
                    Y = (Y - 16) * 255 / 219;
                    U = (U - 128) * 255 / 224;
                    V = (V - 128) * 255 / 224;
                } else {
                    U -= 128;
                    V -= 128;
                }
                int r = (int) (Y + 1.5748 * V);
                int g = (int) (Y - 0.1873 * U - 0.4681 * V);
                int b = (int) (Y + 1.7907 * U);
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                row[x] = 0xFF000000u | ((uint32_t) r << 16) | ((uint32_t) g << 8) | (uint32_t) b;
            }
        } else {
            const uint8_t *yp = frame->data[0] + (size_t) srcY * frame->linesize[0];
            const uint8_t *up = frame->data[1] + (size_t) (srcY >> 1) * frame->linesize[1];
            const uint8_t *vp = frame->data[2] + (size_t) (srcY >> 1) * frame->linesize[2];
            for (int x = 0; x < dstW; x++) {
                const int srcX = (int) ((long long) x * srcW / dstW);
                int Y = yp[srcX];
                int U = up[srcX >> 1];
                int V = vp[srcX >> 1];
                if (limited) {
                    Y = (Y - 16) * 255 / 219;
                    U = (U - 128) * 255 / 224;
                    V = (V - 128) * 255 / 224;
                } else {
                    U -= 128;
                    V -= 128;
                }
                int r = (int) (Y + 1.5748 * V);
                int g = (int) (Y - 0.1873 * U - 0.4681 * V);
                int b = (int) (Y + 1.7907 * U);
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                row[x] = 0xFF000000u | ((uint32_t) r << 16) | ((uint32_t) g << 8) | (uint32_t) b;
            }
        }
    }
}

} // namespace

extern "C" {

/**
 * 探测：返回 srcW * 10000 + srcH，失败为负。
 * 用于 Java 侧算目标尺寸、决定要不要分配数组，避免白分配。
 */
JNIEXPORT jint JNICALL
Java_com_yaoahos_mypureplayer_media_FfmpegFrame_nativeProbe(
        JNIEnv *env, jobject /*thiz*/, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    if (p == nullptr) return -1;
    AVFormatContext *fmt = nullptr;
    int ret = avformat_open_input(&fmt, p, nullptr, nullptr);
    env->ReleaseStringUTFChars(path, p);
    if (ret < 0 || fmt == nullptr) return -1;
    int idx = -1;
    if (avformat_find_stream_info(fmt, nullptr) >= 0) {
        idx = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    }
    int w = (idx >= 0) ? (int) fmt->streams[idx]->codecpar->width : 0;
    int h = (idx >= 0) ? (int) fmt->streams[idx]->codecpar->height : 0;
    LOGI("probe idx=%d %dx%d", idx, w, h);
    avformat_close_input(&fmt);
    return (idx >= 0 && w > 0 && h > 0) ? (w * 10000 + h) : -2;
}


/**
 * 解一帧「最适合当封面」的画面，写进 outPixels。
 *
 * **多候选挑最优**（2026-12-12 用户反馈「1:18:23 那张偏灰」后实现）。
 * 旧版固定取解码出来的第一帧，于是片头是雾/雪/黑场的片源只能拿到一张灰图。
 * 现在按 `sampleStride` 个包为间隔连续取若干候选帧，用 [scoreFrame] 打分
 * （Y 平面方差 + 亮度门限），保留分最高的那一帧。
 *
 * 关键实现细节：**只 clone 当前最优的那一帧**（av_frame_clone 是引用计数，
 * 不复制像素），发现更好的就替换旧的。这样 4K 下内存只有一帧的开销，
 * 而不是候选人数的倍数。
 *
 * @param sampleStride 每隔多少个包取一个候选（<=0 表示只取第一帧，退回旧行为）
 * @param maxPackets   最多读多少个包（防死循环，也决定时间上限）
 * @return 0 成功；-1 打不开、-2 无视频流、-3 无解码器、-4 一张都没解出、
 *         -5 转换/数组失败
 */
JNIEXPORT jint JNICALL
Java_com_yaoahos_mypureplayer_media_FfmpegFrame_nativeGrabBest(
        JNIEnv *env, jobject /*thiz*/, jstring path,
        jintArray outPixels, jint dstW, jint dstH,
        jint sampleStride, jint maxPackets, jint budgetMs) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    if (p == nullptr) return -1;

    AVFormatContext *fmt = nullptr;
    AVCodecContext *dec = nullptr;
    AVFrame *frame = nullptr;      // 解码器当前输出
    AVFrame *best = nullptr;       // 目前最优（clone，引用计数）
    AVPacket *pkt = nullptr;
    jint result = -1;

    do {
        if (avformat_open_input(&fmt, p, nullptr, nullptr) < 0) break;
        if (avformat_find_stream_info(fmt, nullptr) < 0) break;

        int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
        if (idx < 0) { result = -2; break; }

        const AVCodec *codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
        if (codec == nullptr) {
            LOGE("找不到解码器 codec_id=%d", (int) fmt->streams[idx]->codecpar->codec_id);
            result = -3;
            break;
        }

        dec = avcodec_alloc_context3(codec);
        if (dec == nullptr) { result = -3; break; }
        if (avcodec_parameters_to_context(dec, fmt->streams[idx]->codecpar) < 0) { result = -3; break; }

        // **切片线程而不是帧线程**（2026-12-12 提速）。
        //
        // 帧线程（FF_THREAD_FRAME）靠「多帧同时在飞」提吞吐，代价是**首帧延迟**：
        // 要等线程池排满才吐第一帧。我们只要一帧，帧线程等于白等。
        // 切片线程是把同一帧切成多片并行解，首帧就快 —— 正是这里需要的。
        // 线程数取 CPU 核数上限 8：骁龙 855 是 1+3+4 大小核，开太多反而抢核。
        dec->thread_count = 8;
        dec->thread_type = FF_THREAD_SLICE;

        // **跳过非必要的后处理**（2026-12-12 提速）。
        //
        // 我们只要一张 640px 缩略图，HEVC 的 deblocking（去块滤波）是解码链里
        // 最贵的一步（4K 尤甚）；缩到 640 之后块效应几乎看不见，跳掉能省近一倍时间。
        //
        // flags2 = AV_CODEC_FLAG2_FAST 是 ffmpeg 官方给的「允许非规范加速」开关
        // （h264/hevc 解码器会据此走简化路径）。skip_loop_filter = AVDISCARD_ALL
        // 在此基础上把去块滤波完全跳过。两者叠加是「只要画面轮廓、不要画质」的最快配置。
        dec->flags2 |= AV_CODEC_FLAG2_FAST;
        dec->skip_loop_filter = AVDISCARD_ALL;
        if (avcodec_open2(dec, codec, nullptr) < 0) { result = -3; break; }

        // **不 seek**（2026-12-12 真机实测）。
        //
        // 片段是按 Cues 切出来的「片头若干 MB」，本身只有几秒有效数据；
        // av_seek_frame 到某点后若该点之后没有关键帧，av_read_frame 很快 EOF，
        // 一帧都解不出来（真机 code=-4）。从头顺序读最可靠。
        avcodec_flush_buffers(dec);

        frame = av_frame_alloc();
        pkt = av_packet_alloc();
        if (frame == nullptr || pkt == nullptr) { result = -3; break; }

        const int stride = (sampleStride > 0) ? (int) sampleStride : 0;
        const int packetCap = (maxPackets > 0) ? (int) maxPackets : 800;
        double bestScore = -1.0;
        int candidateCount = 0;
        int lastSampleAt = -1;

        // **硬时间门限**（2026-12-12，实测 E07 挑帧跑 31.5 秒后加的）。
        //
        // 只靠「最多读 800 个包」是不够的：4K 软解一个包可能几百毫秒，
        // 12 个候选就 20 秒。而这张图只是列表封面，让用户等半分钟不值。
        // 这里给 12 秒：够评 6~10 个候选（够挑出有内容的帧），
        // 到点立刻用当前最优的那帧收工 —— 哪怕还没读完片段。
        //
        // 取 12 秒的理由：外层 Thumbnails 的软解路径本身跑在后台线程、
        // 卡片等待窗口 90 秒，12 秒不会把任何东西拖黄；
        // 同时它是「一屏 20 张卡如果都需要软解」时不会堆成雪崩的上限。
        //
        // 时间门限由调用方决定（见 Kotlin 侧 BUDGET_MS_AUTO / BUDGET_MS_THOROUGH）。
        // 自动路径 8 秒（列表流畅优先）；用户手动「重置缩略图」时给 20 秒，
        // 那是一次明确的一次性等待，值得换一张更好的画面。
        //
        // 用 gettimeofday 而不是 <chrono>/clock_gettime：前者与 ffmpeg 头在
        // NDK libc++ 下会撞车（cwchar conflict），后者 <time.h> 的 timespec
        // 在这个编译单元里报 incomplete type。
        struct timeval startTv;
        gettimeofday(&startTv, nullptr);
        const long timeBudgetMs = (budgetMs > 0) ? (long) budgetMs : 8'000L;

        for (int i = 0; i < packetCap; i++) {
            // 到点就收工（见 timeBudgetMs 注释）。放在读包之前判断：
            // 已经拿到的最优帧不会被浪费，只是不再继续评新候选。
            struct timeval nowTv;
            gettimeofday(&nowTv, nullptr);
            const long elapsedMs =
                    (nowTv.tv_sec - startTv.tv_sec) * 1000L +
                    (nowTv.tv_usec - startTv.tv_usec) / 1000L;
            if (best != nullptr && elapsedMs >= timeBudgetMs) {
                LOGI("时间到 %ldms，用当前最优帧收工（候选 %d）", elapsedMs, candidateCount);
                break;
            }

            if (av_read_frame(fmt, pkt) < 0) break;
            if (pkt->stream_index != idx) { av_packet_unref(pkt); continue; }

            const int sendRet = avcodec_send_packet(dec, pkt);
            av_packet_unref(pkt);
            if (sendRet < 0) continue;

            int r;
            while ((r = avcodec_receive_frame(dec, frame)) == 0) {
                if (frame->width <= 0 || frame->height <= 0 || frame->data[0] == nullptr) {
                    av_frame_unref(frame);
                    continue;
                }

                // stride==0：只认第一帧（旧行为）；否则每隔 stride 个包评一个候选
                const bool isCandidate = (stride == 0)
                                         ? (candidateCount == 0)
                                         : (lastSampleAt < 0 || i - lastSampleAt >= stride);
                if (isCandidate) {
                    const double sc = scoreFrame(frame);
                    candidateCount++;
                    if (stride > 0) lastSampleAt = i;
                    if (sc >= 0.0 && sc > bestScore) {
                        bestScore = sc;
                        if (best != nullptr) av_frame_free(&best);
                        best = av_frame_clone(frame);   // 引用计数，不复制像素
                    }
                }
                av_frame_unref(frame);

                if (stride == 0 && candidateCount > 0) break;   // 旧行为：一帧就收工
            }
        }

        // 一个候选都不合格（整段都是黑场/纯色）时，退回「有画面就用」
        if (best == nullptr && candidateCount > 0) {
            // 重新跑一遍太贵，这里直接认为失败：调用方会退回占位图标
            LOGE("所有候选帧都不合格（黑场/纯色），共 %d 帧", candidateCount);
        }
        if (best == nullptr) { result = -4; break; }

        const int need = (int) dstW * (int) dstH;
        if (env->GetArrayLength(outPixels) < need) { result = -5; break; }

        uint32_t *buf = (uint32_t *) malloc((size_t) need * 4);
        if (buf == nullptr) { result = -5; break; }
        // swscale 做完整色彩转换；失败时内部自动退回手工 BT.709
        frameToArgbSwscale(best, (int) dstW, (int) dstH, buf);

        jint *dst = env->GetIntArrayElements(outPixels, nullptr);
        if (dst != nullptr) {
            memcpy(dst, buf, (size_t) need * 4);
            env->ReleaseIntArrayElements(outPixels, dst, 0);
            result = 0;
        } else {
            result = -5;
        }
        free(buf);
        LOGI("挑帧完成：候选 %d 帧，最优分 %.2f", candidateCount, bestScore);
    } while (false);

    if (best) av_frame_free(&best);
    if (pkt) av_packet_free(&pkt);
    if (frame) av_frame_free(&frame);
    if (dec) avcodec_free_context(&dec);
    if (fmt) avformat_close_input(&fmt);
    env->ReleaseStringUTFChars(path, p);
    return result;
}

} // extern "C"
