package com.yaoahos.mypureplayer.playback

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import androidx.media3.common.MimeTypes

/**
 * 设备解码能力查询：这条视频能不能硬解、有没有软解兜底。
 *
 * ## 为什么需要它
 *
 * 「硬解放不出画面」在真机上有两种完全不同的表现，而用户看到的都是一句播放失败：
 *
 *  1. **codec 根本没有**：设备压根没有这个编码/档位的硬解器（4K DoVi、AV1、
 *     10bit HEVC 在某些老机型上就是没有）。此时 `MediaCodecVideoRenderer`
 *     建解码器就失败，报的是「解码器初始化失败」。
 *  2. **codec 有但解错了**：最典型的是 Dolby Vision —— 系统声明支持 `video/dolby-vision`，
 *     但只解出基础层的 YUV 却按 BT.2020 之外的矩阵输出，画面整片发绿、发紫。
 *     decoder 不报错，`onPlayerError` 也不会触发，**播放器认为一切正常**。
 *
 * 第 2 种没法靠错误码识别，只能靠「这个档位本机已知不稳」的静态判断来预防。
 *
 * ## 判据为什么这么保守
 *
 * 全部按 `MediaCodecList` 的**实际声明**来，不猜机型：
 *  · 有 `video/dolby-vision` 的解码器 → 认为「声明支持」；
 *  · 同时要求它支持 HEVC Main10（DoVi 的基座是 HEVC 10bit），否则一定解不出来。
 *
 * 查不到就当「不支持」，让调用方走软解 —— 软解慢但至少画面是对的。
 * 这个方向的误判代价可控（软解一条 4K 会吃 CPU），反方向误判则是「绿屏」，
 * 用户完全无法使用，所以宁可保守。
 */
object DecoderCapability {

    private const val TAG = "DecoderCap"

    /** 一条视频的硬解可行性。 */
    enum class Verdict {
        /** 设备有对应的硬解器，按默认走硬解 */
        HARDWARE_OK,

        /** 设备没有这个编码/档位的硬解器，必须软解 */
        HARDWARE_MISSING,

        /** 声明支持但解出来画面不对（当前只有 DoVi 归到这一类），建议软解 */
        HARDWARE_UNRELIABLE,
    }

    /** 一条视频的软解可行性。 */
    enum class SoftwareVerdict {
        /** 设备有对应的纯软件解码器，切软解可行 */
        SOFTWARE_OK,

        /** 设备没有纯软件解码器（系统软解会回退到硬解，等于没切），切软解无意义 */
        SOFTWARE_MISSING,
    }

    /** 软解判定缓存：`mime|profileNeed10bit` → 判定 */
    private val softCache = java.util.concurrent.ConcurrentHashMap<String, SoftwareVerdict>()

    /**
     * 这条视频是否需要 10bit 解码能力（HEVC Main10 / DoVi 基座）。
     *
     * @return true=明确需要 10bit；false=明确是 8bit 或无法判断。
     *
     * codecs 常见写法：
     *   · HEVC `hvc1.2.4.L153` / `hev1.2.4.L153` — 第二段是 profile，2=Main10
     *   · DoVi  `dvhe.08.06` / `dvh1.08.06`     — 第二段是 DoVi profile，基座恒为 10bit HEVC
     *   · H.264 `avc1.640028`                    — 无 10bit 概念，返回 false
     * 保守：解析不出就返回 false（当 8bit 处理，放行），不误伤。
     */
    private fun needs10Bit(mime: String?, codecs: String?): Boolean {
        val c = codecs?.trim().orEmpty()
        if (c.isEmpty()) return false
        val isHevcFamily = mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) ||
            mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) ||
            c.startsWith("hvc1", ignoreCase = true) ||
            c.startsWith("hev1", ignoreCase = true) ||
            c.startsWith("dvhe", ignoreCase = true) ||
            c.startsWith("dvh1", ignoreCase = true)
        if (!isHevcFamily) return false
        // DoVi 基座一定是 10bit HEVC
        if (c.startsWith("dvhe", ignoreCase = true) || c.startsWith("dvh1", ignoreCase = true)) {
            return true
        }
        // HEVC profile 在 codecs 第二段：hvc1.<profile>.<compat>.<level>
        val profile = runCatching {
            c.split('.').getOrNull(1)?.trim()?.toIntOrNull()
        }.getOrNull() ?: return false
        // HEVC profile：1=Main(8bit)、2=Main10、3=Main12、4=Main422... >=2 都要 10bit 以上
        return profile >= 2
    }

    /**
     * 判定这条视频能否真正走软件解码（2026-12-14，用户报「切软解报无法打开」）。
     *
     * ## 为什么切软解也要拦
     *
     * 原来 `toggleHardwareDecode` 只校验「切到硬解」，注释写着「切到软解永远可行」——
     * 这是错的。`AppRenderersFactory.SoftwareOnlySelector` 在没有 `softwareOnly`
     * 解码器时会**回退到全部系统候选**（也就是硬解器），而 FFmpeg 视频解码器
     * 那个 AAR 是音频专用、挂不上。于是：
     *   · 用户切到「软件解码」，开关变成软件，实际还是走硬解；
     *   · 对硬解解不了的片源（10bit HEVC / AV1），重建后直接报「无法打开」。
     *
     * 用户要求：**切换前就判定，不支持则提示「不支持」，开关不动**，
     * 而不是切过去再报错。与切硬解的拦截保持对称。
     *
     * ## 判据
     *
     * 只按 `MediaCodecList` 里有没有 `softwareOnly` 且支持该 mime 的解码器。
     * 保守起见：mime 为空（还没解析出编码）时返回 SOFTWARE_OK，不拦。
     * DoVi 按 HEVC 基座查（与硬解判定同一逻辑），避免把 P8 误判成软解不可用。
     */
    fun softwareVerdictFor(mime: String?, codecs: String? = null): SoftwareVerdict {
        if (mime.isNullOrBlank()) return SoftwareVerdict.SOFTWARE_OK
        val need10Bit = needs10Bit(mime, codecs)
        val cacheKey = "$mime|$need10Bit"
        softCache[cacheKey]?.let { return it }
        val v = runCatching { computeSoftware(mime, need10Bit) }.getOrElse {
            Log.w(TAG, "软解能力查询异常，按可软解处理 $mime ${it.javaClass.simpleName}")
            SoftwareVerdict.SOFTWARE_OK
        }
        softCache[cacheKey] = v
        Log.i(TAG, "软解可行性 $mime need10bit=$need10Bit codecs=${codecs.orEmpty()} → $v")
        return v
    }

    private fun computeSoftware(mime: String, need10Bit: Boolean): SoftwareVerdict {
        val probeMime = if (mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
            MimeTypes.VIDEO_H265
        } else {
            mime
        }
        val codecs = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrDefault(emptyArray())
        val software = codecs.any { info ->
            if (info.isEncoder) return@any false
            val isSoftware = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // softwareOnly 是 API 26 才有的属性；minSdk 24 下 Kotlin 仍会
                    // 拒绝直接引用（编译期按 minSdk 检查），用反射读取。
                    MediaCodecInfo::class.java
                        .getMethod("isSoftwareOnly").invoke(info) as? Boolean ?: false
                } else {
                    // API 24/25 没有该字段：按名字启发式判断，
                    // 与 Media3 MediaCodecInfo 的做法一致（software / ffmpeg 多为软解）。
                    val n = info.name.lowercase()
                    n.contains("software") || n.contains("ffmpeg") ||
                        n.startsWith("omx.google.") || n.contains("c2.android")
                }
            }.getOrDefault(false)
            if (!isSoftware) return@any false
            val supportsMime = info.supportedTypes.any { type ->
                type.equals(probeMime, ignoreCase = true)
            }
            if (!supportsMime) return@any false
            // **关键：10bit 片源要求软解器明确支持 Main10**（2026-12-14）。
            // 只按 mime 判会误伤：设备上的 8bit softwareOnly HEVC 解码器
            // 声明支持 video/hevc，但解不了 Main10 —— 切过去必失败回退。
            // 这里保守：只要有一个软解器声明了 Main10 系列 profile 就放行。
            if (need10Bit && probeMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true)) {
                return@any info.supportsMain10Hevc()
            }
            true
        }
        return if (software) SoftwareVerdict.SOFTWARE_OK else SoftwareVerdict.SOFTWARE_MISSING
    }

    /** 结果缓存：`mime|profile` → 判定。查询要走 MediaCodecList（几十毫秒），不能每帧问一次。 */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Verdict>()

    /**
     * 判定这条视频的硬解可行性。
     *
     * @param mime 视频轨 MIME，来自 `Format.sampleMimeType`（`PlayerState.videoMimeType`）
     */
    fun verdictFor(mime: String?): Verdict {
        if (mime.isNullOrBlank()) return Verdict.HARDWARE_OK // 还没解析出编码，不要贸然改解码方式
        cache[mime]?.let { return it }
        val v = runCatching { compute(mime) }.getOrElse {
            Log.w(TAG, "能力查询异常，按可硬解处理 $mime ${it.javaClass.simpleName}")
            Verdict.HARDWARE_OK
        }
        cache[mime] = v
        Log.i(TAG, "硬解可行性 $mime → $v")
        return v
    }

    private fun compute(mime: String): Verdict {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        // **DoVi 要按它的 HEVC 基座判，不能直接查 video/dolby-vision**（2026-13 关键修正）。
        //
        // 真机实测（1917，`codecs=dvhe.08.06`）：
        //   `verdictFor(video/dolby-vision)` → HARDWARE_MISSING
        //   （这台机器的 MediaCodecList 里**没有**声明 `video/dolby-vision` 的 codec）
        //   → 自动切软解 → **把本来播得好好的片子搞坏了**。
        //
        // 而 DoVi 的 P8 是「HDR10 兼容基座 + 动态元数据」，真正的码流是 HEVC Main10：
        // 系统 HEVC 硬解能解，只是忽略 RPU，输出仍是正确的 HDR10 画面。
        // 用户实测确认「MKV 的 DoVi 播放正常」—— 走的正是这条路。
        //
        // 所以这里把 DoVi 换成 HEVC 去查：有 HEVC 硬解就判可硬解。
        val probeMime = if (mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
            MimeTypes.VIDEO_H265
        } else {
            mime
        }
        val supporting = codecs.filter { info ->
            info.isEncoder.not() && info.supportedTypes.any {
                it.equals(probeMime, ignoreCase = true) ||
                    // 有些 ROM 只声明了 DoVi 而没单独列 HEVC，反向也算支持
                    it.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) &&
                    probeMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true)
            }
        }
        if (supporting.isEmpty()) return Verdict.HARDWARE_MISSING

        // **DoVi 不再判「不稳」**（2026-13 撤回）。
        //
        // 原来这里有一条「SDK < 12 的 DoVi 一律判 UNRELIABLE、自动切软解」。
        // 当时的动机是 m2ts 上的绿屏，但那条推理是错的：
        //   · 那台 K20 Pro 是 Android 11，于是**所有** `video/dolby-vision`
        //     都被判不稳 —— 连工作正常的 MKV DoVi 也被推去软解；
        //   · 用户实测确认「MKV 的 DoVi 播放正常」，说明硬解这条路本来就是好的；
        //   · 绿屏的真因是 TS 容器丢了 DoVi 信息（见 Formats.VIDEO_EXTS 注释），
        //     不是 codec 不行。
        //
        // TS 系既然已经不支持了，这条判定的适用场景也就不存在。
        // 现在只保留「这台机器压根没有该编码的解码器」这一种判断，
        // 那是最硬的事实（`MediaCodecList` 里没有，一定解不了），不会误伤。
        if (probeMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) &&
            mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
        ) {
            // 只有连 HEVC Main10 都不支持的机器，才真的解不了 DoVi 的基座。
            val canHevc10 = supporting.any { it.supportsMain10Hevc() }
            if (!canHevc10) return Verdict.HARDWARE_UNRELIABLE
        }
        return Verdict.HARDWARE_OK
    }

    /** 这个 codec 是否明确支持 HEVC Main10（profile 2）。 */
    private fun MediaCodecInfo.supportsMain10Hevc(): Boolean = runCatching {
        for (type in supportedTypes) {
            if (!type.equals(MimeTypes.VIDEO_H265, ignoreCase = true)) continue
            val profileLevels = getCapabilitiesForType(type).profileLevels
            for (pl in profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                ) {
                    return@runCatching true
                }
            }
        }
        false
    }.getOrDefault(false)

    /**
     * 给用户看的一句话说明。用于手动切换硬解、或自动回退后的提示。
     *
     * 文案原则：**说清「什么编码」「为什么」「做了什么」**，不只给结论。
     * 「不支持硬解」这种句子用户无法判断是不是自己操作错了。
     */
    fun explain(mime: String?, verdict: Verdict): String {
        val name = codecNameOf(mime)
        return when (verdict) {
            Verdict.HARDWARE_OK -> ""
            Verdict.HARDWARE_MISSING -> "本机没有 $name 的硬件解码器，已改用软件解码"
            Verdict.HARDWARE_UNRELIABLE -> "$name 在本机硬解会花屏，已改用软件解码"
        }
    }

    /** 切软解被拒时给用户的一句话（2026-12-14）。 */
    fun explainSoftware(mime: String?, verdict: SoftwareVerdict): String = when (verdict) {
        SoftwareVerdict.SOFTWARE_OK -> ""
        SoftwareVerdict.SOFTWARE_MISSING ->
            "本机不支持 ${codecNameOf(mime)} 的软件解码，已保持当前解码方式"
    }

    /** MIME → 用户能看懂的名字。 */
    fun codecNameOf(mime: String?): String = when (mime?.lowercase()) {
        MimeTypes.VIDEO_H264, "video/avc" -> "H.264"
        MimeTypes.VIDEO_H265, "video/hevc" -> "HEVC/H.265"
        MimeTypes.VIDEO_DOLBY_VISION -> "杜比视界"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_MP4V -> "MPEG-4"
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        // TS 系（ts/m2ts/mts/m2t/tp/trp）已从 Formats.VIDEO_EXTS 摘掉，
        // 界面上不会出现这类文件，这里不再给 MPEG-TS 的名字映射（2026-12-14 剔除）。
        null, "" -> "该编码"
        else -> mime.substringAfterLast('/').uppercase()
    }
}
