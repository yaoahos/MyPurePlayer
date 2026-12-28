package com.yaoahos.mypureplayer.media

import android.graphics.Bitmap
import android.util.Log
import java.io.File

/**
 * HEVC 软解兜底（2026-12-12）。
 *
 * 只在系统路径（MediaMetadataRetriever / MediaCodec 硬解）**全部失败之后**调用，
 * 用来对付那批「2160p x265 10bit、关键帧单帧 8MB+」的片源 —— 硬解在这类帧上
 * 会超时（`解码线程超时未返回`），而 ffmpeg 的帧级控制不受这个限制。
 *
 * 设计上刻意做得极其保守：
 *  · **不替代**现有硬解路径（硬解快 5~10 倍，能用就绝不用这里）；
 *  · 不做缩放（交给调用方的 createScaledBitmap，省掉 swscale 的 80~150KB）；
 *  · 库加载失败时静默降级（返回 null），绝不让缩略图链因为一个原生库崩溃。
 */
object FfmpegFrame {

    private const val TAG = "MPPffmpeg"

    /**
     * 候选帧之间隔多少个包。
     *
     * 24 是实测折中（2026-12-12 从 30 收紧）：8 秒预算下能评到 8~10 个候选，
     * 足够跨过片头雾景/黑场找到正片画面；间隔再小会让每个候选都多解一帧、
     * 反而减少候选总数。
     */
    private const val SAMPLE_STRIDE = 12

    /**
     * 最多读多少个包。
     *
     * 800 是片段上限的保守值：8MB 片段、4K 关键帧 8MB 的情况下，
     * 实际上几十个包就到 EOF；放宽到 800 只为了覆盖「码率低、包多」的片源，
     * 真正的兜底时间由调用方的 withTimeout 负责。
     */
    private const val MAX_PACKETS = 800

    /**
     * 自动路径的时间门限：优先列表流畅（用户定调「以速度为主」）。
     *
     * 8 → 5 秒（2026-12-28 真机）：4K 重片源首轮抽帧总预算只有 10 秒，切片段
     * 就要 3~4 秒，8 秒的 ffmpeg 预算必然把它顶穿 —— 日志里 S04E08 就是
     * 「ffmpeg 无画面 9347ms」紧接着「抽帧超时，中断执行线程」。判废帧通常
     * 在头 2~3 个候选内就能看出（半黑/撕裂/纯色都是持续几秒的），5 秒够扫
     * 20~30 个候选；真正能出图的片段首帧（或第 2~3 帧）就达标收工，
     * 实测 4K x265 只需 1.2~1.5 秒。
     */
    private const val BUDGET_MS_AUTO = 5_000

    /**
     * 手动重置的 ffmpeg 时间门限。
     *
     * **20 → 9 秒**（2026-12-14 用户定调「手动出图速度优先、但不能超时是红线」）。
     *
     * 关键矛盾：调用方 `Thumbnails.resetThumbnail` 的首档等待预算是 15 秒
     * （2026-12-17 由 6 秒上调，见该函数），而原来 thorough 给了 20 秒预算 ——
     * 只要一走 ffmpeg 兜底，手动重置**必然**先返回「还在后台生成」，
     * 任务本身还在跑。用户点一次明确的「重置」却拿到不确定的结论，
     * 这正是他说的「超时问题」。
     *
     * 9 秒的取舍：
     *   · **必须留足余量给前置的片段读取/解复用和收尾**，让 ffmpeg 兜底也能在
     *     首档预算内出结果，不触发「还在后台生成」；
     *   · 自动路径是 8 秒 / stride 24（8~10 个候选）；手动用 9 秒 / stride 12
     *     （候选更密），总时长与自动接近，但挑帧更细 —— 符合「手动换一张更好的」。
     *
     * 红线守门：这个值改大必须同步加长 resetThumbnail 的首档预算，且仍要保证前者 < 后者。
     */
    private const val BUDGET_MS_THOROUGH = 9_000

    /** 手动重置的候选间隔：比自动路径密一倍，能挑到更多候选 */
    private const val STRIDE_THOROUGH = 12

    /** 原生库是否可用。第一次用到时才去加载，避免影响冷启动。 */
    private val available: Boolean by lazy {
        runCatching {
            System.loadLibrary("mppffmpeg")
            true
        }.getOrElse { e ->
            Log.w(TAG, "原生库加载失败，软解兜底不可用：${e.message}")
            false
        }
    }

    /**
     * 从本地文件里挑一张最适合当封面的画面。
     *
     * @param maxWidth 目标宽度；高度按源比例算。
     * @param thorough **手动重置用的「认真模式」**（2026-12-12 用户定调：
     *   「出图尽量以速度为主，少数质量差的可以手动重置」）。
     *   自动路径（thorough=false）走 8 秒门限，优先保证列表流畅；
     *   用户主动点「重置缩略图」时（thorough=true）放宽到 20 秒、候选更密，
     *   因为那是一次明确的一次性等待，用户预期就是「多花点时间换张好图」。
     * @return 挑出的位图；不可用或失败时返回 null（调用方退回占位图标）。
     */
    /**
     * @param maxPackets 最多读多少个 TS/容器包。默认 [MAX_PACKETS]。
     *   **只有 TS 兜底需要调大**（见 Thumbnails 里那段注释）：
     *   它把「文件头 2MB（含 VPS/SPS/PPS）」与「目标位置 8MB」拼成一个片段，
     *   而 ffmpeg 只能从头顺序读，需要多读 2MB 才能走到目标段。
     *   其它调用方保持默认，避免无意中拉长解码时间。
     */
    fun grab(
        file: File,
        maxWidth: Int = 640,
        thorough: Boolean = false,
        maxPackets: Int = MAX_PACKETS,
    ): Bitmap? {
        if (!available) {
            Log.w(TAG, "原生库不可用，跳过")
            return null
        }
        if (!file.exists() || file.length() <= 0L) {
            Log.w(TAG, "文件不存在或为空：${file.absolutePath} exists=${file.exists()}")
            return null
        }
        Log.d(TAG, "开始软解 ${file.name} size=${file.length()} thorough=$thorough")
        return runCatching {
            val probe = nativeProbe(file.absolutePath)
            if (probe <= 0) {
                Log.w(TAG, "probe 失败 code=$probe ${file.name}")
                return@runCatching null
            }
            val srcW = probe / 10000
            val srcH = probe % 10000
            if (srcW <= 0 || srcH <= 0) return@runCatching null

            // 按 maxWidth 等比缩放，最小 2px 防止除零
            val scale = if (srcW > maxWidth) maxWidth.toFloat() / srcW else 1f
            val dstW = (srcW * scale).toInt().coerceAtLeast(2)
            val dstH = (srcH * scale).toInt().coerceAtLeast(2)

            // 原生层直接写进这个 int 数组（ARGB），再用 createBitmap 装成位图。
            // 不走 AndroidBitmap：NDK 27 的 android/bitmap.h 不自带 jni.h，
            // 在这个 .cpp 里会报 unknown type name 'JNIEnv'（见 C++ 侧注释）。
            //
            // 门限与候选密度按模式分（见 grab 的 thorough 注释）：
            //   自动：8s / 间隔 24  → 列表流畅优先
            //   手动：20s / 间隔 12  → 用户主动等，换更好的画面
            val stride = if (thorough) STRIDE_THOROUGH else SAMPLE_STRIDE
            val budgetMs = if (thorough) BUDGET_MS_THOROUGH else BUDGET_MS_AUTO
            // 达标早停门槛（与 Kotlin 侧 GOOD_ENOUGH_SCORE 同口径）：片段起点就是
            // Cues 命中的正片关键帧，首帧打分达标即可直接返回，不再把整段 GOP 的
            // 几百帧全部解完再挑最优（原先 1080p x265 单张解码 3.5 秒）。首帧是
            // 黑场/纯色（打分为负）时继续往后找，不影响健壮性。手动重置要求更高一点。
            val earlyStopScore = if (thorough) 1200 else 600
            val pixels = IntArray(dstW * dstH)
            val ret = nativeGrabBest(
                file.absolutePath, pixels, dstW, dstH, stride, maxPackets, budgetMs, earlyStopScore,
            )
            if (ret != 0) {
                Log.w(TAG, "软解失败 code=$ret ${file.name}")
                return@runCatching null
            }
            Log.d(TAG, "软解完成 thorough=$thorough ${dstW}x$dstH")
            Bitmap.createBitmap(pixels, dstW, dstH, Bitmap.Config.ARGB_8888)
        }.getOrElse { e ->
            // 必须显式打出异常：UnsatisfiedLinkError / 原生崩溃都从这里暴露，
            // 静默 getOrNull 会让人误以为「跑了但没画面」。
            Log.w(TAG, "软解抛出异常 ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * 挑帧时给 native 回调的判帧函数：用与落盘/展示完全同一套 [Thumbnails.judgeFrame]。
     *
     * 背景（2026-12-28 真机）：native 的 `scoreFrame` 只看亮度方差与局部对比度，
     * Kotlin 的 `frameScore` 还额外拦截撕裂帧、半黑帧、字幕黑图、白闪等。
     * 两套标准打架时会出现：native 认为候选达标提前收工，Kotlin 拿到图却判无画面，
     * 整段白白解完、还要换档重抽，用户看到的就是「出图慢、还会卡住」。
     * 现在 native 每出一个候选帧就回调这里，Kotlin 判废的帧 native 直接丢掉继续找。
     *
     * 复用线程内的同一张 Bitmap（`setPixels` 覆写像素，不再每次分配 1MB），
     * 校验本身异常时放行 —— 宁可出图，不能因为校验器坏了导致一张都出不来。
     */
    @JvmStatic
    fun acceptArgb(pixels: IntArray, w: Int, h: Int): Boolean {
        return runCatching {
            var bmp = judgeBitmap.get()
            if (bmp == null || bmp.isRecycled || bmp.width != w || bmp.height != h) {
                runCatching { bmp?.recycle() }
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                judgeBitmap.set(bmp)
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            Thumbnails.judgeFrame(bmp) >= 0
        }.getOrDefault(true)
    }

    private val judgeBitmap = ThreadLocal<Bitmap>()

    // 符号名是 `FfmpegFrame_xxx`（不是 `FfmpegFrame_00024Companion_xxx`）：
    // object 里的 external fun 在字节码层面挂在类本身，不挂 Companion。
    // 写错会抛 UnsatisfiedLinkError，且很容易被 runCatching 静默吞掉。
    private external fun nativeProbe(path: String): Int

    private external fun nativeGrabBest(
        path: String,
        outPixels: IntArray,
        dstW: Int,
        dstH: Int,
        sampleStride: Int,
        maxPackets: Int,
        budgetMs: Int,
        earlyStopScore: Int,
    ): Int
}
