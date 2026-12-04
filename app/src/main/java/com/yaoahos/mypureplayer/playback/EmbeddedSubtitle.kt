package com.yaoahos.mypureplayer.playback

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbMediaDataSource
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.VideoItem
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * 从容器自带的文字轨里读出时间表，让内嵌字幕也能用「延迟」。
 *
 * Media3 只能按片源自己的时间轴吐 cue，没有偏移接口；外挂字幕可以改写文件，
 * 内嵌的做不到。这里把文字轨的 sample 读出来拼成 LiveSubtitle 的时间表，
 * 后续由实时叠加层按「位置 − 偏移」出句，播放器一行都不用碰。
 *
 * 只处理文本型轨（subrip / webvtt / 内嵌 SSA 文本）；位图型字幕（PGS/DVDSUB）
 * 没有可平移的文本时间轴，返回 null，由 UI 明确提示不支持。
 */
internal object EmbeddedSubtitle {

    private const val TAG = "Playback"
    private const val MAX_CUES = 20_000
    private const val MAX_BYTES_PER_CUE = 64 * 1024

    fun extract(item: VideoItem, server: SmbServer?): List<LiveSubtitle.Cue>? {
        val extractor = MediaExtractor()
        var source: MediaDataSource? = null
        try {
            if (item.source == MediaSource.SMB && server != null) {
                // 与缩略图抽帧共用同一条带预算的 SMB 数据源，不会把整部片子拉下来
                source = SmbMediaDataSource(server, item.uri, 96L * 1024 * 1024)
                extractor.setDataSource(source)
            } else {
                val path = item.localPath?.takeIf { it.isNotBlank() }
                    ?: Uri.parse(item.uri).takeIf { it.scheme == "file" }?.path
                    ?: return null
                extractor.setDataSource(path)
            }

            val allMimes = (0 until extractor.trackCount).joinToString(" | ") { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            }
            Log.i(TAG, "内嵌字幕轨道探测：$allMimes")
            val textTracks = (0 until extractor.trackCount).filter { i ->
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                mime.startsWith("text/", true) || mime.contains("subrip", true) ||
                    mime.contains("vtt", true) || mime.contains("ssa", true) ||
                    mime.contains("ass", true)
            }
            if (textTracks.isEmpty()) return null
            extractor.selectTrack(textTracks.first())
            val mime = extractor.getTrackFormat(textTracks.first())
                .getString(MediaFormat.KEY_MIME).orEmpty()

            val cues = ArrayList<LiveSubtitle.Cue>(512)
            val buffer = ByteBuffer.allocateDirect(MAX_BYTES_PER_CUE)
            val starts = ArrayList<Long>(512)
            while (cues.size < MAX_CUES) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val atUs = extractor.sampleTime
                val take = minOf(size, MAX_BYTES_PER_CUE)
                val bytes = ByteArray(take)
                buffer.get(bytes, 0, take)
                val raw = String(bytes, 0, take, StandardCharsets.UTF_8)
                    .replace("\uFEFF", "").trim()
                if (raw.isNotBlank()) {
                    val parsed = parseOne(raw, atUs / 1000L, mime)
                    if (parsed != null) {
                        starts.add(parsed.startMs)
                        cues.add(parsed)
                    }
                }
                if (!extractor.advance()) break
            }
            // sample 本身不带时长：用下一条的开始时间当本条的结束（最后一条给 5 秒）
            for (i in cues.indices) {
                val end = if (i + 1 < starts.size && starts[i + 1] > starts[i]) starts[i + 1]
                else cues[i].startMs + 5_000L
                cues[i] = cues[i].copy(endMs = end)
            }
            if (cues.isEmpty()) {
                Log.w(TAG, "内嵌字幕轨存在但没有可解析的文本 sample：mime=$mime")
                return null
            }
            Log.i(TAG, "内嵌字幕提取成功：${cues.size} 条 mime=$mime")
            return cues.sortedBy { it.startMs }
        } catch (e: Throwable) {
            Log.w(TAG, "内嵌字幕提取失败：${e.javaClass.simpleName} ${e.message}")
            return null
        } finally {
            runCatching { extractor.release() }
            runCatching { source?.close() }
        }
    }

    /** SRT sample 常带 "-->" 时间行；SSA 的 Dialogue 行自带时间戳；纯文本用 sample 时间 */
    private fun parseOne(raw: String, sampleMs: Long, mime: String): LiveSubtitle.Cue? {
        var text = raw
        var start = sampleMs
        var end = sampleMs + 5_000L

        val arrow = raw.indexOf("-->")
        if (arrow > 0) {
            val left = raw.substring(0, arrow).trim()
            val rightPart = raw.substring(arrow + 3)
            val nl = rightPart.indexOf('\n')
            val right = (if (nl >= 0) rightPart.substring(0, nl) else rightPart).trim()
            clock(left)?.let { start = it }
            clock(right)?.let { end = it }
            val body = if (nl >= 0) rightPart.substring(nl + 1) else ""
            text = body.lines().filter { it.isNotBlank() && !it.all { c -> c.isDigit() } }
                .joinToString("\n").trim()
        } else if (raw.startsWith("Dialogue:", true)) {
            val parts = raw.substringAfter(',', "").split(',', limit = 3)
            if (parts.size >= 3) {
                clock(parts[0].trim())?.let { start = it }
                clock(parts[1].trim())?.let { end = it }
            }
            text = raw.substringAfterLast(',', raw).trim()
        } else {
            // 有些容器把序号行和正文放在同一个 sample 里
            text = raw.lines().filter { it.isNotBlank() && !it.all { c -> c.isDigit() } }
                .joinToString("\n").trim()
        }
        if (end <= start) end = start + 5_000L
        if (text.isBlank()) return null
        return LiveSubtitle.Cue(start, end, text)
    }

    private val clockRe = Regex("""(\d{1,3}):(\d{2}):(\d{2})[.,](\d{1,3})""")

    private fun clock(s: String): Long? {
        val m = clockRe.find(s) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val sec = m.groupValues[3].toLongOrNull() ?: return null
        val fracText = m.groupValues[4]
        val frac = when {
            fracText.length >= 3 -> fracText.substring(0, 3).toLongOrNull() ?: 0L
            fracText.length == 2 -> (fracText.toLongOrNull() ?: 0L) * 10L
            else -> (fracText.toLongOrNull() ?: 0L) * 100L
        }
        return ((h * 3600L + min * 60L + sec) * 1000L) + frac
    }
}
