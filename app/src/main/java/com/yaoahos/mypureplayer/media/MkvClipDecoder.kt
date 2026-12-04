package com.yaoahos.mypureplayer.media

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import java.io.File
import java.nio.ByteBuffer

/**
 * 从「MKV 头部 + 关键帧 Cluster」拼出的小片段里解一帧画面。
 *
 * 为什么不用系统 MediaExtractor：这种片段声明着整集的时长（41 分钟）而实际只有几 MB，
 * 系统 extractor 会先建一张巨大的帧索引表（实测直接申请 2.45GB 内存并失败），随后
 * `setDataSource`/`getFrameAtTime` 永久卡住 —— 元数据能读出来（宽高、时长都拿到了），
 * 就是取不到画面。把 Segment/Duration 都改写成真实值也没用。
 *
 * 这里换成 Media3 自带的 MkvExtractor 做解复用（纯 Java，逐元素读，不预建索引），
 * 由它给出正确的 csd（CodecPrivate 转 hvcC/avcC）和第一个关键帧样本，再交给
 * MediaCodec 硬解。MX Player 一类播放器就是这条路。
 */
@UnstableApi
internal object MkvClipDecoder {

    private const val TAG = "MkvClip"

    /** 诊断输出：界面层把它接到缩略图缓存目录的 probe.log，出问题时可直接 pull 出来看 */
    @Volatile
    var diag: (String) -> Unit = {}

    /** 视频轨解析结果：解码器格式 + 第一个关键帧（Annex-B） */
    private class VideoSample(val format: MediaFormat, val data: ByteArray, val isKey: Boolean)

    fun decodeClip(file: File, maxWidth: Int): Bitmap? = runCatching {
        // MediaCodec 必须在带 Looper 的线程上创建与操作：在纯 IO 线程上它的内部
        // 消息循环没人跑，configure/start 之后状态机永远不推进 —— 实测线程直接挂在
        // native 调用里，连 finally 都执行不到（片段文件残留就是这个原因）。
        runOnLooperThread {
            val sample = extractFirstVideoSample(file)
            if (sample == null) {
                diag("  解码: 没解出视频样本")
                Log.d(TAG, "片段里没解出视频样本")
                return@runOnLooperThread null
            }
            val desc = "样本=${sample.data.size}B key=${sample.isKey} " +
                "${sample.format.getString(MediaFormat.KEY_MIME)} " +
                "${sample.format.getInteger(MediaFormat.KEY_WIDTH)}x" +
                "${sample.format.getInteger(MediaFormat.KEY_HEIGHT)}"
            Log.d(TAG, desc)
            diag("  $desc")
            decode(sample, maxWidth)
        }
    }.onFailure {
        diag("  解码异常 ${it.javaClass.simpleName}: ${it.message}")
        Log.d(TAG, "片段解码失败 ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 在一个带 Looper 的后台线程上执行 [block]，超时返回 null。
     *
     * 用 HandlerThread 而不是 Dispatchers.IO：MediaCodec 的同步接口背后是 ALooper
     * 驱动的状态机，线程上没有 Looper 时它会一直等一个永远不会送达的消息。
     */
    private fun runOnLooperThread(block: () -> Bitmap?): Bitmap? {
        val thread = android.os.HandlerThread("mkv-clip-decoder")
        thread.start()
        val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>()
        val done = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(thread.looper).post {
            try {
                holder.set(block())
            } catch (t: Throwable) {
                diag("  线程内异常 ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                done.countDown()
            }
        }
        val finished = done.await(7, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) diag("  解码线程超时未返回")
        runCatching { thread.quitSafely() }
        return holder.get()
    }

    // ------------------------------------------------------------ 解复用

    private fun extractFirstVideoSample(file: File): VideoSample? {
        val dataSource = FileDataSource()
        val length = dataSource.open(DataSpec(android.net.Uri.fromFile(file)))
        try {
            val track = Collector()
            val extractor: Extractor = MatroskaExtractor()
            extractor.init(track)
            val position = PositionHolder()
            val input = DefaultExtractorInput(dataSource, 0L, length)
            var guard = 0
            // 片段截掉了 Cues，SeekHead 还指在文件外：读到后面必然报错。
            // 这里把异常吞掉 —— 只要第一个关键帧样本已经收下，就不影响出图。
            try {
                while (!track.ready && guard++ < 4096) {
                    if (extractor.read(input, position) == Extractor.RESULT_END_OF_INPUT) break
                }
            } catch (t: Throwable) {
                diag("  解复用中断 ${t.javaClass.simpleName}: ${t.message}")
            }
            return track.build(maxWidth = Int.MAX_VALUE)
        } finally {
            runCatching { dataSource.close() }
        }
    }

    /**
     * 收下 MkvExtractor 吐出的轨道信息与样本，只保留视频轨的第一个关键帧。
     *
     * MkvExtractor 会先回调 [track] 建立轨道，再 [format] 给出带 csd 的格式，
     * 最后通过 `sampleData` + `sampleMetadata` 交付一帧数据。
     */
    private class Collector : ExtractorOutput {
        private val outputs = ArrayList<TrackCollector>()
        var ready = false
            private set

        override fun track(id: Int, type: Int): TrackOutput {
            val c = TrackCollector(type) { ready = true }
            outputs.add(c)
            return c
        }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        fun build(@Suppress("UNUSED_PARAMETER") maxWidth: Int): VideoSample? {
            diag("  轨道数=${outputs.size} 类型=" + outputs.joinToString(",") { it.type.toString() })
            val v = outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?: return null
            return v.sample()
        }
    }

    private class TrackCollector(
        val type: Int,
        private val onReady: () -> Unit,
    ) : TrackOutput {

        private var format: Format? = null
        private val buffer = java.io.ByteArrayOutputStream()
        private var keyFrame = false
        private var expectedSize = 0
        private var collected = 0

        fun sample(): VideoSample? {
            val f = format ?: return null
            var mime = f.sampleMimeType ?: return null
            if (!mime.startsWith("video/")) return null
            // 杜比视界 Profile 8 的容器里 MIME 报 video/dolby-vision，但码流本身是
            // HEVC 主体 + RPU（兼容层），系统并没有名为 dolby-vision 的解码器
            // （真机报 NAME_NOT_FOUND）。按 HEVC 解主体即可拿到画面。
            if (mime == "video/dolby-vision") mime = "video/hevc"
            if (buffer.size() <= 0) {
                diag("  buffer 空，未收到样本")
                return null
            }
            val width = f.width.takeIf { it > 0 } ?: run {
                diag("  format 无宽高 ${f.width}x${f.height}")
                return null
            }
            val height = f.height.takeIf { it > 0 } ?: return null
            val mf = MediaFormat.createVideoFormat(mime, width, height)
            f.initializationData.forEachIndexed { i, bytes ->
                if (i < 3) mf.setByteBuffer("csd-$i", ByteBuffer.wrap(bytes))
            }
            // 不转 Annex-B：MKV 的 Block 本来就是「4 字节长度 + NAL」，配 hvcC/avcC 作 csd
            // 时 MediaCodec 正好吃这种格式（ExoPlayer 的 MediaCodecVideoRenderer 就这么喂）。
            // 之前多转一道起始码，反而把 NAL 边界搞坏，样本到了却解不出帧。
            Log.d(TAG, "轨道 $mime ${width}x$height csd=${f.initializationData.size}段")
            return VideoSample(mf, buffer.toByteArray(), keyFrame)
        }

        override fun format(format: Format) {
            this.format = format
            diag("  format回调 type=$type ${format.sampleMimeType} ${format.width}x${format.height} csd=${format.initializationData.size}")
        }

        override fun sampleData(
            input: androidx.media3.common.DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            if (buffer.size() == 0) diag("  sampleData part=$sampleDataPart len=$length")
            val chunk = ByteArray(minOf(length, 256 * 1024))
            var total = 0
            while (total < length) {
                val n = input.read(chunk, 0, minOf(chunk.size, length - total))
                if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) break
                    return androidx.media3.common.C.RESULT_END_OF_INPUT
                }
                buffer.write(chunk, 0, n)
                total += n
            }
            return total
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            append(data, length)
        }

        private fun append(data: ParsableByteArray, length: Int) {
            val off = data.position
            buffer.write(data.data, off, minOf(length, data.limit() - off))
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            expectedSize = size
            collected = buffer.size()
            keyFrame = flags and androidx.media3.common.C.BUFFER_FLAG_KEY_FRAME != 0
            diag("  metadata type=$type size=$size collected=$collected key=$keyFrame")
            if (collected > 0 && size > 0) onReady()
        }
    }

    /** 「4 字节长度 + NAL」→ Annex-B 起始码分隔 */
    private fun toAnnexB(buf: ByteArray): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var p = 0
        while (p + 4 <= buf.size) {
            val len = ((buf[p].toInt() and 0xFF) shl 24) or
                ((buf[p + 1].toInt() and 0xFF) shl 16) or
                ((buf[p + 2].toInt() and 0xFF) shl 8) or
                (buf[p + 3].toInt() and 0xFF)
            p += 4
            if (len <= 0 || p + len > buf.size) return null
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(buf, p, len)
            p += len
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    // ------------------------------------------------------------ 解码

    private fun decode(sample: VideoSample, maxWidth: Int): Bitmap? {
        val mime = sample.format.getString(MediaFormat.KEY_MIME) ?: return null
        // 必须沿用解复用器给的原始格式（含它填好的 csd 与真实分辨率）。
        // 之前按缩略图尺寸另建一个 512x288 的格式，hvcC 里却声明着 3840x2160，
        // 解码器 configure 时直接卡住不返回。缩小交给取帧后的采样缩放去做。
        val srcW = sample.format.getInteger(MediaFormat.KEY_WIDTH)
        val srcH = sample.format.getInteger(MediaFormat.KEY_HEIGHT)
        val format = MediaFormat.createVideoFormat(mime, srcW, srcH)
        for (i in 0 until 3) {
            sample.format.getByteBuffer("csd-$i")?.let { format.setByteBuffer("csd-$i", it) }
        }
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(sample.data.size, 1 shl 20))

        diag(
            "  配置 ${format.getInteger(MediaFormat.KEY_WIDTH)}x${format.getInteger(MediaFormat.KEY_HEIGHT)} " +
                "csd=" + (0 until 3).count { format.containsKey("csd-$it") } + "段",
        )
        // 必须挑硬件解码器：默认可能落到 c2.android.hevc.decoder（软解），
        // 4K 软解一帧要几十秒，表现出来就是 configure/start 之后再也不返回。
        // 注意：不要用 MediaCodecList 枚举硬件解码器 —— MIUI 上那次构造会阻塞
        // （实测整条抽帧链在它上面卡满 7 秒），createDecoderByType 走同一套选择逻辑。
        diag("  创建解码器 $mime")
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            val tCfg = System.currentTimeMillis()
            codec.configure(format, null, null, 0)
            diag("  configure ${System.currentTimeMillis() - tCfg}ms")
            codec.start()
            diag("  start ${System.currentTimeMillis() - tCfg}ms")
            val inIndex = codec.dequeueInputBuffer(10_000L)
            if (inIndex < 0) {
                diag("  拿不到输入缓冲")
                return null
            }
            codec.getInputBuffer(inIndex)?.apply {
                clear()
                put(sample.data)
            }
            codec.queueInputBuffer(
                inIndex, 0, sample.data.size, 0L,
                if (sample.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val index = codec.dequeueOutputBuffer(info, 200L)
                if (index >= 0 && info.size > 0) {
                    val image = codec.getOutputImage(index)
                    codec.releaseOutputBuffer(index, false)
                    if (image != null) return yuvToBitmap(image, maxWidth)
                }
            }
            diag("  3 秒内没有输出帧")
            Log.d(TAG, "3 秒内没有输出帧")
            return null
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    /** 找一个支持该 MIME 的硬件解码器；没有就返回 null 走默认 */
    private fun pickHardwareDecoder(mime: String): String? = runCatching {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        infos.firstOrNull { info ->
            if (info.isEncoder) return@firstOrNull false
            if (!info.supportedTypes.any { it.equals(mime, true) }) return@firstOrNull false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated else true
        }?.name
    }.getOrNull()

    /**
     * YUV_420_888 → ARGB_8888，按 [maxWidth] 采样缩放。
     *
     * 4K 帧有 830 万像素，逐像素转换再缩放要几百毫秒；缩略图只要 512 宽，
     * 直接按步长取样，工作量降到原来的 1/50。
     */
    private fun yuvToBitmap(image: Image, maxWidth: Int): Bitmap? {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val yPlane = image.planes[0]
        val uPlane = image.planes.getOrNull(1)
        val vPlane = image.planes.getOrNull(2)
        val yBuf = yPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uBuf = uPlane?.buffer
        val vBuf = vPlane?.buffer
        val uRow = uPlane?.rowStride ?: 0
        val uPix = uPlane?.pixelStride ?: 1

        val targetW = minOf(maxWidth, w).coerceAtLeast(1)
        val targetH = (h.toLong() * targetW / w).toInt().coerceAtLeast(1)
        val stepX = maxOf(1, w / targetW)
        val stepY = maxOf(1, h / targetH)

        val out = IntArray(targetW * targetH)
        for (ty in 0 until targetH) {
            val sy = ty * stepY
            if (sy >= h) break
            val yBase = sy * yRow
            val uvRow = sy / 2
            for (tx in 0 until targetW) {
                val sx = tx * stepX
                if (sx >= w) break
                val yv = yBuf.get(yBase + sx * yPix).toInt() and 0xFF
                var u = 0
                var v = 0
                if (uBuf != null && vBuf != null) {
                    val uvOff = uvRow * uRow + (sx / 2) * uPix
                    if (uvOff < uBuf.limit()) u = (uBuf.get(uvOff).toInt() and 0xFF) - 128
                    if (uvOff < vBuf.limit()) v = (vBuf.get(uvOff).toInt() and 0xFF) - 128
                }
                val c = (yv - 16).coerceAtLeast(0)
                val r = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
                out[ty * targetW + tx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(out, targetW, targetH, Bitmap.Config.ARGB_8888)
    }
}
