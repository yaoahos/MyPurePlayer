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

    /** 视频轨解析结果：解码器格式 + 样本数据 */
    private class VideoSample(
        val format: MediaFormat,
        val data: ByteArray,
        val isKey: Boolean,
        /** 该样本在片段内的时间戳（微秒，已减去首簇基准） */
        val ptsUs: Long = 0L,
    )

    /** 一次解复用收集到的全部视频样本（同一条轨、按时间顺序） */
    private class ClipSamples(
        val format: MediaFormat,
        val width: Int,
        val height: Int,
        val samples: List<VideoSample>,
    )

    /**
     * **单次解码、多点取样、挑最好的一张**。
     *
     * 与 [decodeClipAt] 的区别：那个是「按比例取一张，不满意再解一遍」——
     * 最多解 5 遍（实测 2001 花了 12.4 秒），而且「满意」的判据很容易误判
     * （黑场星空可能被判通过，logo 反而被拒）。
     *
     * 这里一趟解码里，对 [fractions] 对应的每个时刻各留一张候选图，
     * 用调用方给的 [score] 打分，取最高分。一次解码的成本，
     * 换来「从几张里挑信息量最大的」，比反复重解既快又稳。
     *
     * @param score 分数越高越适合当封面；负数表示不可用。
     */
    fun decodeClipBest(
        file: File,
        maxWidth: Int,
        fractions: DoubleArray,
        score: (Bitmap) -> Int,
    ): Bitmap? = runCatching {
        runOnLooperThread {
            val samples = extractVideoSamples(file, MAX_SAMPLES)
            if (samples == null || samples.samples.isEmpty()) {
                diag("  多帧: 没解出视频样本")
                return@runOnLooperThread null
            }
            // **必须从关键帧开始喂**（2026-07-06 实测确认的根因）。
            //
            // 片段是按 Cues 切的，但切点可能落在 GOP 中间：日志里首帧时间码
            // 41000us、而样本里 key=false 居多。MediaCodec 在这种情形下会
            // 收下前几个输入 buffer 后**再也不产出任何输出**（dequeue 永远 -1），
            // 表现为「多帧取图一张都没拿到、缩略图退回胶片占位」。
            // 解码器要的是 IDR；从它后面开始喂，它就一直等一个永远不会到来的关键帧。
            //
            // 所以这里把前导的非关键帧整段丢掉，只为「从关键帧起、到片段结束」这段解码。
            val keyStart = samples.samples.indexOfFirst { it.isKey }
            if (keyStart < 0) {
                diag("  多帧: 样本里没有关键帧，无法解码")
                return@runOnLooperThread null
            }
            val usable = if (keyStart == 0) samples.samples else samples.samples.subList(keyStart, samples.samples.size)
            diag("  多帧: 丢弃前 ${keyStart} 个非关键帧，实际喂 ${usable.size} 个")
            val first = usable.first().ptsUs
            val last = usable.last().ptsUs
            // 喂入上限：覆盖到「最晚的候选时刻 + 一点余量」即可，不必解完整段
            val feedUntilUs = (first + (last - first) * fractions.max()).toLong() +
                SHOT_FEED_TAIL_US
            val span = (last - first).coerceAtLeast(1L)
            // 每档比例换算成一个目标时刻；按时间排序，便于解码时顺序判断
            val targets = fractions.map { first + (span * it).toLong() }.sorted()
            diag("  多帧: 片段 ${first}~${last}us（${(span / 1000)}ms），" +
                "${usable.size} 个样本，候选 ${targets.size} 个时刻")

            val mime = samples.format.getString(MediaFormat.KEY_MIME) ?: return@runOnLooperThread null
            val codecName = pickHardwareDecoder(mime)
            val codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            try {
                codec.configure(samples.format, null, null, 0)
                codec.start()
                var queued = 0
                var nextTarget = 0
                var best: Bitmap? = null
                var bestScore = Int.MIN_VALUE
                // 取图窗口剩余帧数：跨过目标却取不到图时，靠它继续尝试若干帧
                var shotWindow = 0
                val info = MediaCodec.BufferInfo()
                // **必须短于外层 runOnLooperThread 的 7 秒等待**（2026-12-06 修）。
                // 原来写 12 秒：外层 7 秒先到点，线程被 quitSafely 之后解码还在跑，
                // 日志打出「解码线程超时未返回」，这次解码既拿不到图、又把后续任务挤在
                // 同一时刻抢资源（实测后面几张都跟着 8 秒无画面）。
                // 内层提前收工，外层就能正常拿到结果（哪怕是 null）。
                val deadline = System.currentTimeMillis() + 5_500L
                var idleRounds = 0

                while (System.currentTimeMillis() < deadline) {
                    // **只喂到最后一个目标时刻之后几帧就够**（2026-12-06 优化）。
                    //
                    // 片段里通常有 200~300 个样本（一集 4K HEVC 约 275 个），
                    // 但候选只有 6 个时刻、最晚的那个落在片段 95% 处。
                    // 全喂进去要解 275 帧、单张耗时 4.7 秒，而多解的帧我们一张都不用。
                    // 这里按时间戳截断：超过末目标 SHOT_FEED_TAIL_US 之后不再喂，
                    // 让解码器把已喂的消化完即可。
                    if (queued < usable.size && usable[queued].ptsUs <= feedUntilUs) {
                        val inIndex = runCatching { codec.dequeueInputBuffer(2_000L) }.getOrDefault(-1)
                        if (inIndex >= 0) {
                            val smp = usable[queued]
                            codec.getInputBuffer(inIndex)?.apply {
                                clear()
                                put(smp.data)
                            }
                            codec.queueInputBuffer(
                                inIndex, 0, smp.data.size, smp.ptsUs,
                                if (smp.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                            )
                            queued++
                        }
                    }
                    val outIndex = try {
                        codec.dequeueOutputBuffer(info, 200L)
                    } catch (e: Throwable) {
                        diag("  多帧: dequeue 异常 ${e.javaClass.simpleName}: ${e.message}")
                        -1
                    }

                    if (outIndex >= 0 && info.size > 0) {
                        idleRounds = 0
                        // **一张图都没拿到时，对跨过目标的这一帧必须给足重试机会**（2026-12-06 修）。
                        //
                        // 原实现只有「pt 跨过目标」的那一帧取图，取不到（getOutputImage 返回
                        // null，常见于该帧尚未解出可渲染 buffer）就把目标推进、永不回头。
                        // 实测 1917 的 4K HEVC 片段就这么挂掉：日志打出
                        // `采用最高分 -2147483648`（Int.MIN_VALUE），缩略图退回胶片占位。
                        //
                        // 现在：跨过目标就开一个 SHOT_WINDOW_FRAMES 长度的取图窗口，
                        // 窗口内每帧都尝试，取到至少一张才关窗。已拿到图时不再开窗，不浪费解码。
                        val crossed = nextTarget < targets.size &&
                            info.presentationTimeUs >= targets[nextTarget]
                        if (crossed) {
                            while (nextTarget < targets.size &&
                                info.presentationTimeUs >= targets[nextTarget]
                            ) {
                                nextTarget++
                            }
                            if (best == null) shotWindow = SHOT_WINDOW_FRAMES
                        }
                        if (crossed || shotWindow > 0) {
                            val image = runCatching { codec.getOutputImage(outIndex) }.getOrNull()
                            if (image != null) {
                                val bmp = yuvToBitmap(image, maxWidth)
                                if (bmp != null) {
                                    val sc = score(bmp)
                                    diag("  多帧: 候选 pts=${info.presentationTimeUs}us 得分=$sc")
                                    if (sc > bestScore) {
                                        best?.let { runCatching { it.recycle() } }
                                        best = bmp
                                        bestScore = sc
                                    } else {
                                        runCatching { bmp.recycle() }
                                    }
                                    // 拿到一张就关窗，之后不再无谓取图
                                    shotWindow = 0
                                }
                            } else if (shotWindow > 0) {
                                shotWindow--
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        // 所有目标都跨过了、且已经有图 → 收工。
                        // **不能再要求 nextTarget 走完就 break**：那时可能一张图都没有
                        // （窗口还没试到），要继续解到窗口收干才收工。
                        if (nextTarget >= targets.size && best != null) break
                        if (nextTarget >= targets.size && shotWindow == 0 && best == null) break
                    } else {
                        idleRounds++
                        // 样本喂完、连续几轮没有输出 → 结束
                        if ((queued >= usable.size || usable[queued].ptsUs > feedUntilUs) && idleRounds > 6) break
                    }
                }
                diag("  多帧: 采用最高分 $bestScore")
                best
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        }
    }.onFailure {
        diag("  多帧解码异常 ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 解出片段**指定进度处**的一帧画面。
     *
     * 这是与 [decodeClip] 的本质区别：原来只喂一个样本、拿第一帧，于是永远
     * 拿到片段开头（片头 logo）；片段被剥掉了 Cues，系统取帧器也无法跳到中间。
     *
     * 这里改成「解复用收集多个样本 → MediaCodec 连续解码 → 丢掉前几帧、
     * 在接近目标时刻时输出」。MX Player 能拿到剧情画面走的就是这条。
     *
     * @param fraction 0.0~1.0，片段内的时间进度。0.4~0.7 通常已越过片头。
     */
    fun decodeClipAt(file: File, maxWidth: Int, fraction: Double): Bitmap? = runCatching {
        runOnLooperThread {
            val samples = extractVideoSamples(file, MAX_SAMPLES)
            if (samples == null || samples.samples.isEmpty()) {
                diag("  多帧: 没解出视频样本")
                return@runOnLooperThread null
            }
            diag("  多帧: 收到 ${samples.samples.size} 个样本 " +
                "${samples.width}x${samples.height} 首帧=${samples.samples.first().ptsUs}us " +
                "末帧=${samples.samples.last().ptsUs}us")
            decodeAt(samples, maxWidth, fraction)
        }
    }.onFailure {
        diag("  多帧解码异常 ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 一次最多收多少个视频样本。
     *
     * 90 个只够 3.3 秒（实测 1917 片段 334~3629ms），而正片在片段内 4~8 秒处，
     * 比例点全落在前面去了。片段本身有 12 秒数据量，收 360 个能覆盖约 13 秒
     * （24fps 计），足够把整段读完。再多就开始吃内存了（4K 帧每帧几百 KB）。
     */
    private const val MAX_SAMPLES = 360

    /**
     * 跨过目标时刻后，最多再尝试取图多少帧。
     *
     * `MediaCodec.getOutputImage()` 在某些帧上会返回 null（buffer 还没转成
     * 可渲染格式），尤其是 4K HEVC 首帧之后那几帧。只试一次就会「一张图都没有」，
     * 缩略图退回占位。4 帧足够覆盖解码器预热，又不会把解码拖长。
     */
    private const val SHOT_WINDOW_FRAMES = 4

    /** 喂入样本时，越过末目标时刻后仍多喂这么长时间，给取图窗口留余量 */
    private const val SHOT_FEED_TAIL_US = 400_000L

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

    /**
     * 解复用整个片段，收下最多 [maxSamples] 个视频样本。
     *
     * 与 [extractFirstVideoSample] 的区别只在于「收多少」：那个收到第一个关键帧就停，
     * 这个一直收到上限或片段末尾。片段的 Cues 已被剥掉，所以只能顺序读 ——
     * 但片段本身就是「头部 + 十几秒的数据」，顺序读完代价可控（几 MB）。
     */
    private fun extractVideoSamples(file: File, maxSamples: Int): ClipSamples? {
        val dataSource = FileDataSource()
        val length = dataSource.open(DataSpec(android.net.Uri.fromFile(file)))
        try {
            val track = Collector()
            // **必须在 init 之前设好上限**：track() 回调发生在第一次 read 里，
            // 而 TrackCollector 是那一刻才 new 出来的，init 之后再调 limitSamples
            // 根本影响不到已经建好的收集器 —— 实测就是只收到 1 个样本。
            track.limitSamples(maxSamples)
            val extractor: Extractor = MatroskaExtractor()
            extractor.init(track)
            val position = PositionHolder()
            val input = DefaultExtractorInput(dataSource, 0L, length)
            var guard = 0
            try {
                while (!track.ready && guard++ < 8192) {
                    if (extractor.read(input, position) == Extractor.RESULT_END_OF_INPUT) break
                }
            } catch (t: Throwable) {
                // 片段末尾被截断、SeekHead 指向文件外，都会在这里抛；已收下的样本仍然可用
                diag("  多样本解复用中断 ${t.javaClass.simpleName}: ${t.message}")
            }
            val v = track.videoPicked()
            if (v.isEmpty()) return null
            val f = v.first().format
            return ClipSamples(
                format = f,
                width = f.getInteger(MediaFormat.KEY_WIDTH),
                height = f.getInteger(MediaFormat.KEY_HEIGHT),
                samples = v,
            )
        } finally {
            runCatching { dataSource.close() }
        }
    }

    /**
     * 连续解码，输出最接近 `fraction` 处的那一帧。
     *
     * 做法：
     *  1. 按 PTS 算出目标时刻（首末样本插值）；
     *  2. 把所有样本一次灌进解码器（片段只有十几秒，输入缓冲够用）；
     *  3. 逐帧 dequeue，丢掉 PTS 小于目标的帧，第一张跨过目标的就返回。
     *
     * 相比「只喂一帧」，这里多做的是解码前面那些帧 —— 4K 下约 10~20ms/帧，
     * 十几帧的总代价 200ms 量级，换来的是能真正跳过片头 logo。
     */
    private fun decodeAt(clip: ClipSamples, maxWidth: Int, fraction: Double): Bitmap? {
        val mime = clip.format.getString(MediaFormat.KEY_MIME) ?: return null
        val codecName = pickHardwareDecoder(mime)
        val codec = if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createDecoderByType(mime)
        }
        return try {
            codec.configure(clip.format, null, null, 0)
            codec.start()

            val first = clip.samples.first().ptsUs
            val last = clip.samples.last().ptsUs
            val span = (last - first).coerceAtLeast(1L)
            val targetUs = first + (span * fraction).toLong()
            diag("  多帧: 目标 ${targetUs}us（片段 ${first}~${last}，比例 $fraction）")

            // 灌入全部样本。输入缓冲可能不够，逐帧排队并在没空间时先排空输出。
            var queued = 0
            var outCount = 0
            var best: Bitmap? = null
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + 8_000L

            while (System.currentTimeMillis() < deadline) {
                // 还有样本没喂进去就继续喂
                if (queued < clip.samples.size) {
                    val inIndex = runCatching { codec.dequeueInputBuffer(2_000L) }.getOrDefault(-1)
                    if (inIndex >= 0) {
                        val smp = clip.samples[queued]
                        codec.getInputBuffer(inIndex)?.apply {
                            clear()
                            put(smp.data)
                        }
                        codec.queueInputBuffer(
                            inIndex, 0, smp.data.size, smp.ptsUs,
                            if (smp.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                        )
                        queued++
                    }
                }
                val outIndex = runCatching { codec.dequeueOutputBuffer(info, 200L) }.getOrDefault(-1)
                if (outIndex >= 0 && info.size > 0) {
                    outCount++
                    val image = codec.getOutputImage(outIndex)
                    // 到目标之前只释放、不取图
                    val reached = info.presentationTimeUs >= targetUs
                    if (reached && image != null) {
                        val bmp = yuvToBitmap(image, maxWidth)
                        codec.releaseOutputBuffer(outIndex, false)
                        diag("  多帧: 第 $outCount 帧命中 pts=${info.presentationTimeUs}us")
                        return bmp
                    }
                    if (image == null) {
                        // 个别解码器只给 Buffer 不给 Image，退回 ByteBuffer 路径不支持，直接释放
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (outCount > 0) best = null
                }
                // 样本已全部喂完且没有更多输出：跳出
                if (queued >= clip.samples.size && outIndex == -1) {
                    // 再给一轮机会
                    if (outCount > 0) break
                }
            }
            diag("  多帧: 未命中目标，共产出 $outCount 帧")
            best
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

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

        private var wantedSamples = 1

        override fun track(id: Int, type: Int): TrackOutput {
            val c = TrackCollector(type) { ready = true }
            if (type == androidx.media3.common.C.TRACK_TYPE_VIDEO) c.limitSamples(wantedSamples)
            outputs.add(c)
            return c
        }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        /** 收下所有视频轨样本（供多帧解码用） */
        fun videoPicked(): List<VideoSample> =
            outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?.picked() ?: emptyList()

        /** 设置每条视频轨最多收多少个样本（默认 1）。须在 [MatroskaExtractor.init] 之前调用 */
        fun limitSamples(n: Int) {
            wantedSamples = n.coerceAtLeast(1)
            outputs.forEach { if (it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) it.limitSamples(wantedSamples) }
        }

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
        private var sampleTimeUs = 0L
        /** 收下的视频样本（按时间顺序）；[maxSamples] 为上限，防止大片段吃满内存 */
        private val picked = ArrayList<VideoSample>()
        private var maxSamples = 1

        /** 已经收下的样本（供 Collector 汇总） */
        fun picked(): List<VideoSample> = picked

        /** 让这个收集器最多收多少个样本（默认 1 = 只收第一个关键帧，保持旧行为） */
        fun limitSamples(n: Int) {
            maxSamples = n.coerceAtLeast(1)
        }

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
            sampleTimeUs = timeUs
            diag("  metadata type=$type size=$size collected=$collected key=$keyFrame t=$timeUs")
            if (collected > 0 && size > 0) {
                // 收下这一帧（只收视频轨；音频轨 maxSamples 恒为 1 且 type 不匹配）
                if (type == androidx.media3.common.C.TRACK_TYPE_VIDEO && picked.size < maxSamples) {
                    val f = format
                    if (f != null) {
                        var mime = f.sampleMimeType ?: "video/avc"
                        if (mime == "video/dolby-vision") mime = "video/hevc"
                        val w = f.width.takeIf { it > 0 } ?: 0
                        val h = f.height.takeIf { it > 0 } ?: 0
                        if (w > 0 && h > 0) {
                            val mf = MediaFormat.createVideoFormat(mime, w, h)
                            f.initializationData.forEachIndexed { i, bytes ->
                                if (i < 3) mf.setByteBuffer("csd-$i", ByteBuffer.wrap(bytes))
                            }
                            picked.add(
                                VideoSample(mf, buffer.toByteArray(), keyFrame, timeUs),
                            )
                        }
                    }
                }
                buffer.reset()
                // 收满才放行；否则继续往下读（连续解码需要连续样本）
                if (picked.size >= maxSamples) onReady()
            }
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
