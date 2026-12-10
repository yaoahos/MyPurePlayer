package com.yaoahos.mypureplayer.playback

import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.SubtitleParser.OutputOptions
import androidx.media3.extractor.text.SubtitleParser.Factory

/**
 * 把 ASS / SSA 事件交给 Media3 的**文本**字幕层排版。
 *
 * 背景（2026-12-10 真机确证）：ass-media 的 CUES 模式虽然叫 "CUES"，但
 * `AssSubtitleParser.parse()` 对每条事件调用 libass `renderFrame()`，拿回
 * `AssTex.bitmap` 后只构造 `Cue.Builder().setBitmap(...)`。media3-ui 的
 * `SubtitlePainter.draw()` 一旦看到 `Cue.bitmap != null` 就完全走位图分支，
 * `textPaint`（字号/颜色/描边）与 `bottomPaddingFraction`（位置）一次都不读。
 * 因此位图 cue 上四项设置**全部无效** —— 这正是用户反馈的「颜色大小/描边/
 * 位置有的没效果，但按钮没置灰」。
 *
 * 主流播放器（mpv / VLC / Kodi）保留 libass 渲染，同时把用户的字号/颜色/
 * 描边设置翻译成 libass 样式覆盖（mpv 的 `sub-ass-override=force` +
 * `sub-ass-style-overrides`）。本项目用的 ass-media 0.6.0-beta01 没有暴露
 * 等价的 JNI 入口，因此采用同样的目标、不同的实现：**事件文本交给
 * SubtitleView 排版**，样式与位置完全由我们的 CaptionStyleCompat 决定。
 * 代价是 ASS 的卡拉 OK / 矢量绘图等高级特效不再参与显示；与「能点却没
 * 反应」相比，这是更小的代价。真正的图形字幕（PGS / VobSub / DVB）仍走
 * 原来的位图路径，四项照旧置灰。
 *
 * 这里直接读对话行，不用 libass 的 AssTrack：文本本来就要剥掉 ASS 覆盖标签，
 * 时间轴只需要 Dialogue 的起止字段，没有别的信息要借库内部对象。
 */
@UnstableApi
internal class AdjustableAssParserFactory(
    private val delegate: Factory = DefaultSubtitleParserFactory(),
) : Factory {

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        delegate.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser =
        if (isAss(format)) AdjustableAssParser(format) else delegate.create(format)

    internal companion object {
        fun isAss(format: Format): Boolean {
            val values = listOfNotNull(format.sampleMimeType, format.codecs)
                .map { it.lowercase() }
            return values.any {
                it == MimeTypes.TEXT_SSA ||
                    it == "text/x-ass" || it == "application/x-ass" ||
                    it == "application/x-ssa" || it.contains("substation")
            }
        }
    }
}

@UnstableApi
private class AdjustableAssParser(
    format: Format,
) : SubtitleParser {

    /** 内嵌 MKV 的 sample 只有对话行；外挂 .ass 文件一次给完整脚本头。 */
    private val segmented = format.containerMimeType == MimeTypes.VIDEO_MATROSKA

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: OutputOptions,
        output: androidx.media3.common.util.Consumer<CuesWithTiming>,
    ) {
        if (length <= 0) return
        val source = String(data, offset, length, Charsets.UTF_8).replace("\uFEFF", "")
        val dialogues = source.lines().filter { it.trimStart().startsWith("Dialogue:", true) }
        var count = 0
        if (dialogues.isNotEmpty()) {
            for (line in dialogues) {
                val fields = line.trimStart().substringAfter(':').split(',', limit = 10)
                // ASS: Layer,Start,End,Style,Name,MarginL,R,V,Effect,Text
                // SSA: Marked=0,Start,End,Style,Name,MarginL,R,V,Effect,Text
                if (fields.size < 10) continue
                val startMs = clockMs(fields[1]) ?: continue
                var endMs = clockMs(fields[2]) ?: (startMs + 5_000L)
                if (endMs <= startMs) endMs = startMs + 5_000L
                val text = plainText(fields[9]) ?: continue
                val cue = Cue.Builder().setText(text).build()
                output.accept(
                    CuesWithTiming(listOf(cue), startMs * 1_000L, (endMs - startMs) * 1_000L),
                )
                count++
            }
        } else {
            // 少数片源把对话行去掉前缀、只给正文；用容器给的 sample 时间兜底。
            val text = plainText(source) ?: return
            val startUs = outputOptions.startTimeUs
            output.accept(
                CuesWithTiming(
                    listOf(Cue.Builder().setText(text).build()),
                    startUs,
                    5_000_000L,
                ),
            )
            count = 1
        }
        if (count > 0) Log.d(TAG, "ASS 文本cue $count 条 内嵌=$segmented")
    }

    override fun getCueReplacementBehavior(): Int =
        // 与 libass 的 AssSubtitleParser 一致：一批 cue 直接替换上一批。
        2

    private companion object {
        const val TAG = "Playback"
        val OVERRIDE = Regex("""\{[^}]*\}""")
        val HTML_TAG = Regex("""<[^>]+>""")
        val DRAWING = Regex("""\{\\[pP][1-9]""")
        val CLOCK = Regex("""(\d{1,3}):(\d{1,2}):(\d{1,2})[.:](\d{1,3})""")

        /** ASS 的 0:00:01.23 与 SSA 的 0:00:01:23 都按百分秒读。 */
        fun clockMs(s: String): Long? {
            val m = CLOCK.find(s) ?: return null
            val h = m.groupValues[1].toLongOrNull() ?: return null
            val min = m.groupValues[2].toLongOrNull() ?: return null
            val sec = m.groupValues[3].toLongOrNull() ?: return null
            val fracText = m.groupValues[4]
            val cs = when {
                fracText.length >= 2 -> fracText.substring(0, 2).toLongOrNull() ?: 0L
                else -> (fracText.toLongOrNull() ?: 0L) * 10L
            }
            return ((h * 3600L + min * 60L + sec) * 1000L) + cs * 10L
        }

        /** 去掉 ASS 覆盖标签，只留可读台词；纯绘图事件没有文字，直接丢弃。 */
        fun plainText(raw: String): String? {
            if (DRAWING.containsMatchIn(raw)) return null
            val cleaned = OVERRIDE.replace(raw, "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
            return HTML_TAG.replace(cleaned, "").trim().takeIf { it.isNotBlank() }
        }
    }
}
