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
    var diag: ((String) -> Unit)? = null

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
                diag?.invoke("  多帧: 没解出视频样本")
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
            // **没有关键帧就放弃，不再「从首个样本硬解」**（2026-12-16 用户报「出图还有花屏」）。
            //
            // 原实现（2026-12-10）在找不到关键帧时把起点归 0，理由是
            // 「部分硬件解码器能从 P/B 帧链里补出画面，输出帧少、起始偏花，
            //   但对缩略图完全够用」。**这个判断是错的**：
            //
            //   · 注释自己就写着「起始偏花」，而 P/B 帧**必须**有前面的参考帧
            //     才能正确重建；我们喂给解码器的只是一小段片段，参考帧本来就不在，
            //     解出来的必然是**缺参考块的残缺画面** —— 方块、绿边、人物边缘糊成一片。
            //   · 更糟的是它**会被写进磁盘缓存并长期命中**：一次残缺，这个视频
            //     以后每次进目录都显示那张坏图（重置虽然能重来，但重来还是这条路径）。
            //   · 而且它只在「部分硬件解码器」上成立，等于把结果交给机型运气。
            //
            // 现在直接返回 null，交给上层走别的路径：片段里没有关键帧通常意味着
            // Cues 偏移算错或片段截在 GOP 中间，那条路径本就不该出图；
            // 上层还有 MMR（OPTION_CLOSEST_SYNC，永远是完整关键帧）与
            // 完整数据源兜底，宁可晚一点、或这次没图，也不交残缺画面。
            if (keyStart < 0) {
                diag?.invoke("  多帧: 片段内无关键帧，放弃直解（避免残缺帧）")
                return@runOnLooperThread null
            }
            val effectiveStart = keyStart
            val usable = if (effectiveStart == 0) samples.samples
                else samples.samples.subList(effectiveStart, samples.samples.size)
            diag?.invoke("  多帧: 丢弃前 $keyStart 个非关键帧，实际喂 ${usable.size} 个")
            val first = usable.first().ptsUs
            val last = usable.last().ptsUs
            // 喂入上限：覆盖到「最晚的候选时刻 + 一点余量」即可，不必解完整段
            val feedUntilUs = (first + (last - first) * fractions.max()).toLong() +
                SHOT_FEED_TAIL_US
            val span = (last - first).coerceAtLeast(1L)
            // 每档比例换算成一个目标时刻；按时间排序，便于解码时顺序判断
            val targets = fractions.map { first + (span * it).toLong() }.sorted()
            diag?.invoke("  多帧: 片段 ${first}~${last}us（${(span / 1000)}ms），" +
                "${usable.size} 个样本，候选 ${targets.size} 个时刻")

            val mime = samples.format.getString(MediaFormat.KEY_MIME) ?: return@runOnLooperThread null
            // **诊断桩（2026-12-10）**：真机日志显示卡死发生在
            // 「样本收集完成」与「多帧: 丢弃前 N 个」之间，逐段打点定位。
            diag?.invoke("  多帧: 样本收集完成，开始选解码器")
            val codecName = pickHardwareDecoder(mime)
            diag?.invoke("  多帧: 解码器选定 ${codecName ?: "(默认)"}")
            val codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            diag?.invoke("  多帧: 实例创建完成，configure 中…")
            try {
                codec.configure(samples.format, null, null, 0)
                diag?.invoke("  多帧: configure 完成，start 中…")
                codec.start()
                diag?.invoke("  多帧: start 完成，开始喂帧")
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
                        diag?.invoke("  多帧: dequeue 异常 ${e.javaClass.simpleName}: ${e.message}")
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
                                    diag?.invoke("  多帧: 候选 pts=${info.presentationTimeUs}us 得分=$sc")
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
                diag?.invoke("  多帧: 采用最高分 $bestScore")
                best
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        }
    }.onFailure {
        diag?.invoke("  多帧解码异常 ${it.javaClass.simpleName}: ${it.message}")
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
                diag?.invoke("  多帧: 没解出视频样本")
                return@runOnLooperThread null
            }
            diag?.invoke("  多帧: 收到 ${samples.samples.size} 个样本 " +
                "${samples.width}x${samples.height} 首帧=${samples.samples.first().ptsUs}us " +
                "末帧=${samples.samples.last().ptsUs}us")
            decodeAt(samples, maxWidth, fraction)
        }
    }.onFailure {
        diag?.invoke("  多帧解码异常 ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 一次最多收多少个视频样本。
     *
     * 90 个只够 3.3 秒（实测 1917 片段 334~3629ms），而正片在片段内 4~8 秒处，
     * 比例点全落在前面去了。片段本身有 12 秒数据量，收 360 个能覆盖约 13 秒
     * （24fps 计），足够把整段读完。再多就开始吃内存了（4K 帧每帧几百 KB）。
     */
    /**
     * 单次多帧解码最多收多少个视频样本（**硬上限**，防止大片段吃满内存）。
     *
     * 历史：360 → 60（2026-12-10 为绕开解析死循环）→ 240（同日真机回归）。
     *
     * 60 太小是致命的：4K x265 的 GOP 通常是 10 秒 / 250 帧，而 Cues 给出的
     * `CueClusterPosition` 只定位到**簇起点**，簇内第一个 Block 未必是关键帧
     * （x265 常见做法是把 IDR 之外的 B/P 帧也放进同一簇）。于是切出来的片段
     * 前 60 个样本可能**一个 key=true 都没有** → [decodeClipBest] 直接打出
     * 「样本里没有关键帧，无法解码」→ 多帧补救 0 帧产出 → 该集永远出不了图。
     * 真机证据（怪奇物语 S04，2026-12-10 平板）：9 集里 4 集走到这条死路。
     *
     * 现在以 [TrackCollector.trimToFirstKey] 为主闸（收到第一个关键帧后
     * 再收 [KEY_TAIL_SAMPLES] 个就停），240 只是「一直等不到关键帧」时的兜底，
     * 保证最坏情况也不会把 12 秒的片段全解一遍。
     */
    private const val MAX_SAMPLES = 240

    /**
     * 收到第一个关键帧后，再收多少个非关键帧就停止解析。
     *
     * 多帧解码的候选时刻是按样本实际跨度换算的（[MULTI_FRAME_FRACTIONS] 打在最晚
     * 95% 处），必须有「关键帧之后的一段连续样本」才能解出画面；只收关键帧本身
     * 会让 span=1us，六个候选时刻全撞在同一帧上。
     * 120 帧 ≈ 5 秒（24fps）/ 2 秒（60fps），足够覆盖候选区间且不浪费解析。
     */
    private const val KEY_TAIL_SAMPLES = 200

    /**
     * 前导非关键帧备份的字节上限（8MB）。
     *
     * 只在「整段都等不到 IDR」的极端片段里才用得上；正常情况下这些帧
     * 收进 [TrackCollector.leadingFallback] 后一直闲置。给 8MB 是因为
     * 4K HEVC 单帧压缩数据能到 300~500KB，8MB 约 16~26 帧，够验证一次硬解。
     */
    private const val LEADING_FALLBACK_BYTES = 8L * 1024 * 1024

    /**
     * 样本数据的**总字节上限**（16MB）。
     *
     * 只有 [MAX_SAMPLES] 这个「个数」上限是不够的（2026-12-10 真机实测）：
     * 片子是 x265 1080p Blu-ray 时单帧压缩数据能到 300~500KB，
     * 360 帧就是 **100MB 以上**的 `ByteArray` 常驻在堆里。真机上表现为：
     *
     *  · `HeapTaskDaemon` 持续 **100% CPU**，`sticky/non sticky GC` 每 8~30ms 交替触发；
     *  · 解码线程被 `WaitForGcToComplete blocked Alloc` 反复卡住（单次 27ms）；
     *  · 主线程抢不到 CPU，列表滑动卡顿，**片子越重越明显** —— 用户说的
     *    「十几个 2G 视频生图后整机卡、必须重启」正是这个机制的极端形态。
     *
     * 16MB 足够覆盖 13 秒的 1080p 片段（平均 1.2MB/s 的压缩码流）；
     * 真遇到 4K 高码率，宁可少收几个样本、少覆盖几秒，也不能把堆撑爆。
     * 覆盖不到的部分由 [MULTI_FRAME_FRACTIONS] 的靠后档位与「重置缩略图」补。
     */
    // **16MB → 按堆预算**（2026-12-10 真机 + 全链路复查）。
    //
    // 16MB 对 4K 是硬伤：单帧 300~500KB 时只能收 32~50 帧，永远等不到关键帧
    // （实测该片源 GOP 长达 275 帧）。但也不能写死 48MB —— 它要跟同时持有的
    // 片段字节（[Thumbnails] 那边按 1/8 堆预算，256MB 机器约 32MB）叠加，
    // 两路并发就能吃掉大半堆。这里同样按堆的 1/8 给，并在
    // [KEY_TAIL_SAMPLES] 之外允许「够用就停」，把实际占用压在下限。
    //
    // 256MB 堆 → 32MB（约 64~100 帧）：配合 KEY_TAIL_SAMPLES=200 会先撞字节闸，
    // 收不满 200 帧也能解码（从关键帧起连续帧就够出图）。
    // 512MB 堆 → 64MB，4K 长 GOP 能完整跨过。
    private val MAX_SAMPLE_BYTES: Long =
        (Runtime.getRuntime().maxMemory() / 8).coerceIn(16L * 1024 * 1024, 64L * 1024 * 1024)

    /**
     * 实际生效的尾部样本数：按堆预算缩放，避免「字节闸先满、个数闸永远到不了」
     * 导致只能等 [MAX_SAMPLE_BYTES] 耗尽才停（多读数据、多耗时间）。
     *
     * 4K HEVC 单帧压缩数据约 300~500KB，按 [MAX_SAMPLE_BYTES] 反推能装多少帧，
     * 取它与 [KEY_TAIL_SAMPLES] 的较小值：256MB 堆约 64~100 帧（够解出画面），
     * 512MB 堆才拿到完整的 200 帧。
     */
    private val keyTailSamples: Int =
        minOf(KEY_TAIL_SAMPLES, (MAX_SAMPLE_BYTES / (400L * 1024)).toInt().coerceAtLeast(24))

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
                diag?.invoke("  解码: 没解出视频样本")
                Log.d(TAG, "片段里没解出视频样本")
                return@runOnLooperThread null
            }
            val desc = "样本=${sample.data.size}B key=${sample.isKey} " +
                "${sample.format.getString(MediaFormat.KEY_MIME)} " +
                "${sample.format.getInteger(MediaFormat.KEY_WIDTH)}x" +
                "${sample.format.getInteger(MediaFormat.KEY_HEIGHT)}"
            Log.d(TAG, desc)
            diag?.invoke("  $desc")
            decode(sample, maxWidth)
        }
    }.onFailure {
        diag?.invoke("  解码异常 ${it.javaClass.simpleName}: ${it.message}")
        Log.d(TAG, "片段解码失败 ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 解码用的**唯一**后台线程（懒创建、进程内复用）。
     *
     * **为什么不再每次新建 HandlerThread**（2026-12-09 修复整机卡顿）：
     *
     * 原来是「每次调用 new HandlerThread → post → 等 7 秒 → quitSafely」。
     * 问题出在超时之后：`quitSafely()` 只是「排空消息队列后退出」，**不会打断
     * 已经卡在 native 里的 MediaCodec 调用**。一旦某个 ROM 的解码器挂在
     * `dequeueOutputBuffer` / `getOutputImage` 上，这个线程就永久存活，
     * 连同它持有的 MediaCodec 实例一起泄漏。
     *
     * 十几个 2G 视频连续抽帧时，这种任务会有几十个：
     *  · 每个失败/超时的多帧解码都留下一个永不退出的线程 + 一个解码器实例；
     *  · 解码器实例在系统层面是**全局资源**（`media.codec` 服务统一分配），
     *    泄漏几十个之后该服务响应不过来 —— 表现就是「整机都卡」，连桌面都掉帧。
     *
     * 现在改成进程内单例：所有解码任务在**同一个** looper 线程上串行执行。
     * 最坏情况也只泄漏这一个线程、一个解码器实例，不会随视频数量累积。
     * 串行还能顺带避免「多路 4K 解码同时吃满大核」造成的 UI 卡顿（
     * 这正是 `REMOTE_THUMB_CONCURRENCY` 从 4 降到 2 的同一个理由）。
     */
    private val looperThread: android.os.HandlerThread by lazy {
        android.os.HandlerThread("mkv-clip-decoder").apply { start() }
    }

    /** 串行化并发请求：同一时刻只有一个解码任务占用 looper 线程 */
    private val decodeLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * 在一个带 Looper 的后台线程上执行 [block]，超时返回 null。
     *
     * 用 HandlerThread 而不是 Dispatchers.IO：MediaCodec 的同步接口背后是 ALooper
     * 驱动的状态机，线程上没有 Looper 时它会一直等一个永远不会送达的消息。
     *
     * 线程**复用**（见 [looperThread]），并且**不调用 quitSafely**：一旦某个 block
     * 卡死，退出该线程只会让泄漏更隐蔽（下次又新建一个）。保活一个线程、串行复用，
     * 泄漏上限就固定为 1。卡死的那个任务由 [decodeLock] 之外的超时逻辑放弃即可。
     */
    private fun runOnLooperThread(block: () -> Bitmap?): Bitmap? {
        // 串行：拿不到锁说明已有解码在跑，直接放弃这一轮（缩略图可以稍后再取，
        // 但绝不能让多路解码同时压满 CPU）。
        //
        // **等 2 秒 → 0.5 秒**（2026-12-10 全链路复查）：
        // 一次 4K 多帧解码现在要 8~16 秒，两路并发同时到达时，第二路等 2 秒
        // 也绝不可能拿到锁 —— 那 2 秒是纯粹白等，还占着它自己的抽帧许可，
        // 反而拖慢别人。0.5 秒只够「前一个刚好收尾」的情况，够用且不浪费。
        if (!decodeLock.tryLock(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            diag?.invoke("  解码忙，跳过本轮")
            return null
        }
        try {
            val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>()
            val done = java.util.concurrent.CountDownLatch(1)
            val tPost = android.os.SystemClock.elapsedRealtime()
            diag?.invoke("  任务已投递到 looper 线程")
            android.os.Handler(looperThread.looper).post {
                try {
                    diag?.invoke("  任务开始执行 +${android.os.SystemClock.elapsedRealtime() - tPost}ms")
                    holder.set(block())
                } catch (t: Throwable) {
                    diag?.invoke("  线程内异常 ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    done.countDown()
                }
            }
            // **7 → 16 秒**（2026-12-10 真机修预算错配）。
            //
            // 这里是「解析 + 解码」的总等待。7 秒时多次实测：解析（等关键帧、
            // 12MB 片段解复用）就要 3~6 秒，剩下给 MediaCodec 的时间不够它
            // 从 configure/start 跑到第一个输出帧，日志只留下
            // 「多帧补救无画面」，而内层解码循环自己还有 5.5 秒 deadline ——
            // 两层预算互相矛盾，等于永远拿不到图。
            // 放到 16 秒后：解析最多 3 秒（墙钟保险丝）+ 解码 5.5 秒，留足余量。
            // 外层仍是 20 秒（tryMultiFrame），不会顶到卡片 30 秒的总预算。
            val finished = done.await(16, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) diag?.invoke("  解码线程超时未返回")
            return holder.get()
        } finally {
            decodeLock.unlock()
        }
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
        val uri = android.net.Uri.fromFile(file)
        var length = dataSource.open(DataSpec(uri))
        try {
            val track = Collector()
            // **必须在 init 之前设好上限**：track() 回调发生在第一次 read 里，
            // 而 TrackCollector 是那一刻才 new 出来的，init 之后再调 limitSamples
            // 根本影响不到已经建好的收集器 —— 实测就是只收到 1 个样本。
            track.limitSamples(maxSamples)
            // **等到关键帧再收尾部**（2026-12-10 真机修复 4K 出图率）：
            // Cues 的 CueClusterPosition 只给「簇起点」，簇内第一个 Block 未必是
            // 关键帧。这段片段的前导 N 个样本可能全是 B/P 帧，解码器等不到 IDR
            // 就一帧都不吐。打开后前导非关键帧不落盘、一直读到首个 IDR，
            // 再收 KEY_TAIL_SAMPLES 个就停（详见 MAX_SAMPLES 的注释）。
            track.waitForKeyThenTail()
            // **FLAG_DISABLE_SEEK_FOR_CUES**（2026-12-10 真机修复解码线程空转烧 CPU）。
            //
            // 片段剥掉了 Cues，但 SeekHead 还在：extractor 读到 SeekHead 后会返回
            // RESULT_SEEK 要求跳去读（已不存在的）Cues。即使调用方正确处理了 seek，
            // 它读回的位置还是找不到 Cues，于是**反复 seek、反复重读，永远循环**
            // —— 真机 `kill -3` 线程栈：mkv-clip-decoder 线程 Runnable、
            // utm 累计 97 秒 CPU 全烧在 MatroskaExtractor.read 里，样本收集
            // 永远结束不了，后续所有解码请求全部「解码忙」。
            // 这个 flag 让 extractor 对无 Cues 的流按线性读完，
            // 从根源上不再发起 seek（RESULT_SEEK 处理保留作兜底）。
            val extractor: Extractor =
                androidx.media3.extractor.mkv.MatroskaExtractor(
                    androidx.media3.extractor.mkv.MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES,
                )
            extractor.init(track)
            val position = PositionHolder()
            var input = DefaultExtractorInput(dataSource, 0L, length)
            var guard = 0
            val tParse = android.os.SystemClock.elapsedRealtime()
            try {
                while (!track.ready && !track.abort && guard++ < 8192) {
                    // **墙钟保险丝**（2026-12-10 真机）：解析曾在这条循环里永久卡死
                    // （诊断桩显示样本 100ms 收完、之后 7 秒无任何日志直到外层 7s
                    // 看门狗放弃），底下的 RESULT_SEEK 处理是根因修复，这里再兜一层：
                    // 超时就带着已收样本走，缩略图照样能解。
                    if (guard % 64 == 0 &&
                        android.os.SystemClock.elapsedRealtime() - tParse > 3_000L
                    ) {
                        diag?.invoke(
                            "  多样本解析超时 3s，guard=$guard，" +
                                "用已收 ${track.videoPicked().size} 个样本继续",
                        )
                        break
                    }
                    when (extractor.read(input, position)) {
                        Extractor.RESULT_END_OF_INPUT -> break
                        // **RESULT_SEEK 必须真的 seek**（2026-12-10 真机修复）。
                        //
                        // 片段把 Cues 剥掉了，但 SeekHead 还指向（已不存在的）Cues
                        // 位置；MatroskaExtractor 读完 Clusters 后会返回 RESULT_SEEK
                        // 要求跳到那个位置。原代码把返回值忽略，循环在原地反复 read
                        // —— extractor 期待的数据永远不来，8192 次 guard 全被烧光
                        // 都到不了头，looper 线程被这一个解析任务永久占死：这就是
                        // 「多帧补救无画面」与「片段取帧无画面」同毫秒出现、
                        // 解码器一次都没跑过的直接原因（真机诊断：收集完 294 个
                        // 样本后静默 7s 直到超时，之后所有解码请求全部「解码忙」）。
                        //
                        // Media3 自己的处理（ProgressiveMediaPeriod.ExtractingLoadable）
                        // 就是按 positionHolder.position 重建输入流 —— 这里照做；
                        // seek 目标落在片段外（被剥掉的 Cues）时直接停止收集，
                        // 已收样本足够解码。
                        Extractor.RESULT_SEEK -> {
                            val seekPos = position.position
                            if (seekPos <= 0L || seekPos >= length) {
                                diag?.invoke(
                                    "  解析 seek 目标 $seekPos 在片段外($length)，停止收集",
                                )
                                break
                            }
                            runCatching { dataSource.close() }
                            val remain = length - seekPos
                            val opened = runCatching {
                                dataSource.open(DataSpec(uri, seekPos, remain))
                            }.getOrElse {
                                diag?.invoke("  解析重开数据流失败，停止收集")
                                break
                            }
                            length = seekPos + opened
                            input = DefaultExtractorInput(dataSource, seekPos, opened)
                        }
                    }
                }
            } catch (t: Throwable) {
                // 片段末尾被截断、SeekHead 指向文件外，都会在这里抛；已收下的样本仍然可用
                diag?.invoke("  多样本解复用中断 ${t.javaClass.simpleName}: ${t.message}")
            }
            diag?.invoke(
                "  多样本收集结束 guard=$guard ready=${track.ready} " +
                    "视频样本=${track.videoPicked().size} 耗时=${android.os.SystemClock.elapsedRealtime() - tParse}ms",
            )
            val (seen, keys, firstKey) = track.videoKeyStats()
            Log.d(
                TAG,
                "片段解析 guard=$guard ready=${track.ready} abort=${track.abort} " +
                    "视频样本=${track.videoPicked().size} 耗时=${android.os.SystemClock.elapsedRealtime() - tParse}ms",
            )
            // **关键帧分布**：这是「为什么出不了图」最关键的一条诊断。
            // 若 keys=0 → 片段里真的没有 IDR，只能硬解或换切点；
            // 若 keys>0 但 firstKey 很大 → 说明切点离关键帧太远，需要调整 MAX_SAMPLES。
            Log.w(
                TAG,
                "关键帧分布：扫过 $seen 个视频样本，其中关键帧 $keys 个，首个关键帧下标 $firstKey",
            )
            // **兜底**（2026-12-10）：解析提前结束（墙钟保险丝 / 超长元素 abort /
            // 异常中断）时，picked 可能仍为空 —— 前导非关键帧全被跳过而关键帧
            // 还没读到。这时把备份的非关键帧转正，交给解码器硬解：
            // 部分硬件解码器能从 P/B 帧链补出画面，比直接判死强。
            // **不再用非关键帧兜底**（2026-12-16 与 decodeClipBest 同一类修正）。
            //
            // 原实现把备份的非关键帧「转正」交给解码器，注释说「部分硬件解码器能
            // 从 P/B 帧链补出画面，比直接判死强」—— 但补出来的是**缺参考帧的残缺图**，
            // 会被写进缓存长期命中，用户看到的就是花屏 / 半边绿块。
            // 宁可这一轮没图（上层还有 MMR 与完整数据源兜底），也不交坏帧。
            val v = track.videoPicked().ifEmpty {
                if (track.leadingFallbackSamples().isNotEmpty()) {
                    diag?.invoke("  解析未等到关键帧，放弃（避免残缺帧）")
                }
                emptyList()
            }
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
            diag?.invoke("  多帧: 目标 ${targetUs}us（片段 ${first}~${last}，比例 $fraction）")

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
                        diag?.invoke("  多帧: 第 $outCount 帧命中 pts=${info.presentationTimeUs}us")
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
            diag?.invoke("  多帧: 未命中目标，共产出 $outCount 帧")
            best
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun extractFirstVideoSample(file: File): VideoSample? {
        val dataSource = FileDataSource()
        val uri = android.net.Uri.fromFile(file)
        var length = dataSource.open(DataSpec(uri))
        try {
            val track = Collector()
            // 同 extractVideoSamples：剥了 Cues 的片段禁用「找 Cues 的 seek」，
            // 避免 extractor 反复 seek 空转（见那边的详细注释）
            val extractor: Extractor =
                androidx.media3.extractor.mkv.MatroskaExtractor(
                    androidx.media3.extractor.mkv.MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES,
                )
            extractor.init(track)
            val position = PositionHolder()
            var input = DefaultExtractorInput(dataSource, 0L, length)
            var guard = 0
            val tParse = android.os.SystemClock.elapsedRealtime()
            // 片段截掉了 Cues，SeekHead 还指在文件外：读到后面必然报错。
            // 这里把异常吞掉 —— 只要第一个关键帧样本已经收下，就不影响出图。
            try {
                while (!track.ready && !track.abort && guard++ < 4096) {
                    // 墙钟保险丝 + RESULT_SEEK 处理：与 extractVideoSamples 同根的
                    // 卡死隐患（本路径 ready 触发早、风险低，但同样不能靠吞异常兜）。
                    if (guard % 64 == 0 &&
                        android.os.SystemClock.elapsedRealtime() - tParse > 2_000L
                    ) {
                        diag?.invoke("  解复用超时 2s，guard=$guard")
                        break
                    }
                    when (extractor.read(input, position)) {
                        Extractor.RESULT_END_OF_INPUT -> break
                        Extractor.RESULT_SEEK -> {
                            val seekPos = position.position
                            if (seekPos <= 0L || seekPos >= length) {
                                diag?.invoke("  解复用 seek 目标 $seekPos 在片段外，停止")
                                break
                            }
                            runCatching { dataSource.close() }
                            val opened = runCatching {
                                dataSource.open(DataSpec(uri, seekPos, length - seekPos))
                            }.getOrElse { break }
                            length = seekPos + opened
                            input = DefaultExtractorInput(dataSource, seekPos, opened)
                        }
                    }
                }
            } catch (t: Throwable) {
                diag?.invoke("  解复用中断 ${t.javaClass.simpleName}: ${t.message}")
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

        /** 任何轨道报告了异常尺寸的回调（容器解析疑似异常）时置位，读循环据此中止 */
        var abort = false
            private set

        /** 稀疏异常日志：不受 [Thumbnails.diagEnabled] 控制（每次尝试最多几条，不会背压 logd） */
        internal fun noteAbort(reason: String) {
            if (!abort) {
                abort = true
                Log.w(TAG, "MKV 解析中止：$reason")
                diag?.invoke("  解析中止：$reason")
            }
        }

        private var wantedSamples = 1
        private var waitForKey = false

        override fun track(id: Int, type: Int): TrackOutput {
            val c = TrackCollector(type, { ready = true }, { noteAbort(it) })
            if (type == androidx.media3.common.C.TRACK_TYPE_VIDEO) {
                c.limitSamples(wantedSamples)
                if (waitForKey) c.waitForKeyThenTail()
            }
            outputs.add(c)
            return c
        }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        /** 收下所有视频轨样本（供多帧解码用） */
        fun videoPicked(): List<VideoSample> =
            outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?.picked() ?: emptyList()

        /** 前导非关键帧备份（等不到 IDR 时的兜底，见 [TrackCollector.leadingFallback]） */
        fun leadingFallbackSamples(): List<VideoSample> =
            outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?.leadingFallbackSamples() ?: emptyList()

        /** 视频轨的关键帧分布：(扫过的样本数, 关键帧数, 首个关键帧下标) */
        fun videoKeyStats(): Triple<Int, Int, Int> =
            outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?.keyStats() ?: Triple(0, 0, -1)

        /** 设置每条视频轨最多收多少个样本（默认 1）。须在 [MatroskaExtractor.init] 之前调用 */
        fun limitSamples(n: Int) {
            wantedSamples = n.coerceAtLeast(1)
            outputs.forEach { if (it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) it.limitSamples(wantedSamples) }
        }

        /** 让视频轨等到关键帧再收尾部（见 [TrackCollector.waitForKeyThenTail]） */
        fun waitForKeyThenTail() {
            waitForKey = true
            outputs.forEach {
                if (it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) it.waitForKeyThenTail()
            }
        }

        fun build(@Suppress("UNUSED_PARAMETER") maxWidth: Int): VideoSample? {
            diag?.invoke("  轨道数=${outputs.size} 类型=" + outputs.joinToString(",") { it.type.toString() })
            val v = outputs.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                ?: return null
            return v.sample()
        }
    }

    private class TrackCollector(
        val type: Int,
        private val onReady: () -> Unit,
        private val onAbort: (String) -> Unit,
    ) : TrackOutput {

        private var format: Format? = null
        private val buffer = java.io.ByteArrayOutputStream()

        /**
         * **复用的读缓冲**（2026-12-10 真机修复 GC 风暴）。
         *
         * 原来在 `sampleData` 里每次回调都 `ByteArray(minOf(length, 256KB))`：
         * 收一个 14MB 片段的全部样本要几千次回调，就产生几千个 256KB 的
         * **LOS 大对象**（>12KB 直接进 Large Object Space）—— 真机 GC 日志
         * `freed 799(202MB) LOS objects`。LOS 对象 sticky GC 不回收，堆一直
         * 涨到触发秒级 full concurrent copying GC，此时所有分配线程都卡死在
         * `WaitForGcToComplete`：解码线程收样本收一半就冻住 7 秒，外层看门狗
         * 判超时，「多帧补救」从没跑完过（`kill -3` 线程栈实锤卡点）。
         * 复用一个缓冲区后 LOS 恒定只有这一个大对象。
         *
         * 只在 looper 线程的 `extractor.read` 循环里访问（串行），无并发问题。
         */
        private val chunk = ByteArray(64 * 1024)

        private var keyFrame = false
        private var expectedSize = 0
        private var collected = 0
        private var sampleTimeUs = 0L
        /** 收下的视频样本（按时间顺序）；[maxSamples] 为上限，防止大片段吃满内存 */
        private val picked = ArrayList<VideoSample>()
        private var maxSamples = 1

        /**
         * 「收到首个关键帧后再收 [KEY_TAIL_SAMPLES] 个就停」模式。
         *
         * 多帧补救专用：Cues 切点可能落在 GOP 中间，前导几十上百个样本全是
         * B/P 帧（key=false），此时 [maxSamples] 只数个数就停会「一个关键帧都没收到」。
         * 打开这里后：
         *  · 关键字（首帧即 key）→ 立刻按 [KEY_TAIL_SAMPLES] 计尾部；
         *  · 非关键字 → 一直往下读，直到遇到 key 才开始计尾部。
         * 读循环那边另有 3 秒墙钟保险丝与异常元素毒丸，不会重演解析死循环。
         */
        private var trimToFirstKey = false

        /** 首个关键帧之前丢掉了多少个非关键样本（仅诊断用） */
        private var skippedBeforeKey = 0

        /**
         * 前导非关键帧的个数上限：超过就放弃等待。
         *
         * 如果片段里根本没有 IDR（Cues 落在极端位置、或片段切得太靠后），
         * 无限等下去会把整个片段读完 —— 那正是昨天 97 秒空转的形态。
         * 240 个 ≈ 10 秒（24fps），超过就认定「这里等不到」。
         */
        private var maxLeadingSkips = 300

        /**
         * 前导非关键帧的**备份**：仅在等不到任何 IDR 时兜底使用。
         *
         * 片段的 Cues 切点理论上一定对着关键帧（Matroska 规范要求 CuePoint
         * 指向的关键帧簇），但真实片源里存在 Cues 偏移算错、或切点被截断在
         * GOP 中间的情况。那种片段里可能 240 个样本全是 B/P 帧：此时
         *  `picked` 为空 → 上层判「没解出视频样本」→ 该集永远出不了图。
         * 保底策略：把这些非关键帧也留一份，等不到 IDR 时交给解码器
         * 「从第一个可解帧硬解」（部分解码器能靠 B 帧参考链的后向补帧出图）。
         */
        private val leadingFallback = ArrayList<VideoSample>()

        /** [leadingFallback] 的字节数 */
        private var leadingFallbackBytes = 0L

        /**
         * 本轨是否已被判定「不要再收数据」（超长元素 / 字节超限）。
         *
         * 由 [sampleData] 自己置位，用于后续回调的短路 —— 不依赖 Collector.abort，
         * 因为那个标志在一次 `extractor.read` 内部不会重新检查，
         * 而超长元素恰恰会在这**一次 read 内部**连刷上万次回调。
         */
        private var aborted = false

        /** 大帧诊断只打一次，避免刷屏（4K 关键帧期间每次回调都超大） */
        private var bigFrameLogged = false

        /** 已「看到」的视频样本总数（含被跳过的前导帧，仅诊断用） */
        private var seenSamples = 0

        /** 其中标记为关键帧的个数 */
        private var seenKeys = 0

        /** 首个关键帧的下标；-1 表示整段都没遇到 */
        private var firstKeyIndex = -1

        /** 关键帧分布诊断（供解析结束后一次性日志） */
        fun keyStats(): Triple<Int, Int, Int> = Triple(seenSamples, seenKeys, firstKeyIndex)

        /** 已收样本的累计字节数：见 [MAX_SAMPLE_BYTES] 的说明 */
        private var pickedBytes = 0L

        /**
         * 片段级 [MediaFormat]，首次收样本时构建、之后复用。
         *
         * 它只承载 mime / 宽高 / csd 这些**容器级**参数，与具体帧无关，
         * 所以没必要每帧重建（那会制造上千个短命对象，把 GC 拖进 100% CPU）。
         */
        private var sharedFormat: android.media.MediaFormat? = null

        /** 已经收下的样本（供 Collector 汇总） */
        fun picked(): List<VideoSample> = picked

        /** 前导非关键帧备份（等不到 IDR 时用它兜底硬解） */
        fun leadingFallbackSamples(): List<VideoSample> = leadingFallback

        /** 让这个收集器最多收多少个样本（默认 1 = 只收第一个关键帧，保持旧行为） */
        fun limitSamples(n: Int) {
            maxSamples = n.coerceAtLeast(1)
        }

        /**
         * 打开「等到关键帧再收尾部」模式（见 [trimToFirstKey]）。
         * 须在 extractor 第一次 read 之前调用（与 [limitSamples] 同理）。
         */
        fun waitForKeyThenTail() {
            trimToFirstKey = true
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
                diag?.invoke("  buffer 空，未收到样本")
                return null
            }
            val width = f.width.takeIf { it > 0 } ?: run {
                diag?.invoke("  format 无宽高 ${f.width}x${f.height}")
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
            diag?.invoke("  format回调 type=$type ${format.sampleMimeType} ${format.width}x${format.height} csd=${format.initializationData.size}")
        }

        override fun sampleData(
            input: androidx.media3.common.DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            // **超长回调诊断 + 防爆闸**（2026-12-10 真机）。
            //
            // 线程栈实锤：mkv-clip-decoder 曾烧 CPU 97 秒全耗在
            // `MatroskaExtractor.read → sampleData` 里，metadata 不再回调 ——
            // extractor 卡在一个尺寸异常的 binary 元素上，每次回调都要求
            // 巨量数据，读满还嫌不够，反复循环。这里把单次回调长度直接
            // 打进日志定位真相，并给样本 buffer 加字节上限：
            // 超限后**照常消费数据流**（推进 extractor 的流位置，不能短路），
            // 但不再写入 buffer —— metadata 回调时 collected=0 自然不会收。
            //
            // **阈值必须按轨道类型分开**（2026-12-12 修复「4K x265 永久出不了图」）。
            //
            // 原来一律用 `length > 4MB` 判异常，而 2160p x265 10bit 的**关键帧
            // 单帧压缩数据就可能超过 4MB**（怪奇物语 S04 实测回调 4194305 字节）。
            // 于是正常的视频帧被当成「尺寸异常的 binary 元素」拦下：
            //   `解析中止：超长 sampleData 回调 4194305 字节 type=2 buffer=10620`
            //   → `解码忙，跳过本轮` → `解码线程超时未返回`
            // 这就是那几集永久占位的真正原因（与字幕附件无关，我把附件剥了仍然复现）。
            //
            // 现在：**视频轨道永不 abort，只做诊断**（2026-12-12 最终修复）。
            // 8MB 阈值只把出图率从 4/9 提到 7/9 —— 剩下两集的帧更大，仍被拦。
            // 根因在于判据本身错了：extractor 一次要 12MB 是**合法**的（4K 关键帧
            // 就这样），真正的失控由下面 `MAX_SAMPLE_BYTES`（按堆预算，512MB 堆 = 64MB）
            // 负责。所以视频轨道只记一次诊断、照常累积；非视频轨道（附件/字体/字幕）
            // 继续 1MB 严格卡死 —— 历史上把 extractor 拖死的正是那些元素。
            val isVideoTrack = type == androidx.media3.common.C.TRACK_TYPE_VIDEO
            val sampleLimit = if (isVideoTrack) 8L * 1024 * 1024 else 1L * 1024 * 1024
            if (length > sampleLimit) {
                if (isVideoTrack) {
                    // 4K 关键帧单帧就是这么大，属正常体量：只诊断一次，继续累积
                    if (!bigFrameLogged) {
                        bigFrameLogged = true
                        diag?.invoke("  大帧回调 $length 字节（4K 关键帧，继续累积）")
                    }
                } else {
                    // **只报第一次**（2026-12-10 真机）：这个回调会被同一个异常元素
                    // 连续触发成千上万次（实测刷屏 30 条/秒、length 每次 +1），
                    // 无条件打日志等于自己给自己造 logd 背压，解码线程又被日志拖死。
                    aborted = true
                    onAbort("超长 sampleData 回调 $length 字节 type=$type buffer=${buffer.size()}")
                }
            }
            // **abort 后一切数据都只消费不保存**（2026-12-10 真机）。
            //
            // 超长回调触发 abort 后，extractor 还会继续从同一个异常元素里
            // 一个字节一个字节地要数据（实测 length 从 11.5M 每次 +1 递增）。
            // 若这里不短路，每次都要真的读一遍 64KB 循环 —— 几万次下来
            // 就是几十秒 CPU，外层看门狗照样判超时。
            // 现在：不写 buffer、只按请求长度把流"吃掉"（让 extractor 能推进），
            // 并且用一个硬上限把单次读取的字节数卡住，避免被拖住。
            val giveUp = aborted || (type == androidx.media3.common.C.TRACK_TYPE_VIDEO &&
                buffer.size() >= MAX_SAMPLE_BYTES)
            if (giveUp) {
                // abort 时最多吃掉 2MB 就放弃：让 extractor 有一次推进的机会，
                // 同时保证单次回调不会因为 length=11MB 而白读十几秒。
                val cap = if (aborted) minOf(length, 2 * 1024 * 1024) else length
                var total = 0
                while (total < cap) {
                    val want = minOf(chunk.size, cap - total)
                    val n = input.read(chunk, 0, want)
                    if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) {
                        if (allowEndOfInput) break
                        return androidx.media3.common.C.RESULT_END_OF_INPUT
                    }
                    total += n
                }
                // 返回请求长度（而不是实际吃掉的长度）：告诉 extractor「这段我处理了」，
                // 让它继续往下解析；返回短长度会让它认为流提前结束。
                return length
            }
            if (buffer.size() == 0) diag?.invoke("  sampleData part=$sampleDataPart len=$length")
            var total = 0
            while (total < length) {
                val want = minOf(chunk.size, length - total)
                val n = input.read(chunk, 0, want)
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
            // 关键帧分布统计（只统计视频轨；总条数很少，不会背压 logd）
            if (type == androidx.media3.common.C.TRACK_TYPE_VIDEO && collected > 0 && size > 0) {
                seenSamples++
                if (keyFrame) {
                    seenKeys++
                    if (firstKeyIndex < 0) firstKeyIndex = seenSamples - 1
                }
            }
            diag?.invoke("  metadata type=$type size=$size collected=$collected key=$keyFrame t=$timeUs")
            if (collected > 0 && size > 0) {
                // 收下这一帧（只收视频轨；音频轨 maxSamples 恒为 1 且 type 不匹配）
                //
                // **两道闸门**（2026-12-10 真机修复 GC 风暴）：
                //  · 个数上限 `maxSamples`（360）
                //  · **字节上限** `MAX_SAMPLE_BYTES`（16MB）
                //
                // 只有个数上限时，x265 1080p Blu-ray 一帧 300~500KB，360 帧就是
                // 100MB+ 的 ByteArray 常驻堆。真机上 `HeapTaskDaemon` 跑到 100% CPU、
                // sticky/non sticky GC 每 8~30ms 交替，解码线程被
                // `WaitForGcToComplete blocked Alloc` 卡住 27ms/次 —— 这就是
                // 「片子越重、生图越多，整机越卡」的根因。字节闸门一加，堆就稳了。
                // **关键帧优先闸门**（2026-12-10）：打开 trimToFirstKey 时，
                // 首个关键帧之前不进 [picked]（这些帧单独存在时解不出画面，
                // 且会白占字节额度把后面的关键帧挤掉）。
                // 但要留一份到 [leadingFallback]：万一整段都没有 IDR，
                // 至少还有帧可试，不至于直接判死。
                val leading = trimToFirstKey && picked.isEmpty() && !keyFrame
                if (leading) {
                    skippedBeforeKey++
                    // **跳过太多就立刻放弃解析**（2026-12-10 真机）。
                    //
                    // 不能只靠循环末尾的 giveUpWaiting：extractor 还要继续往下读
                    // 才会回到循环，而后面正是那个 11.5MB 的异常元素
                    // （真机实测：跳过若干帧后就撞上它，日志每秒刷几十条）。
                    // 这里当场置 aborted 让 sampleData 短路并触发 onReady，
                    // 循环下一次检查就退出；把备份转正的操作由循环末尾统一做。
                    if (skippedBeforeKey >= maxLeadingSkips) {
                        aborted = true
                        diag?.invoke("  前导 $skippedBeforeKey 个样本仍无关键帧，立即停止解析")
                        buffer.reset()
                        onReady()
                        return
                    }
                }
                val keepThis = !leading
                if (type == androidx.media3.common.C.TRACK_TYPE_VIDEO &&
                    keepThis &&
                    picked.size < maxSamples &&
                    pickedBytes + collected <= MAX_SAMPLE_BYTES
                ) {
                    val f = format
                    if (f != null) {
                        var mime = f.sampleMimeType ?: "video/avc"
                        if (mime == "video/dolby-vision") mime = "video/hevc"
                        val w = f.width.takeIf { it > 0 } ?: 0
                        val h = f.height.takeIf { it > 0 } ?: 0
                        if (w > 0 && h > 0) {
                            // MediaFormat **每个片段只建一次**：它承载的是容器级参数
                            // （mime/宽高/csd），与具体哪一帧无关。原来每帧都
                            // `createVideoFormat` + 三段 `ByteBuffer.wrap`，
                            // 360 帧就是上千个短命对象，纯粹给 GC 添压力。
                            val mf = sharedFormat ?: MediaFormat.createVideoFormat(mime, w, h).also { one ->
                                f.initializationData.forEachIndexed { i, bytes ->
                                    if (i < 3) one.setByteBuffer("csd-$i", ByteBuffer.wrap(bytes))
                                }
                                sharedFormat = one
                            }
                            val payload = buffer.toByteArray()
                            val sample = VideoSample(mf, payload, keyFrame, timeUs)
                            if (leading) {
                                // 前导非关键帧：备份留底（有上限，别把 4K 全存下来）
                                if (leadingFallbackBytes + payload.size <= LEADING_FALLBACK_BYTES) {
                                    leadingFallback.add(sample)
                                    leadingFallbackBytes += payload.size
                                }
                            } else {
                                pickedBytes += payload.size
                                picked.add(sample)
                            }
                        }
                    }
                }
                buffer.reset()
                // 收满（个数或字节）就放行；否则继续往下读（连续解码需要连续样本）
                val full = picked.size >= maxSamples || pickedBytes >= MAX_SAMPLE_BYTES
                // trimToFirstKey：关键帧之后够 [KEY_TAIL_SAMPLES] 个就提前收工 ——
                // 后面再读就是在碰「尺寸异常的 binary 元素」（昨天 97 秒空转的坑）。
                // picked 的第一个元素必然是关键帧（前导非关键帧在 keepThis 里被跳过了），
                // 所以这里只需判断「已收到首个关键帧且尾部够了」。
                val tailEnough = trimToFirstKey && picked.isNotEmpty() &&
                    picked.size >= keyTailSamples
                // 前导跳过太多 → 这个片段等不到 IDR。**不判死**：把备份的非关键帧
                // 转正，交给解码器硬解（部分解码器能从 P/B 帧链里补出画面）。
                val giveUpWaiting = trimToFirstKey && picked.isEmpty() &&
                    skippedBeforeKey >= maxLeadingSkips
                if (giveUpWaiting) {
                    // **放弃而不是用非关键帧硬解**（2026-12-16，同 decodeClipBest）：
                    // 非关键帧缺参考帧，解出来是残缺画面，会被写进缓存固化。
                    diag?.invoke(
                        "  前导 $skippedBeforeKey 个样本仍无关键帧，放弃（避免残缺帧）",
                    )
                    leadingFallback.clear()
                    leadingFallbackBytes = 0L
                    aborted = true
                }
                if (full || tailEnough || giveUpWaiting) {
                    if (tailEnough && !full) {
                        diag?.invoke(
                            "  关键帧后收满 $keyTailSamples 个，提前停止（跳过前导 $skippedBeforeKey 个非关键帧）",
                        )
                    }
                    onReady()
                }
            }
        }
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

        diag?.invoke(
            "  配置 ${format.getInteger(MediaFormat.KEY_WIDTH)}x${format.getInteger(MediaFormat.KEY_HEIGHT)} " +
                "csd=" + (0 until 3).count { format.containsKey("csd-$it") } + "段",
        )
        // 必须挑硬件解码器：默认可能落到 c2.android.hevc.decoder（软解），
        // 4K 软解一帧要几十秒，表现出来就是 configure/start 之后再也不返回。
        // 注意：不要用 MediaCodecList 枚举硬件解码器 —— MIUI 上那次构造会阻塞
        // （实测整条抽帧链在它上面卡满 7 秒），createDecoderByType 走同一套选择逻辑。
        diag?.invoke("  创建解码器 $mime")
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            val tCfg = System.currentTimeMillis()
            codec.configure(format, null, null, 0)
            diag?.invoke("  configure ${System.currentTimeMillis() - tCfg}ms")
            codec.start()
            diag?.invoke("  start ${System.currentTimeMillis() - tCfg}ms")
            val inIndex = codec.dequeueInputBuffer(10_000L)
            if (inIndex < 0) {
                diag?.invoke("  拿不到输入缓冲")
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
            // **3 → 8 秒**（2026-12-12，为 4K x265 关键帧放宽）。
            //
            // 怪奇物语 S04E07（2160p x265 10bit）实测：单个关键帧 8388609 字节，
            // 高通硬解收下这个输入缓冲后要 6 秒以上才吐第一帧输出，
            // 3 秒 deadline 直接判「解码线程超时未返回」→ 该集永久占位。
            // 这只是「等一帧输出」的上限，不是整段解码的时间；4K 大帧本来就慢，
            // 给到 8 秒仍远小于外层 20 秒的 mask 预算。
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline) {
                val index = codec.dequeueOutputBuffer(info, 200L)
                if (index >= 0 && info.size > 0) {
                    val image = codec.getOutputImage(index)
                    codec.releaseOutputBuffer(index, false)
                    if (image != null) return yuvToBitmap(image, maxWidth)
                }
            }
            diag?.invoke("  3 秒内没有输出帧")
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
    internal fun yuvToBitmap(image: Image, maxWidth: Int): Bitmap? {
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
