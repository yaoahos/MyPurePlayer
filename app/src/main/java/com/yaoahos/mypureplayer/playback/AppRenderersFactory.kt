package com.yaoahos.mypureplayer.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * 带音频直通能力的渲染器工厂。
 *
 * ## 为什么必须有这个类
 *
 * Media3 的 [DefaultRenderersFactory.buildAudioSink] 只做三件事：
 * `DefaultAudioSink.Builder(context)` + `setEnableFloatOutput` +
 * `setEnableAudioOutputPlaybackParameters`，**没有把设备的音频能力集交给 AudioSink**。
 * 于是 [DefaultAudioSink] 用的是 `AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES`
 * （只标了 PCM）—— 它认为任何位流都不能直通，于是：
 *
 *  - AC3 / E-AC3 / DTS / TrueHD 一律先解码成 PCM 再输出；
 *  - 接入支持 Dolby 的 HDMI 功放 / USB DAC 时，功放收不到原始位流，
 *    全景声（E-AC3 JOC / TrueHD Atmos）的对象音频信息在解码时被丢弃；
 *  - 设备自带的高规格解码器（这台机器有 `OMX.dolby.eac3-joc.decoder`）用不上。
 *
 * 补上 `setAudioCapabilities(AudioCapabilities.getCapabilities(context))` 之后，
 * Media3 会按系统报告的直通能力挑路径：能直通就位流输出，不能就仍然解成 PCM。
 * 手机外放走后者，行为与之前一致；接 HDMI / 功放时才多出这条直通路径。
 *
 * ## 已知限制
 *
 * 能力集是在播放器创建时读一次的，插拔 HDMI 后需要重启应用（或重新进视频）
 * 才会按新设备重新判定。Media3 没有提供运行中更新能力集的公开接口，
 * 而重建播放器会打断正在播的内容，代价更大。
 */
internal class AppRenderersFactory(
    context: Context,
    /**
     * true = 软件解码：视频轨只挑不依赖硬解器的解码器。
     *
     * 渲染器在播放器构造时就固定下来，所以切换解码方式必须重建播放器 ——
     * 见 `Playback.toggleHardwareDecode()`。
     */
    private val softwareDecode: Boolean = false,
    /** 渲染器真正送出 cue 时回调：true 表示位图字幕，样式项必须置灰。 */
    private val onCueKind: (bitmapCue: Boolean) -> Unit = {},
) : DefaultRenderersFactory(context) {

    /**
     * 视频渲染器：软件解码时把系统硬解器从候选里摘掉。
     *
     * 只过滤、不换实现——仍然交给 Media3 的 MediaCodecVideoRenderer，
     * 因此缓冲、HDR、缩放这些行为与硬解完全一致，区别只在选中哪个 codec。
     * 若该编码在这台设备上没有纯软件解码器（HEVC 10bit 常见），回退到默认候选
     * 并记一条日志：宁可继续能播，也不要因为切了开关就放不出来。
     */
    @UnstableApi
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        val selector = if (softwareDecode) SoftwareOnlySelector else mediaCodecSelector
        super.buildVideoRenderers(
            context,
            extensionRendererMode,
            selector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            allowedVideoJoiningTimeMs,
            out,
        )
        // **软解时把 FFmpeg 视频解码器放进渲染器列表**（2026-13 关键修复）。
        //
        // ## 为什么原来「切软解也没用」
        //
        // `SoftwareOnlySelector` 只是**在系统解码器里挑 softwareOnly 的那些**
        // （`c2.android.hevc.decoder` 这类）。它们确实不叫硬解，但：
        //   · 8bit 软件解码器解不了 10bit DoVi 的 10bit 码流；
        //   · 即便能解，它们和硬解一样不理解 DoVi 的 RPU，输出仍是绿屏。
        // 所以用户切到「软件解码」看到的是**同样的绿屏** —— 这就是
        // 「硬解软解都打不开」的直接原因。
        //
        // 本项目早就引入了 `media3-ffmpeg-decoder`（libs/*.aar，含
        // `ExperimentalFfmpegVideoRenderer`），但它一直**只被 AudioSink 那条路用到**，
        // 视频这条从来没挂上去。现在补上：软解时把 FFmpeg 解码器排在
        // 系统解码器**之前**，`supportsFormat` 认得的格式直接由它解。
        //
        // 顺序很关键：FFmpeg 在前 = 优先它；系统 softwareOnly 在后 = 兜底。
        // 只对 HEVC/AV1/VP9 这些「系统软解常缺 10bit」的编码生效，
        // H.264 仍走系统解码器（FFmpeg 解 H.264 更费电、没收益）。
        if (softwareDecode) {
            runCatching {
                // **必须先查 native 能力再挂**（2026-13 实测）。
                //
                // 本仓库这个 AAR（libs/media3-ffmpeg-decoder-min.aar）是**音频专用**
                // 的精简版：`llvm-nm` 里只有
                //   Java_..._FfmpegAudioDecoder_ffmpegDecode / ffmpegInitialize / ...
                // 与 `FfmpegLibrary_ffmpegHasDecoder`，
                // **没有任何视频解码符号，也没有 FfmpegVideoDecoder 这个类**。
                // 那个 `ExperimentalFfmpegVideoRenderer` 只是个壳，硬挂上去会在
                // createDecoder 里抛 FfmpegDecoderException，把「本来能播的软解」也搞坏。
                //
                // 所以：只有 native 明确支持该编码的视频解码时才挂；
                // 否则老实走系统软解 —— 它虽然解不了 10bit DoVi，
                // 但至少 8bit HEVC/H.264 是能解的，不会比现在更差。
                // Java 静态方法，Kotlin 里必须直接写全限定类名调用
                val available = androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()
                Log.w(
                    TAG,
                    "FFmpeg native 可用=$available 版本=" +
                        runCatching {
                            androidx.media3.decoder.ffmpeg.FfmpegLibrary.getVersion()
                        }.getOrNull(),
                )
                val h265Video = androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(
                    androidx.media3.common.MimeTypes.VIDEO_H265,
                )
                if (available && h265Video) {
                    val ffmpeg = androidx.media3.decoder.ffmpeg.ExperimentalFfmpegVideoRenderer(
                        allowedVideoJoiningTimeMs,
                        eventHandler,
                        eventListener,
                        /* maxDroppedFramesToNotify = */ 0,
                    )
                    out.add(0, ffmpeg)
                    Log.w(TAG, "软解已挂载 FFmpeg 视频解码器（优先于系统软解）")
                } else {
                    Log.w(
                        TAG,
                        "FFmpeg 不含视频解码，软解走系统解码器" +
                            "（AAR 为音频专用精简版，见 build.gradle 注释）",
                    )
                }
            }.onFailure {
                Log.w(TAG, "FFmpeg 视频渲染器装配失败，退回系统软解 ${it.javaClass.simpleName}")
            }
        }
        Log.i(TAG, "视频解码方式: ${if (softwareDecode) "软件" else "硬件"}（渲染器已按此重建）")
    }

    /** 只保留纯软件解码器；一个都没有时退回默认候选，保证还能播。 */
    private object SoftwareOnlySelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ): List<MediaCodecInfo> {
            val all = MediaCodecSelector.DEFAULT
                .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            val software = all.filter { it.softwareOnly }
            if (software.isEmpty() && all.isNotEmpty()) {
                Log.w(TAG, "$mimeType 没有纯软件解码器，回退到系统候选")
                return all
            }
            return software
        }
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val capabilities = AudioCapabilities.getCapabilities(context)
        Log.i(TAG, "音频输出能力: ${describe(capabilities)}")
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
            .setAudioCapabilities(capabilities)
            .build()
    }

    /**
     * 用可平移时间轴的文本渲染器替换 Media3 默认的 [TextRenderer]。
     *
     * 字幕延迟必须在这一层做：Media3 在轨道解析阶段就把 SRT / ASS / 内嵌文本轨
     * 统一成 cue，只有渲染器拿得到"当前播放位置"这个输入。此前自己解析字幕再贴到
     * SubtitleView 的方案对内嵌轨无能为力（MediaExtractor 读不到文本 sample），
     * 用户看到的正是"延迟不生效"。见 [OffsetTextRenderer]。
     */
    @UnstableApi
    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) {
        out.add(OffsetTextRenderer(StyleProbeTextOutput(output, onCueKind), outputLooper))
    }

    /**
     * **不建 metadata 渲染器**（2026-12-13）。
     *
     * 起因是 TS 系片源（现已不支持）的崩溃：真机堆栈为
     *   `ExoPlayerImplInternal: Caused by: java.lang.IllegalStateException`
     *     at `SpliceInfoDecoder.decode`
     *     at `SimpleMetadataDecoder.decode`
     *     at `MetadataRenderer.render`
     * 也就是：**容器早就解析成功了**（视频轨已读出、解码器已开始 FLUSHING），
     * 崩在「解析 SCTE-35 广告插入元数据」这一步 —— 那类流里常带私有段，
     * Media3 1.11.1 的 SpliceInfoDecoder 对某些写法会抛
     * IllegalStateException（它内部假定 splices 非空）。
     *
     * **保留这个行为的理由不只是 TS**：SCTE-35 是广播侧的东西（广告拼接、
     * 节目切换），本地播放器拿它没有任何用途；而任何封装（MKV/MP4 也可能内嵌
     * 私有 metadata 轨）都可能在 metadata 解析上踩到同类问题。
     * 所以直接返回空列表：
     *   · 少一个渲染器，启动略快；
     *   · 彻底不会因为某个片源的私有段写法而整部片子放不出来。
     */
    @UnstableApi
    override fun buildMetadataRenderers(
        context: Context,
        output: androidx.media3.exoplayer.metadata.MetadataOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) {
        // 故意不往 out 里放任何东西。
    }

    /** 把能力集翻成一行可读日志，接功放排查时直接看这行。 */
    private fun describe(capabilities: AudioCapabilities): String {
        val encodings = listOf(
            C.ENCODING_AC3 to "AC3",
            C.ENCODING_E_AC3 to "E-AC3",
            C.ENCODING_E_AC3_JOC to "E-AC3 JOC(Atmos)",
            C.ENCODING_DTS to "DTS",
            C.ENCODING_DTS_HD to "DTS-HD",
            C.ENCODING_DOLBY_TRUEHD to "TrueHD",
            C.ENCODING_AC4 to "AC-4",
        )
        val passthrough = encodings
            .filter { capabilities.supportsEncoding(it.first) }
            .joinToString("、") { it.second }
        return if (passthrough.isEmpty()) "仅 PCM（无直通）" else "可直通 $passthrough"
    }

    private companion object {
        const val TAG = "Playback"
    }
}

/**
 * 探测字幕 cue 的真实形态。
 *
 * 只看字幕轨的 MIME 会漏判：ASS/SSA 在部分片源里被 Media3 统一改写成
 * `application/x-media3-cues`，而 libass 解析出来的 cue 自带 bitmap，
 * SubtitleView 只负责把这张图贴上去 —— 字号、颜色、描边对它不是同一个渲染路径。
 * 等 cue 真的送出来再判，才能把所有「改了没反应」的字幕一网打尽。
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // 两套 onCues 都要转发，Media3 1.x 仍会按渲染路径挑其中一套调用
private class StyleProbeTextOutput(
    private val delegate: TextOutput,
    private val onCueKind: (Boolean) -> Unit,
) : TextOutput {

    /**
     * 把文本 cue 的片源位置字段清掉，让文本字幕统一按默认留白排，
     * 之后用户的上下位置调节由 `SubtitleView.translationY` 整体平移完成。
     *
     * 根因（2026-12-10 反编译 media3-ui 1.11.1 + 静态解析片源确证）：
     * `setApplyEmbeddedStyles(false)` 只会清 windowColor 与文字 span，
     * 不会清 `cue.line/lineType/lineAnchor`。WEB-DL 的 tx3g(mov_text) 字幕
     * 自带 line≈0.8，SubtitlePainter 优先用它定位，bottomPaddingFraction
     * 完全被忽略。把这些字段重置为 UNSET，painter 才会退回到底部留白比例。
     *
     * 只处理文本 cue：位图字幕（PGS/DVB/VobSub）保留片源的精确排版位置，
     * 它们与文本一起被 SubtitleView 整体平移，所以上下位置同样可调，
     * 只是字号/颜色/描边不可调。
     */
    private fun normalize(cues: List<Cue>): List<Cue> {
        var changed = false
        val out = cues.map { cue ->
            if (cue.bitmap != null || cue.text == null ||
                (cue.line == Cue.DIMEN_UNSET && cue.position == Cue.DIMEN_UNSET && cue.size == Cue.DIMEN_UNSET)
            ) {
                cue
            } else {
                changed = true
                cue.buildUpon()
                    .setLine(Cue.DIMEN_UNSET, Cue.LINE_TYPE_FRACTION)
                    .setLineAnchor(Cue.ANCHOR_TYPE_END)
                    .setPosition(Cue.DIMEN_UNSET)
                    .setPositionAnchor(Cue.TYPE_UNSET)
                    .setSize(Cue.DIMEN_UNSET)
                    .build()
            }
        }
        return if (changed) out else cues
    }

    override fun onCues(cues: List<Cue>) {
        // 空 cue 只是两句话之间的空档，不代表换了字幕类型；这时不改判定，
        // 否则位图字幕在每句之间都会把外观三项重新放开。
        if (cues.isNotEmpty()) onCueKind(cues.any { it.bitmap != null })
        delegate.onCues(normalize(cues))
    }

    override fun onCues(cueGroup: CueGroup) {
        if (cueGroup.cues.isNotEmpty()) {
            onCueKind(cueGroup.cues.any { it.bitmap != null })
        }
        delegate.onCues(CueGroup(normalize(cueGroup.cues), cueGroup.presentationTimeUs))
    }
}
