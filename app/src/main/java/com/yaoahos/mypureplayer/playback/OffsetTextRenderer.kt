package com.yaoahos.mypureplayer.playback

import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.SubtitleDecoderFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer

/**
 * 支持整体时间平移的字幕渲染器。
 *
 * 实现参考开源播放器 Next Player 的 nextlib：`TextRenderer` 没有公开的偏移接口，
 * 但它在 `render(positionUs, ...)` 里用传入的播放位置去 cue 时间表取当前句，
 * 所以把送进去的位置减掉偏移量，就能让整条字幕时间轴平移，且不重开媒体、不丢画面。
 *
 * 关键点：偏移发生在渲染器层，Media3 已经把 SRT / ASS / 内嵌文本轨统一解析成 cue，
 * 因此内嵌字幕同样能平移 —— 这正是此前自己解析字幕再贴的方案做不到的。
 *
 * 正数 = 字幕延后：画面 5s 时去查 3s 的台词，于是那句台词晚 2s 出现。
 */
@UnstableApi
internal class OffsetTextRenderer(
    output: TextOutput,
    outputLooper: Looper?,
    decoderFactory: SubtitleDecoderFactory = SubtitleDecoderFactory.DEFAULT,
    private val delegate: TextRenderer = TextRenderer(output, outputLooper, decoderFactory),
) : Renderer by delegate {

    /** 字幕偏移（毫秒），正数 = 延后。渲染线程读，UI 线程写，故 volatile。 */
    @Volatile
    var offsetMs: Long = 0L

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val adjusted = positionUs - offsetMs * 1_000L
        // 不要 clamp 到 0：字幕延后于片头时，取 0 时刻的 cue 会让第一句常驻。
        // 直接把负值交给 TextRenderer —— 内部按 cue.startTimeUs 比较，负位置早于
        // 所有 cue，自然输出空字幕列表；等 adjusted 追上第一句才显示，行为正确。
        delegate.render(adjusted, elapsedRealtimeUs)
    }
}
