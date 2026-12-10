package com.yaoahos.mypureplayer.media

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * MP4 缩略图的硬解兜底：MediaExtractor 取首个关键帧 → MediaCodec 解码。
 *
 * 为什么不用 MediaMetadataRetriever：真机上这批 1080p WEB-DL 即使把片头
 * （含 moov）导成本地 24MB 文件，`getScaledFrameAtTime` 仍然超过 8 秒不返回；
 * 而同文件的播放链路靠 MediaCodec 正常出画面。说明卡住的是取帧器的定位逻辑，
 * 不是片源本身。MX Player 一类播放器对怪异片源也是绕开取帧器、直接解样本。
 *
 * MediaCodec 的同步接口背后是 ALooper：必须在带 Looper 的线程上跑，
 * 否则部分 ROM 会永久阻塞在 configure/start。整条调用用 CountDownLatch
 * 限时，超时只放弃这一轮，解码线程仍在自己的 Looper 上继续跑完。
 */
internal object Mp4ClipDecoder {

    private const val TAG = "MPPthumb"
    private const val MAX_SAMPLE_BYTES = 12 * 1024 * 1024

    private val decodeThread: HandlerThread by lazy {
        HandlerThread("thumb-mp4-decode").apply { start() }
    }
    private val decodeHandler: Handler by lazy { Handler(decodeThread.looper) }

    fun decodeFirstFrame(
        file: File,
        maxWidth: Int,
        fallbackWidth: Int = 0,
        fallbackHeight: Int = 0,
        timeoutMs: Long = 20_000L,
    ): Bitmap? {
        val holder = AtomicReference<Bitmap?>(null)
        val done = CountDownLatch(1)
        decodeHandler.post {
            try {
                holder.set(decodeOnLooper(file, maxWidth, fallbackWidth, fallbackHeight))
            } catch (t: Throwable) {
                Log.w(TAG, "MP4 硬解异常：${t.javaClass.simpleName} ${t.message}")
            } finally {
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "MP4 硬解超时 ${timeoutMs}ms")
            return null
        }
        return holder.get()
    }

    private fun decodeOnLooper(
        file: File,
        maxWidth: Int,
        fallbackWidth: Int,
        fallbackHeight: Int,
    ): Bitmap? {
        val extractor = MediaExtractor()
        val t0 = System.currentTimeMillis()
        Log.d(TAG, "MP4 硬解开始 ${file.length() / 1024}KB")
        try {
            extractor.setDataSource(file.absolutePath)
            Log.d(TAG, "MP4 硬解 setDataSource ${System.currentTimeMillis() - t0}ms")
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/", true) == true
            } ?: run {
                Log.w(TAG, "MP4 片段没有视频轨")
                return null
            }
            val fmt = extractor.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(track)
            Log.d(TAG, "MP4 硬解选轨 ${System.currentTimeMillis() - t0}ms mime=$mime")
            // 从头找最近的关键帧：不按时间比例猜，稀疏/截断片段也能取到第一帧。
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            Log.d(TAG, "MP4 硬解 seek ${System.currentTimeMillis() - t0}ms")
            val buffer = ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size <= 0) {
                Log.w(TAG, "MP4 片段读不到视频样本")
                return null
            }
            val data = ByteArray(size)
            buffer.get(data)
            val isKey = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            Log.d(TAG, "MP4 硬解读到样本 ${size / 1024}KB ${System.currentTimeMillis() - t0}ms")
            if (fmt.getInteger(MediaFormat.KEY_WIDTH) <= 0 && fallbackWidth > 0) {
                fmt.setInteger(MediaFormat.KEY_WIDTH, fallbackWidth)
            }
            if (fmt.getInteger(MediaFormat.KEY_HEIGHT) <= 0 && fallbackHeight > 0) {
                fmt.setInteger(MediaFormat.KEY_HEIGHT, fallbackHeight)
            }
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(size, 1 shl 20))

            Log.d(TAG, "MP4 硬解创建解码器 ${System.currentTimeMillis() - t0}ms")
            // MIUI 上 createDecoderByType 会枚举全部编解码器，冷启动时能卡满 9 秒
            // （真机日志：setDataSource/seek/读样本都只花 73ms，下一步再无输出）。
            // 按名字直接建，1080p 软件 AVC 解一帧只要几十毫秒，缩略图完全够用。
            // K20 Pro 真机：按顺序试 "c2.android.avc.decoder" 时 createByCodecName
            // 永久阻塞 20 秒（日志停在「创建解码器 14ms」，下一个"选中"再无输出）。
            // 播放链路实际用的是高通 OMX 硬解，把它排到最前；C2 全部去掉，
            // 避免 MIUI 上 C2 初始化卡死拖垮缩略图。
            val names = if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                listOf(
                    "OMX.qcom.video.decoder.avc",
                    "OMX.google.h264.decoder",
                )
            } else emptyList()
            var codec: MediaCodec? = null
            for (name in names) {
                codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull()
                if (codec != null) {
                    Log.d(TAG, "MP4 硬解选中 $name ${System.currentTimeMillis() - t0}ms")
                    break
                }
            }
            if (codec == null) codec = MediaCodec.createDecoderByType(mime)
            try {
                val t1 = System.currentTimeMillis()
                Log.d(TAG, "MP4 硬解 configure 前 ${System.currentTimeMillis() - t0}ms")
                codec.configure(fmt, null, null, 0)
                Log.d(TAG, "MP4 硬解 configure 后 ${System.currentTimeMillis() - t1}ms")
                codec.start()
                Log.d(TAG, "MP4 解码器 configure+start ${System.currentTimeMillis() - t1}ms")
                val inIndex = codec.dequeueInputBuffer(5_000L)
                if (inIndex < 0) {
                    Log.w(TAG, "MP4 解码器拿不到输入缓冲")
                    return null
                }
                codec.getInputBuffer(inIndex)?.apply {
                    clear()
                    put(data)
                }
                codec.queueInputBuffer(
                    inIndex, 0, size, 0L,
                    if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
                val info = MediaCodec.BufferInfo()
                val deadline = System.currentTimeMillis() + 4_000L
                while (System.currentTimeMillis() < deadline) {
                    val index = codec.dequeueOutputBuffer(info, 200L)
                    if (index >= 0 && info.size > 0) {
                        val image = codec.getOutputImage(index)
                        codec.releaseOutputBuffer(index, false)
                        if (image != null) {
                            val bitmap = MkvClipDecoder.yuvToBitmap(image, maxWidth)
                            image.close()
                            Log.d(TAG, "MP4 硬解出图 ${System.currentTimeMillis() - t1}ms")
                            return bitmap
                        }
                    }
                }
                Log.w(TAG, "MP4 解码器 4 秒内没有输出帧")
                return null
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        } finally {
            runCatching { extractor.release() }
        }
    }
}
