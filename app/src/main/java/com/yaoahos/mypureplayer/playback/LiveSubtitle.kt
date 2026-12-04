package com.yaoahos.mypureplayer.playback

import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 外挂文本字幕（SRT / WebVTT）的**实时**时间轴。
 *
 * 存在的理由：
 *
 * 调字幕延迟原本是「把整份字幕的时间戳平移，写成副本，再重新挂载」——
 * 重新挂载意味着 `setMediaItem + prepare`，画面会停一下（本地两三百毫秒，
 * 网络片源一两秒）。用户的原话是「不转圈了但是会停顿加载」。
 * 转圈只是被藏起来了，停顿才是真实的代价。
 *
 * 这里换一种做法：字幕文件解析成一张时间表，显示哪一句完全由
 * 「当前播放位置 − 偏移」决定。播放器一行代码都不碰，所以调延迟是**瞬时**的，
 * 画面、声音、缓冲状态全都不动，连正在显示的那一句都会立刻跟着挪。
 *
 * 只处理文本格式。ASS/SSA 由 libass 在原生层按视频时间直接渲染，
 * 没有对外的偏移接口，仍走"改写文件再挂载"那条路（见 Playback.shiftSubtitle）。
 */
internal class LiveSubtitle {

    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /** 按 startMs 升序。解析在 IO 线程、查询在主线程，用 @Volatile 保证换表可见 */
    @Volatile
    private var cues: List<Cue> = emptyList()
    private var loadedKey: String? = null

    /** 这份字幕能不能走实时偏移 */
    fun supports(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf("srt", "vtt", "webvtt")

    /**
     * 读入并解析字幕。返回 false 表示这份文件没有可用的时间轴（空文件、格式不认识）。
     *
     * 解析结果按「路径 + 修改时间 + 长度」缓存：连续点延迟不会反复读盘。
     * 任何异常都收敛成 false，让上层退回"改写副本再挂载"那条路 ——
     * 静默失败会让用户点了加号却什么都没发生。
     */
    fun load(file: File, name: String): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val key = "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        if (key == loadedKey && cues.isNotEmpty()) return true
        return runCatching {
            val text = decode(file.readBytes())
            val parsed = parse(text, name)
            if (parsed.isEmpty()) return false
            cues = parsed
            loadedKey = key
            true
        }.getOrElse {
            Log.w("Playback", "实时字幕解析失败：${it.javaClass.simpleName} ${it.message}")
            false
        }
    }

    /** 内嵌字幕轨提取出来的时间表（见 EmbeddedSubtitle） */
    fun loadEmbedded(parsed: List<Cue>, key: String): Boolean {
        if (parsed.isEmpty()) return false
        cues = parsed
        loadedKey = key
        return true
    }

    fun clear() {
        cues = emptyList()
        loadedKey = null
    }

    /** 解析出来的台词条数（排查用） */
    fun size(): Int = cues.size

    /**
     * [positionMs] 时刻该显示的字幕（已叠加偏移），没有则返回 null。
     *
     * 正偏移 = 字幕往后推：拿「当前位置 − 偏移」去时间表里查，
     * 于是同一句话会比原来晚 [shiftMs] 出现。
     */
    fun textAt(positionMs: Long, shiftMs: Long): String? {
        if (cues.isEmpty()) return null
        val t = positionMs - shiftMs
        // 二分找最后一条 start <= t 的 cue，再回头把仍在有效期内的都收上
        var low = 0
        var high = cues.lastIndex
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= t) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (found < 0) return null
        val active = ArrayList<String>(2)
        // 往回最多看 8 条：字幕偶尔会叠两三条，没必要扫整份文件
        var i = found
        var scanned = 0
        while (i >= 0 && scanned < 8) {
            val cue = cues[i]
            if (cue.startMs <= t && t < cue.endMs && cue.text.isNotBlank()) active.add(cue.text)
            i--
            scanned++
        }
        if (active.isEmpty()) return null
        // 越靠后的 cue 越"新"，拼在上面前面更符合阅读顺序
        active.reverse()
        return active.joinToString("\n")
    }

    // ------------------------------------------------------------------ 解析

    private val clock = Regex("""(?:(\d{1,3}):)?(\d{1,2}):(\d{2})[.,:](\d{1,3})""")

    private fun parse(text: String, name: String): List<Cue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        // 不用正则拆分：Android 的 ICU 正则对 `{`/`}` 比 JVM 严格得多，
        // 一条 `\{\\[^}]*}` 在桌面上能过、在真机上直接抛 PatternSyntaxException
        val blocks = normalized.split("\n\n")
        val out = ArrayList<Cue>(blocks.size)
        for (block in blocks) {
            val lines = block.trim('\n').lines()
            if (lines.isEmpty()) continue
            // WebVTT 的 WEBVTT 头、NOTE/STYLE/REGION 段不是台词
            val first = lines.first().trim()
            if (first.startsWith("WEBVTT", true) || first.startsWith("NOTE", true) ||
                first.startsWith("STYLE", true) || first.startsWith("REGION", true)
            ) continue
            val arrow = lines.indexOfFirst { it.contains("-->") }
            if (arrow < 0) continue
            val times = lines[arrow].split("-->")
            if (times.size < 2) continue
            val start = parseClock(times[0]) ?: continue
            // 结束时间后面可能跟着 VTT 的定位参数（align:start line:90%），只取时间部分
            val end = parseClock(times[1]) ?: continue
            if (end <= start) continue
            val body = lines.drop(arrow + 1).joinToString("\n").trim('\n')
            val clean = cleanText(body)
            if (clean.isBlank()) continue
            out.add(Cue(start, end, clean))
        }
        out.sortBy { it.startMs }
        return out
    }

    private fun parseClock(raw: String): Long? {
        val m = clock.find(raw) ?: return null
        val h = m.groupValues[1].ifBlank { "0" }.toLongOrNull() ?: return null
        val mi = m.groupValues[2].toLongOrNull() ?: return null
        val s = m.groupValues[3].toLongOrNull() ?: return null
        val ms = m.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        return ((h * 60 + mi) * 60 + s) * 1000L + ms
    }

    /**
     * 去掉 SRT 的 `<i>`、ASS 的 `{\an8}` 之类的标记；`\N` 当换行。
     *
     * 手写扫描而不用正则：Android 的 ICU 正则在真机上对 `{`/`}` 的处理与桌面 JVM 不同，
     * `\{\\[^}]*}` 这一条在桌面上能编译，装到手机上直接抛 PatternSyntaxException，
     * 整个实时偏移就静默失效了。
     */
    private fun cleanText(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                // {\...} 是 ASS 的覆盖标记（\an8、\pos(...)、\b1）；普通花括号原样保留
                c == '{' -> {
                    val close = raw.indexOf('}', i + 1)
                    if (close > i && i + 1 < raw.length && raw[i + 1] == '\\') {
                        i = close + 1
                    } else {
                        sb.append(c); i++
                    }
                }
                c == '\\' && i + 1 < raw.length && (raw[i + 1] == 'N' || raw[i + 1] == 'n') -> {
                    sb.append('\n'); i += 2
                }
                // <i> / </i> / <font color=...>：短标签整块丢掉
                c == '<' -> {
                    val close = raw.indexOf('>', i + 1)
                    if (close > i && close - i <= 32) i = close + 1 else { sb.append(c); i++ }
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
    }

    private fun decode(raw: ByteArray): String {
        if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() &&
            raw[2] == 0xBF.toByte()
        ) {
            return String(raw, 3, raw.size - 3, Charsets.UTF_8)
        }
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8
        return runCatching { String(raw, Charset.forName("GB18030")) }
            .getOrDefault(String(raw, Charsets.ISO_8859_1))
    }
}
