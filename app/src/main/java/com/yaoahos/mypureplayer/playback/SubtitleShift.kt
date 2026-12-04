package com.yaoahos.mypureplayer.playback

/**
 * 外挂字幕的时间轴平移。
 *
 * 为什么要在文件层面做：Media3 没有「字幕延迟」API，它把 cue 的时间当成字幕格式的一部分，
 * 交给渲染层时已经按时间过滤过（`onCues` 拿到的就是"此刻该显示的那几句"），
 * 在渲染层再改时间是改不动的。libass（ASS/SSA）更是在原生层直接消费时间戳。
 *
 * 所以走「改写一份带偏移的字幕文件，再重新挂载」：偏移从**原始文件**每次重算，
 * 不会在已经偏移过的副本上层层叠加，反复调整也不会漂。
 *
 * 只处理常见的三种文本格式。二进制/DVD SUB 之类没有通用文本时间轴，直接不支持。
 */
object SubtitleShift {

    /** 支持的时间戳格式 */
    private enum class Format { SRT, ASS }

    /** 秒/毫秒时间戳：`00:01:23,456`（SRT）或 `00:01:23.456`（WebVTT） */
    private val clockTime = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")

    /**
     * ASS 的时间戳是 `H:MM:SS.cc`，两位百分秒，小时可以超过两位。
     *
     * 必须与 [clockTime] 分开匹配：`0:00:01.00` 用毫秒规则会被当成 1.000 秒（碰巧对），
     * 但 `0:00:01.50` 会被读成 1.500 秒而不是 1.50 秒 —— 差 3 倍，整条时间轴全歪。
     */
    private val assTime = Regex("""(\d{1,3}):(\d{2}):(\d{2})[.:](\d{2})""")

    private fun formatOf(fileName: String): Format? = when (fileName.substringAfterLast('.', "").lowercase()) {
        "srt", "vtt", "webvtt" -> Format.SRT
        "ass", "ssa" -> Format.ASS
        else -> null
    }

    /** 这个字幕文件能不能做时间轴偏移 */
    fun supports(fileName: String): Boolean = formatOf(fileName) != null

    /**
     * 把 [text] 里所有时间戳整体平移 [deltaMs]，返回新文本。
     *
     * 早于 0 的时间点夹到 0：负时间在 SRT/VTT 里非法，播放器会丢弃整条字幕，
     * 于是"往前调 2 秒"会让片头几条直接消失 —— 夹紧只是把它们挤到开头。
     */
    fun shiftText(text: String, deltaMs: Long, fileName: String): String {
        val format = formatOf(fileName) ?: return text
        if (deltaMs == 0L) return text
        val deltaUs = deltaMs * 1_000L
        // WebVTT 规定小数点是 `.`，SRT 惯例是 `,`。写成另一种，VTT 解析器会直接跳过整行。
        val separator = if (fileName.substringAfterLast('.', "").lowercase() == "vtt") '.' else ','
        return when (format) {
            Format.SRT -> clockTime.replace(text) { m ->
                val us = parseClock(m) + deltaUs
                formatClock(us.coerceAtLeast(0L), m.groupValues[4].length, separator)
            }

            Format.ASS -> text.lineSequence().joinToString("\n") { line ->
                // 只动对话行：样式行、事件格式行里的 `0:00:00.00` 是占位字段，改了反而破坏文件
                if (!line.startsWith("Dialogue:", ignoreCase = true)) {
                    return@joinToString line
                }
                var replaced = 0
                assTime.replace(line) { m ->
                    if (replaced >= 2) {
                        m.value
                    } else {
                        replaced++
                        val us = parseAss(m) + deltaUs
                        formatAss(us.coerceAtLeast(0L))
                    }
                }
            }
        }
    }

    private fun parseClock(m: MatchResult): Long {
        val h = m.groupValues[1].toLong()
        val mi = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        val ms = m.groupValues[4].padEnd(3, '0').toLong()
        return ((h * 60 + mi) * 60 + s) * 1_000_000L + ms * 1_000L
    }

    private fun parseAss(m: MatchResult): Long {
        val h = m.groupValues[1].toLong()
        val mi = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        // 两位百分秒：`50` = 500ms
        val cs = m.groupValues[4].toLong() * 10_000L
        return ((h * 60 + mi) * 60 + s) * 1_000_000L + cs
    }

    /** 保持原文件的小数位数，避免 SRT 的 `,456` 被写成 `,4` 之后播放器解析不出毫秒 */
    private fun formatClock(us: Long, fractionDigits: Int, separator: Char): String {
        val totalMs = us / 1_000L
        val h = totalMs / 3_600_000L
        val mi = (totalMs / 60_000L) % 60
        val s = (totalMs / 1_000L) % 60
        val ms = totalMs % 1_000L
        val digits = fractionDigits.coerceIn(1, 3)
        val msText = when (digits) {
            1 -> ms / 100
            2 -> ms / 10
            else -> ms
        }
        return "%02d:%02d:%02d%c%0${digits}d".format(h, mi, s, separator, msText)
    }

    private fun formatAss(us: Long): String {
        val totalCs = us / 10_000L
        val h = totalCs / 360_000L
        val mi = (totalCs / 6_000L) % 60
        val s = (totalCs / 100L) % 60
        val cs = totalCs % 100L
        return "%d:%02d:%02d.%02d".format(h, mi, s, cs)
    }
}
