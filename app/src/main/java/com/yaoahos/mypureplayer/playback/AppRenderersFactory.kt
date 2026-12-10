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
     * 把文本 cue 的片源位置字段清掉，让字幕位置统一由
     * `SubtitleView.setBottomPaddingFraction()`（我们的位置调节）决定。
     *
     * 根因（2026-12-10 反编译 media3-ui 1.11.1 + 静态解析片源确证）：
     * `setApplyEmbeddedStyles(false)` 只会清 windowColor 与文字 span，
     * 不会清 `cue.line/lineType/lineAnchor`。WEB-DL 的 tx3g(mov_text) 字幕
     * 自带 line≈0.8，SubtitlePainter 优先用它定位，bottomPaddingFraction
     * 完全被忽略 —— 这正是「位置能调但不生效」。把这些字段重置为 UNSET，
     * painter 才会退回到底部留白比例。
     *
     * 只处理文本 cue：位图字幕（PGS/DVB/图形 ASS）必须保留片源的精确排版位置，
     * 且它们本来就走位图分支、四项已置灰。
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
        // 否则位图字幕在每句之间都会把四项重新放开。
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
