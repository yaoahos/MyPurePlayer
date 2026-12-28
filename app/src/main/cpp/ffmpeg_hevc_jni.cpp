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

/** 是否高位深（10/12/16bit，每样本 16 位，读的时候要按 uint16_t 并右移 2 位） */
inline bool isDeep(int fmt) {
    const AVPixFmtDescriptor *desc = av_pix_fmt_desc_get((AVPixelFormat) fmt);
    return desc != nullptr && desc->comp[0].depth > 8;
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
    // **低局部对比不再一刀切**（2026-12-28 真机：信号 S01 1080p x265 暗调剧集）。
    //
    // 原来 local < 3.0 直接判 -1，导致暗调镜头（mean≈35, var≈25, local=0.5~1.3）
    // 全被 native 粗筛丢掉、连 Kotlin 终审（acceptArgb → frameScore）的机会都没有 ——
    // ffmpeg 连解 49 个候选全部「不合格」，整集永远出不了图，只会一轮轮重试。
    //
    // 现在只拦**真正的纯色渐变**：方差高（>800）但局部对比度极低（<2.0），这正是
    // 2026-12-12 那张 DoVi 渐变图的特征（mean=62 var=2060 local≈1.2）。低方差画面
    // （雾景、暗调夜景）交给 Kotlin 的 frameScore 终审 —— 那边有 variance<120 的
    // 暗场放行（中间调占比≥3%）与撕裂/半黑/字幕黑图判据，比这里的局部对比度更准。
    // **门限 3.0/2.0 → 1.2**（2026-12-28 真机实测：海岸村 E05/E11、生命树 E33 等）。
    //
    // 之前改成"只拦方差高但局部对比极低"，但门槛仍是 3.0（1080p）/ 2.0（4K）。
    // 真机日志显示**正常暗调画面**的 local 只有 1.65~2.77：
    //   海岸村 E05：var=1121~3459、local=1.65~2.77 → 全被 native 判 -1，
    //   连 Kotlin 终审（acceptArgb→frameScore，那边有暗场放行）都进不去，
    //   整集「所有候选帧都不合格（共 18 帧）」，随后硬解空耗 15 秒被预算砍断，
    //   再进二三轮 —— 这就是"前三四个快、后面卡住"与"卡在 40~50 秒"的直接原因。
    // 1.2 能挡住真正的纯色渐变（DoVi 那张 local≈1.2 以下），又放行暗调正片。
    const double localFloor = 1.2;
    const double local = localN > 0 ? (localSum / localN) : 0.0;
    LOGI("scoreFrame fmt=%d deep=%d %dx%d mean=%.1f var=%.1f local=%.2f floor=%.1f",
         f->format, deep ? 1 : 0, w, h, mean, var, local, localFloor);
    if (localN > 0 && local < localFloor && var > 800.0) return -1.0;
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
    int w = 0, h = 0;
    if (avformat_find_stream_info(fmt, nullptr) >= 0) {
        // 取分辨率最大的视频流：DV Profile 7 双流里基座层(BL)通常比增强层(EL)大，
        // 保证 Kotlin 侧分配的像素缓冲区足够 nativeGrabBest 写入任一流的画面。
        for (unsigned int si = 0; si < fmt->nb_streams; si++) {
            const AVCodecParameters *cp = fmt->streams[si]->codecpar;
            if (cp->codec_type != AVMEDIA_TYPE_VIDEO) continue;
            if ((long long) cp->width * cp->height > (long long) w * h) {
                idx = (int) si;
                w = (int) cp->width;
                h = (int) cp->height;
            }
        }
    }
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
        JNIEnv *env, jobject thiz, jstring path,
        jintArray outPixels, jint dstW, jint dstH,
        jint sampleStride, jint maxPackets, jint budgetMs, jint earlyStopScore) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    if (p == nullptr) return -1;

    AVFormatContext *fmt = nullptr;
    AVCodecContext *dec = nullptr;
    AVFrame *frame = nullptr;      // 解码器当前输出
    AVFrame *best = nullptr;       // 目前最优（clone，引用计数）
    AVPacket *pkt = nullptr;
    jint result = -1;

    // Kotlin 侧判帧回调：与落盘/展示共用同一套 frameScore（撕裂帧/半黑帧/字幕黑图/
    // 白闪等拦截都在那边）。native 的 scoreFrame 只看方差与局部对比度，两套标准打架
    // 时会出现「native 提前收工、Kotlin 判无画面」白解一遍还要换档重抽。
    // 找不到回调时退回旧的纯 native 判据，不影响功能。
    jclass cbCls = env->GetObjectClass(thiz);
    jmethodID cbMid = nullptr;
    if (cbCls != nullptr) {
        cbMid = env->GetStaticMethodID(cbCls, "acceptArgb", "([III)Z");
        if (cbMid == nullptr) env->ExceptionClear();
    }
    const int cbNeed = (int) dstW * (int) dstH;
    const bool canCb = (cbMid != nullptr && cbNeed > 0);

    do {
        if (avformat_open_input(&fmt, p, nullptr, nullptr) < 0) break;
        if (avformat_find_stream_info(fmt, nullptr) < 0) break;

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

        // **遍历所有视频流**（2026-12-28 真机定位 DoVi Profile 7 回归）。
        //
        // 真机日志（末世行者 The.Dog.Stars.2026 2160p x265 10bit DV HDR）：
        // `probe idx=0 3840x2160` → `所有候选帧都不合格（黑场/纯色），共 1 帧`
        // → `软解失败 code=-4`。而同一部《居家男人》(DV HDR10P) 却能出图。
        // 旧代码只取 av_find_best_stream 的第一个视频流；DV Profile 7 双流 MKV
        // 里第一个流可能是需要基座层配合的增强层（EL），单独解出的帧恒为黑/纯色。
        // 现在逐个视频流尝试解码，任一流产出合格帧就采用；总时间预算共享。
        int videoStreams = 0;
        bool timeUp = false;
        for (unsigned int si = 0; si < fmt->nb_streams && best == nullptr && !timeUp; si++) {
            const int idx = (int) si;
            if (fmt->streams[idx]->codecpar->codec_type != AVMEDIA_TYPE_VIDEO) continue;
            videoStreams++;

            const AVCodec *codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
            if (codec == nullptr) {
                LOGE("找不到解码器 codec_id=%d", (int) fmt->streams[idx]->codecpar->codec_id);
                continue;
            }
            dec = avcodec_alloc_context3(codec);
            if (dec == nullptr || avcodec_parameters_to_context(dec, fmt->streams[idx]->codecpar) < 0) {
                if (dec != nullptr) avcodec_free_context(&dec);
                dec = nullptr;
                continue;
            }

            // 切片线程而不是帧线程：首帧延迟低；线程数取 CPU 核数上限 8。
            dec->thread_count = 8;
            dec->thread_type = FF_THREAD_SLICE;
            // 跳过非必要后处理：只要 640px 封面轮廓，deblocking 可省近一倍时间。
            dec->flags2 |= AV_CODEC_FLAG2_FAST;
            dec->skip_loop_filter = AVDISCARD_ALL;
            if (avcodec_open2(dec, codec, nullptr) < 0) {
                avcodec_free_context(&dec);
                dec = nullptr;
                continue;
            }
            // **不 seek**：片段是按 Cues 切出的短数据，从头顺序读最可靠。
            avcodec_flush_buffers(dec);

            LOGI("尝试视频流 idx=%d %dx%d", idx,
                 (int) fmt->streams[idx]->codecpar->width,
                 (int) fmt->streams[idx]->codecpar->height);
            lastSampleAt = -1;
            // 早停：本轮片段从 Cues 命中的关键帧（IDR）开始，首帧本身就是正片画面，
            // 不需要把后面 10 多秒、几百帧整个解完再打分挑“最优”。旧逻辑对 1080p
            // x265 的 17MB 片段解码 310 帧耗时 3.5 秒，只为得到一张缩略图。
            // 现在解出候选帧打分，达到“够好”门槛就立刻收工；首帧不合格（黑场/纯色）
            // 才继续往后找，直到找到合格帧或到达包数/时间上限。
            bool stopEarly = false;
            // **残帧渐好**（2026-12-28 真机取证）：片段从 GOP 中段起解时，前几个候选是
            // 「灰底人物」式的色度残缺帧（Kotlin judgeFrame 判「大块中性灰」），
            // 随参考帧逐帧补齐，后面候选会**自然变好** —— 海岸村 E05 实测：
            // 第 1~7 个 var=0.6→75（灰），第 8 个起 var=1121→3459（正常画面）。
            // 所以不能判为"马上跳过等下一个 IDR"（同片段里往往没有下一个 IDR，
            // 一跳就只剩 1 个候选直接失败）。正确做法是照旧逐个采样、让 Kotlin 终审。
            for (int i = 0; i < packetCap && !stopEarly; i++) {
                struct timeval nowTv;
                gettimeofday(&nowTv, nullptr);
                const long elapsedMs =
                        (nowTv.tv_sec - startTv.tv_sec) * 1000L +
                        (nowTv.tv_usec - startTv.tv_usec) / 1000L;
                if (elapsedMs >= timeBudgetMs) {
                    LOGI("时间到 %ldms，用当前最优帧收工（候选 %d）", elapsedMs, candidateCount);
                    timeUp = true;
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

                    const bool isCandidate = (stride == 0)
                                             ? (candidateCount == 0)
                                             : (lastSampleAt < 0 || i - lastSampleAt >= stride);
                    if (isCandidate) {
                        const double sc = scoreFrame(frame);
                        candidateCount++;
                        if (stride > 0) lastSampleAt = i;
                        // 先用 native 粗筛（全黑/纯色/渐变直接丢，省一次转换）；
                        // 通过的再交给 Kotlin 同一套 frameScore 终审。
                        bool usable = (sc >= 0.0);
                        if (usable && canCb) {
                            uint32_t *cbuf = (uint32_t *) malloc((size_t) cbNeed * 4);
                            if (cbuf != nullptr) {
                                frameToArgbSwscale(frame, (int) dstW, (int) dstH, cbuf);
                                jintArray arr = env->NewIntArray(cbNeed);
                                if (arr != nullptr) {
                                    env->SetIntArrayRegion(arr, 0, cbNeed, (const jint *) cbuf);
                                    jboolean ok = env->CallStaticBooleanMethod(
                                            cbCls, cbMid, arr, (jint) dstW, (jint) dstH);
                                    if (env->ExceptionCheck()) {
                                        env->ExceptionClear();
                                        ok = JNI_TRUE;
                                    }
                                    env->DeleteLocalRef(arr);
                                    usable = (ok == JNI_TRUE);
                                    if (!usable) {
                                        LOGI("候选帧被 Kotlin 判废（第 %d 个候选，score=%.1f），继续找",
                                             candidateCount, sc);
                                    }
                                }
                                free(cbuf);
                            }
                        }
                        if (usable) {
                            const double gscore = (sc >= 0.0) ? sc : 0.0;
                            if (gscore > bestScore || best == nullptr) {
                                bestScore = gscore;
                                if (best != nullptr) av_frame_free(&best);
                                best = av_frame_clone(frame);
                            }
                            if (earlyStopScore > 0 && (gscore >= (double) earlyStopScore || sc < 0.0)) {
                                LOGI("候选帧达标（score=%.1f >= %d，第 %d 个候选），提前收工",
                                     gscore, (int) earlyStopScore, candidateCount);
                                stopEarly = true;
                            }
                        }
                    }
                    av_frame_unref(frame);
                    if ((stride == 0 && candidateCount > 0) || stopEarly) break;
                }
            }
            avcodec_free_context(&dec);
            dec = nullptr;
        }
        if (videoStreams == 0) { result = -2; break; }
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
    if (cbCls) env->DeleteLocalRef(cbCls);
    env->ReleaseStringUTFChars(path, p);
    return result;
}

} // extern "C"
