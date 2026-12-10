package com.yaoahos.mypureplayer.media

import android.content.ComponentCallbacks2
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.SmbMediaDataSource
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.VideoItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import com.yaoahos.mypureplayer.data.SmbClient
import java.util.concurrent.ConcurrentHashMap

/**
 * 视频缩略图：内存 LRU + 磁盘缓存 + MediaMetadataRetriever 抽帧。
 *
 * 参考 NextPlayer 的思路：抽帧结果落盘缓存，滚动列表时直接读缓存；
 * 额外支持 SMB —— 用 MediaDataSource 包一层 SMB 随机读，网络视频同样有缩略图。
 */
object Thumbnails {

    private const val CACHE_DIR = "thumbs"
    private const val TAG = "Thumbnails"

    /** 保险箱缩略图目录（在 filesDir 下，不参与普通缓存的 LRU 淘汰） */
    private const val VAULT_THUMB_DIR = "vault_thumbs"

    /** 缩略图磁盘缓存总上限，超出后按最近使用时间淘汰 */
    private const val DISK_CACHE_LIMIT = 200L * 1024 * 1024

    /**
     * 缩略图缓存格式版本。
     *
     * v1 时期解码器有 CSD/stride 缺陷，落盘的图可能是黑屏或花屏；文件名带版本号后，
     * 升级到新算法会自动绕过旧图，并顺手清掉它们（见 [ensureCacheVersion]）。
     *
     * v6：抽帧判据（黑场/白闪/发亮过曝/纯色）与续读时间点都改过。文件名不带版本的话，
     * 以前存下的「发亮封面」会一直被命中，用户看到的仍是旧图 —— 改算法不升版本等于没改。
     *
     * v7：sidecar 探测改成并发匹配群晖 @eaDir 的完整文件名 + S/M 多档；
     * 旧版本只试不带扩展名的 M 档，绝大多数图落回灰色占位。升版本让旧图失效。
     *
     * v8：探针从 2MB 提到 4MB、取帧时间点越过片头（10~15s 优先），
     * 目的是抽到正片镜头而不是灰蒙蒙的演职员表。旧图必须失效才能看到效果。
     *
     * v9：改用 MKV Cues 索引直接定位 20 秒正片关键帧，替换片头猜测抽帧。
     * 保持 v9：曾短暂升 v10 想让旧白图失效重抽，但那会连带删掉所有好图；
     * 而实测大文件（10bit x265）在弱 SMB 上抽帧普遍 15s 超时，重抽一批反而
     * 让原本有图的目录全变空占位，体验更差。新策略（cue 多点候选、换图走 Cues）
     * 作用于新生成的图；已缓存白图由用户「重置缩略图」按需替换，不全局失效。
     */
    private const val CACHE_VERSION = "v9"

    /** 「播放过的网络视频」登记文件；不是缩略图，清除缓存时必须保留 */
    private const val PLAYED_FILE = "played.txt"

    /**
     * 缩略图「跑完但没图」时的自动重试次数上限。
     * 从 3 提到 6：视频多（一集几十集的剧集目录）时，后排卡片会因排队超时
     * 连续几轮没轮到，3 次太快耗尽，表现就是「沉默的荣耀那种大目录总有十几张
     * 一直是图标」。6 次配合退避（1.5s×n）足够覆盖一轮排队，又不会无限重试。
     */
    private const val MAX_QUIET_RETRIES = 6

    /**
     * 快重试用完后，还能再慢重试多少次。
     *
     * 慢档间隔 30s 起、封顶 2 分钟，8 次大约覆盖 10 分钟 —— 足够跨过「NAS 临时
     * 慢 / Wi-Fi 抖动 / 同时有别的片子占带宽」这类短时故障，但也不至于对
     * 真的取不出画面的文件无限重试（那种通常会走 `recordFailure` 的另一条路）。
     *
     * 之所以要这一档：原来 6 次快重试（合计约 31 秒）用完就彻底不再尝试，
     * 而 5GB 的 x265 片源在 31 秒里连六次超时是很常见的 —— 表现就是
     * 「生成几个图之后不再新增」。
     */
    private const val MAX_SLOW_RETRIES = 8

    /** 网络抽帧并发数。与 [remoteSemaphore] 一致；等待预算按它估算要排几批 */
    /**
     * 多帧解码的取帧进度档位。片段内按时间比例挑点，律在片头 logo 与正片之间。
     *
     * 实测 1917（40MB 片段≈13.6 秒）：0s 环球、2s 梦工厂、**4~8s 是桥与水面（正片）**、
     * 10s 又回到 logo。所以 60% ≈ 8 秒正好落在正片上；35% 与 85% 覆盖别的片源。
     */
    /**
     * 多帧解码的取帧进度档位，按顺序试，第一张「非纯色」的采用。
     *
     * 为什么从 75% 起：片头 logo 只占开头一小段，越往后越可能是正片。
     * 实测 1917（片段 6 秒）60% 处仍是 logo、85% 才拿到桥；
     * 2001（片段 15 秒）60% 是 MGM 狮子。所以优先取靠后位置。
     * 末尾 95% 留给「片尾黑场」多的片源作兜底，最后才退 55%/35%。
     */
    private val MULTI_FRAME_FRACTIONS = doubleArrayOf(0.25, 0.40, 0.55, 0.70, 0.85, 0.95)

    /**
     * 远程抽帧的并发路数。
     *
     * **2026-12-10 定为 2**（真机 K20 Pro 线程栈实锤）：4 路并发时每路都在
     * 解 4K HEVC——`getFrameAtTime` 一张 4K ARGB Bitmap 就是 29.5MB，外加
     * 解码器内部一帧 YUV，瞬时堆分配过百 MB，`HeapTaskDaemon` 跑满 CPU
     * （`kill -3` trace：utm=12398），其它线程全部卡死在 `WaitForGcToComplete`
     * —— 解码线程在样本收集中死等 GC 7 秒，整条多帧补救链路「再也不新增」。
     * 取帧已改走 `getScaledFrameAtTime` 直接输出小图（见 [scaledFrameAt]），
     * 但 4K 解码本身仍然重：2 路是「每张都能跑完」与「整屏出图速度」的平衡点。
     * 顺带让出算力给 UI（多帧连续解码很吃大核），网络读带宽也受益。
     */
    private const val REMOTE_THUMB_CONCURRENCY = 2

    /** 「取不出画面」落盘标记的有效期：过期后自动重试，避免偶发网络故障让视频永久没图 */
    private const val NO_THUMB_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * 本地判死标记的「救助窗口」：进目录时，只清理这个时间内落下的本地标记。
     *
     * 本地失败绝大多数是「刚录完 / 刚拷进来，媒体库还没出图」，几秒到几分钟内就会补上，
     * 这类必须能自愈。而一个已经判死半小时以上的本地文件，多半是解码器真不支持，
     * 每次进目录都重抽只是白白占 IO —— 交给 [NO_THUMB_TTL_MS] 一周后再试即可。
     */
    private const val LOCAL_RESCUE_WINDOW_MS = 10L * 60 * 1000

    /**
     * 判死标记的代次。抽帧策略发生实质变化时加一代，让旧的 `.nothumb3` 全部作废。
     * d1：2026-12 换成「Cues 定位 + Media3 解复用」链路
     * d2：2026-12 本地改为「系统图 → 自行抽帧」两条都试，且数据源 content:// 与路径互为兜底
     * d3：2026-12 修 4K x265 长 GOP —— 片段 12s→24s（跨完整 GOP）、
     *     等首个关键帧再收尾部、解码/解析预算重新对齐、堆预算动态夹取。
     *     **这一代必须加**：d2 时期 4K 剧集（怪奇物语、生活与命运等）连续失败，
     *     已经落盘了大量 `.nothumb3`，有效期一周 —— 不换代的话代码修好了，
     *     这些视频在接下来一周里仍然只剩图标，用户会以为「根本没修」。
     * d4：2026-12 MP4 改走本地头部片段（moov 在头时不再造 GB 级稀疏文件）
     * d5：MMR 在本地片段上也超时，改成 MediaExtractor + MediaCodec 直接解首个关键帧
     */
    private const val DEAD_MARK_EPOCH = "d5"

    /**
     * `server == null` 时的叫醒次数上限。
     *
     * 冷启动配置还没读完时确实需要叫醒一次；但服务器列表加载完仍解析不到
     * （历史里的旧地址、共享名改过、服务器被删）叫多少次都不会成功，
     * 无上限的定时叫醒会退化成每 600ms 一次的空转，白耗电还刷满日志。
     */
    private const val MAX_WAKE_RETRIES = 3

    /** 缓存命中的最小「刷新修改时间」间隔，只服务于磁盘 LRU 的淘汰顺序 */
    private const val TOUCH_MIN_GAP_MS = 12L * 60 * 60 * 1000
    // 卡片上的图会被放大到 100~200dp 显示，256px 的源在上屏后明显发糊，
    // 尤其手机 3 列宫格与平板 1~2 列列表。这里按「两倍于最大显示宽度」取：
    // 本地 720px、网络 640px（网络再大只是多耗 SMB 流量，视觉提升有限）。
    // 手机宫格一行 4 格、单格约 84dp（约 250px），留足余量后 640/512 已经足够清晰；
    // 再往上加只会让网络抽帧多读数据、磁盘缓存更占空间。
    private const val MAX_WIDTH_LOCAL = 640
    private const val MAX_WIDTH_REMOTE = 512
    private const val JPEG_QUALITY_LOCAL = 88
    private const val JPEG_QUALITY_REMOTE = 82

    /** Matroska 顶层元素 ID：Segment / Cluster / Cues（Cues 用于跳到正片关键帧） */
    private const val EBML_SEGMENT = 0x18538067L
    private const val EBML_HEADER = 0x1A45DFA3L
    private const val EBML_CLUSTER = 0x1F43B675L
    private const val EBML_ATTACHMENTS = 0x1941A469L
    private const val EBML_CUES = 0x1C53BB6BL
    private const val EBML_CUE_POINT = 0xBBL
    private const val EBML_CUE_TIME = 0xB3L
    private const val EBML_CUE_TRACK_POSITIONS = 0xB7L
    private const val EBML_CUE_CLUSTER_POSITION = 0xF1L
    private const val EBML_TIMECODESCALE = 0x2AD7B1L
    private const val EBML_INFO = 0x1549A966L
    private const val EBML_TRACKS = 0x1654AE6BL
    private const val EBML_DURATION = 0x4489L
    // 视频轨的显示宽高：TrackEntry → Video → PixelWidth(0xB0) / PixelHeight(0xBA)。
    // 详情页在「缓存里没有、也没播过」时靠这几个 ID 现读一次文件头。
    private const val EBML_TRACK_ENTRY = 0xAEL
    private const val EBML_VIDEO = 0xE0L
    private const val EBML_PIXEL_WIDTH = 0xB0L
    private const val EBML_PIXEL_HEIGHT = 0xBAL
    // SeekHead（0x114D9B74）是 Segment 的第一个子元素，里面每个 Seek（0x4DBB）
    // 用 SeekID（0x53AB，值是目标元素 ID 的原始字节）+ SeekPosition（0x53AC，
    // 相对 Segment 数据起点的绝对偏移）直接给出 Cues 元素的位置。
    // 读文件头几十 KB 就能拿到，不必再盲扫文件尾部 4MB 去找 Cues ID。
    private const val EBML_SEEK_HEAD = 0x114D9B74L
    private const val EBML_SEEK = 0x4DBBL
    private const val EBML_SEEK_ID = 0x53ABL
    private const val EBML_SEEK_POSITION = 0x53ACL

    /**
     * 位图内存缓存上限。
     *
     * 单张 640px 16:9 的 RGB_565 位图约 460KB。原来固定 24MB 只能放五十来张，
     * 而本地一个 Camera 目录就能有一百多条：用户把列表滑到底，首屏那批早已被
     * LRU 挤出去，返回再进来必须重新从磁盘解码 —— 这就是「每次新进入都要
     * 重新加载缩略图」的直接原因。
     *
     * 改成按堆大小给额度（1/8，24~64MB）：常见 256MB 堆的机器拿到 32MB（约七十张），
     * 512MB 的拿到 64MB（一百四十张），一个目录基本能整屏留住。
     * 仍不申请 largeHeap，低内存回调 [trimMemory] 里照旧会主动裁剪。
     */
    private val memoryBudgetBytes: Int = run {
        val heap = Runtime.getRuntime().maxMemory()
        (heap / 8).coerceIn(24L * 1024 * 1024, 64L * 1024 * 1024).toInt()
    }

    private val memory = object : LruCache<String, Bitmap>(memoryBudgetBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 通知/锁屏封面用的 JPEG 字节缓存。
     *
     * 过去通知封面在主线程同步做「磁盘 JPEG 解码 + 再压缩」，点开视频那一瞬间
     * 主线程要花几十 ms 在这件事上。改成：每当一张位图进入内存缓存，就顺手在
     * IO 线程压好字节；通知侧只读这里的现成字节，零磁盘、零解码。
     */
    private val artwork = LruCache<String, ByteArray>(12)

    /** 在 IO 线程把位图压成通知封面字节；失败静默，通知侧自会退回应用图标 */
    private fun primeArtwork(context: Context, item: VideoItem, bitmap: Bitmap) {
        val key = keyOf(item)
        if (artwork.get(key) != null) return
        workScope.launch {
            runCatching {
                val out = java.io.ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) {
                    artwork.put(key, out.toByteArray())
                }
            }
        }
    }

    /** 通知封面字节：只走内存，绝不为封面读盘或读网络 */
    /**
     * 这个条目现在**是否已经有一张落盘的缩略图**。
     *
     * 给「重置缩略图」的结果判断用：重置是「删缓存 → 后台重抽」，
     * 界面拿到的布尔值只能说明"这一轮等到结果没有"，说明不了
     * "最终有没有图"。判断最终状态要看缓存文件在不在 ——
     * 在 = 已换好；不在 = 还在后台跑（或真的取不出）。
     *
     * 只查文件，不解码、不联网，可以从主线程调用。
     */
    fun hasCached(context: Context, item: VideoItem): Boolean {
        if (item.source == MediaSource.STREAM) return false
        val key = keyOf(item)
        if (memory.get(key) != null) return true
        val file = File(cacheDir(context), "$key.$CACHE_VERSION.jpg")
        return file.exists() && file.length() > 0L
    }

    fun cachedArtwork(item: VideoItem): ByteArray? {
        val key = keyOf(item)
        artwork.get(key)?.let { return it }
        // 位图刚生成、字节还没压完的窗口期：内存里有就直接压（一次性十几 ms，可接受）
        val bmp = memory.get(key) ?: return null
        return runCatching {
            val out = java.io.ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)) return null
            out.toByteArray().also { artwork.put(key, it) }
        }.getOrNull()
    }

    /** 系统低内存回调：按级别裁剪缩略图缓存（应用层从未挂过 onTrimMemory） */
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                memory.evictAll()
                artwork.evictAll()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> memory.trimToSize(memory.maxSize() / 4)
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> memory.trimToSize(memory.maxSize() / 2)
        }
    }

    private val localSemaphore = Semaphore(4)

    /**
     * 磁盘缓存解码的并发上限。
     *
     * 进一个目录时首屏十几张卡会同时请求，每张都要做一次 640px JPEG 解码（约 10ms）
     * 并分配 460KB 位图。全部并发时瞬时就是十几 MB 的分配 + 十几个核上的解码，
     * 冷启动后第一次进大目录会有一两帧掉到 100~200ms。
     * 限到 4 路后依旧是一提交就开始出图，只是不会一帧之内把 CPU 和分配器打满；
     * 后面的卡片晚几十毫秒出现，观感上比"整页顿一下"好得多。
     */
    private val decodeSemaphore = Semaphore(4)
    // 网络抽帧并发：2 路足够（一张封面只要几百 KB），再多只会把 SMB 会话挤满，
    // 连列目录和首帧都排在后面，用户感受就是「进文件夹慢、打开视频慢」。
    // 网络抽帧一次只跑一张。
    // 2.4G Wi-Fi 实测吞吐只有 ~1.8MB/s，两张并发不是「快一倍」，而是各自把对方的
    // 往返拖长：实测同时抽 4 张时会冒出 `Timed out waiting for 12000 ms`，
    // 那一批卡片就真的再也没有图了。串行虽然晚几秒，但每一张都能跑完。
    /**
     * 网络抽帧并发。
     *
     * 原来只有 2：那时 `SmbClient.readRange` 用一把全局锁把「seek + 读 4MB」锁死，
     * 开更多并发也只是排队。锁拆到每条句柄之后，多路读是真并行（实测一条 1GB
     * 剧集读 4MB 片段约 750ms，2.5GB 的 4K 约 1.1s），4 路下一屏二十张能压到
     * 十秒以内、而单条连接的带宽远没打满（播放时测到 17~19MB/s）。
     * 仍然收着点：抽帧优先级低于播放，播放时由 [remotePaused] 整体挡住。
     */
    private val remoteSemaphore = Semaphore(REMOTE_THUMB_CONCURRENCY)

    /**
     * 时长探测的并发上限，与抽帧**分开**。
     *
     * 时长只要读 256KB 容器头，和抽帧的 4MB 片段不是一个量级；旧实现两者共用
     * 全局读锁，于是整屏时长要等抽帧一轮轮跑完才陆续出现。拆开之后一屏二十个
     * 256KB 能在几百毫秒内并发读完，同时最多 4 路，不会把 NAS 打满。
     */
    private val durationSemaphore = Semaphore(4)

    /**
     * 片段直解（Media3 解复用 + MediaCodec）的熔断开关。
     *
     * 这套解码一旦在某台设备上卡住，线程会永久挂在 native 调用里，`finally` 都执行不到，
     * 每试一次就泄漏一个解码器实例 —— 试到几十次后系统 media.codec 服务整个失去响应
     * （连 `dumpsys media.player` 都超时）。所以连续失败几次之后要停一段时间。
     *
     * **但绝不能一失败就永久停用**：旧实现第一次超时就把这条链路按死到进程结束，
     * 之后每一张缩略图都退到「片头探针」那条路 —— 每张先读 4MB、再最多追加 3×2.5MB，
     * 还取不出图时再深读 24MB。用户看到的就是「清除缩略图后一张都出不来，网速却
     * 跑到十几兆」。现在改成「连续 3 次失败 → 冷却 2 分钟 → 自动再试」。
     */
    private val clipDecodeFailStreak = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var clipDecodeCooldownUntil = 0L

    private fun clipDecodeAllowed(): Boolean = System.currentTimeMillis() >= clipDecodeCooldownUntil

    private fun noteClipDecodeFailure() {
        if (clipDecodeFailStreak.incrementAndGet() < 3) return
        clipDecodeFailStreak.set(0)
        clipDecodeCooldownUntil = System.currentTimeMillis() + 120_000L
        Log.w("MPPthumb", "片段直解连续失败，冷却 2 分钟")
    }

    private fun noteClipDecodeSuccess() {
        clipDecodeFailStreak.set(0)
    }
    private val knownDurations = ConcurrentHashMap<String, Long>()

    /**
     * 「重置缩略图」点过几次。
     *
     * 抽帧本身是猜：自动挑选只能保证「不是黑场/白闪」，未必是用户想要的那一帧。
     * 每点一次换成下一档取帧策略（见 [bitmapFromRetriever] 的 variant 分支），
     * 走完一轮回到自动模式，于是一个视频可以在几种画面之间循环。
     */
    private val variants = ConcurrentHashMap<String, Int>()

    /** 取帧策略档位数：0 为自动，1..5 为固定时间点 */
    private const val VARIANT_COUNT = 6

    /** resumeRemoteThumbs 的广播节流窗口：连续进出目录时避免累积请求风暴 */
    private const val REMOTE_RESUME_THROTTLE_MS = 500L

    /**
     * 缩略图重置计数。
     *
     * 卡片在 `produceState` 里拿到图之后就不再重新取值了，重置时必须有一个 key 变化
     * 才能让屏幕上的卡片重新读缓存 —— 否则「换了图但界面还是旧图」。
     */
    private val _epoch = MutableStateFlow(0)
    val epoch: StateFlow<Int> = _epoch


    /**
     * 已知分辨率。
     *
     * 网络视频列目录只拿得到文件名/大小/时间，宽高永远是 0，信息页就显示「未知」。
     * 播放器的 onVideoSizeChanged 与抽帧时的容器元数据都能拿到真实宽高，统一记在这里
     * 并落盘 `.wh`：杀进程、重装后信息页仍能显示，而不是每次都靠再播一遍。
     */
    private val knownSizes = ConcurrentHashMap<String, IntArray>()

    /**
     * 正在播放网络视频时暂停抽帧。
     *
     * 播放和抽帧原本共用 SMB 通道，一屏二十多张封面同时开工会让首帧和快进
     * 排在它们后面 —— 这是「打开慢、快进要等」最直接的来源。
     * 播放期间只读已有缓存，返回列表页时再继续补图。
     */
    @Volatile
    private var remotePaused = false

    fun pauseRemoteThumbs() {
        remotePaused = true
        // 预热链立刻停手：它每一张都要从同一个共享读几 MB，正好压在首帧的 moov/首个
        // 视频块读取上 —— 2.4G 下两路抽帧能把起播拖慢好几秒（用户反馈「SMB 头一次播放
        // 又卡了」）。已经发出去的那一次读打断不了（阻塞的 smbj 调用不响应取消），
        // 但不会再排下一张。
        prefetchJob?.cancel()
        prefetchJob = null
        // 连正在排队的抽帧也一起取消（理由见 cancelPendingThumbs）。
        // 播放期间本来就不需要列表封面：返回列表时 resumeRemoteThumbs 会重新唤醒卡片，
        // 已落盘的那些不受影响（磁盘命中照样出图）。
        cancelPendingThumbs()
    }

    /**
     * 恢复网络抽帧。
     *
     * 除了翻标记，还要主动叫醒那些被暂缓过的卡片：它们在拿到 null 之后会一直
     * 等 [thumbVersion] 变化再重试（见 VideoThumb 的 produceState），若此刻队列里
     * 没有任何一张图跑完，版本号永远不会动 —— 卡片就永久停在占位图标上。
     * 真机上表现为「播过一次网络视频之后，历史记录里的网络封面再也不出现」。
     */
    fun resumeRemoteThumbs() {
        // 即使 remotePaused 已是 false 也要自增版本号：下拉刷新/进入页面时
        // 卡片可能正停在「等 thumbVersion 再取」的状态，早退会让它永远不出图。
        //
        // **但要节流**（2026-12-09）：全局版本自增会唤醒全屏所有没图的卡片重新 load，
        // 20 张卡就是近 200 次 load + 抽帧任务重建。连续进出多个文件夹时，每次进入
        // 都触发一次风暴，上一轮任务还没跑完又叠一轮 —— 用户感知就是「连进几个目录
        // 之后越来越卡，再点重置缩略图半天没反应」（任务队列被堵死）。
        // 500ms 内只放行一次，连续翻页不会累积。
        remotePaused = false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRemoteResumeAt < REMOTE_RESUME_THROTTLE_MS) return
        lastRemoteResumeAt = now
        _thumbVersion.value = _thumbVersion.value + 1
    }

    /** 连续进出目录时，避免每一页都触发一次全屏重取风暴 */
    private var lastRemoteResumeAt = 0L

    /**
     * 离开某个浏览页时调用：**取消这一批还在排队的抽帧**，但不广播、不重复唤醒。
     *
     * 之前离开页面调的是 [resumeRemoteThumbs]，既让旧目录的任务继续跑、又触发一次
     * 全屏重取 —— 连续进出几个电视文件夹后，inflight 里堆着几轮旧任务，把
     * remoteSemaphore 占满，用户再点「重置缩略图」只能排到队尾，
     * 表现就是「连进几个目录越来越卡，重置缩略图半天没反应」。
     *
     * 只取消尚未完成的：已经落盘的图不受影响，下次进入照常磁盘命中直接出图。
     */
    fun cancelPendingThumbs() {
        prefetchJob?.cancel()
        prefetchJob = null
        // **取消之外还要中断**（2026-12-10）。
        //
        // `Deferred.cancel()` 只让协程「不再等结果」，里面阻塞的 SMB 读照旧在跑，
        // 句柄与许可都被继续占着。连进几个目录后这些僵尸读越积越多，
        // `remoteSemaphore` 名义上只有 2，实际有十几个线程在读、全都堵在
        // 句柄锁上 —— 这正是「生几个图后不再新增」和「SMB 连接卡死」的来源。
        //
        // 这里在取消后把每个任务正在执行的线程打断，阻塞读才会真正退出。
        inflight.values.forEach {
            runCatching { interruptWorkerOf(it) }
            runCatching { it.cancel() }
        }
        inflight.clear()
    }

    /**
     * 打断某个 inflight 任务正在使用的线程。
     *
     * 线程句柄按 **url key** 记在 [WORKERS] 里（见 `extractOutcome` 的注册处）。
     */
    private fun interruptWorkerOf(task: kotlinx.coroutines.Deferred<*>) {
        // Deferred 上没有反查 key 的接口，这里按「所有登记过的 worker」逐一检查：
        // 数量上限就是并发抽帧数（几个），成本可忽略，胜在可靠。
        WORKERS.forEach { (k, t) ->
            if (t.isAlive) {
                Log.d(TAG, "取消抽帧，中断执行线程 $k")
                t.interrupt()
            }
        }
    }

    /** 正在执行抽帧的线程：key → Thread（取消时用来中断阻塞读） */
    private val WORKERS = java.util.concurrent.ConcurrentHashMap<String, Thread>()

    /**
     * 页面转场期间暂停**新生成**缩略图（本地与网络都挡）。
     *
     * 首次进视频多的文件夹（Camera 一百多条）时，首屏十几张卡会在同一帧里
     * 各自取系统缩略图 + 分配位图 + JPEG 落盘 + 触发重组，主线程实测掉 33 帧
     * （约 275ms），正好压在页面滑入动画上，表现就是「进入卡一下」。
     *
     * **网络条目也必须挡**（2026-12-09 真机修复）：原来这里只对本地生效
     * （`loadSlow` 里写的是 `if (!remote && localPaused)`），于是进一个网络大目录时
     * 首屏二十多张卡一边做转场动画、一边各自发起「读 4MB 片段 + 4K 解码」——
     * 实测连进三个剧集目录，帧时间 50 分位从 13ms 恶化到 **73~200ms**、
     * 卡顿率 **31~38%**、90 分位到 **850ms**。网络抽帧的单张开销远大于本地系统图，
     * 压在转场上的代价也大得多，所以它比本地更需要让路。
     *
     * 但暂停的语义必须是「不许现生成」，不能连磁盘缓存也一起挡 —— 之前实现成
     * [load] 开头直接返回 null，导致**每次**进文件夹（哪怕图早就落盘了）都要先
     * 空一屏图标、等 320ms 转场结束才补图，看起来就是「每次都重新加载」。
     * 现在这个标记只在 [loadSlow] 走到「必须现生成」那段之前才生效：
     * 缓存命中的解码照常立即返回（十几 ms，转场期间完成，卡片一出现就有图）。
     */
    @Volatile
    private var generationPaused = false

    fun pauseLocalThumbs() {
        generationPaused = true
    }

    fun resumeLocalThumbs() {
        if (!generationPaused) return
        generationPaused = false
        // 叫醒转场期间拿到 null、正在等版本号重试的卡片
        _thumbVersion.value = _thumbVersion.value + 1
    }

    /**
     * 缩略图版本号：后台抽帧落盘后自增，列表订阅它重取。
     *
     * 有的卡片第一次等超时只显示了占位图标，抽帧其实还在后台跑；没有这个信号，
     * 它就要等到下次滚动重新组合才会显示，用户看到的就是「图一直不出来」。
     */
    private val _thumbVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val thumbVersion: kotlinx.coroutines.flow.StateFlow<Int> = _thumbVersion

    /**
     * 逐帧诊断日志开关，**默认关闭**。
     *
     * 打开后 `MkvClipDecoder` 会把每个样本的 `sampleData` / `metadata` 都打出来，
     * 360 个样本 × 2 条 = 720 条，并逐条落盘到 `probe.log`。
     * 这只在定位「某部片子为什么取不到画面」时才有价值 —— 常开会让
     * `HeapTaskDaemon` 跑到 100% CPU、解码线程被自己的日志拖到超时。
     *
     * 需要排查时：把 `adb shell setprop log.tag.MPPdebug 1` 或直接改这个初值后重装。
     *
     * **setprop 通道现在真的实现了**（2026-12-10）：以前这里只是注释里写了、
     * 代码根本没人读，导致每次排查都得改代码重装一个包。现在开机读一次
     * `log.tag.MPPdebug`（`System.getProperty("log.tag.MPPdebug")` 拿不到系统属性，
     * 必须走 `getprop`），命中 `1`/`true` 就自动打开。
     */
    @Volatile
    var diagEnabled: Boolean = false

    /** 读一次系统属性决定是否开诊断（在首次抽帧前调用，结果写进 [diagEnabled]） */
    private fun refreshDiagFlag() {
        runCatching {
            val p = ProcessBuilder("getprop", "log.tag.MPPdebug")
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
            p.waitFor()
            // 双向：setprop 清掉后要能关回去，否则排查完还得重装一次包
            diagEnabled = out == "1" || out.equals("true", true)
        }
    }

    /** 攒批写 `probe.log`：逐条 appendText 是 720 次 open/write/close，只用于诊断模式 */
    private fun appendProbeLog(context: Context, line: String) {
        runCatching {
            synchronized(this) {
                File(cacheDir(context), "probe.log").appendText("$line\n")
            }
        }
    }

    /**
     * 按条目定向的缩略图版本号。
     *
     * [thumbVersion] 是全局广播：早先每一张图落盘都 +1，把这一屏所有还没图的卡片
     * 一起叫醒重取；20 张图依次完成就是近 200 次 load，抽帧任务被反复重建、
     * IO 线程池被占满，表现正是「一触发生图就卡顿，图反而更慢甚至出不来」。
     * 现在单张图的完成/失败/重试只递增自己那一份，全局版本只留给清缓存、
     * 暂停恢复这类真正影响所有卡片的操作。
     */
    private val itemVersions = ConcurrentHashMap<String, kotlinx.coroutines.flow.MutableStateFlow<Int>>()

    /**
     * 这一张图的「定向版本号」：卡片订阅它，只在这张图有结果时被唤醒。
     *
     * 与全局的 [thumbVersion] 分工：全局版本用于「清缓存、暂停恢复」这类影响所有卡片的
     * 事件；单张图完成/失败只递增自己这一份，避免一屏二十张卡互相唤醒（那是早先
     * 「生图越多越卡」的根源）。
     */
    fun itemVersion(item: VideoItem): kotlinx.coroutines.flow.StateFlow<Int> =
        itemVersions.computeIfAbsent(keyOf(item)) { kotlinx.coroutines.flow.MutableStateFlow(0) }

    private fun bumpItem(item: VideoItem) {
        itemVersions.computeIfAbsent(keyOf(item)) { kotlinx.coroutines.flow.MutableStateFlow(0) }.value += 1
    }

    /**
     * 已知时长的版本号：网络视频的时长要等抽帧完成后才有，
     * 列表页订阅它来让「按时长排序」在时长补齐后自动重排，而不是一直按 0 排。
     */
    private val _durationVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val durationVersion: kotlinx.coroutines.flow.StateFlow<Int> = _durationVersion

    /**
     * 抽帧放在独立作用域里：列表滚动导致 Compose 协程取消时，SMB 抽帧不会跟着中断，
     * 同一个视频也不会被反复请求；结果出来后统一写磁盘缓存。
     *
     * **并发必须有硬上限**（2026-12-09 真机修复「生图多了整机卡」）。
     *
     * 原来直接用 `Dispatchers.IO`：它的默认上限是 64 个线程，且**来者不拒**——
     * 真机实测连进三个大剧集目录后，进程线程从 44 暴涨到 118，其中
     * `DefaultDispatch` 占 **71 个**。这 71 条线程同时做 SMB 读与 4K 解码：
     *
     *  · 把大核全部占满，主线程只能挤小核 → 帧时间 13ms 恶化到 **73ms**（50 分位）、
     *    90 分位 **850ms**、卡顿率 **37.76%**；
     *  · 每个任务还要各持一份位图与容器缓冲，内存跟着涨；
     *  · 系统侧的 `media.codec` 也被多路解码请求压住，**连桌面都掉帧**——
     *    用户描述的就是「整机都卡」，而不只是应用内。
     *
     * 缩略图是**后台的、可等的**工作：晚几秒出图没人抱怨，卡住 UI 一定会被投诉。
     * 所以这里固定 8 路：足够把一屏 28 张在十几秒内推完（每张 SMB 读 4MB + 解码），
     * 又给 UI 与播放留出余量。真正的读并发仍由 `remoteSemaphore`(2) 与
     * `localSemaphore`(4) 收窄，这里只是防止**线程创建本身**失控。
     */
    private val workScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(4),
    )
    private val inflight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    /** 正在跑的预热任务：换目录时先取消旧的，避免两条预热链同时抢连接 */
    @Volatile
    private var prefetchJob: kotlinx.coroutines.Job? = null

    /**
     * 本次运行里确认抽不出帧的视频：只显示图标，不再反复尝试拖慢列表。
     * （失败两次才落盘标记，见 [recordFailure]）
     */
    private val unsupported = ConcurrentHashMap.newKeySet<String>()

    /** 每个视频的失败次数：>1 才落盘，避免一次网络抖动就把缩略图永久判死 */
    private val failCounts = ConcurrentHashMap<String, Int>()

    /**
     * 已经走过一次「深读」的视频。
     *
     * 深读 = 跳过片头探针，把整个文件交给 MediaMetadataRetriever 按索引定位，
     * 单次最多读 24MB。它对「首个关键帧离片头很远」的文件有效，但代价是一个视频
     * 十几秒的带宽；因此只在探针失败后试一次，试过就记下来，不再重复烧流量。
     */
    private val deepFallbackUsed = ConcurrentHashMap.newKeySet<String>()

    /**
     * 已经试过「MP4 重排片段」的条目。
     *
     * 重排要顺序读 16MB mdat + 4MB 尾部 moov，代价不小；而它在某些片源上
     * （stco 改写后仍解不出）本来就不成立。限制为每条目一次，避免滚动时反复读。
     * 清缩略图 / 重进目录时随 [resetRetriesFor] 一起清空。
     */
    private val mp4ClipTried = ConcurrentHashMap.newKeySet<String>()
    /** 稀疏片段每部片子只生成一次；失败后不再每屏重读 24MB。 */
    private val mp4SparseTried = ConcurrentHashMap.newKeySet<String>()
    /** 建片段时顺手读到的宽高，交给硬解器兜底 stsd 里写成 0 的片源。 */
    private val mp4SparseSize = ConcurrentHashMap<String, Pair<Int, Int>>()

    /**
     * 「这条视频所有取帧路径都失败过」的短时冷却：itemId → 解冻时间戳。
     *
     * **为什么必须有它**（2026-12-06 实测）：
     * `.m2ts`（蓝光原盘流，DoVi 编码）在这台设备上取不到帧 —— 系统取帧器与
     * SMB 数据源两条路都返回 null。而 `recordFailure` 出于「网络抖动不能永久判死」
     * 的考虑，对网络条目**不落盘判死标记**，于是每次进目录都会重新试：
     * 日志里同一个文件连着 5 次 `失败 21xx ms`，日志间隔正好 2 秒一次。
     * 每次失败都占满抽帧并发（`REMOTE_THUMB_CONCURRENCY=2`），
     * 把同目录其它正常视频的抽帧全堵住 —— 用户体感就是
     * 「连续进出几个大视频目录之后，再点目录要等二十秒才进去」。
     *
     * 冷却只在内存里、10 分钟后自动重试，不落盘、不会永久剥夺，
     * 网络抖动恢复后照样能出图。
     */
    private val thumbCooldownUntil = ConcurrentHashMap<String, Long>()

    private const val THUMB_COOLDOWN_MS = 10L * 60 * 1000

    /**
     * 自动重试计数。
     *
     * 抽帧任务「跑完但没图」（SMB 读超时、容器异常）时，卡片会停在占位图标上；
     * 而卡片自己不会再次发起请求 —— 之前的表现就是「有的缩略图一直没有」，
     * 除非用户退出目录再进来。这里记次数并安排退避重试，最多 [MAX_QUIET_RETRIES] 次。
     */
    private val retryCounts = ConcurrentHashMap<String, Int>()

    /**
     * `server == null` 时的叫醒计数，上限 [MAX_WAKE_RETRIES]。
     *
     * 只用于「配置还没加载完」这个短窗口；解析不到就是解析不到，不能靠定时
     * 自增版本号把它变出来 —— 那会变成每秒一次的空转。
     */
    private val wakeCounts = ConcurrentHashMap<String, Int>()

    /**
     * 已播放过的网络视频（保留 played.txt 只用于返回列表后触发一次刷新）。
     *
     * 现在的策略与主流播放器一致：网络视频和本地视频一样**按需生成**缩略图，
     * 只对真正滚到可见区域的卡片抽帧，并发上限 2，不再只照顾「已播放」的条目 ——
     * 之前那样做会让没播过的卡片永远是图标，用户看到的就是「大部分是空白」。
     */
    private val played = ConcurrentHashMap.newKeySet<String>()
    /** 可能被 UI 线程与抽帧协程同时读（[markPlayed] / [VideoThumb]），用 volatile 保证可见性 */
    @Volatile
    private var playedLoaded = false

    /** 正在补时长的视频：同一时刻只跑一个，避免列表滚动时重复打 NAS */
    private val durationInflight = ConcurrentHashMap.newKeySet<String>()

    /** 本次运行里探测时长失败过的视频：别每次进目录都重跑一遍慢探测 */
    private val durationFailed = ConcurrentHashMap.newKeySet<String>()

    fun knownDuration(id: String): Long = knownDurations[id] ?: 0L

    /**
     * 记下解析出的视频宽高。
     *
     * 两个来源都会调：播放器 [Playback] 的 onVideoSizeChanged（最准），
     * 以及抽帧时 MediaMetadataRetriever 的 METADATA_KEY_VIDEO_WIDTH/HEIGHT。
     * 值没变化就直接返回，避免播放中每次尺寸回调都写一次盘。
     */
    fun rememberSize(context: Context, item: VideoItem, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val old = knownSizes[item.id]
        if (old != null && old[0] == width && old[1] == height) return
        knownSizes[item.id] = intArrayOf(width, height)
        workScope.launch {
            runCatching {
                val f = File(cacheDir(context), "${keyOf(item)}.wh")
                f.parentFile?.mkdirs()
                f.writeText("$width $height")
            }
        }
    }

    /** 取已知分辨率：条目自带 > 内存 > 磁盘；都没有返回 null（信息页显示「未知」） */
    fun cachedSize(context: Context, item: VideoItem): Pair<Int, Int>? {        if (item.width > 0 && item.height > 0) return item.width to item.height
        knownSizes[item.id]?.let { return it[0] to it[1] }
        val f = File(cacheDir(context), "${keyOf(item)}.wh")
        if (!f.exists()) return null
        val nums = runCatching { f.readText().trim().split(' ').map { it.toInt() } }.getOrNull() ?: return null
        if (nums.size != 2 || nums[0] <= 0 || nums[1] <= 0) return null
        knownSizes[item.id] = intArrayOf(nums[0], nums[1])
        return nums[0] to nums[1]
    }

    /**
     * 详情页专用：拿到这个条目的分辨率，拿不到返回 null（界面显示「未知」）。
     *
     * 与 [probeLocalSize] 的分工：
     *  · 那个服务于「转场方向」，只在**本地**做文件读取，网络一律走缓存
     *    （为一次方向判定去连服务器不划算），所以网络条目常常拿不到宽高；
     *  · 这个是用户在详情页主动发起的，愿意等一次小读，于是网络也真的去读。
     *
     * 顺序：条目自带 → 内存/磁盘缓存 → 现读（本地读文件头 / 网络读远端 256KB）。
     * 读到的结果都会 [rememberSize] 落盘，下次直接命中。
     *
     * 属于 IO 操作，调用方必须在 IO 线程上执行。
     */
    suspend fun probeSize(context: Context, item: VideoItem): Pair<Int, Int>? {
        cachedSize(context, item)?.let { return it }
        return when (item.source) {
            MediaSource.LOCAL -> withContext(Dispatchers.IO) { probeLocalSize(context, item) }
            MediaSource.SMB -> probeRemoteSize(context, item)
            MediaSource.STREAM -> null
        }
    }

    /**
     * 读远端文件的容器头部，解析视频宽高。
     *
     * 只读 256KB：MKV 的 Tracks、MP4 的 moov 都在这个范围内（faststart 片源）。
     * 读不到（moov 在文件尾、或 SMB 抖动）就返回 null —— 详情页显示「未知」
     * 也比转圈半天强，用户可以播一次让播放器自己补。
     */
    /**
     * MP4 片段：把「文件头部（含 ftyp+moov+前若干 MB 的 mdat）」拼成一个本地小文件。
     *
     * 为什么必须这么做（2026-12-10 真机，K20 Pro）：
     * MP4 的 `moov` 索引在文件前部（faststart）时，MMR 走 `SmbMediaDataSource`
     * 仍要「读头 → 跳首个关键帧 → 再回跳」，每次未命中触发一次 SMB 随机读；
     * 真机上 38 秒都跑不完（日志整批 `数据源抽帧超时 38000ms`），一集封面都出不来。
     * 而同一个目录在平板上 28/28 全部成功 —— 差别只在 SMB 随机读的延迟。
     *
     * 解法与 MKV 片段一致：**只读一段连续数据**（一次顺序读，不跳），
     * 拼成本地文件交给 MMR。因为 moov 在 mdat 之前，原文件的
     * `stco/co64` 里的 chunk 偏移在拼接后**依然指向正确位置**
     * （头部字节数与顺序都没变），无需改写索引 —— 这是它比 MKV 片段更简单的地方。
     *
     * 只取 [MP4_CLIP_BYTES] 的 mdat 前缀：覆盖片头十几秒画面足够抽封面；
     * 超出范围的 chunk 我们不会去取（只取片头第一个关键帧附近）。
     *
     * @return 本地片段文件；头部里找不到 moov（非 faststart）时返回 null
     *         （那种必须读尾部，交给原来的数据源路径，不做高风险索引改写）。
     */
    private data class MoovBox(val type: String, val start: Int, val end: Int)

    /**
     * 精简 moov：缩略图只需要视频轨，删掉音频/字幕/提示轨可砍掉大部分 sample table。
     *
     * K20 Pro 2026-12-10 实测：目标 1080p WEB-DL 的 moov 5.17MB，其中视频轨
     * 1.29MB（94,295 samples / 94,295 chunks）、音频轨 3.05MB（约 14 万 samples）。
     * MMR 的 setDataSource 要完整解析所有轨道的表，卡死超过 60 秒；MediaExtractor
     * 的硬解兜底也在创建解码器前超时 20 秒。裁掉非视频轨后索引降到约 1.3MB。
     */
    private fun trimMoovKeepVideo(moov: ByteArray): ByteArray {
        fun spans(data: ByteArray, from: Int, to: Int): List<MoovBox> {
            val out = mutableListOf<MoovBox>()
            var p = from
            while (p + 8 <= to) {
                var size = readInt32(data, p).toLong() and 0xffffffffL
                val type = String(data.copyOfRange(p + 4, minOf(p + 8, to)), Charsets.US_ASCII)
                var head = 8
                if (size == 1L) {
                    if (p + 16 > to) break
                    size = readInt64(data, p + 4)
                    head = 16
                } else if (size == 0L) size = (to - p).toLong()
                if (size < head || p + size > to) break
                out.add(MoovBox(type, p, (p + size).toInt()))
                p += size.toInt()
            }
            return out
        }
        // moov 自身的前 8 字节是 size+type，子 box 从 8 开始（之前从 0 解析，
        // 把整个 moov 当成一个 box，trak 一个都没识别出来，精简从未触发）。
        val children = spans(moov, 8, moov.size)
        val kept = mutableListOf<ByteArray>()
        for (b in children) {
            if (b.type == "trak") {
                val hdlr = indexOfAscii(moov, "hdlr", b.start)
                val handler = if (hdlr >= 0 && hdlr + 16 <= b.end) {
                    String(moov.copyOfRange(hdlr + 12, hdlr + 16), Charsets.US_ASCII)
                } else ""
                if (handler != "vide") continue
            }
            kept.add(moov.copyOfRange(b.start, b.end))
        }
        if (kept.isEmpty() || kept.size == children.size) return moov
        val out = ByteArray(8 + kept.sumOf { it.size })
        writeInt32(out, 0, out.size)
        "moov".toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        var p = 8
        kept.forEach { it.copyInto(out, p); p += it.size }
        return out
    }

    /** MP4 box 的解析结果（含 header 长度，兼容 largesize） */
    private data class ClipBox(val type: String, val start: Int, val end: Int, val hdr: Int)

    /**
     * 解析 [from]..[to) 内的 MP4 box，可选递归子 box。
     * 只用于片段重建，失败时返回已解析到的部分，由调用方做完整性校验。
     */
    private fun parseClipBoxes(
        data: ByteArray, from: Int, to: Int, depth: Int = 0, maxDepth: Int = 6,
    ): List<ClipBox> {
        val out = mutableListOf<ClipBox>()
        var p = from
        var guard = 0
        val recurse = setOf("moov", "trak", "mdia", "minf", "stbl", "edts")
        while (p + 8 <= to && guard++ < 200_000) {
            var size = readInt32(data, p).toLong() and 0xffffffffL
            var hdr = 8
            if (size == 1L) {
                if (p + 16 > to) break
                size = readInt64(data, p + 4)
                hdr = 16
            } else if (size == 0L) size = (to - p).toLong()
            if (size < hdr || p + size > to) break
            val end = (p + size).toInt()
            val type = String(data.copyOfRange(p + 4, minOf(p + 8, to)), Charsets.US_ASCII)
            out.add(ClipBox(type, p, end, hdr))
            if (depth < maxDepth && type in recurse) {
                out.addAll(parseClipBoxes(data, p + hdr, end, depth + 1, maxDepth))
            }
            p = end
        }
        return out
    }

    /**
     * 重写视频轨 sample table，只保留片头约 12MB（~16 秒）的 sample。
     *
     * K20 Pro 2026-12-10 真机：目标 1080p WEB-DL 的视频轨有 94,295 个 sample /
     * 94,295 个 chunk 偏移、3,144 个关键帧，moov 5.17MB。仅删音轨降到 2.07MB 后
     * MMR 仍卡死 —— 真正的问题是这 9 万条索引里绝大多数 chunk 偏移指向 3.5GB
     * 原文件的深处，在 16MB 片段里全部越界。把视频轨 sample table 真正裁到片头
     * （stts/stsz/stco/stss 全部重建、时长对齐）后 moov 只有约 10KB。
     *
     * @return 重建后的 moov（stco/co64 保留**原文件偏移**，由 [assembleMp4] 统一平移）；
     *         解析失败返回 null，调用方回退到 [trimMoovKeepVideo]。
     */
    private fun rebuildMoovHeadClip(moov: ByteArray): ByteArray? {
        val all = parseClipBoxes(moov, 0, moov.size)
        val mvhd = all.firstOrNull { it.type == "mvhd" } ?: return null
        val videoTrak = all.firstOrNull { b ->
            if (b.type != "trak") false else {
                val h = indexOfAscii(moov, "hdlr", b.start)
                h >= 0 && h + 16 <= b.end &&
                    String(moov.copyOfRange(h + 12, h + 16), Charsets.US_ASCII) == "vide"
            }
        } ?: return null
        fun child(parent: ClipBox, tag: String): ClipBox? = all.firstOrNull {
            it.type == tag && it.start >= parent.start && it.end <= parent.end
        }
        val mdia = child(videoTrak, "mdia") ?: return null
        val minf = child(mdia, "minf") ?: return null
        val stbl = child(minf, "stbl") ?: return null
        val stsd = child(stbl, "stsd") ?: return null
        val tkhd = child(videoTrak, "tkhd") ?: return null
        val mdhd = child(mdia, "mdhd") ?: return null
        val stts = child(stbl, "stts") ?: return null
        val stsc = child(stbl, "stsc") ?: return null
        val stsz = child(stbl, "stsz") ?: return null
        val stss = child(stbl, "stss")
        val stco = child(stbl, "stco")
        val co64 = child(stbl, "co64")
        if (stco == null && co64 == null) return null

        val u32 = { b: ByteArray, o: Int -> readInt32(b, o).toLong() and 0xffffffffL }
        // ---- sample sizes ----
        val uniformSize = u32(moov, stsz.start + 12)
        val sampleCount = u32(moov, stsz.start + 16).toInt()
        if (sampleCount <= 0 || sampleCount > 2_000_000) return null
        val sizes = IntArray(sampleCount)
        if (uniformSize != 0L) {
            if (uniformSize > Int.MAX_VALUE) return null
            java.util.Arrays.fill(sizes, uniformSize.toInt())
        } else {
            if (stsz.start + 20L + sampleCount.toLong() * 4L > stsz.end) return null
            for (i in 0 until sampleCount) sizes[i] = readInt32(moov, stsz.start + 20 + i * 4)
        }
        // 取 12MB：小于 16MB body 的固定余量，保证保留的 stco 偏移都在实际写入的数据内
        var keep = 0
        var cum = 0L
        while (keep < sampleCount && cum < 12L * 1024L * 1024L) {
            cum += sizes[keep].toLong()
            keep++
        }
        if (keep <= 0) return null

        // ---- chunk offsets（原文件偏移，交给 assembleMp4 平移）----
        fun readOffsets(box: ClipBox, wide: Boolean): LongArray? {
            val cnt = u32(moov, box.start + 12).toInt()
            val es = if (wide) 8 else 4
            if (cnt <= 0 || cnt > 2_000_000) return null
            if (box.start + 16L + cnt.toLong() * es > box.end) return null
            return LongArray(cnt) { i ->
                if (wide) readInt64(moov, box.start + 16 + i * 8)
                else u32(moov, box.start + 16 + i * 4)
            }
        }
        val offsets = (if (stco != null) readOffsets(stco, false) else readOffsets(co64!!, true))
            ?: return null
        keep = minOf(keep, offsets.size)
        if (keep <= 0) return null

        // ---- stts：截断到 keep 个 sample，同时算片段时长 ----
        val sttsCnt = u32(moov, stts.start + 12).toInt()
        if (sttsCnt <= 0 || sttsCnt > 2_000_000 ||
            stts.start + 16L + sttsCnt.toLong() * 8L > stts.end
        ) return null
        val newStts = mutableListOf<Pair<Int, Int>>()
        var acc = 0
        var clipTicks = 0L
        for (i in 0 until sttsCnt) {
            if (acc >= keep) break
            val c = readInt32(moov, stts.start + 16 + i * 8)
            val d = readInt32(moov, stts.start + 20 + i * 8)
            if (c <= 0) break
            val take = minOf(c, keep - acc)
            newStts.add(take to d)
            clipTicks += take.toLong() * (d.toLong() and 0xffffffffL)
            acc += take
        }
        if (newStts.isEmpty()) return null

        // ---- box 构造工具 ----
        fun concat(vararg parts: ByteArray): ByteArray {
            val n = parts.sumOf { it.size }
            val out = ByteArray(n)
            var p = 0
            for (part in parts) { part.copyInto(out, p); p += part.size }
            return out
        }
        fun word(v: Long): ByteArray = byteArrayOf(
            (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
        )
        fun box(type: String, payload: ByteArray): ByteArray = concat(
            word((8L + payload.size)), type.toByteArray(Charsets.US_ASCII), payload,
        )
        val vf = byteArrayOf(0, 0, 0, 0)

        val sttsBody = concat(word(newStts.size.toLong()),
            *newStts.flatMap { listOf(word(it.first.toLong()), word(it.second.toLong())) }.toTypedArray())
        val newSttsBox = box("stts", concat(vf, sttsBody))

        val stszEntries = ByteArray(keep * 4)
        for (i in 0 until keep) writeInt32(stszEntries, i * 4, sizes[i])
        val newStszBox = box("stsz", concat(vf, word(0L), word(keep.toLong()), stszEntries))

        // 统一输出 stco（32 位）：片段偏移都 < 16MB，32 位足够
        val stcoEntries = ByteArray(keep * 4)
        for (i in 0 until keep) writeInt32(stcoEntries, i * 4, offsets[i].toInt())
        val newStcoBox = box("stco", concat(vf, word(keep.toLong()), stcoEntries))

        val newStssBox = stss?.let { s ->
            val cnt = u32(moov, s.start + 12).toInt()
            if (cnt > 0 && cnt <= 2_000_000 && s.start + 16L + cnt.toLong() * 4L <= s.end) {
                val kept = (0 until cnt).map { readInt32(moov, s.start + 16 + it * 4) }
                    .filter { it in 1..keep }
                box("stss", concat(vf, word(kept.size.toLong()),
                    *kept.map { word(it.toLong()) }.toTypedArray()))
            } else null
        }

        // ---- 重建 stbl → minf → mdia → trak → moov，保留兄弟 box ----
        fun rebuildParent(parent: ClipBox, replacementTag: String, replacement: ByteArray): ByteArray {
            val direct = parseClipBoxes(moov, parent.start + parent.hdr, parent.end, 1, 1)
                .filter { it.start >= parent.start && it.end <= parent.end }
            val parts = direct.map { c ->
                when (c.type) {
                    replacementTag -> replacement
                    else -> moov.copyOfRange(c.start, c.end)
                }
            }
            return box(parent.type, concat(*parts.toTypedArray()))
        }
        // stbl 里要替换 5 个表，单独拼（rebuildParent 只处理单个 tag）
        val newStbl = run {
            val direct = parseClipBoxes(moov, stbl.start + stbl.hdr, stbl.end, 1, 1)
                .filter { it.start >= stbl.start && it.end <= stbl.end }
            val parts = direct.map { c ->
                when (c.type) {
                    "stsd" -> moov.copyOfRange(c.start, c.end)
                    "stts" -> newSttsBox
                    "stss" -> newStssBox ?: moov.copyOfRange(c.start, c.end)
                    "stsc" -> moov.copyOfRange(c.start, c.end)
                    "stsz" -> newStszBox
                    "stco", "co64" -> newStcoBox
                    else -> moov.copyOfRange(c.start, c.end)
                }
            }
            box("stbl", concat(*parts.toTypedArray()))
        }
        val newMinf = rebuildParent(minf, "stbl", newStbl)

        fun patchDuration(raw: ByteArray, boxTag: String, ticks: Long): ByteArray {
            val r = raw.copyOf()
            val ver = r[8].toInt() and 0xFF
            when {
                boxTag == "tkhd" && ver == 0 -> writeInt32(r, 28, ticks.toInt())
                boxTag == "tkhd" -> writeInt64(r, 36, ticks)
                ver == 0 -> writeInt32(r, 24, ticks.toInt())
                else -> writeInt64(r, 32, ticks)
            }
            return r
        }
        val mdhdTimescale = u32(moov, mdhd.start + 20)
        val mvhdTimescale = u32(moov, mvhd.start + 20)
        if (mdhdTimescale <= 0L || mvhdTimescale <= 0L) return null
        val clipMs = clipTicks * 1000L / mdhdTimescale
        val movieTicks = clipMs * mvhdTimescale / 1000L

        val newMdhd = patchDuration(moov.copyOfRange(mdhd.start, mdhd.end), "mdhd", clipTicks)
        val newMdia = run {
            val direct = parseClipBoxes(moov, mdia.start + mdia.hdr, mdia.end, 1, 1)
                .filter { it.start >= mdia.start && it.end <= mdia.end }
            val parts = direct.map { c ->
                when (c.type) {
                    "mdhd" -> newMdhd
                    "minf" -> newMinf
                    else -> moov.copyOfRange(c.start, c.end)
                }
            }
            box("mdia", concat(*parts.toTypedArray()))
        }
        val newTkhd = patchDuration(moov.copyOfRange(tkhd.start, tkhd.end), "tkhd", movieTicks)
        val newTrak = let {
            val direct = parseClipBoxes(moov, videoTrak.start + videoTrak.hdr, videoTrak.end, 1, 1)
                .filter { it.start >= videoTrak.start && it.end <= videoTrak.end }
            val parts = direct.map { c ->
                when (c.type) {
                    "tkhd" -> newTkhd
                    "mdia" -> newMdia
                    else -> moov.copyOfRange(c.start, c.end)
                }
            }
            box("trak", concat(*parts.toTypedArray()))
        }
        val newMvhd = patchDuration(moov.copyOfRange(mvhd.start, mvhd.end), "mvhd", movieTicks)
        val newMoov = box("moov", concat(newMvhd, newTrak))
        Log.w("MPPthumb", "moov 重建 ${moov.size / 1024}KB→${newMoov.size / 1024}KB " +
            "sample $sampleCount→$keep dur ${clipMs}ms")
        return newMoov
    }

    private suspend fun buildMp4Clip(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        /** true = 只接受 moov 在头部的 faststart，非 faststart 直接放弃（不改写索引） */
        fastStartOnly: Boolean = false,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val total = item.sizeBytes.takeIf { it > 0L } ?: run {
                Log.w("MPPthumb", "MP4 片段跳过：无文件大小 ${item.fileName}")
                return@runCatching null
            }
            // 头部按 8MB 读：ftyp + moov 一定在这个范围（真机这批就是 256KB 内命中）
            val headLen = minOf(total, MP4_HEAD_BYTES.toLong()).toInt()
            val head = SmbClient.readRange(server, item.uri, 0L, headLen) ?: run {
                Log.w("MPPthumb", "MP4 片段跳过：读头 ${headLen / 1024}KB 失败 ${item.fileName}")
                return@runCatching null
            }
            // **moov 在尾部**（非 faststart）时，用「尾部 moov + 头部 mdat 前缀」
            // 重排成 moov 在前的新文件，并改写 stco/co64 偏移。
            //
            // 真机事实：这批 1080p WEB-DL 的 mp4 头部 8MB 里没有 moov（日志确认），
            // 而 MMR 直读远程数据源要跳到 1GB 文件的末尾找索引，K20 上 38 秒跑不完。
            // 重排后片段结构是标准的 faststart mp4，MMR 只读本地文件即可。
            val moovAt = indexOfAscii(head, "moov", 0)
            if (moovAt < 0) {
                if (fastStartOnly) {
                    Log.w("MPPthumb", "MP4 片段跳过：非 faststart ${item.fileName}")
                    return@runCatching null
                }
                return@runCatching buildTailMoovClip(context, item, server, head)
            }
            // 大 moov 精简（K20 Pro 真机）：moov 超过 512KB 时，sample table 动辄
            // 十几万条。优先用 [rebuildMoovHeadClip] 把视频轨裁到片头 12MB 并重排
            // stts/stsz/stco/stss（moov 降到约 10KB）；失败再回退到仅删音轨的
            // [trimMoovKeepVideo]。两者都交给 assembleMp4 统一平移 stco、回填尺寸。
            val moovStart = moovAt - 4
            if (moovStart >= 0) {
                val rawSize = readInt32(head, moovStart).toLong() and 0xffffffffL
                val moovSize = if (rawSize == 1L) readInt64(head, moovStart + 4) else rawSize
                if (moovSize in (512 * 1024L)..head.size.toLong() &&
                    moovStart + moovSize <= head.size
                ) {
                    val raw = head.copyOfRange(moovStart, (moovStart + moovSize).toInt())
                    val rebuilt = rebuildMoovHeadClip(raw)
                    if (rebuilt != null && rebuilt.size < raw.size / 2) {
                        return@runCatching assembleMp4(context, item, server, head, rebuilt)
                    }
                    val trimmed = trimMoovKeepVideo(raw)
                    if (trimmed.size < raw.size * 3 / 4) {
                        Log.w(
                            "MPPthumb",
                            "moov 精简(回退) ${raw.size / 1024}KB → ${trimmed.size / 1024}KB ${item.fileName}",
                        )
                        return@runCatching assembleMp4(context, item, server, head, trimmed)
                    }
                }
            }
            // 数据段：接着头部往后读一段（顺序，不跳读）
            val bodyStart = head.size.toLong()
            val bodyLen = minOf(MP4_CLIP_BYTES.toLong(), (total - bodyStart).coerceAtLeast(0L)).toInt()
            if (bodyLen <= 0) return@runCatching null
            val body = SmbClient.readRange(server, item.uri, bodyStart, bodyLen)
                ?: return@runCatching null
            val file = File(cacheDir(context), "clip-${keyOf(item)}.mp4")
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0L)
                raf.seek(0L)
                raf.write(head)
                raf.write(body)
            }
            Log.w(
                "MPPthumb",
                "MP4 片段 ${file.length() / 1024}KB（头${head.size / 1024}KB+段${body.size / 1024}KB）" +
                    " ${item.fileName}",
            )
            file
        }.getOrNull()
    }

    /**
     * moov 在文件尾部时的 MP4 片段：重排为 `ftyp + moov + mdat前缀` 并改写 chunk 偏移。
     *
     * 结构变换：
     *   原文件： [ftyp][mdat ...大段... ][moov]
     *   片段：  [ftyp][moov][mdat 前缀 N MB]
     *
     * stco/co64 里记的是「chunk 相对文件起点的绝对偏移」。重排后 mdat 前缀的起点
     * 从原来的 `oldMdatStart` 变成 `newMdatStart`，所以每个落在片段范围内的偏移
     * 都要减去 `(oldMdatStart - newMdatStart)`；越界的项保持原值（我们只取片头帧，
     * 用不到它们，但值不能改成负数，否则可能让解析器误判）。
     *
     * 这一步是「让 MMR 只读本地文件」的唯一可行做法：直接给远程数据源时，
     * 它必须跳到文件末尾读 moov，K20 上 38 秒都跑不完（真机实测）。
     */
    private suspend fun buildTailMoovClip(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        head: ByteArray,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val total = item.sizeBytes.takeIf { it > 0L } ?: return@runCatching null
            // 尾部按 4MB 读：moov 一般 < 2MB（1080p 电影级别的索引也就几百 KB）
            val tailLen = minOf(total, MP4_TAIL_BYTES.toLong()).toInt()
            val tailStart = total - tailLen
            val tail = SmbClient.readRange(server, item.uri, tailStart, tailLen)
                ?: return@runCatching null
            val moovOff = indexOfAscii(tail, "moov", 0)
            if (moovOff < 4) {
                Log.w("MPPthumb", "MP4 尾部 ${tailLen / 1024}KB 也没找到 moov：${item.fileName}")
                return@runCatching null
            }
            // box 头：4 字节 size + "moov"。size==1 表示 64 位长度（紧随 8 字节 largesize）
            var moovStart = moovOff - 4
            var moovSize = readInt32(tail, moovStart).toLong()
            if (moovSize == 1L) {
                moovSize = readInt64(tail, moovStart + 4)
                if (moovSize <= 0L) return@runCatching null
            }
            if (moovSize < 8L || moovStart + moovSize > tail.size) {
                // moov 跨出尾部读取范围：再往前多读一段重试一次
                val extra = (moovSize - (tail.size - moovStart)).coerceAtLeast(0L)
                val more = SmbClient.readRange(
                    server, item.uri, (tailStart - extra).coerceAtLeast(0L), extra.toInt(),
                ) ?: return@runCatching null
                val merged = ByteArray(more.size + tail.size)
                more.copyInto(merged, 0)
                tail.copyInto(merged, more.size)
                val moovBytes = merged.copyOfRange(more.size + moovStart, more.size + moovStart + moovSize.toInt())
                return@runCatching assembleMp4(context, item, server, head, moovBytes)
            }
            val moovBytes = tail.copyOfRange(moovStart, moovStart + moovSize.toInt())
            assembleMp4(context, item, server, head, moovBytes)
        }.getOrNull()
    }

    /** 由「原文件头部 + moov」拼出 faststart 片段，并修正 stco/co64 偏移 */
    private suspend fun assembleMp4(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        head: ByteArray,
        moov: ByteArray,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val total = item.sizeBytes
            // ftyp 段：原文件最前面的 ftyp box。
            //
            // **必须带上**：MP4 规范要求 ftyp 是第一个 box，没有它部分
            // MediaExtractor 实现会直接判定「不是 MP4」而不解析（真机表现：
            // 重排片段 18MB、MMR 10 秒跑完，但 `取帧无画面`，一帧都解不出）。
            // 找不到时按常见配置造一个最小可用的（isom + mp41）。
            val ftyp = indexOfAscii(head, "ftyp", 0)
            val ftypEnd = if (ftyp >= 4) {
                val size = readInt32(head, ftyp - 4)
                if (size in 8..head.size) ftyp - 4 + size else 0
            } else 0
            Log.d(
                TAG,
                "MP4 重排：ftyp@${ftyp} size=${if (ftyp >= 4) readInt32(head, ftyp - 4) else 0} " +
                    "end=$ftypEnd ${item.fileName}",
            )
            val mdatOff = indexOfAscii(head, "mdat", ftypEnd)
            if (mdatOff < 4) {
                Log.w("MPPthumb", "MP4 头部找不到 mdat：${item.fileName}")
                return@runCatching null
            }
            val oldMdatStart = (mdatOff - 4).toLong()
            // 原 mdat 大小（可能远大于我们取的前缀）
            var oldMdatSize = readInt32(head, mdatOff - 4).toLong()
            if (oldMdatSize == 1L) oldMdatSize = readInt64(head, mdatOff)
            val dataOff = if (oldMdatSize == 1L) 16L else 8L
            val bodyStart = oldMdatStart + dataOff
            val bodyLen = minOf(
                MP4_CLIP_BYTES.toLong(),
                (total - bodyStart).coerceAtLeast(0L),
            ).toInt()
            if (bodyLen <= 0) return@runCatching null
            val body = SmbClient.readRange(server, item.uri, bodyStart, bodyLen)
                ?: return@runCatching null

            // 新文件里 mdat 的数据起点 = ftyp(实际写入长度) + moov + 8 字节 box 头
            val ftypLen = if (ftypEnd > 0) ftypEnd else FTYP_FALLBACK.size
            val newMdatData = ftypLen.toLong() + moov.size + 8L
            // stco 里记的是「相对文件起点的绝对偏移」：
            // 原数据起点 bodyStart → 新数据起点 newMdatData，差值就是整体平移量
            val delta = bodyStart - newMdatData
            // 只修正落在我们取到的这段数据范围内的项（越界的项保持原值：
            // 它们指向没取到的数据，我们只抽片头帧，不会用到）
            rewriteChunkOffsets(moov, bodyStart, bodyStart + bodyLen, delta)
            // **把 tkhd 的宽高回填到 avc1/hvc1**（2026-12-10，离线核对发现的关键 bug）。
            //
            // 真机这批 1080p WEB-DL 的 mp4 里，`stsd/avc1` 的 width/height 是 **0**，
            // 只有 `tkhd` 里写着 1920×1080（用 Python 解析重排后的片段确认：
            // `avc1 width,height = 0 0`、`tkhd width=1920 height=1080`）。
            // MMR 建解码器时读的是 stsd 里的尺寸，拿到 0 就直接放弃 ——
            // 表现是「片段 18MB、索引全对、MMR 10 秒跑完但一帧都不出」。
            // 回填后与常规片源完全一致。
            fillSampleEntrySize(moov)

            val file = File(cacheDir(context), "clip-${keyOf(item)}.mp4")
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0L)
                raf.seek(0L)
                if (ftypEnd > 0) {
                    raf.write(head, 0, ftypEnd)
                } else {
                    // 兜底 ftyp：majorBrand=isom，compatible=isom/iso2/mp41。
                    // 24 字节，与常见 MP4 的 ftyp 等价（不含品牌特有约束）。
                    raf.write(FTYP_FALLBACK)
                }
                // **moov 必须写在这里**（曾经漏掉：结果文件只有 ftyp+mdat，
                // MMR 找不到索引 → 10 秒后判「取帧无画面」，且日志里的
                // moov 大小是内存字节数，看起来「都正常」，极难发现）。
                raf.write(moov)
                // 新 mdat 头（32 位长度足够，前缀只有十几 MB）
                val mdatHdr = ByteArray(8)
                writeInt32(mdatHdr, 0, body.size + 8)
                mdatHdr[4] = 'm'.code.toByte(); mdatHdr[5] = 'd'.code.toByte()
                mdatHdr[6] = 'a'.code.toByte(); mdatHdr[7] = 't'.code.toByte()
                raf.write(mdatHdr)
                raf.write(body)
            }
            Log.w(
                "MPPthumb",
                "MP4 重排片段 ${file.length() / 1024}KB（ftyp${ftypEnd / 1024}KB" +
                    "+moov${moov.size / 1024}KB+mdat${body.size / 1024}KB）${item.fileName}",
            )
            file
        }.getOrNull()
    }

    /**
     * MP4 的**稀疏本地片段**：保留原文件的全部偏移，只把真正会读到的两段写进本地文件。
     *
     * 为什么不重排 moov（[assembleMp4]）：重排要改 stco/co64，一旦改错就会把 mdhd
     * 等相邻 box 写坏；真机上重排片段 11 个全部「结构正确但取帧无画面」。
     * 稀疏文件不移动任何字节：
     *
     *   - `setLength(原文件大小)` 得到一个同尺寸文件（空洞不占空间）；
     *   - 顺序读片头 24MB 写在 0 偏移处；
     *   - 顺序读尾部 4MB，找到 moov 后写在**原偏移**处。
     *
     * 于是 MMR 读本地文件：moov 在原来的尾部偏移、stco 指向的片头样本在原来的
     * 片头偏移，两边都是真实数据，不需要改写任何索引。尾部 moov 里的
     * `avc1 width/height = 0` 仍是这批 WEB-DL 的坑，就地回填后不变更盒大小。
     *
     * 代价是每部片子一次性读约 28MB（成功出图后缓存，不会重复）；
     * 换来的是不再让 MMR 在 SMB 上做两次远距离随机读、不再 18 秒超时。
     */
    private suspend fun buildSparseMp4Clip(
        context: Context,
        item: VideoItem,
        server: SmbServer,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val total = item.sizeBytes.takeIf { it > 0L }
                ?: return@runCatching null
            val headLen = minOf(total, MP4_SPARSE_HEAD_BYTES.toLong()).toInt()
            val head = SmbClient.readRange(server, item.uri, 0L, headLen)
                ?: return@runCatching null
            runCatching { readMp4PixelSize(head) }.getOrNull()?.let {
                mp4SparseSize[keyOf(item)] = it
            }

            var moovBytes: ByteArray? = null
            var moovAbs = -1L
            var moovInHead = false
            val headMoov = indexOfAscii(head, "moov", 0)
            if (headMoov >= 4) {
                val start = headMoov - 4
                var size = readInt32(head, start).toLong()
                if (size == 1L) size = readInt64(head, start + 4)
                if (size in 8..(head.size - start).toLong()) {
                    moovBytes = head.copyOfRange(start, start + size.toInt())
                    moovAbs = start.toLong()
                    moovInHead = true
                }
            }
            if (moovBytes == null) {
                val tailLen = minOf(total, MP4_TAIL_BYTES.toLong()).toInt()
                val tailStart = total - tailLen
                val tail = SmbClient.readRange(server, item.uri, tailStart, tailLen)
                    ?: return@runCatching null
                val at = indexOfAscii(tail, "moov", 0)
                if (at < 4) {
                    Log.w("MPPthumb", "MP4 稀疏片段：尾部也没找到 moov ${item.fileName}")
                    return@runCatching null
                }
                val start = at - 4
                var size = readInt32(tail, start).toLong()
                if (size == 1L) size = readInt64(tail, start + 4)
                if (size < 8L) return@runCatching null
                moovAbs = tailStart + start
                if (start + size <= tail.size) {
                    moovBytes = tail.copyOfRange(start, start + size.toInt())
                } else {
                    // moov 跨出尾部窗口：往前补读缺口，拼回完整 box
                    val extra = (start + size - tail.size).toLong()
                    val moreStart = (tailStart - extra).coerceAtLeast(0L)
                    val moreLen = (tailStart - moreStart).toInt()
                    val more = if (moreLen > 0) {
                        SmbClient.readRange(server, item.uri, moreStart, moreLen)
                            ?: return@runCatching null
                    } else byteArrayOf()
                    val merged = ByteArray(more.size + tail.size)
                    more.copyInto(merged, 0)
                    tail.copyInto(merged, more.size)
                    moovAbs = moreStart + start
                    moovBytes = merged.copyOfRange(
                        more.size + start,
                        more.size + start + size.toInt(),
                    )
                }
            }
            val patched = moovBytes?.copyOf() ?: return@runCatching null
            // 就地回填宽高：stsd 里的 0 会让 MMR 直接放弃建解码器。
            fillSampleEntrySize(patched)
            if (moovInHead) patched.copyInto(head, moovAbs.toInt())

            val file = File(cacheDir(context), "sparse-${keyOf(item)}.mp4")
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0L)
                // moov 就在片头时**不要**造 GB 级空洞文件：真机实测 MMR 会挂在
                // 3GB 文件的取帧上（8 秒仍无结果）；直接从头部截一段就行。
                if (!moovInHead) raf.setLength(total)
                raf.seek(0L)
                raf.write(head)
                if (!moovInHead) {
                    raf.seek(moovAbs)
                    raf.write(patched)
                }
            }
            Log.w(
                "MPPthumb",
                "MP4 ${if (moovInHead) "头部片段" else "稀疏片段"} " +
                    "${head.size / 1024}KB 片头 + ${patched.size / 1024}KB moov@$moovAbs" +
                    " / 原长 ${total / (1024 * 1024)}MB ${item.fileName}",
            )
            file
        }.getOrNull()
    }

    /**
     * 把 `tkhd` 的宽高回填到视频 SampleEntry（`avc1` / `hvc1` / `hev1` / `av01` / `vp09`）。
     *
     * 有些 WEB-DL 压制出来的 mp4 只在 `tkhd` 写显示尺寸，`stsd` 里的
     * VisualSampleEntry 宽高是 0。MediaExtractor/MMR 建解码器时读 stsd 尺寸，
     * 拿到 0 就判定无效、直接放弃解析（本机实测：重排片段结构完全正确、
     * stco 偏移全部落在 mdat 内、stss 首帧就是关键帧，但仍「取帧无画面」）。
     *
     * VisualSampleEntry 布局（相对 box 起点）：
     *   box header(8) reserved(6) dataRefIndex(2) preDefined(2) reserved(2)
     *   preDefined[3](12) → 然后是 width(2) height(2)
     */
    private fun fillSampleEntrySize(moov: ByteArray) {
        // **必须从 stsd 里找**：直接 `indexOfAscii("avc1")` 会在 ftyp 的品牌串
        // （`mp41` 之类的组合）或其它 box 的字节里撞到假匹配 —— 离线核对时
        // 就是这样读到 `avc1 box size=1769172786`（垃圾值），误判成「宽高全是 0」。
        val stsd = indexOfAscii(moov, "stsd", 0)
        if (stsd < 0) return
        for (tag in listOf("avc1", "hvc1", "hev1", "av01", "vp09", "mp4v")) {
            val at = indexOfAscii(moov, tag, stsd)
            if (at < 4) continue
            val boxAt = at - 4
            val boxSize = readInt32(moov, boxAt)
            if (boxSize !in 16..moov.size) continue
            val whAt = boxAt + 8 + 6 + 2 + 2 + 2 + 12
            if (whAt + 4 > boxAt + boxSize) continue
            val w = readInt16(moov, whAt)
            val h = readInt16(moov, whAt + 2)
            if (w > 0 && h > 0) continue // 已经是正常值，不动
            val size = nearestTkhdSize(moov, boxAt)
            if (size != null) {
                writeInt16(moov, whAt, size.first)
                writeInt16(moov, whAt + 2, size.second)
                Log.w("MPPthumb", "回填 $tag 尺寸 ${size.first}x${size.second}")
            }
        }
    }

    /** 找 [beforeAt] 之前最近的 tkhd，读出它的显示宽高（16.16 定点，取高 16 位） */
    private fun nearestTkhdSize(moov: ByteArray, beforeAt: Int): Pair<Int, Int>? {
        var best = -1
        var from = 0
        var guard = 0
        while (guard++ < 16) {
            val at = indexOfAscii(moov, "tkhd", from)
            if (at < 0 || at >= beforeAt) break
            best = at
            from = at + 4
        }
        if (best < 4) return null
        val ver = moov[best + 4].toInt() and 0xFF
        val off = best + 4 + 4 +
            if (ver == 1) 8 + 8 + 4 + 4 + 8 else 4 + 4 + 4 + 4 + 4
        val whAt = off + 8 + 2 + 2 + 2 + 2 + 36
        if (whAt + 8 > moov.size) return null
        val w = readInt32(moov, whAt) shr 16
        val h = readInt32(moov, whAt + 4) shr 16
        return if (w > 0 && h > 0) w to h else null
    }

    private fun readInt16(buf: ByteArray, at: Int): Int {
        if (at + 2 > buf.size) return 0
        return ((buf[at].toInt() and 0xFF) shl 8) or (buf[at + 1].toInt() and 0xFF)
    }

    private fun writeInt16(buf: ByteArray, at: Int, value: Int) {
        if (at + 2 > buf.size) return
        buf[at] = (value shr 8).toByte()
        buf[at + 1] = value.toByte()
    }

    /**
     * 把 moov 里落在 [from, to) 范围内的 stco/co64 项整体平移 [delta]。
     *
     * **只改一次性命中的第一个** box，且严格按 boxSize 校验后**整段**改完再退出 ——
     * 早先版本用「改完继续找下一个 stco」，`from2 = boxAt + boxSize` 一旦因为
     * boxSize 是坏值而落在 moov 中间，后面的 `indexOfAscii` 就会在其它 box
     * （mdhd 的 timescale 字段里恰好含 "stco" 字节序列的情况）上再"找到"一个
     * 假 stco，把 mdhd 的 timescale/duration 整段写坏 ——
     * 离线核对确认：重排后的片段 `mdhd timescale=251524800`（正常应为 90000），
     * 于是 MMR 按错误时间轴取帧，一帧都不出。
     */
    private fun rewriteChunkOffsets(moov: ByteArray, from: Long, to: Long, delta: Long) {
        for (tag in listOf("stco", "co64")) {
            var from2 = 0
            var guard = 0
            while (guard++ < 8) {
                val at = indexOfAscii(moov, tag, from2)
                if (at < 4) break
                val boxAt = at - 4
                val boxSize = readInt32(moov, boxAt)
                // 严格校验：boxSize 必须覆盖到「计数 + 全部条目」的末尾，
                // 且不能越过整个 moov
                val is64 = tag == "co64"
                val countAt = at + 8
                if (countAt + 4 > moov.size) break
                val count = readInt32(moov, countAt)
                val entryAt = countAt + 4
                val entrySize = if (is64) 8 else 4
                val needEnd = entryAt + count.toLong() * entrySize
                if (count < 0 || needEnd > moov.size || boxSize !in 16..moov.size ||
                    boxAt + boxSize < needEnd
                ) {
                    // 不像一个真实的 stco/co64（可能是别的 box 里的字节巧合）：
                    // 跳过，且**不要**用 boxSize 推进（那个值本身不可信）
                    from2 = at + 4
                    continue
                }
                for (i in 0 until count) {
                    val p = entryAt + i * entrySize
                    if (p + entrySize > moov.size) break
                    val v = if (is64) readInt64(moov, p) else readInt32(moov, p).toLong()
                    if (v in from until to) {
                        val nv = v - delta
                        if (nv >= 0) {
                            if (is64) writeInt64(moov, p, nv) else writeInt32(moov, p, nv.toInt())
                        }
                    }
                }
                // 这一个 box 已经完整处理完，继续找同一 moov 里的下一个（每个 trak 一个）
                from2 = boxAt + boxSize
            }
        }
    }

    private fun readInt64(buf: ByteArray, at: Int): Long {
        if (at + 8 > buf.size) return 0L
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (buf[at + i].toLong() and 0xFF)
        return v
    }

    private fun writeInt32(buf: ByteArray, at: Int, value: Int) {
        if (at + 4 > buf.size) return
        buf[at] = (value shr 24).toByte()
        buf[at + 1] = (value shr 16).toByte()
        buf[at + 2] = (value shr 8).toByte()
        buf[at + 3] = value.toByte()
    }

    private fun writeInt64(buf: ByteArray, at: Int, value: Long) {
        if (at + 8 > buf.size) return
        for (i in 0 until 8) buf[at + i] = (value shr (56 - i * 8)).toByte()
    }

    /** 兜底 ftyp box（原文件头部找不到 ftyp 时用）：isom / iso2 / mp41 三品牌 */
    private val FTYP_FALLBACK = byteArrayOf(
        0x00, 0x00, 0x00, 0x18, // size = 24
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        0x69, 0x73, 0x6F, 0x6D, // major_brand = "isom"
        0x00, 0x00, 0x02, 0x00, // minor_version = 512
        0x69, 0x73, 0x6F, 0x6D, // "isom"
        0x69, 0x73, 0x6F, 0x32, // "iso2"
        0x6D, 0x70, 0x34, 0x31, // "mp41"
    )

    /** MP4 尾部读取量：覆盖 moov（1080p 索引通常 < 2MB） */
    private const val MP4_TAIL_BYTES = 4 * 1024 * 1024

    /** MP4 片段头部读取量：ftyp + moov + 可选的 mdat 起始覆盖 */
    private const val MP4_HEAD_BYTES = 8 * 1024 * 1024

    /** MP4 片段数据段长度：覆盖片头十几秒画面 */
    private const val MP4_CLIP_BYTES = 16 * 1024 * 1024

    /**
     * 稀疏片段的片头读取量（24MB）。
     *
     * 1080p WEB-DL 约 1~2MB/s，24MB 覆盖前 12~24 秒；取帧点在 3~13 秒，
     * 全部落在真实写入的区间内。文件本身按原大小 setLength，空洞不占磁盘。
     */
    private const val MP4_SPARSE_HEAD_BYTES = 24 * 1024 * 1024

    private suspend fun probeRemoteSize(
        context: Context,
        item: VideoItem,
    ): Pair<Int, Int>? {
        // 服务器上下文从全局容器取：详情页只需要一个条目，没必要把 ServerRepo
        // 沿着六七层 UI 调用链传下来（那些页面本来也都在用它）。
        val srv = runCatching { Graph.servers.byId(item.serverId) }.getOrNull() ?: return null
        val ext = Formats.extensionOf(item.fileName).lowercase()
        val ebml = ext == "mkv" || ext == "webm"
        val mp4 = ext == "mp4" || ext == "mov" || ext == "m4v"
        if (!ebml && !mp4) return null
        val head = withContext(Dispatchers.IO) {
            SmbClient.readRange(srv, item.uri, 0L, 256 * 1024)
        } ?: return null
        val size = when {
            ebml -> readMkvPixelSize(head)
            else -> readMp4PixelSize(head)
        } ?: return null
        rememberSize(context, item, size.first, size.second)
        return size
    }

    /**
     * 从 MP4 / MOV 的字节里读 `tkhd` 里的显示宽高。
     *
     * tkhd 的 width/height 是「最后 8 个字节」，按 16.16 定点数存
     * （前 2 字节整数部分、后 2 字节小数部分）。box 长度要跳过 version 差异：
     *   v0：version/flags(4) creation(4) mod(4) trackId(4) reserved(4) duration(4)
     *   v1：version/flags(4) creation(8) mod(8) trackId(4) reserved(4) duration(8)
     * 之后是 reserved(8) layer(2) altGroup(2) volume(2) reserved(2) matrix(36)，
     * 再往后 8 字节就是 width/height。
     */
    private fun readMp4PixelSize(bytes: ByteArray): Pair<Int, Int>? {
        var from = 0
        var guard = 0
        while (guard++ < 8) {
            val tkhd = indexOfAscii(bytes, "tkhd", from)
            if (tkhd < 0) return null
            val d = tkhd + 4
            if (d + 4 > bytes.size) return null
            val version = bytes[d].toInt() and 0xFF
            // version/flags 之后到 width 之间的固定长度
            val toSize = if (version == 1) 4 + 8 + 8 + 4 + 4 + 8 + 8 + 2 + 2 + 2 + 2 + 36 else
                4 + 4 + 4 + 4 + 4 + 4 + 8 + 2 + 2 + 2 + 2 + 36
            val at = d + toSize
            if (at + 8 <= bytes.size) {
                val wRaw = readInt32(bytes, at)
                val hRaw = readInt32(bytes, at + 4)
                // 16.16 定点：取高 16 位就是像素数
                val w = wRaw shr 16
                val h = hRaw shr 16
                // tkhd 里非视频轨（音频/字幕）宽高是 0，跳过继续找下一个
                if (w > 0 && h > 0 && w <= 32768 && h <= 32768) return w to h
            }
            from = tkhd + 4
        }
        return null
    }

    private fun readInt32(buf: ByteArray, at: Int): Int {
        if (at + 4 > buf.size) return 0
        return ((buf[at].toInt() and 0xFF) shl 24) or
            ((buf[at + 1].toInt() and 0xFF) shl 16) or
            ((buf[at + 2].toInt() and 0xFF) shl 8) or
            (buf[at + 3].toInt() and 0xFF)
    }

    /**
     * 进入播放页之前，把本地视频的宽高补齐。
     *
     * 为什么要这一步：方向必须在**进页面之前**就定好，否则转场已经按上一条的比例跑完，
     * 进页面才发现是竖屏、再翻一次 —— 用户看到的就是「打开视频转了两次」。
     * MediaStore 一般带宽高，但外置存储/部分 ROM 上会是 0，这时直接读文件头补一次
     * （本地 mp4/mkv 通常几毫秒），结果顺手落盘，下次连这一步都省了。
     *
     * 只处理本地：网络视频要读远端头，为一次方向判定去连服务器不值得，
     * 那一路由「等首帧报尺寸」兜底。
     */
    fun probeLocalSize(context: Context, item: VideoItem): Pair<Int, Int>? {
        // 本地条目**先读文件**，缓存与 MediaStore 的宽高只做兜底。
        //
        // 原来第一句是 `cachedSize(...)`，而 cachedSize 又优先返回条目自带的
        // width/height —— 那来自 MediaStore，部分 ROM 上是**编码尺寸**（未应用旋转），
        // 与实际显示方向正好相反。于是：
        //   · 编码横、实际竖的视频 → 先按横屏进页面，首帧再转竖；
        //   · 编码竖、实际横的视频（如 rot2.mp4）→ 先按竖屏进，首帧再转横。
        // 两个方向相反的「先摆错一次」都是它造成的。读一次文件头只要几十毫秒，
        // 而且只在跳转前发生一次，换来的是转场方向一次就对。
        if (item.source != MediaSource.LOCAL) return cachedSize(context, item)
        val path = item.localPath ?: return cachedSize(context, item)
        val retriever = android.media.MediaMetadataRetriever()
        val fromFile = try {
            retriever.setDataSource(path)
            val w = retriever
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val h = retriever
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) {
                null
            } else {
                if (rotation == 90 || rotation == 270) h to w else w to h
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        // 读不出来（容器损坏、权限被拒）才退回缓存
        return (fromFile ?: cachedSize(context, item))?.also { size ->
            rememberSize(context, item, size.first, size.second)
        }
    }

    /**
     * 重新进入目录时给这些视频一次重试机会。
     *
     * 旧逻辑对「连续两次取不出画面」落盘 `.nothumb3` 并压进 [unsupported]，有效期一周。
     * 用户第一次进目录时网络抖动/超时被判死，之后再进同一个文件夹也不会重试 ——
     * 表现就是「第一次没生成，以后永远没有缩略图」。进目录时把这一批的判定清掉，
     * 每进一次最多重跑一次，失败也不会滚雪球（并发与超时仍受原策略约束）。
     *
     * **本地条目也要救**（2026-12-09 补齐）。此前这里只有 `SMB` 才清理，本地被
     * `continue` 跳过 —— 而本地恰恰是最容易「第一次没图」的一类：
     *
     *  - 刚录完 / 刚从电脑拷进来的文件，媒体库还没来得及给它出图，首轮必然失败；
     *  - 失败两次就落 `.nothumb3`，有效期一周，期间进多少次目录都只剩图标。
     *
     * 但本地不能像网络一样无条件清：本地文件不会「网络抖动」，失败多意味着文件本身
     * 有问题（解码器不支持、权限不足）。每次进目录都全量重抽一批坏文件，会把 IO 占满。
     * 所以只救「**刚失败不久**」的那批 —— 也就是「媒体库还没准备好」这个真实场景；
     * 已经判死超过 [LOCAL_RESCUE_WINDOW_MS] 的仍然保留，避免无意义的重扫。
     */
    fun allowRetry(context: Context, items: Collection<VideoItem>) {
        var cleared = false
        // 目录里上百个视频时，这个是进目录那一下的主要开销之一（2026-12-06 优化）：
        //   · 原来每条要算**两次** MD5 —— keyOf(item) 一次，noThumbMark() 内部又调一次；
        //   · 原来每条都执行一次 File.delete()，哪怕标记文件根本不存在（每次都是
        //     一次 stat + 一次系统调用，上百条就是上百次 syscall）。
        // 现在：每条只算一次 key，并**先判存在再删**；只有真的删掉了才算 cleared。
        items.forEach { item ->
            val key = keyOf(item)
            if (item.source == MediaSource.LOCAL) {
                // 只救「近期失败」的：标记越新，越可能是媒体库尚未出图或一次偶发解码失败。
                val mark = File(cacheDir(context), "$key.nothumb3")
                if (!mark.exists()) return@forEach
                val age = System.currentTimeMillis() - mark.lastModified()
                if (age > LOCAL_RESCUE_WINDOW_MS) return@forEach
                if (runCatching { mark.delete() }.getOrDefault(false)) {
                    unsupported.remove(item.id)
                    failCounts.remove(key)
                    retryCounts.remove(key)
                    cleared = true
                }
                return@forEach
            }
            var had = false
            if (unsupported.remove(item.id)) had = true
            if (failCounts.remove(key) != null) had = true
            if (retryCounts.remove(key) != null) had = true
            if (deepFallbackUsed.remove(item.id)) had = true
            if (durationFailed.remove(item.id)) had = true
            if (cuesAbsCache.remove(item.uri) != null) had = true
            // 复用已经算好的 key，避免二次 MD5；存在才删，避免无谓 syscall
            val mark = File(cacheDir(context), "$key.nothumb3")
            if (mark.exists()) {
                if (runCatching { mark.delete() }.getOrDefault(false)) had = true
            }
            if (had) cleared = true
        }
        // 卡片一旦因为「已判死」停在图标上，就不会再自己请求；这里主动发一次版本号，
        // 让还空着的卡片重新取图（只在本目录确实有失败标记时触发，避免每次进目录都重排整屏）。
        if (cleared) _thumbVersion.value = _thumbVersion.value + 1
    }

    fun displayDuration(item: VideoItem): Long =
        if (item.durationMs > 0L) item.durationMs else knownDuration(item.id)

    /**
     * 只从缓存里取时长（内存 → 磁盘），不抽帧、不联网。
     *
     * 本地视频的时长由 MediaStore 扫描时带出；网络视频第一次播放时可能还没有，
     * 但只要列表里生成过缩略图（或之前播放/抽帧过），磁盘上就有 `.dur` 记录。
     * 播放页在起播前调一次，长度立刻可见，不必等播放内核解析完容器再跳出来。
     */
    fun cachedDuration(context: Context, item: VideoItem): Long {
        if (item.durationMs > 0L) return item.durationMs
        hydrateDuration(context, item)
        return knownDuration(item.id)
    }

    private fun playedFile(context: Context): File = File(cacheDir(context), PLAYED_FILE)

    private fun ensurePlayedLoaded(context: Context) {
        if (playedLoaded) return
        playedLoaded = true
        runCatching {
            val lines = playedFile(context).readLines().map { it.trim() }.filter { it.isNotEmpty() }
            lines.forEach { played.add(it) }
            // 旧版本可能留下重复行（或同一个视频被网络重放登记过多次）。
            // 加载时顺手压一遍：文件大小只跟「播放过的视频数」走，不随播放次数增长。
            if (lines.size != played.size) {
                runCatching { playedFile(context).writeText(played.joinToString("\n", postfix = "\n")) }
            }
        }
    }

    /** 视频播放成功后由播放内核登记，之后才会为它生成网络缩略图 */
    fun markPlayed(context: Context, item: VideoItem, server: SmbServer? = null) {
        if (item.source != MediaSource.SMB) return
        ensurePlayedLoaded(context)
        val key = keyOf(item)
        if (!played.add(key)) return
        workScope.launch {
            runCatching {
                val f = playedFile(context)
                f.parentFile?.mkdirs()
                f.appendText(key + "\n")
            }
            // 通知列表重取：播放成功登记后，返回目录就能看到该视频的缩略图。
            // 注意：不在这里主动抽帧——播放中 SMB 大文件正被 HTTP Range 读取，
            // 并发抽帧会抢同一条 SMB 通道，导致播放器首帧失败（connection failed）。
            // 返回列表后由 VideoThumb 按需加载，已验证能正常生成。
            //
            // 用 epoch 而不是另开一个 playedVersion：卡片每订阅一个全局版本号都要挂
            // 一套生命周期监听，一屏二十张卡就是二十套；两者语义本来就是「让卡片重取」，
            // 合并成一个既有版本号即可。
            _epoch.value += 1
        }
    }

    /**
     * 把播放时截下来的画面存成缩略图 —— **只作为最后兜底**。
     *
     * 网络视频靠「下载片头再解码」出图，代价取决于 NAS 带宽：实测这台服务器只有
     * 约 1MB/s，而字幕组/WEB-DL 的 MKV 把字体附件堆在文件头，片头 6MB 里连一个
     * 视频块都没有 —— 一张缩略图要挖十几 MB、十几秒，几十张卡片根本抽不完。
     * 播放时这一帧本来就已经解码上屏了，直接拷过来是零流量、零等待。
     *
     * 但这条路径**只在列表抽帧已经确认取不到画面时才接管**：
     *  - 已有封面：丢弃（封面是列表里的身份标识，不该随观看进度漂移，
     *    真正要换图走「重置缩略图」）；
     *  - 封面还在生成 / 还没轮到：丢弃。截帧发生在「首帧上屏 2.5 秒后」，取的
     *    是当前播放位置 —— 续播一集 40 分钟的剧会截到第 40 分钟那一帧，而其它
     *    未播放的集是片头附近的正片镜头，同一部剧里就「播过的那几集封面不一样」。
     *    这种「还没生成就播放」是常态，交给抽帧在播放结束后补，画面来源才统一。
     *
     * @return [CaptureResult]：去向 + 亮度（亮度过低时调用方要重截一次）
     */
    fun saveCaptured(context: Context, item: VideoItem, bitmap: Bitmap): CaptureResult {
        val key = keyOf(item)
        val maxWidth = if (item.source == MediaSource.SMB) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL
        // 已有封面：直接丢弃这一帧。
        if (memory.get(key) != null || cachedFile(context, key).let { it.exists() && it.length() > 0L }) {
            runCatching { if (bitmap !== memory.get(key)) bitmap.recycle() }
            Log.d(TAG, "已有封面，播放截帧不改写 ${item.title}")
            return CaptureResult(CaptureOutcome.EXISTS)
        }
        // 还没生成：不拿播放位置这一帧抢在抽帧前面落盘
        if (!confirmedMissing(context, item)) {
            runCatching { bitmap.recycle() }
            // 打 info 且不带片名：这一行是「这一集的封面为什么和其它集不一样」的判据，
            // 出问题时用户导出的日志里要能看到，但不能带出文件路径
            Log.i(TAG, "播放截帧：跳过（封面待生成）")
            return CaptureResult(CaptureOutcome.PENDING)
        }
        var luma = 0
        runCatching {
            // 先裁掉画面四周的黑边再缩放。
            //
            // 截帧截的是画面层本身，而画面层的尺寸由比例框决定：遇到竖屏片源、
            // 或者比例框量错（画面只占中间一小块）时，位图里大半是黑边 ——
            // 直接 16:9 中心裁切，裁出来的是一张「中间一小块图 + 四周全黑」的东西，
            // 放进卡片里就是用户说的「缩略图只占了空位中一小半」。
            val trimmed = trimLetterbox(bitmap)
            val scaled = if (trimmed.width > maxWidth) {
                val ratio = maxWidth.toFloat() / trimmed.width
                Bitmap.createScaledBitmap(
                    trimmed,
                    maxWidth,
                    (trimmed.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                trimmed
            }
            val cropped = cropCover16x9(scaled)
            // 缩放中间产物在裁切链里没人持有，显式回收（原图所有权已经转给 trimmed）
            if (trimmed !== scaled && trimmed !== cropped) runCatching { trimmed.recycle() }
            luma = averageLuma(cropped)
            memory.put(key, cropped)
            primeArtwork(context, item, cropped)
            runCatching {
                val file = File(cacheDir(context), "$key.$CACHE_VERSION.jpg")
                file.parentFile?.mkdirs()
                FileOutputStream(file).use { out ->
                    cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY_REMOTE, out)
                }
            }
            unsupported.remove(item.id)
            runCatching { noThumbMark(context, item).delete() }
            bumpItem(item)
            Log.i(TAG, "播放截帧：已存为封面 亮度=$luma")
        }.onFailure { Log.d(TAG, "播放截帧保存失败 ${it.javaClass.simpleName}") }
        if (bitmap !== memory.get(key)) runCatching { bitmap.recycle() }
        return CaptureResult(CaptureOutcome.SAVED, luma)
    }

    /**
     * 是否已确认「列表抽帧取不到封面」。
     *
     * 只有连续失败两次、落了判死标记（[unsupported] / `.nothumb3`）才算确认。
     * 抽帧在跑、排队没轮到、播放期间被暂停，都属于「还没生成」—— 此时截帧若
     * 抢先落盘，取的是续播位置那一帧，与其它集不是同一类画面。
     */
    private fun confirmedMissing(context: Context, item: VideoItem): Boolean =
        unsupported.contains(item.id) || thumbMarkedDead(context, item)

    /**
     * 离开播放页时补一次封面，走列表同一套抽帧策略。
     *
     * 网络视频播放期间抽帧会给播放器让路（[pauseRemoteThumbs]），用户「进目录就点
     * 播放」时这一集的封面往往还在排队。以前靠播放截帧兜底，于是播过的集封面画面
     * 与其它集不一致；现在截帧只在确认取不到时接管，正常情况下由这里在播放结束后
     * 生成 —— 与其它集同一来源、同一个取帧时间点。
     *
     * 已有封面 / 正在生成 / 已判定取不到时直接返回，不重复读服务器。
     */
    fun ensureCoverAfterPlayback(context: Context, item: VideoItem, server: SmbServer?) {
        if (item.source != MediaSource.SMB) return
        val key = keyOf(item)
        if (memory.get(key) != null) return
        if (cachedFile(context, key).let { it.exists() && it.length() > 0L }) return
        if (inflight.containsKey(key)) return
        if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) return
        workScope.launch {
            runCatching { load(context.applicationContext, item, server) }
        }
    }

    /** 播放截帧的去向，见 [saveCaptured] */
    enum class CaptureOutcome {
        /** 已存为封面 */
        SAVED,

        /** 已有封面，这一帧丢弃 */
        EXISTS,

        /** 封面还没生成，这一帧丢弃，等抽帧来 */
        PENDING,
    }

    class CaptureResult(val outcome: CaptureOutcome, val luma: Int = 0)

    /**
     * 只补时长，不管缩略图。
     *
     * 时长和缩略图是两件独立的事：宫格取不出帧（moov 位置刁钻）时，
     * 列表仍然应该能显示时长、按住时长排序，所以这里单独开一条轻量通道，
     * 只读容器元数据区，不取画面。
     */
    fun ensureDuration(context: Context, item: VideoItem, server: SmbServer? = null) {
        if (item.source == MediaSource.STREAM) return
        if (displayDuration(item) > 0L) return
        if (durationFailed.contains(item.id)) return
        if (!durationInflight.add(item.id)) return
        val app = context.applicationContext
        workScope.launch {
            try {
                if (!hydrateDuration(app, item)) backfillDuration(app, item, server)
            } finally {
                durationInflight.remove(item.id)
            }
        }
    }

    /**
     * 只读缓存：内存 → 磁盘，不抽帧、不联网。
     *
     * 媒体通知栏的封面要得急，而且绝不能为了封面去读一遍网络视频（会和正在播放的
     * 数据流抢带宽）。列表滚过一遍后缓存里基本都有图，取不到就让通知栏退回应用图标。
     */
    fun cached(context: Context, item: VideoItem): Bitmap? {
        if (item.source == MediaSource.STREAM) return null
        val key = keyOf(item)
        memory.get(key)?.let { return it }
        ensureCacheVersion(context)
        val file = File(cacheDir(context), "$key.$CACHE_VERSION.jpg")
        if (!file.exists() || file.length() == 0L) return null
        val width = if (item.source == MediaSource.SMB) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL
        return runCatching { decodeSampled(file, width) }.getOrNull()?.also { memory.put(key, it) }
    }

    /**
     * 空闲预热：把「下一屏」的封面提前抓好，滚动下去时直接命中缓存。
     *
     * 为什么不在进入目录时就全量抽：一屏十几张已经把 2 路并发占满，
     * 第一屏自己都还没出图，再往里塞只会让首屏更慢。
     *
     * 所以这里做三件事：
     *  1. 先等 1.5 秒，让首屏可见卡片把自己的请求发出去；
     *  2. 逐张处理，且**只在有闲余许可时**动手（[Semaphore.tryAcquire]）——
     *     拿不到许可说明可见卡片正在跑或排队，这一轮直接让路，绝不插队；
     *  3. 单个文件夹的变化会重新触发一次，新任务先取消旧任务，不会叠加两条预热链。
     *
     * 预热的图不推 [thumbVersion]：目标条目还在屏幕外，没有卡片在等它；
     * 等用户滚过去，[load] 直接命中内存/磁盘缓存，不产生任何唤醒风暴。
     */
    fun prefetch(context: Context, items: List<VideoItem>, server: SmbServer?) {
        if (items.isEmpty()) return
        val app = context.applicationContext
        prefetchJob?.cancel()
        // **进目录即重置这批条目的重试额度**（2026-12-10）。
        //
        // `retryCounts` 原来只在「抽帧成功」或「用户手动清缓存」时清零，
        // 于是上一轮浏览里耗掉的额度会一直留着：某个片子在上次因为 NAS 慢而
        // 六次超时，这次进目录额度已经是满的，`scheduleQuietRetry` 立刻判定
        // 「已达上限」不再叫醒 —— 用户感受就是「这个片子以前有过图，
        // 现在再看就永远空着」。而目录本身已经换了内容、网络条件也可能变了。
        //
        // 语义上「重新进目录」就是「重新开始一轮」，额度应当归零。
        // 只清这一批实际可见的条目，不动别的目录的记录。
        for (item in items) {
            val k = keyOf(item)
            retryCounts.remove(k)
            // **冷却不在这里解除**：`thumbCooldownUntil` 是「本轮全路径都失败」的
            // 保护（10 分钟），它防的是「反复重试把 NAS 打爆」。用户重进目录不等于
            // 故障已恢复，贸然解除会让刚失败的片子立刻再压一轮。
            // 冷却自己的到期唤醒逻辑仍在（见 `load` 开头），到点会自然重试。
        }
        prefetchJob = workScope.launch {
            // **时长先干**：进目录的第一件事，不是等缩略图。
            //
            // 时长的快路径只是「读容器头 256KB，解析 Info>Duration」——真机实测
            // 这个 40GB 的 MKV 只要 9ms（Duration 就在前 64KB 里）。它跟抽帧
            // （读 12 秒数据、解码、几秒起步）完全不是一个量级，却因为原来只挂在
            // 卡片 load 里、和抽帧共用同一条链路，用户看到的就是「时长要等很久」。
            //
            // 这里在延迟 1.5s 预热缩略图**之前**就把时长成批按下去（并发 4，
            // 一屏 20 条约 5 批 × 9ms ≈ 50ms），卡片副标题立刻有值，
            // 按时长排序也不必等抽帧。
            for (item in items) {
                if (item.source != MediaSource.SMB) continue
                if (displayDuration(item) > 0L) continue
                ensureDuration(app, item, server)
            }
            delay(1_500L)
            for (item in items) {
                if (remotePaused) return@launch
                if (item.source != MediaSource.SMB) continue
                val key = keyOf(item)
                if (memory.get(key) != null) continue
                val file = File(cacheDir(app), "$key.$CACHE_VERSION.jpg")
                if (file.exists() && file.length() > 0L) continue
                if (inflight.containsKey(key)) continue
                if (unsupported.contains(item.id) || thumbMarkedDead(app, item)) continue
                // 许可被可见卡片占着：这一张先跳过，不排队、不等待
                if (!remoteSemaphore.tryAcquire()) continue
                try {
                    // 与 `extractOutcome` 同样的「超时 + 中断」处理（2026-12-10）。
                    //
                    // 这里的 `withTimeoutOrNull` 原来只让协程不再等，`extract` 里
                    // 阻塞的 SMB 读照旧跑在 IO 线程上；许可虽然 finally 还回去了，
                    // 但那条读还占着句柄锁，后续请求全在 `tryLock` 上排队 ——
                    // 预热链于是变成「越跑越慢、最后完全不新增」。加看守线程才真正打断。
                    val frame = withExtractTimeout(
                        timeoutMs = 15_000L,
                        label = item.fileName,
                        registerKey = item.uri,
                    ) { extract(app, item, server) }
                    if (frame != null) {
                        memory.put(key, frame)
                        primeArtwork(app, item, frame)
                        runCatching {
                            file.parentFile?.mkdirs()
                            FileOutputStream(file).use { out ->
                                frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY_REMOTE, out)
                            }
                        }
                    }
                } finally {
                    remoteSemaphore.release()
                }
                // 每张之间留一点空档：连续打满会把 SMB 往返延迟堆起来，
                // 用户此时往下滚，可见卡片反而要排在预热后面。
                delay(80L)
            }
        }
    }

    /**
     * 只查内存缓存，同步返回，用于卡片的**首帧**。
     *
     * 卡片原来一律从 null 起步、等协程跑完再 setValue：哪怕图早就在内存里，
     * 屏幕上的第一帧画的也是占位图标，下一帧才"闪"成缩略图 —— 每次进文件夹、
     * 每次从播放页返回，整屏都会先闪一下图标，看起来就像"每次都在重新加载"。
     *
     * 这里在主线程做一次 LruCache 查找（纯内存 Map，微秒级），命中就把它当作
     * 首帧的初值，卡片一出现就是图；未命中再交给 [load] 走磁盘/生成。
     */
    fun memoryCached(item: VideoItem): Bitmap? {
        if (item.source == MediaSource.STREAM) return null
        return memory.get(keyOf(item))
    }

    suspend fun load(context: Context, item: VideoItem, server: SmbServer? = null): Bitmap? {
        // 整个 load（含 keyOf 的 MD5、冷却检查、内存查表、磁盘解码）都放到 IO。
        // 调用方 VideoThumb 的 LaunchedEffect 跑在主线程，一屏几十张卡同时组合时，
        // 这些同步碎片不该留在主线程。注：单独下沉这一处未实测到进目录慢帧下降，
        // 卡顿另有主因，此处只是去掉一处已知的主线程负担。
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            if (item.source == MediaSource.STREAM) return@withContext null
            val key = keyOf(item)
            val remote = item.source == MediaSource.SMB
            val maxWidth = if (remote) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL
            memory.get(key)?.let { return@withContext it }
            thumbCooldownUntil[item.id]?.let { until ->
                if (System.currentTimeMillis() < until) {
                    // **不能静默返回**（2026-12-09 修复）。
                    //
                    // 冷却由「网络抽帧全路径失败」设置（10 分钟），命中时原来直接 return null，
                    // 既不叫醒卡片也不排重试。而卡片拿到 null 后是在
                    // `while (bitmap == null) { 等版本号变化 }` 里等 —— 冷却期内没有任何
                    // 抽帧在跑，版本号不会动，卡片就静默挂到冷却结束，用户看到的就是
                    // 「这个视频第一次没生成，以后一直没有图」。
                    //
                    // 现在排一次「到冷却结束」的定向唤醒：到点让这张卡重新 load，
                    // 冷却已过期、正常进入抽帧。只叫醒这一张，不影响整屏。
                    workScope.launch {
                        kotlinx.coroutines.delay((until - System.currentTimeMillis()).coerceIn(0L, 10L * 60 * 1000))
                        bumpItem(item)
                    }
                    return@withContext null
                } else {
                    thumbCooldownUntil.remove(item.id)
                }
            }
            loadSlow(appContext, item, server, key, remote, maxWidth)
        }
    }

    /**
     * 重置某个视频的缩略图：丢掉当前这张，换下一档取帧策略重新生成。
     *
     * 抽帧是猜的，自动挑选只保证「不是黑场/白闪/纯色」，未必是用户想看到的那一帧。
     * 这里每调用一次就换一档（自动 → 自动+30s → +60s → +90s → +120s → +150s → 回到自动），
     * 相邻两档一定错开十几秒，等于换了一个关键帧；走完一轮回到自动，可以一直点下去。
     *
     * 同时清掉「取不出画面」的判定与失败计数：用户明确要求重来，就不该被之前的
     * 结论挡住。
     *
     * @return 后台生成任务。调用方**不要**在点击后等它：网络抽帧常要四五秒，
     *   等的这段时间界面没有任何反馈，用户会以为没点上。正确用法是先提示「正在重新生成」，
     *   再在任务完成时按 true / false 给出最终结果。
     */
    suspend fun resetThumbnail(
        context: Context,
        item: VideoItem,
        server: SmbServer? = null,
    ): Deferred<Boolean> = withContext(Dispatchers.IO) {
        if (item.source == MediaSource.STREAM) {
            return@withContext CompletableDeferred(false)
        }
        val key = keyOf(item)
        variants[key] = ((variants[key] ?: 0) + 1) % VARIANT_COUNT

        memory.remove(key)
        artwork.remove(key)
        inflight.remove(key)
        unsupported.remove(item.id)
        deepFallbackUsed.remove(item.id)
        // 取帧失败的 10 分钟冷却也要清：不清的话重置后 load() 入口直接命中冷却
        // 返回 null，用户点「重置缩略图」看着毫无反应（上一轮的真凶）。
        thumbCooldownUntil.remove(item.id)
        failCounts.remove(key)
        retryCounts.remove(key)
        runCatching { File(cacheDir(context), "$key.$CACHE_VERSION.jpg").delete() }
        runCatching { noThumbMark(context, item).delete() }
        // 先用 epoch 叫醒卡片丢弃旧图，再生成：生成完成后还会定向通知这一张
        _epoch.value += 1

        // 生成放到后台，点击立即返回。load() 内置 4s 卡片预算（为列表流畅），
        // 大文件 SMB 抽帧常要十几秒 —— 只看它的返回值会误报「取不到画面」，
        // 而后台任务其实还在跑；这里等真正的 inflight 任务结束再给结论。
        val appContext = context.applicationContext
        workScope.async {
            load(appContext, item, server)
            val task = inflight[key]
            // 等待上限从 30s 收到 6s（2026-12-06）。
            //
            // 30 秒是「大文件 SMB 抽帧可能很慢」的保守值，但它让整个交互变成
            // 「点一下 → 静默半分钟」。用户无法判断是在正常工作还是卡死了，
            // 于是反复点击（每次都换一档 variant，画面来回跳）。
            // 实测 4K / 40GB 文件的片段路径是 2~4 秒，6 秒足够覆盖绝大多数情况；
            // 真超过 6 秒就让调用方先给结论，后台继续跑完再定向通知这张卡片刷新。
            val frame = if (task != null) {
                runCatching { withTimeoutOrNull(6_000L) { task.await() } }.getOrNull()
                    ?: memory.get(key)
            } else {
                memory.get(key)
            }
            if (frame != null && task != null && task.isCompleted) inflight.remove(key, task)
            if (frame != null) bumpItem(item)
            frame != null
        }
    }

    /** 当前这一轮用第几档取帧策略（0 = 自动），只用于界面提示 */
    fun variantOf(item: VideoItem): Int = variants[keyOf(item)] ?: 0

    private suspend fun loadSlow(
        context: Context,
        item: VideoItem,
        server: SmbServer?,
        key: String,
        remote: Boolean,
        maxWidth: Int,
    ): Bitmap? {
        val appContext = context.applicationContext

        // 先把上次落盘的时长读回来：卡片副标题、按时长排序都靠它，
        // 等抽帧才显示时长的话，网络视频往往要几十秒后才出现，看着就像「没有时长」
        hydrateDuration(context, item)

        // 网络视频的时长只读 256KB 容器头，和封面互不依赖：先按下去，
        // 不要排在「侧车封面探测 → 抽帧」后面，否则一屏时长要一张张等抽帧跑完才冒出来。
        // 这里与后面那句 ensureDuration 重复调用无副作用（durationInflight 去重）。
        if (remote) ensureDuration(context, item, server)

        ensureCacheVersion(context)
        val file = File(cacheDir(context), "$key.$CACHE_VERSION.jpg")
        if (file.exists()) {
            decodeSemaphore.withPermit { decodeSampled(file, maxWidth) }?.let { cached ->
                // 升级前可能把「黑底广告卡 / 白屏首帧」当成封面存了下来，这种缓存必须
                // 丢掉重生成，否则卡片永远是黑的、用户以为没取到图。
                //
                // **网络也纳入**（2026-12-09 用户要求「尽量减少手动重置」）：
                // 原来只对本地做，理由是"网络重抽要读 NAS、代价太大"。但代价其实只落在
                // **真的被判为无效的那几张**上 —— 正常封面命中判定直接返回，不会重抽；
                // 而片头广告卡这类黑图在 NAS 片源里非常常见，不自动清掉就得让用户
                // 一张张手动「重置缩略图」。
                // 黑图判定本身也没有额外开销：位图已经解码在手上，只是多扫 16×9 个像素。
                if (isNearlyBlank(cached)) {
                    Log.d(TAG, "缓存封面是空白帧，丢弃重生成 ${item.title}")
                    memory.remove(key)
                    runCatching { cached.recycle() }
                    runCatching { file.delete() }
                } else {
                    memory.put(key, cached)
                    // 磁盘命中不再 primeArtwork：图已在磁盘缓存里，再压缩一份 JPEG
                    // 只服务通知栏，而 cachedArtwork() 会按需从 memory 现场压一次，有兜底。
                    // 注：单独去掉这一处未实测到进目录慢帧下降，卡顿另有主因。
                    touchIfStale(file)
                    // 旧缓存可能只有图没有时长：立即返回画面，后台补时长，列表随后自动重排
                    if (!hydrateDuration(context, item) && item.durationMs <= 0L) {
                        workScope.launch { backfillDuration(appContext, item, server) }
                    }
                    return cached
                }
            }
        }

        // ------------------------------------------------------------------
        // 以下是「必须现生成」的冷路径：取系统缩略图、向 NAS 抽帧、压缩落盘。
        //
        // 转场期间（[generationPaused]）先不做这些，让滑入动画只用组合与位图绘制，
        // 避免十几张卡同时分配/压缩把帧率压下去；转场结束后 resumeLocalThumbs()
        // 会自增版本号，没有图的卡片自行重试。
        // 缓存命中已在上面直接返回，所以「第二次以后进同一个文件夹」不受这里影响。
        //
        // **网络条目同样挡在这里**（2026-12-09）：网络抽帧单张要读 4MB 再做 4K 解码，
        // 比本地系统图重一个量级。原来只挡本地，进网络大目录时二十多张卡一边转场
        // 一边生图，实测卡顿率 31~38%、90 分位 850ms。理由详见 [generationPaused]。
        // ------------------------------------------------------------------
        if (generationPaused) {
            Log.d(TAG, "转场中，暂缓生成缩略图 ${item.title} src=${item.source}")
            return null
        }

        // 本地 MediaStore 视频：系统早就生成了缩略图，直接取比自己解容器快得多。
        // 必须放到 IO 线程：取系统缩略图在慢设备上要几百毫秒到几秒，放在主线程会直接卡住列表。
        // 这里不占 localSemaphore：实测系统缩略图单次只要几毫秒，它不是「进文件夹卡一下」的原因，
        // 限流反而会让一屏卡片排队更久、出图更慢。
        if (!remote) {
            // **重置过的本地视频跳过系统缩略图**：MediaStore 那张是固定帧，
            // 不跳过就永远换不了画面。variant 0..5 循环，转回 0 时就回到系统图
            // （用户要的"多次重置又回到系统图"）。
            //
            // **不按文件大小开特例**：黑首帧由下面的 isNearlyBlank 统一识别 ——
            // 不管是 2GB 下载片还是一小段录屏，只要系统给的是近纯色帧就丢弃、
            // 自动落到 localFrameFor 自己抽帧。按体积判断既会漏掉小黑屏片，
            // 也会让有正常片头的大文件白抽一次，得不偿失。
            val variantRaw = variants[key] ?: 0
            // 档位直接作为抽帧偏移：0 = 自动时间点，1..5 每次 +30 秒，6 次一轮回。
            val variantNow = variantRaw
            // 先按条目里的 content:// 取；历史记录 / 播放列表里的旧条目可能还带着
            // 早已失效的 MediaStore 行号，这时按本地路径回查一次媒体库 —— 文件没动，
            // 行号变了而已，这条兜底能让旧记录也恢复封面。
            // **判空必须在 16:9 裁剪之前做**：竖屏录屏（1440×3200）裁完只剩中间那条，
            // 而录屏内容集中在顶部，中间是一大片纯白 —— 裁完再判就会被当成空白帧丢掉，
            // 自抽帧同样被裁成纯白，两条路一起失败，卡片只剩图标（2026-12-09 实测）。
            val rawSys = if (variantRaw > 0) null else (
                mediaStoreThumbnail(context, item, maxWidth)
                    ?: item.localPath
                        ?.takeIf { it.isNotBlank() }
                        ?.let { systemThumbnailByPath(context, it, maxWidth) }
                )
            val sysBlank = rawSys != null && isNearlyBlank(rawSys)
            val sysThumb = if (sysBlank) {
                runCatching { rawSys?.recycle() }
                null
            } else {
                rawSys?.let { cropCover16x9(it) }
            }
            if (sysThumb != null) {
                memory.put(key, sysThumb)
                primeArtwork(context, item, sysThumb)
                // 落盘放到后台：640px JPEG 压缩单张要 8~15ms，压在返回路径上等于
                // 每张卡都晚十几毫秒才出图；先给界面位图，写盘不参与首屏时序。
                persistAsync(file, sysThumb, JPEG_QUALITY_LOCAL)
                return sysThumb
            }
            if (sysBlank) {
                Log.i(TAG, "系统封面是空白帧，改为自行抽帧")
            }

            // 系统图缺失（刚录完 / 刚拷进来的文件还没被媒体库出图，或者所在卷不在库里）
            // 或整张纯色时，**自己抽一帧**。
            //
            // 旧实现到这里就直接给图标，理由是不想为了封面去读本地文件；代价是
            // 「录屏、新文件永远没有缩略图」，而且同一台设备上其它视频都有图，
            // 看起来就像功能坏了。抽帧一次几十毫秒到一两秒，结果落盘后不再重复，
            // 比一直空着划算。并发由 localSemaphore 限住，不会把首屏拖垮。
            var frameError: String? = null
            var frameDiag = ""
            val framed = runCatching {
                localSemaphore.withPermit {
                    localFrameFor(context, item, maxWidth, variantNow) { frameDiag = it }
                }
            }.onFailure { frameError = "${it.javaClass.simpleName}: ${it.message}" }.getOrNull()
            if (framed != null) {
                memory.put(key, framed)
                primeArtwork(context, item, framed)
                persistAsync(file, framed, JPEG_QUALITY_LOCAL)
                return framed
            }
            Log.i(TAG, "本地封面与抽帧都失败，显示图标 ${item.title}")
            // 走到这里说明「系统图 + 自行抽帧」两条都没成。设备各版本差异很大，
            // 光看 logcat 没法排查，写一行到可导出的日志里（见 [[thumbDiag]]）。
            thumbDiag(
                context,
                "无封面 sys=${if (sysBlank) "空白" else "缺失"} " +
                    "src=${item.source} uri=${item.uri} path=${item.localPath ?: "-"} " +
                    "dur=${item.durationMs}ms " +
                    "err=${frameError ?: frameDiag.ifBlank { "抽帧无结果" }}",
            )
            // 媒体库可能还没给这个新文件出图（刚录完 / 刚从电脑拷进来）：
            // 隔一会儿再试，等系统那张图生成好就能自动补上，不用用户退出重进。
            scheduleQuietRetry(context, item)
            return null
        }

        // 网络视频现在也走同一条「按需生成」通道：只有真正滚到可见的卡片才会请求，
        // 每个视频并发上限由 remoteSemaphore 控制，不会一次打满 NAS。

        if (remote && remotePaused) {
            // 正在播网络视频：不去抢同一条 SMB 通道，先让首帧/快进拿到带宽。
            // 返回列表页会 resumeRemoteThumbs()，那时再按需补图。
            Log.d(TAG, "播放中，暂缓网络抽帧 ${item.title}")
            return null
        }

        // 服务器还没从配置里解析出来（冷启动首帧、服务器条目被删）：不发请求。
        // [extract] 拿不到 server 会直接返回 null，但这一轮会被记成一次「取不出画面」，
        // 连续两次就落 .nothumb3 —— 之后一周这个视频只剩图标，而它本身完全没问题。
        if (remote && server == null) {
            Log.d(TAG, "服务器未就绪，暂缓网络抽帧 ${item.title}")
            // 这里拿到 null 后卡片会一直等 thumbVersion 再重试，而冷启动首帧服务器配置
            // 还没从 DataStore 加载完时，可能一张图都没跑完、版本号永远不动 ——
            // 用户看到的就是「冷启动进网络目录，所有缩略图都不生成，退出再进才有」。
            // 所以安排一次延迟叫醒，等配置加载完自然就能取到 server。
            //
            // **但必须限次**：服务器列表已加载完却仍解析不到（服务器被删、共享名改过、
            // 历史里的旧地址），叫醒多少次都不会成功，无上限的定时叫醒会退化成
            // 每 600ms 一次的空转 —— 实测日志里就是这样每秒刷一行「服务器未就绪」。
            val tries = (wakeCounts[key] ?: 0) + 1
            if (tries <= MAX_WAKE_RETRIES) {
                wakeCounts[key] = tries
                workScope.launch {
                    kotlinx.coroutines.delay(600L * tries)
                    // 只叫醒这一个条目，不要把整屏正在等号的卡片一起唤起重取
                    bumpItem(item)
                }
            } else {
                Log.d(TAG, "服务器始终未就绪，停止叫醒 ${item.title} uri=${item.uri}")
            }
            return null
        }

        // 已播放过的网络视频优先用 NAS 上现成的同名封面图。
        // 只对播过的条目做：否则每张卡片都要试 2~4 个文件名，一屏就是上百次 SMB 探测，
        // 既拖慢列表，也把连接占满（这是过去「缩略图基本没有」的主因之一）。
        if (remote && server != null) {
            // 群晖给视频预生成的 @eaDir 缩略图只有几十 KB：先试这一条路，
            // 命中就不用为每张卡去读几 MB 的视频数据。未播放过的条目也试 ——
            // 之前只给播过的试，首屏一整页卡片全靠抽帧，观感上就是"半天不出图"。
            loadRemoteSidecar(
                context.applicationContext, item, server, key, file, maxWidth, quick = true,
            )?.let { return it }
            ensurePlayedLoaded(context)
            if (played.contains(key)) {
                loadRemoteSidecar(context.applicationContext, item, server, key, file, maxWidth)?.let { return it }
            }
        }

        // 失败两次才落盘标记；命中标记就不再重试（本次安装内已确认取不出画面）
        if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) {
            Log.d(TAG, "跳过抽帧（此前已判定取不出画面）${item.title}")
            // 缩略图放弃重试，但时长还得补：否则「按时长排序」对这些大文件永远失效
            ensureDuration(context, item, server)
            return null
        }

        Log.d(TAG, "开始抽帧 ${item.title} src=${item.source}")

        // 时长与缩略图并行，不必等抽帧结束。
        //
        // 旧逻辑只在「抽不到图」的分支里补时长，于是**有图的条目永远没时长** ——
        // 之前卡片上那些 41:33 全是历史缓存，清一次缩略图就永久消失。
        // 现在时长走「读容器头部 Info>Duration」快路径（几十毫秒、256KB），
        // 内部还有 durationInflight 去重与 durationFailed 短路，这里每次进列表调用都很便宜。
        ensureDuration(context, item, server)

        val task = inflight.computeIfAbsent(key) {
            // 关键：任务结束时必须把自身从 inflight 移除。
            // 原来只有 load() 在「await 返回且 task 已完成」时才 remove —— 但 4s/15s
            // 预算先超时的情况下 load 早已返回，任务稍后跑完就永远留在 map 里。
            // 下次同一张卡 load 时 computeIfAbsent 直接复用这个**已完成的旧 Deferred**
            // （结果往往是 null/超时），于是再也不发起新的抽帧 —— 清空缩略图后
            // 列表/历史/播放列表整片不出图，根因就在这里。
            // invokeOnCompletion 无论正常完成、异常还是取消都会执行，且只移除自己这一份。
            val deferred = workScope.async {
                val outcome = extractOutcome(context.applicationContext, item, server)
                val raw = outcome?.frame
                // **黑帧不落盘**（2026-12-09）：片头广告卡/审查水印卡在 NAS 片源里很常见，
                // 抽到它们时 extract 会正常返回一张近全黑的图。以前直接 persistAsync，
                // 于是这张黑图被固化，之后每次进目录都命中它 —— 用户只能一张张手动重置。
                // 现在判为无效就当"这一轮没拿到画面"，不写盘、不缓存，让它在后续进目录时
                // 重新抽（extract 的多候选时间点通常会换到正片）。
                val frame = raw?.takeIf { !isNearlyBlank(it) }
                if (raw != null && frame == null) {
                    Log.i(TAG, "抽到黑帧，丢弃重试 ${item.title}")
                    runCatching { raw.recycle() }
                }
                if (frame != null) {
                    failCounts.remove(key)
                    retryCounts.remove(key)
                    unsupported.remove(item.id)
                    memory.put(key, frame)
                    primeArtwork(context.applicationContext, item, frame)
                    // 压缩落盘不参与本次等待：位图已进内存，界面可以立刻拿到；
                    // 写盘只影响下次启动能否直接命中
                    persistAsync(file, frame, if (remote) JPEG_QUALITY_REMOTE else JPEG_QUALITY_LOCAL)
                    runCatching { noThumbMark(context.applicationContext, item).delete() }
                    // 只通知这一张卡片来重取；用全局版本会把整屏没图的卡片一起唤醒，
                    // 每张又各自重建抽帧任务，越生成越慢（见 [itemVersions] 注释）
                    bumpItem(item)
                } else if (outcome != null) {
                    // 真的跑完却没画面：连续两次才判「取不出画面」
                    recordFailure(context.applicationContext, item)
                    // 关键：失败后也要叫醒等待中的卡片。卡片的预算超时后会进入
                    // 「等版本号」的状态，而全局版本原来只在成功时自增 —— 一批视频
                    // 全超时（大文件 10bit x265 在弱 Wi-Fi 下 smbj 超时）时没有任何
                    // 事件唤醒它们，整屏就永久停在占位图标。
                    //
                    // **重试要换档**（2026-12-09）：同一档位重试必然抽到同一张图。
                    // 片头广告卡/黑场被落盘判据拦下后，如果原地重试，下一轮还是同一张，
                    // 永远出不来 —— 这正是「第一次没生成，以后再也没有」的另一条链路。
                    // 每次重试往后换一档时间点（30s × 档位），几轮下来就能跨过片头。
                    advanceVariant(key)
                    scheduleQuietRetry(context.applicationContext, item)
                } else {
                    // 超时：这一轮不算数，下次滚到再试
                    Log.d(TAG, "抽帧超时，暂不记录失败 ${item.title}")
                }
                frame
            }
            // 只移除「自己这一份」：清空缓存后可能已经换成新任务，不能误删别人的。
            deferred.invokeOnCompletion { inflight.remove(key, deferred) }
            deferred
        }
        // 再加一层等待上限：个别容器（或 ROM 的 native 播放器实现）会让抽帧长时间不返回，
        // 连 withTimeout 都打断不了。这里到点就先按「没有缩略图」处理，绝不让列表被它拖住。
        // 网络视频每张只读 2.5MB 左右，单张约 1s；但一屏几十张排队，不能让任何一张
        // 把界面按住。这里只等 4s，超时先显示占位图标，后台任务继续跑完并落盘，
        // 完成后 thumbVersion 自增、卡片自动补图。
        // 卡片这一次愿意等多久。
        //
        // 网络条目的定值原来是 4 秒，而真机实测单张要 2.5~3.2 秒（一集 1.1GB 的 MKV，
        // 读 4MB 片段再解码），并发只有 4 条。一屏 16 张时排在后面的卡片光排队就要
        // 十几秒 —— 4 秒预算必然超时，只能退回占位图标，再靠 thumbVersion 事件
        // 逐个叫醒重试。用户看到的正是「一进目录只有头几张有图，其余空白一大片，
        // 过一会儿才陆陆续续补上」，很容易当成「永远没有缩略图」。
        //
        // 这里的等待不会卡界面：卡片本来就走独立协程，等的是图不是帧；真正的
        // 首屏流畅由「滚动到才请求」和并发上限保证。所以按「可能排多少张」给预算：
        // 每张约 3 秒、并发 4 条，(排队数/4)*3s，下限 4 秒、上限 30 秒。
        val budget = if (remote) {
            val pending = inflight.size.coerceAtLeast(1)
            val waves = (pending + REMOTE_THUMB_CONCURRENCY - 1) / REMOTE_THUMB_CONCURRENCY
            (waves * 3_000L).coerceIn(4_000L, 30_000L)
        } else 15_000L
        val result = runCatching { withTimeoutOrNull(budget) { task.await() } }.getOrNull()
        val finished = task.isCompleted
        if (finished) inflight.remove(key, task)
        if (result == null) {
            // 「取不出画面」只由后台任务里的 recordFailure 判定（连续两次才落盘）。
            // 这里绝不能补一刀：排队超时的卡片本来只是没轮到，之前那样会把整屏永久判死。
            if (finished) {
                ensureDuration(context, item, server)
                // 跑完了却没图（多数是 SMB 读超时）：隔一会儿自动再试一次。
                // 没有这一步，卡片会一直空到用户手动退出目录再进来。
                scheduleQuietRetry(context, item)
            }
        }
        return result
    }

    /**
     * 抽帧超时的**中断看守**。
     *
     * 为什么需要它：`withTimeoutOrNull` 只让协程「不再等」，打不断里面阻塞的 SMB 读。
     * 而超时是在**同一个线程**上恢复的，没法在那个线程上「自己打断自己」。
     * 所以用一个独立调度线程，到点直接 `Thread.interrupt()` 真正把阻塞读拽出来。
     *
     * 单线程足够：每个任务只做一次 `interrupt()`，没有 IO、没有等待。
     * 绝不能放进 `Dispatchers.IO` —— 那里的线程正被卡住的读占着。
     */
    private object InterruptGuard {
        val SCHED: java.util.concurrent.ScheduledThreadPoolExecutor by lazy {
            java.util.concurrent.ScheduledThreadPoolExecutor(1, { r ->
                Thread(r, "thumb-interruptor").apply { isDaemon = true }
            }).apply { removeOnCancelPolicy = true }
        }
    }

    private class Outcome(val frame: Bitmap?)

    /**
     * 带结果包装的抽帧入口，供 [load] 的后台任务调用。
     * @return null 表示本轮被超时打断（不计入失败次数）；否则为抽帧结果
     */
    private suspend fun extractOutcome(
        context: Context,
        item: VideoItem,
        server: SmbServer?,
    ): Outcome? {
        val remote = item.source == MediaSource.SMB
        // 关键：先排队拿到并发许可，再开始计时。
        //
        // 之前许可是在 extract 内部拿的，12 秒超时从「进函数」就开始算，
        // 一屏十二张串行时，排在后面的任务光排队就超过 12 秒，还没开始读就被掐断 ——
        // 表现就是「越往后越没有缩略图」，而且一次能空掉六七张。
        val permit = if (remote) remoteSemaphore else localSemaphore
        return permit.withPermit {
            // **必须 runInterruptible，不能只 withTimeoutOrNull**（2026-12-10 关键修复）。
            //
            // `withTimeoutOrNull` 只是「不再等这个协程」，它**打不断**里面阻塞的
            // SMB 读：协程被取消后 `withPermit` 的 finally 立刻把许可还回去，
            // 可线程还卡在 `reader.read()` 上（smbj 的 soTimeout 是 60 秒）。
            //
            // 于是许可数字看着完全正常（`remoteSemaphore=2`），实际却有 N 个线程
            // 都在读、都堵在同一把 `synchronized(handle.lock)` 上 —— 抽帧队列越跑
            // 越堵，表现就是「生几个图之后不再新增」，最后把连接池拖死、连目录都
            // 打不开（用户必须退出重进才恢复）。
            //
            // `runInterruptible` 打不断 suspend 函数（它要求 block 是普通 lambda），
            // 所以统一走 [withExtractTimeout]：限时 + 到点由独立线程中断执行线程。
            // **网络 30 → 45 秒**（2026-12-10 全链路复查）。
            //
            // 这条链的最坏耗时现在是：
            //   ① 读片段（4~80MB，爬坡 + 机械盘寻道，看门狗上限 20 秒）
            //   ② 解复用收集样本（墙钟保险丝 3 秒）
            //   ③ 多帧解码（runOnLooperThread 等 16 秒）
            // 三项相加能到 39 秒，而原来是 30 秒 —— 也就是说「读得慢一点」
            // 叠加「解码慢一点」必被这一层砍掉，前面的修复全白做。
            // **45 → 60 秒**：MP4 走完整数据源这最后一条兜底路径最多 38 秒等待，
            // 加上前置的 sidecar 探测、时长读取与收尾，45 秒会被频繁顶掉。
            // 60 秒只在「其余所有路径都没出图」时才会走满，常见场景仍是几百毫秒。
            return withExtractTimeout(
                timeoutMs = if (remote) 60_000L else 10_000L,
                label = item.fileName,
                registerKey = if (remote) item.uri else null,
            ) { Outcome(extract(context, item, server)) }
        }
    }

    /**
     * 限时执行 [block]，**超时后真正中断执行线程**。
     *
     * ## 为什么不能用裸 `withTimeoutOrNull`
     *
     * `withTimeoutOrNull` 只让协程「不再等」，它**打不断**里面阻塞的 SMB 读
     * （smbj 的 soTimeout 是 60 秒）。协程被取消后 `withPermit` 的 finally
     * 立刻把许可还回去，可线程还卡在 `reader.read()` 上、句柄锁还没放。
     *
     * 于是许可数字看着完全正常，实际却有 N 个线程都在读、都堵在同一把句柄锁上 ——
     * 抽帧队列越跑越堵（「生几个图之后不再新增」），最终把连接池拖死
     * （「SMB 卡死、进不去共享、退出刷新才恢复」）。
     *
     * ## 为什么中断要交给独立线程
     *
     * `withTimeoutOrNull` 超时是在**同一个线程**上恢复执行的，所以在 finally 里
     * 「自己打断自己」既判不出来也没意义。必须由 [InterruptGuard] 的看守线程去中断。
     *
     * @param label 日志用的文件名
     * @param registerKey 非空则登记进 [WORKERS]，供 `cancelPendingThumbs()` 主动打断
     */
    private suspend fun <T> withExtractTimeout(
        timeoutMs: Long,
        label: String,
        registerKey: String? = null,
        block: suspend () -> T,
    ): T? {
        val workerThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val guard = InterruptGuard.SCHED.schedule({
            if (!done.get()) {
                workerThread.get()?.let {
                    Log.w(TAG, "抽帧超时，中断执行线程 $label")
                    it.interrupt()
                }
            }
        }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            return withTimeoutOrNull(timeoutMs) {
                val me = Thread.currentThread()
                workerThread.set(me)
                if (registerKey != null) WORKERS[registerKey] = me
                try {
                    block()
                } catch (io: java.io.IOException) {
                    // 网络抖动 / 会话超时 / 句柄被看门狗回收：这一轮不算数，交给自动重试
                    Log.d(TAG, "网络异常，本轮不计失败：$label ${io.message}")
                    null
                } catch (ie: InterruptedException) {
                    // 被看守线程中断：不计失败，下次滚到再试。
                    // 清掉中断位，免得污染线程池里排着的下一个任务。
                    Thread.interrupted()
                    Log.d(TAG, "抽帧被中断，本轮不计失败：$label")
                    null
                }
            }
        } finally {
            done.set(true)
            guard.cancel(false)
            if (registerKey != null) WORKERS.remove(registerKey)
            // 即使正常完成也要清中断位：防止看守线程在取消的边界上刚好打断
            Thread.interrupted()
        }
    }

    /**
     * 自动换到下一档取帧时间点。
     *
     * 用于「抽到的是黑场/广告卡」这种**可救**的失败：同一档时间点再取还是同一张，
     * 必须换档才会换到正片。与用户手动「重置缩略图」共用同一套档位（0..5 循环），
     * 所以自动换档走完一轮也会回到自动档，不会永久偏移。
     *
     * 换档后要清掉内存里的「已判死」结论，否则下一轮 load 会在入口就被挡住。
     */
    private fun advanceVariant(key: String) {
        variants[key] = ((variants[key] ?: 0) + 1) % VARIANT_COUNT
        // 只换内存里的档位。失败计数与判死标记由调用方决定是否清理 ——
        // 这里不能顺手清，否则「文件真的取不出画面」也会被无限重试。
        Log.d(TAG, "自动换档至 ${variants[key]}")
    }

    /** 真正抽帧：SMB 只读片头一小段，其余交给 MediaMetadataRetriever */
    private suspend fun extract(context: Context, item: VideoItem, server: SmbServer?): Bitmap? {
        val remote = item.source == MediaSource.SMB
        val maxWidth = if (remote) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL
        // 0 = 自动挑选；1..5 = 用户点过「重置缩略图」后，在自动档时间点上依次 +30s 的偏移档
        val variant = variants[keyOf(item)] ?: 0
        // 并发许可由 extractOutcome 统一持有（那里还负责计时），这里只负责干活。
        return run {
            run {
                // MediaMetadataRetriever 在部分 ROM 上「构造即卡死」，绝不能在入口就 new。
                // 改成按需创建：SMB 走纯 MediaCodec 解码，根本不会构造它。
                var retriever: MediaMetadataRetriever? = null
                var source: MediaDataSource? = null
                var headFile: File? = null
                var pfd: android.os.ParcelFileDescriptor? = null
                try {
                    when (item.source) {
                        MediaSource.SMB -> {
                            // **server 没传进来时按 uri 兜底解析**（2026-12-10 真机）。
                            //
                            // 真机日志里有一半条目 `失败 0ms`：卡的就是这一句
                            // `server ?: return null`。原因是卡片侧用
                            // `forSmbItemWithin(serverId, uri, folderKey)` 做归属校验，
                            // 而历史/列表里存在 folderKey 或 serverId 与当前配置对不上的
                            // 旧快照 —— 校验返回 null，抽帧就 0 毫秒判死，连一次读都不发。
                            // 用户看到的是「有些目录一张图都没有」，且重进目录也没用。
                            //
                            // 这里退一步：只要 uri 本身能解析出 host+share，就按它连。
                            // 归属校验的目的是拦「网络位置已被移除」的条目，而那种情况下
                            // uri 里的 host 也已经不存在了 —— [forSmbItem] 同样会返回 null，
                            // 拦截语义不变，但能让「配置只是改过目录」的条目恢复正常。
                            val srv: SmbServer = server
                                ?: Graph.servers.forSmbItem(item.serverId, item.uri)
                                ?: return@run run {
                                    // 归属解析失败时留一条明确日志：这种情况以前是
                                    // `server ?: return null` 静默返回，日志只留一个
                                    // 「失败 0ms」，根本看不出是「服务器没匹配上」。
                                    Log.w(
                                        "MPPthumb",
                                        "服务器未匹配（serverId=${item.serverId} " +
                                            "uri=${item.uri.take(60)}）${item.title}",
                                    )
                                    null
                                }
                            val tDs = System.currentTimeMillis()
                            // 按容器分策略，两条路各打各的强项：
                            //
                            // 1) Matroska/WebM（EBML）：元素长度显式写在前面，能按偏移跳过
                            //    字体附件，只取「头部 + 首个 Cluster」。实测一集 1GB 的番剧
                            //    只读 768KB~2MB、约 1.5~2.4s 就能出图。
                            // 2) MP4/MOV 这类：moov 索引常在文件**尾部**，只读片头永远取不到
                            //    画面（实测 3MB 片头仍是「所有时间点取帧均失败」）。交给
                            //    MediaDataSource 让系统解码器自己去尾部定位，容器无关。
                            val container = Formats.extensionOf(item.fileName).lowercase()
                            val ebml = container == "mkv" || container == "webm" || container == "mka"

                            // Cues 索引优先：从索引里取「片长 20 秒处」那个关键帧的字节偏移，
                            // 只读「头部 + 该 Cluster」这几 MB 就能拿到正片画面，跨过片头
                            // 演职员表/白闪黑场（对照 MX 的剧情画面取法）。自动档与手动换图档
                            // 都走 Cues —— 手动档只是把目标点往后推 30s×档位。
                            val cue = if (ebml) {
                                // **IOException 必须放行**（2026-12-10）。
                                // `findCueNear` 内部要靠 `readRange` 读 Cues，而
                                // `readRange` 现在把「建连失败/读超时」抛成 IOException
                                // （见那边的说明）。这里是整条链路上最容易把
                                // IOException 吞回 null 的地方 —— 一旦吞了，上层
                                // `extractOutcome` 就收不到 IO 异常、会把这一轮
                                // 当成「真的没画面」，连续两次就判死该文件，
                                // 缩略图永久不再生成。所以只吞「解析类」异常。
                                try {
                                    findCueNear(srv, item.uri, item.sizeBytes, cuesTargetMs(item, variant))
                                } catch (io: java.io.IOException) {
                                    throw io
                                } catch (t: Throwable) {
                                    null
                                }
                            } else {
                                null
                            }
                            // 诊断（release 也保留 W 级）：这一轮到底走到哪条路、读了多数
                            Log.w(
                                "MPPthumb",
                                "cue=${cue?.timeMs}ms ebml=$ebml variant=$variant " +
                                    "size=${item.sizeBytes / 1024}KB",
                            )
                            if (cue != null) {
                                // 快路径：Cues 已经把「20 秒」换算成了字节偏移，于是把
                                // 「MKV 头部（几 KB）+ 该关键帧所在 Cluster（4MB）」拼成
                                // 一个本地小片段，再交给系统解码器解本地文件。
                                //
                                // 为什么不再直接把完整数据源喂给解码器：那条路（下面
                                // retrieveViaSource）对 4K H.265 实测 7 秒只走到 1.3MB，
                                // 随后外层 15 秒预算耗尽、整批全部超时 —— 一屏 28 集一张
                                // 图都出不来。而同一时刻的「读 4MB 片段」只要 700ms，
                                // 瓶颈根本不在网速，在解码器对着网络数据源反复 seek。
                                val clip = buildProbeFile(
                                    context, item, srv, atCluster = cue.clusterAbs,
                                )
                                Log.w(
                                    "MPPthumb",
                                    "clip=${clip?.bytes?.div(1024)}KB " +
                                        "elapsed=${System.currentTimeMillis() - tDs}ms",
                                )
                                if (clip != null) {
                                    // **诊断回调必须默认关闭**（2026-12-10 真机修复）。
                                    //
                                    // 原来无条件 `Log.w` + **每条都 appendText 写磁盘**：
                                    // `TrackCollector` 对每个样本会打 `sampleData` 与
                                    // `metadata` 两条，360 个样本就是 **720 条**，每条都
                                    // 做一次完整的 open/write/close。
                                    //
                                    // 真机后果（我在平板上实测复现）：
                                    //  · `HeapTaskDaemon` **96~100% CPU**，sticky/non sticky GC
                                    //    每 8~30ms 交替触发，堆被撑到 143MB（其中 96MB 空闲），
                                    //    `WaitForGcToComplete blocked Alloc` 单次 27~35ms；
                                    //  · 解码线程被自己的日志 + 磁盘写入拖到 7 秒超时，
                                    //    日志里反复出现「解码线程超时未返回 / 多帧补救无画面」；
                                    //  · 主线程抢不到 CPU，用户看到的就是「生图后整机卡，
                                    //    必须重启」。
                                    //
                                    // 现在默认只保留**结果级**日志（成功/失败/耗时各一条），
                                    // 逐帧明细仅在 `Thumbnails.diagEnabled` 打开时才输出。
                                    // setprop 通道（见 diagEnabled 注释）：每次进到这个
                                    // 分支都读一次，开销是一次 getprop 进程（~5ms），
                                    // 只在「真的要抽帧」时发生，不影响滚动。
                                    refreshDiagFlag()
                                    if (diagEnabled) {
                                        MkvClipDecoder.diag = { line ->
                                            Log.w("MPPclip", line)
                                            appendProbeLog(context, line)
                                        }
                                    } else {
                                        MkvClipDecoder.diag = null
                                    }
                                    try {
                                        // **多帧连续解码：改为「取帧器判废之后的补救」**（2026-12-06 修正）。
                                        //
                                        // 我上一版把它放到了第一优先，那是错的 —— 真机实测：
                                        // 1917（4K DoVi/HEVC 10bit）的片段喂给 MediaCodec 后
                                        // 只收下 3~4 个输入缓冲就再不产出任何输出（dequeue 恒为 -1），
                                        // 因为拼接出的片段**整段没有关键帧**（日志：样本 key=false 全为假），
                                        // 解码器一直在等一个不会到来的 IDR。
                                        // 原代码注释早就记过同一现象，所以它把顺序定为「先取帧器、后直解」。
                                        //
                                        // 现在的顺序：
                                        //   ① 系统取帧器（200~300ms，容器无关，绝大多数文件够用）
                                        //   ② 取到的图被 frameScore 判为不可用（黑场 / 片头 logo / 过曝）
                                        //      → 才用多帧解码补救（它能解到片段中段的正片画面）
                                        // 这样快的路径不受影响，慢的补救只在必要时发生。
                                        suspend fun tryMultiFrame(): android.graphics.Bitmap? {
                                            if (!clipDecodeAllowed()) return null
                                            // **熔断器只记解码器自身的健康度**（2026-12-10 真机修正）。
                                            //
                                            // 原来这里没有任何记账：成败都静默。而记账点错挂在
                                            // retrieveViaSource（MMR 走网络数据源，7s 预算）的失败上 ——
                                            // 代码注释自己写着「4K H.265 实测 7 秒只走到 1.3MB」，
                                            // 也就是说 4K 文件的 viaSource **注定超时**，三次就把
                                            // 熔断器点着，随后 2 分钟里真正的 MediaCodec 补救
                                            // 全在 clipDecodeAllowed() 处被跳过；冷却一过又是
                                            // 三次 viaSource 超时……恶性循环，解码器从头到尾
                                            // 没得到过一次机会（真机日志证实：整轮测试
                                            // 「多帧补救无画面」全部与「片段取帧无画面」同毫秒
                                            // 出现，即补救 0ms 就被熔断跳过了）。
                                            //
                                            // 现在把口径修正为：
                                            //   · 出帧（哪怕画面被判废）→ 解码器健康，清零连败；
                                            //   · 真跑了但 12s 一帧不出 / 抛异常 → 记一次连败；
                                            //   · 被熔断跳过 → 不记账（避免冷却自我延续）。
                                            // **12 → 20 秒**（2026-12-10 修预算错配）。
                                            // 里面的解析要先读到第一个关键帧（12MB 片段、
                                            // 4K x265 大 GOP 时前导可能上百帧），再解码 5.5 秒，
                                            // 12 秒只够解析、解码必然被砍 —— 真机日志里
                                            // 「多帧补救无画面 14000ms」全部顶在 14 秒附近。
                                            val bmp = withTimeoutOrNull(20_000L) {
                                                withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        MkvClipDecoder.decodeClipBest(
                                                            clip.file, maxWidth, MULTI_FRAME_FRACTIONS,
                                                        ) { b -> frameScore(b) }
                                                    }.getOrElse { t ->
                                                        if (t is kotlinx.coroutines.CancellationException) throw t
                                                        Log.w(
                                                            "MPPthumb",
                                                            "片段直解异常 ${t.javaClass.simpleName}: ${t.message}",
                                                        )
                                                        null
                                                    }
                                                }
                                            }
                                            if (bmp != null) noteClipDecodeSuccess() else noteClipDecodeFailure()
                                            return bmp
                                        }


                                        //
                                        // 之前是反过来的（先直解）。真机日志：4K 10bit HEVC
                                        // 片段 configure/start 都只要几十毫秒，但 3 秒内一张
                                        // 输出帧都没有；而同一片段交给 MediaMetadataRetriever
                                        // 只要 200~300ms 就出图。先直解等于每张缩略图白扔 4 秒，
                                        // 一屏二十张就是一分多钟 —— 用户看到的「缩略图加载很慢」。
                                        //
                                        // 保留直解做兜底：个别文件的时长改写不被取帧器接受时，
                                        // Media3 解复用 + MediaCodec 还能把它解出来。
                                        val local = retrieveFromLocalFile(
                                            context,
                                            clip.file,
                                            item,
                                            maxWidth,
                                            // **片段一律按"限定时长内的比例点"取帧**。
                                            //
                                            // 这里原先写的是 `clip.baseTimeUs < 0L`：
                                            // 归零成功（baseTimeUs == 0）反而得到 false，
                                            // 于是走进"cueTimeUs 绝对时间"分支，用 0/2/5/10 秒
                                            // 去取一个只有 1.1 秒长的片段 —— 必然全部越界。
                                            //
                                            // 现在恒为 true：让 bitmapFromRetriever 走
                                            // 「按片段时长比例挑点」那条路，与是否归零无关。
                                            // 归零失败时片段的第一簇仍从原时间码开始，
                                            // 比例点照样落在它能覆盖的范围内。
                                            nearStart = true,
                                            timeoutMs = 6_000L,
                                            cueTimeUs = clip.baseTimeUs,
                                            trustDuration = false,
                                        )
                                        val localOk = local?.takeIf { !isUnusableFrame(it) }
                                        if (localOk != null) {
                                            Log.w(
                                                "MPPthumb",
                                                "片段取帧成功 ${System.currentTimeMillis() - tDs}ms " +
                                                    "(${cue.timeMs}ms 读≈${clip.bytes / 1024}KB)",
                                            )
                                            return@run localOk
                                        }
                                        if (local != null) runCatching { local.recycle() }
                                        Log.w(
                                            "MPPthumb",
                                            "片段取帧无画面 ${System.currentTimeMillis() - tDs}ms",
                                        )

                                        // **多帧补救**：取帧器判废（黑场 / 片头 logo / 过曝）时才启用。
                                        //
                                        // 取帧器在剥了 Cues 的片段上只能解第一帧（片头 logo），
                                        // 所以「取到图但判废」是常态；多帧解码能连续解到片段中段，
                                        // 拿到正片画面。代价是要先把片段解复用收样本，
                                        // 因此只在必要时付这笔钱（上面 fast path 已经覆盖大多数文件）。
                                        val multi = tryMultiFrame()
                                        val multiOk = multi?.takeIf { !isUnusableFrame(it) }
                                        if (multiOk != null) {
                                            noteClipDecodeSuccess()
                                            Log.w(
                                                "MPPthumb",
                                                "多帧补救成功 ${System.currentTimeMillis() - tDs}ms " +
                                                    "(${cue.timeMs}ms 读≈${clip.bytes / 1024}KB)",
                                            )
                                            return@run multiOk
                                        }
                                        if (multi != null) runCatching { multi.recycle() }
                                        Log.w(
                                            "MPPthumb",
                                            "多帧补救无画面 ${System.currentTimeMillis() - tDs}ms",
                                        )
                                    } finally {
                                        runCatching { clip.file.delete() }
                                    }
                                }
                                // 兜底：完整数据源，让解码器自己按索引定位（慢，但容器无关）
                                val viaCue = retrieveViaSource(
                                    context, item, srv, maxWidth, cueTimeUs = cue.timeUs,
                                )
                                if (viaCue != null) {
                                    Log.w(
                                        "MPPthumb",
                                        "解码器定位成功 ${System.currentTimeMillis() - tDs}ms",
                                    )
                                    return@run viaCue
                                }
                                Log.w(
                                    "MPPthumb",
                                    "解码器定位失败 ${System.currentTimeMillis() - tDs}ms",
                                )
                                // **这里不能再记熔断**（2026-12-10 真机修正）。
                                //
                                // 「解码器定位」这条路是 retrieveViaSource —— MMR 挂在
                                // SmbMediaDataSource 上，7s 预算对 4K 片源注定超时
                                // （见上面快路径注释：「4K H.265 实测 7 秒只走到 1.3MB」）。
                                // 它的失败与 MediaCodec 健康无关，却曾把熔断计数喂满，
                                // 于是真正能出图的 MediaCodec 多帧补救（tryMultiFrame）
                                // 被永久挡在 clipDecodeAllowed() 后面 —— 真机日志证据：
                                // 「多帧补救无画面」每次都与「片段取帧无画面」同毫秒出现，
                                // 即补救 0ms 就被熔断跳过，整轮测试解码器一次都没跑过。
                                // 熔断记账已移到 tryMultiFrame 内部，只看解码器自己的产出。
                                Log.d(TAG, "Cues 命中但取帧失败，回退探针 ${item.title}")
                            }

                            // 手动换图（variant > 0）时不走片头探针：探针只能取前十几秒，
                            // 而用户要的正是「换一帧」，必须让解码器按索引跳到片长其它位置。
                            //
                            // cue != null 时也不走：Cues 已经给出正片关键帧，上面两条路
                            // 都比「读片头猜时间点」准；再串一条 3.5s×4 的探针只会在
                            // 外层 15s 预算里把前面刚花掉的时间挤干净。
                            //
                            // 注意这里**不能**再带「片段直解被熔断」这个条件：熔断期间
                            // 每个文件都会走一遍 4MB + 3×2.5MB 的片头探针（还经常一无所获），
                            // 整屏十几张就是十几兆流量 —— 这正是「清除缩略图后网速跑满、
                            // 图却一张不出」的由来。熔断时下面还有按 Cues 定位的解码器路径。
                            if (ebml && variant == 0 && cue == null) {
                                val probe = buildProbeFile(context, item, srv)
                                if (probe != null) {
                                    try {
                                        var frame = retrieveFromLocalFile(
                                            context,
                                            probe.file,
                                            item,
                                            maxWidth,
                                            nearStart = true,
                                            timeoutMs = 3_500L,
                                            trustDuration = false,
                                        )
                                        // 两种「没结果」都要继续往后补数据：
                                        //  1) 取不到帧（首个 Cluster 前几 MB 没有关键帧）；
                                        //  2) 取到了但几乎全黑 —— 片头黑场被当成画面，
                                        //     这正是「有缩略图但全黑」的来源。
                                        // 每次补 2.5MB，最多补三次（合计约 11MB）。
                                        // 曾按「4K 关键帧更大」提到 3MB×4，后被数据否定
                                        // （Cluster 仅 1.5MB），已回退。
                                        var extra = 0
                                        while ((frame == null || isUnusableFrame(frame)) && extra < 3) {
                                            extra++
                                            if (!probe.extend(2_500_000L)) break
                                            runCatching { frame?.recycle() }
                                            frame = retrieveFromLocalFile(
                                                context,
                                                probe.file,
                                                item,
                                                maxWidth,
                                                nearStart = true,
                                                timeoutMs = 3_500L,
                                                // 每补一次数据，取帧时间点整体往后推一档
                                                extraDepth = extra,
                                                trustDuration = false,
                                            )
                                        }
                                        val usable = frame?.takeIf { !isUnusableFrame(it) }
                                        if (usable != null) {
                                            Log.d(
                                                TAG,
                                                "SMB 结构探针抽帧成功 ${System.currentTimeMillis() - tDs}ms " +
                                                    "读≈${probe.bytes / 1024}KB ${item.title}",
                                            )
                                            return@run usable
                                        }
                                        if (frame != null) runCatching { frame.recycle() }
                                        // 探针这条捷径走完仍没画面（首个关键帧离得更远、
                                        // 或者扩展名与真实容器不符）：不要直接判死。
                                        // 旧实现到这里就返回 null，连续两次失败后落盘 .nothumb2，
                                        // 这一集从此永远只剩图标 —— 用户看到的就是「总有些图生成不了」。
                                        // 这里改成交给解码器按索引自己定位，深读一次再下结论。
                                        Log.d(
                                            TAG,
                                            "结构探针无画面，转深读 ${System.currentTimeMillis() - tDs}ms ${item.title}",
                                        )
                                    } finally {
                                        runCatching { probe.file.delete() }
                                    }
                                    // 探针走完仍没画面时，**允许深读一次**：交给解码器按
                                    // 索引自己定位（最多读 24MB）。这类文件多是首个关键帧
                                    // 离片头很远，深读能出图；但成本高，同一个视频只试一次，
                                    // 避免每次滚动都重读几十 MB。
                                    if (!deepFallbackUsed.add(item.id)) {
                                        Log.d(
                                            TAG,
                                            "结构探针无画面且已深读过一次，放弃 " +
                                                "${System.currentTimeMillis() - tDs}ms ${item.title}",
                                        )
                                        return@run null
                                    }
                                }
                            }
                            // **MP4 本地头部片段 + 硬解**（诊断开关，默认关闭）。
                            //
                            // 指定文件 S01E05 只有 1080p，但仍 18 秒超时、取帧 0 字节：
                            // 头部 8MB 没有 moov，MMR 要跳到 3GB 文件尾部读索引再跳回，
                            // 回环 HTTP 也没有收到任何请求（解码器在 setDataSource 阶段
                            // 就挂住）。稀疏片段不改变任何偏移，只把片头 24MB 与尾部
                            // moov 写到本地同尺寸文件，MMR 全程只读本地磁盘。
                            // 每个文件只试一次，避免失败后在整屏卡片上反复烧流量。
                            val mp4Container = container == "mp4" || container == "m4v" ||
                                container == "mov"
                            // 默认关闭：K20 真机上 MediaCodec 创建本身会阻塞 20 秒以上
                            // （播放链路当时也停在缓冲），启用只会让浏览更慢。等设备
                            // 编解码服务恢复、或换一台机器验证通过后再默认打开。
                            val tryMp4Head = runCatching {
                                ProcessBuilder("getprop", "log.tag.MPPtryhead")
                                    .start().inputStream.bufferedReader()
                                    .use { it.readText() }.trim() == "1"
                            }.getOrDefault(false)
                            val sparse = if (tryMp4Head && mp4Container &&
                                mp4SparseTried.add(item.id)
                            ) {
                                buildSparseMp4Clip(context, item, srv)
                            } else null
                            if (sparse != null) {
                                try {
                                    // 这批 WEB-DL 在 MMR 上必然挂住（本地 24MB 片段也
                                    // 超过 8 秒），直接走 MediaExtractor + MediaCodec。
                                    val size = mp4SparseSize[keyOf(item)]
                                    val local = Mp4ClipDecoder.decodeFirstFrame(
                                        sparse, maxWidth,
                                        fallbackWidth = size?.first ?: 0,
                                        fallbackHeight = size?.second ?: 0,
                                    )
                                    val ok = local?.takeIf { !isUnusableFrame(it) }
                                    if (ok != null) {
                                        Log.w(
                                            "MPPthumb",
                                            "MP4 稀疏片段取帧成功 " +
                                                "${System.currentTimeMillis() - tDs}ms ${item.title}",
                                        )
                                        return@run ok
                                    }
                                    if (local != null) runCatching { local.recycle() }
                                    Log.w(
                                        "MPPthumb",
                                        "MP4 稀疏片段取帧无画面 ${System.currentTimeMillis() - tDs}ms",
                                    )
                                } finally {
                                    if (!runCatching {
                                            ProcessBuilder("getprop", "log.tag.MPPkeepclip")
                                                .start().inputStream.bufferedReader()
                                                .use { it.readText() }.trim() == "1"
                                        }.getOrDefault(false)
                                    ) {
                                        runCatching { sparse.delete() }
                                    }
                                }
                            }
                            // **MP4 本地片段 + MMR**（2026-12-10 定案：faststart 默认启用）。
                            //
                            // 静态解析这批 WEB-DL 的决定性事实（NAS 上直接读文件确证）：
                            //  · 全部是 **faststart**：ftyp@0(32B) + moov@32(4.6~5.4MB) + mdat；
                            //  · 视频 stco 首偏移 = 5008403，正好是 moov 之后的 mdat 数据起点，
                            //    **拼接后偏移完全不变**，无需改写 stco/co64/mdhd；
                            //  · 首关键帧是第 31 个样本，16MB mdat 前缀覆盖开场多个关键帧。
                            // 所以之前「跳到 3GB 尾部读索引导致挂住」的判断是错的 —— moov 本就在头部。
                            //
                            // 之前失败走的是 buildSparseMp4Clip + Mp4ClipDecoder（MediaCodec 硬解）
                            // 那条弯路：K20 上 MediaCodec.createByCodecName 阻塞 20 秒以上。
                            // 正确路径是 buildMp4Clip（头 moov + 连续 mdat 前缀，不改偏移）
                            // 交给 **MediaMetadataRetriever 读本地文件** —— 全程零网络随机读、
                            // 零索引改写、零解码器手工创建。离线生成 24MB 片段校验：
                            // ftyp+moov+mdat 结构合法，前 2000 chunk 有 791 个落在片段内。
                            //
                            // 只对 faststart 生效；buildMp4Clip 在 moov 不在头时会转
                            // buildTailMoovClip（改写偏移的高风险路径），那种仍由诊断开关
                            // MPPtrymp4clip 控制，默认不启用。
                            val allowTailMoov = runCatching {
                                ProcessBuilder("getprop", "log.tag.MPPtrymp4clip")
                                    .start().inputStream.bufferedReader()
                                    .use { it.readText() }.trim() == "1"
                            }.getOrDefault(false)
                            val wantMp4Clip = mp4Container && mp4ClipTried.add(item.id)
                            // 默认只要 faststart（安全路径，零索引改写）；尾部 moov 的
                            // 重排路径仅诊断开关打开时尝试。
                            val mp4Clip = if (wantMp4Clip) {
                                buildMp4Clip(context, item, srv, fastStartOnly = !allowTailMoov)
                            } else null
                            if (mp4Clip != null) {
                                try {
                                    // **必须走「片头绝对秒数」分支，不能用 nearStart 比例**。
                                    //
                                    // faststart 片段只截了 mdat 前 16MB（约十几秒），但 moov
                                    // 里的 mvhd/mdhd 仍是**整片 41 分钟**时长。nearStart=true
                                    // 会按这个时长算 40%/55%/70% → 16/22/28 分钟，全部落在
                                    // 24MB 片段之外，MMR 取帧必然 null —— 这正是之前
                                    // 「片段生成成功却取帧无画面」的真凶（MKV 探针会归零时长，
                                    // MP4 片段不改 moov，所以只有它中招）。
                                    //
                                    // 传 cueTimeUs=0 + nearStart=false 命中 4808 分支，
                                    // 用 0/2/5/10 秒绝对时间点：全部落在片段数据内，且这批
                                    // WEB-DL 关键帧密集（2948 个 / 41 分钟 ≈ 每 0.8 秒一个），
                                    // 每个点都能落到 IDR。
                                    val local = retrieveFromLocalFile(
                                        context, mp4Clip, item, maxWidth,
                                        nearStart = false,
                                        cueTimeUs = 0L,
                                        // 2026-12-10 K20 Pro 真机：8s 时整批
                                        // `片头抽帧超时 9xxxms`，24MB faststart 片段的
                                        // moov 有 4.78MB sample table，4 个 probe 各要
                                        // 一次 seek+解码，8s 根本不够。放宽到 22s：
                                        // 仍在卡片 30s 预算附近，超时的卡片先显示图标，
                                        // 后台跑完会落盘并广播 thumbVersion 补图。
                                        //
                                        // moov 重建后只有约 10KB sample table，取帧
                                        // 应在秒级完成；22s 足够，超时先出图标、
                                        // 后台落盘再补图。不再放宽到 60s（会让失败
                                        // 卡片白等一分钟）。
                                        timeoutMs = 22_000L,
                                        trustDuration = false,
                                    )
                                    val ok = local?.takeIf { !isUnusableFrame(it) }
                                    if (ok != null) {
                                        Log.w(
                                            "MPPthumb",
                                            "MP4 片段取帧成功 " +
                                                "${System.currentTimeMillis() - tDs}ms ${item.title}",
                                        )
                                        return@run ok
                                    }
                                    if (local != null) runCatching { local.recycle() }
                                    Log.w(
                                        "MPPthumb",
                                        "MP4 片段取帧无画面 ${System.currentTimeMillis() - tDs}ms",
                                    )
                                } finally {
                                    // 保留片段以便离线核对（`setprop log.tag.MPPkeepclip 1`）。
                                    // 排查「片段生成成功但 MMR 解不出」时，必须拿到真实文件
                                             // 用外部工具看 moov/stco/ftyp 到底哪里不对；
                                    // 默认仍然删掉，不占用户空间。
                                    if (!runCatching {
                                            ProcessBuilder("getprop", "log.tag.MPPkeepclip")
                                                .start().inputStream.bufferedReader()
                                                .use { it.readText() }.trim() == "1"
                                        }.getOrDefault(false)
                                    ) {
                                        runCatching { mp4Clip.delete() }
                                    }
                                }
                            }
                            // 兜底：直接给数据源（片段都取不出时才有意义）
                            val shallowUs = (30_000L + 30_000L * variant.coerceAtLeast(0)) * 1_000L
                            val viaSource = retrieveViaSource(
                                context, item, srv, maxWidth,
                                variant = variant, cueTimeUs = shallowUs,
                            )
                            if (viaSource != null) {
                                Log.d(
                                    TAG,
                                    "SMB 数据源抽帧成功 ${System.currentTimeMillis() - tDs}ms " +
                                        "($container) ${item.title}",
                                )
                                return@run viaSource
                            }
                            Log.w(
                                "MPPthumb",
                                "失败 ${System.currentTimeMillis() - tDs}ms ($container) ${item.title}",
                            )
                            // **出图失败时顺手补一次分辨率**（2026-12-10）。
                            //
                            // 走这条失败路径的恰恰是 4K x265 这类重片源，而它们的
                            // 宽高在整个抽帧链路里从来没被写进缓存 —— 抽帧路径只在
                            // MMR 真的 setDataSource 成功后才 rememberSize，而这里正是
                            // 「全都失败」。于是用户点开详情，分辨率永远显示「未知」，
                            // 偏偏这类片源用户最想知道它是不是 4K。
                            // 现读一次 256KB 头部（比再试一遍解码便宜得多）。
                            runCatching {
                                probeRemoteSize(context, item)?.let { size ->
                                    Log.d(
                                        TAG,
                                        "失败后补到分辨率 ${size.first}x${size.second} ${item.title}",
                                    )
                                }
                            }
                            // 所有路径都没出图：冷却 10 分钟，别每次进目录都重烧一遍
                            thumbCooldownUntil[item.id] =
                                System.currentTimeMillis() + THUMB_COOLDOWN_MS
                        }

                        // 本地：content:// 交给 Retriever 常常卡在「拿不到可 seek 的句柄」上，
                        // 先解析出真实路径给它，最稳；拿不到再退到文件描述符
                        MediaSource.LOCAL -> {
                            val r = MediaMetadataRetriever().also { retriever = it }
                            val parsed = Uri.parse(item.uri)
                            val tl = System.currentTimeMillis()
                            // 条目自带真实路径时直接用：content:// 行号变化后文件本身仍可读，
                            // 旧实现只认 content URI，行号一换就再也抽不出帧。
                            val path = item.localPath?.takeIf { File(it).canRead() }
                                ?: localFilePath(context, parsed)
                            if (path != null) {
                                r.setDataSource(path)
                            } else {
                                val opened = runCatching {
                                    if (parsed.scheme == "content") {
                                        context.contentResolver.openFileDescriptor(parsed, "r")
                                    } else {
                                        null
                                    }
                                }.getOrNull()
                                pfd = opened
                                if (opened != null) {
                                    r.setDataSource(opened.fileDescriptor)
                                } else {
                                    r.setDataSource(context, parsed)
                                }
                            }
                            Log.d(TAG, "本地 setDataSource ${System.currentTimeMillis() - tl}ms path=$path")
                            // 换图档位对本地同样生效：目前「重置缩略图」只挂网络条目，
                            // 但这里不传 variant 的话，将来给本地加同一个入口会「点了没变化」。
                            return@run frameFrom(context, r, item, maxWidth, variant = variant)
                        }
                        MediaSource.STREAM -> return@run null
                    }

                    frameFrom(context, retriever ?: return@run null, item, maxWidth)
                } catch (t: Throwable) {
                    Log.w(TAG, "抽帧异常 ${item.uri}: ${t.javaClass.simpleName}: ${t.message}")
                    // 网络类异常（SMB 会话超时、连接被回收）与「这个文件取不出画面」
                    // 是两件事：前者过一会儿重试通常就好了，不能算进失败次数，
                    // 否则两次网络抖动就把这集的缩略图永久判死。
                    if (t is java.io.IOException) throw t
                    null
                } finally {
                    runCatching { retriever?.release() }
                    runCatching { source?.close() }
                    runCatching { pfd?.close() }
                    headFile?.let { runCatching { it.delete() } }
                }
            }
        }.also { frame ->
            if (frame == null) {
                Log.d(TAG, "没有取到画面，退回图标：${item.uri.substringAfterLast('/')}")
            }
        }
    }

    /** 从磁盘恢复此前记录的时长（抽帧成功时写下的小文件） */
    private fun hydrateDuration(context: Context, item: VideoItem): Boolean {
        if (knownDurations.containsKey(item.id)) return true
        val dur = File(cacheDir(context), "${keyOf(item)}.dur")
        if (!dur.exists()) return false
        val value = runCatching { dur.readText().trim().toLong() }.getOrNull() ?: return false
        if (value > 0L) {
            if (knownDurations.put(item.id, value) == null) _durationVersion.value += 1
            return true
        }
        return false
    }

    /**
     * 旧版本缓存里只有缩略图、没有时长文件。
     * 命中缩略图时不阻塞界面，后台补一次时长（只解元数据，不抽帧）。
     */
    /**
     * 记下时长：内存 + 落盘 + 通知列表刷新。
     *
     * 落盘是为了杀进程/重装后列表不必等探测完成就能显示时长、按时长排序。
     */
    /**
     * 时长是否可信。
     *
     * **解得离谱就拒绝**（2026-12-06 加）：`MediaMetadataRetriever` 对某些容器
     * （实测 `.m2ts` 蓝光原盘流，32GB / DoVi）只认到文件里第一个节目段，
     * 返回 10592ms —— 卡片上就显示成 `00:10`，而真实片长是 2:42。
     * 这种错值一旦写进 `.dur` 会永久固化（下次启动直接读它），必须挡在写入前。
     *
     * 判据用「码率上限」：按 4K 高码率也到不了 400MB/s 来估。
     * 32GB 的电影不可能是 10 秒。这个界很宽松，正常片源不会被误伤。
     */
    private fun plausibleDuration(item: VideoItem, ms: Long): Boolean {
        if (ms <= 0L) return false
        val bytes = item.sizeBytes
        if (bytes <= 0L) return true
        // 允许的最高瞬时码率（byte/ms = KB/s）
        val maxBps = 400_000.0
        val minMs = (bytes / maxBps).toLong()
        return ms >= minMs
    }

    private fun rememberDuration(context: Context, item: VideoItem, ms: Long) {
        if (ms <= 0L) return
        if (!plausibleDuration(item, ms)) {
            Log.w(TAG, "时长不可信，拒绝记录 ${item.title} ${ms}ms / ${item.sizeBytes}B")
            return
        }
        // 与抽帧路径同一规则：只在首次拿到时长时广播
        if (knownDurations.put(item.id, ms) != null) return
        _durationVersion.value += 1
        runCatching {
            val dur = File(cacheDir(context), "${keyOf(item)}.dur")
            dur.parentFile?.mkdirs()
            dur.writeText(ms.toString())
        }
    }

    private suspend fun backfillDuration(context: Context, item: VideoItem, server: SmbServer?) {
        if (knownDurations.containsKey(item.id)) return
        runCatching {
            // 快路径：容器自带时长。MKV 的 Info>Duration 在文件头几十 KB 内，
            // MP4/MOV 的 moov 也可能在头部（faststart）；一次 256KB 顺序读就能拿到
            // （实测几十毫秒），比走「完整数据源 + MediaMetadataRetriever」快两个数量级
            // —— 后者是取帧同一个瓶颈，实测几十秒都返回不了。
            //
            // 之前这条快路径只解析 MKV，MP4 一律掉进 60 秒慢探测：用户看到的就是
            // 「网络视频的时长要等很久才出来」。MP4 的 moov 在文件尾部时再补读一次
            // 尾部 2MB（moov 通常就在最后，几百 KB）。
            val fast = runCatching {
                withTimeoutOrNull(8_000L) {
                    if (item.source == MediaSource.SMB && server != null) {
                        val container = Formats.extensionOf(item.fileName).lowercase()
                        val ebml = container == "mkv" || container == "webm" || container == "mka"
                        val mp4 = container == "mp4" || container == "m4v" || container == "mov"
                        durationSemaphore.withPermit {
                            // 渐进读取：先 16KB，不够再补到 256KB。
                            //
                            // 实测「扎克·施奈德版正义联盟」（40.37GB）的 Info>Duration
                            // 就在第 4241 字节，读 **8KB、3ms** 就拿到整段时长（242:15）。
                            // 原先一律读 256KB —— 单个文件多传 240KB，一屏二十个就是 5MB，
                            // 纯浪费。但 16KB 不能覆盖所有片源（附件/大 Tracks 会把
                            // Duration 往后挤），所以保留 256KB 作为第二档，
                            // 第一次没解析出结果才补读。
                            val headSmall = withContext(Dispatchers.IO) {
                                SmbClient.readRange(server, item.uri, 0L, 16 * 1024)
                            }
                            var ms = when {
                                headSmall == null -> 0L
                                ebml -> readMkvDurationMs(headSmall)
                                mp4 -> readMp4DurationMs(headSmall)
                                else -> 0L
                            }
                            // 第二档：16KB 没解析出来，补读完整 256KB（同一次往返内的追加读）
                            if (ms <= 0L) {
                                val head = withContext(Dispatchers.IO) {
                                    SmbClient.readRange(server, item.uri, 0L, 256 * 1024)
                                }
                                if (head != null) {
                                    ms = when {
                                        ebml -> readMkvDurationMs(head)
                                        mp4 -> readMp4DurationMs(head)
                                        else -> 0L
                                    }
                                }
                            }
                            // moov 在尾部（非 faststart 的 MP4）：补读最后 2MB 再找一次
                            if (ms <= 0L && mp4 && item.sizeBytes > 0L) {
                                val tailLen = minOf(item.sizeBytes, 2L * 1024 * 1024)
                                val tail = withContext(Dispatchers.IO) {
                                    SmbClient.readRange(
                                        server, item.uri, item.sizeBytes - tailLen, tailLen.toInt(),
                                    )
                                }
                                if (tail != null) ms = readMp4DurationMs(tail)
                            }
                            ms
                        }
                    } else {
                        0L
                    }
                } ?: 0L
            }.getOrDefault(0L)
            if (fast > 0L) {
                rememberDuration(context, item, fast)
                return@runCatching
            }

            // SMB 打开数据源就可能要 20~30s（要定位 moov/cues），给足预算
            withTimeoutOrNull(60_000L) {
                val retriever = MediaMetadataRetriever()
                var source: MediaDataSource? = null
                try {
                    when (item.source) {
                        MediaSource.SMB -> {
                            val srv = server ?: return@withTimeoutOrNull
                            val ds = SmbMediaDataSource(srv, item.uri)
                            source = ds
                            retriever.setDataSource(ds)
                        }
                        MediaSource.LOCAL -> retriever.setDataSource(context, Uri.parse(item.uri))
                        MediaSource.STREAM -> return@withTimeoutOrNull
                    }
                    val ms = runCatching {
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    }.getOrNull() ?: 0L
                    if (ms > 0L) {
                        rememberDuration(context, item, ms)
                    } else {
                        // 探测不出来就先记着，别再让目录页每开一次就跑一遍慢探测
                        durationFailed.add(item.id)
                    }
                } finally {
                    runCatching { retriever.release() }
                    runCatching { source?.close() }
                }
            }
        }.onFailure { Log.w(TAG, "补时长失败 ${item.uri}: ${it.javaClass.simpleName}") }
    }

    /** 从已设置数据源的 Retriever 里取一帧并记录时长 */
    private fun frameFrom(
        context: Context,
        retriever: MediaMetadataRetriever,
        item: VideoItem,
        maxWidth: Int,
        nearStart: Boolean = false,
        fewProbes: Boolean = false,
        extraDepth: Int = 0,
        variant: Int = 0,
        /** Cues 定位到的正片关键帧时间（微秒），>=0 时优先用它取帧 */
        cueTimeUs: Long = -1L,
        /** 见 [retrieveFromLocalFile]：片段读出的时长不是全片时长，不能写缓存 */
        trustDuration: Boolean = true,
    ): Bitmap? {
        val durationMs = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }.getOrNull() ?: 0L
        // 抽帧时顺手把容器里的真实宽高记下来：网络视频的信息页就靠这份数据，
        // 不必等用户先播一遍（播放页的 onVideoSizeChanged 也会写同一份缓存）。
        val px = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        val py = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        // 部分手机把旋转信息单独给出，宽高按显示方向交换后再记
        val rotation = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        if (px > 0 && py > 0) {
            if (rotation == 90 || rotation == 270) rememberSize(context, item, py, px) else rememberSize(context, item, px, py)
        }
        // 片段（[ProbeFile]）不行：它的 Duration 被我们改写成了片段自身的长度（几秒），
        // 照它写会把卡片上正确的 41:33 覆盖成 00:05。全片时长由 [backfillDuration]
        // 走完整数据源补。
        // 只在首次拿到时长时广播，毫秒抖动不重排（避免列表在缩略图陆续出来时一顿一顿跳）
        if (trustDuration && durationMs > 0L && plausibleDuration(item, durationMs)) {
            val hadDuration = knownDurations.put(item.id, durationMs) != null
            if (!hadDuration) _durationVersion.value += 1
            // 时长同时落盘：杀进程/重装后列表不必等抽帧完成就能显示时长、按时长排序
            runCatching {
                val dur = File(cacheDir(context), "${keyOf(item)}.dur")
                dur.parentFile?.mkdirs()
                dur.writeText(durationMs.toString())
            }
        }

        return bitmapFromRetriever(retriever, maxWidth, nearStart, fewProbes, extraDepth, variant, cueTimeUs)
    }

    /**
     * 本地探针文件：头部 + 第一个 Cluster 的紧凑副本。
     *
     * 一开始试过「按原偏移留空洞、用 Void 填缺口」，理论上更完美（元素偏移一个都不动），
     * 但实测某集 843KB 缺口填 Void 后本地解码器直接取不到画面 —— 而同样的文件
     * 顺序读前 3MB 却能出图。说明取帧这条老链路对「有洞的 MKV」不友好。
     * 所以改成把两段数据**紧挨着**写下来：MKV 的元素都是自描述长度，
     * 块内的时间码是相对 Cluster 的、不是文件偏移，拼接不会破坏解码；
     * 唯一失效的是 SeekHead/Cues 里的绝对偏移 —— 而我们本来就只取片头帧，
     * 顺序解析足够。
     *
     * @param bytes 已落盘的总字节数
     * @param extend 取不到画面时继续往后追加视频块，返回是否成功追加
     */
    private class ProbeFile(
        val file: File,
        var bytes: Long,
        /** 片段起始时刻（微秒）：Cluster 的 Timecode 被归零时为 0，否则是 -1（未知，按片头区间猜） */
        val baseTimeUs: Long,
        val extend: suspend (Long) -> Boolean,
    )

    /** 容器顶层元素：只记位置，用来决定「哪些块可以不读」 */
    private class EbmlElement(val id: Long, val start: Long, val dataStart: Long, val size: Long)

    /**
     * 拼一个「只含必要数据」的本地探针文件。
     *
     * 目标是让一集 1GB 的番剧只读几 MB 就能出图：
     *  - 头部（EBML/SeekHead/Info/Tracks）必须原样保留，它在文件最前面几十 KB；
     *  - 字体/封面这类附件必须跳过 —— 它们能有几十 MB，但解码画面完全不需要；
     *  - 第一个 Cluster 必须保留，画面就在这里。
     *
     * 附件在 Cluster 之前时，头部只读到附件起点为止，剩下的字节用「视频块」顶上来，
     * 两段紧挨着写成连续文件。
     */
    private suspend fun buildProbeFile(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        /**
         * Cues 定位到的正片关键帧 Cluster 绝对偏移。
         *
         * <0 表示用文件开头的第一个 Cluster（片头探针，无索引时的兜底）；
         * >=0 时数据段从那里开始 —— 这才是「画面是剧情而不是演职员表」的来源，
         * 而且同样只读几 MB（Cues 已经把秒数换算成字节偏移了）。
         */
        atCluster: Long = -1L,
    ): ProbeFile? = withContext(Dispatchers.IO) {
        runCatching {
            val total = item.sizeBytes.takeIf { it > 0L }
            if (total == null) {
                Log.d(TAG, "探针跳过：没有文件大小 ${item.fileName}")
                return@runCatching null
            }
            // **不再对文件大小设上限**（2026-12-06 去掉 32GB 硬限制）。
            //
            // 原来这里有一句 `if (total > 32G) return null`，没有任何理由：
            // 片段只读「头部几 KB + 目标簇 12 秒的数据」，与文件总量无关。
            // 代价是「扎克·施奈德版正义联盟」（40.37GB / x264 / 242 分钟）这一类
            // 超过 32GB 的片子连片段都不切、直接判死，用户看到的就是「怎么取不到缩略图」。
            //
            // 真正的边界应该是「读多少」，不是「文件多大」：下面 bodyLen 已按码率
            // 算出「覆盖 12 秒需要多少字节」并夹在 4~40MB，与总量天然无关。
            // 保险起见把 total 转成 Int 时可能溢出，故仅在「剩余可读长度 > 0」时继续。

            val elements = ArrayList<EbmlElement>()
            var clusterStart = -1L
            var pos = 0L
            var guard = 0
            // Segment 的 size 字段位置：拼接后的片段必须把这里改成真实长度，
            // 否则容器仍然声明着原文件的体积（比如 1.5GB），解码器会一直找不到索引。
            var segSizeAt = -1
            var segSizeLen = 0
            var segDataStart = -1L
            val limit = minOf(total, 96L * 1024 * 1024)
            while (pos in 0L until limit && guard++ < 96) {
                val head = readEbmlHead(server, item.uri, pos) ?: break
                when {
                    head.id == EBML_CLUSTER -> {
                        clusterStart = pos
                        break
                    }
                    head.id == EBML_SEGMENT -> {
                        segSizeAt = (pos + head.idLen).toInt()
                        segSizeLen = head.sizeLen
                        segDataStart = head.dataStart
                        pos = head.dataStart
                    }
                    head.size < 0L -> break
                    else -> {
                        elements += EbmlElement(head.id, pos, head.dataStart, head.size)
                        pos = head.dataStart + head.size
                    }
                }
            }
            if (clusterStart <= 0L) {
                Log.d(TAG, "探针跳过：定位不到第一个视频块 ${item.fileName}")
                return@runCatching null
            }

            // 附件（字体/封面）在 Cluster 之前时跳过，头部只读到附件起点；
            // 附件不大（<512KB）就不折腾，整段连着读，省一次往返也少一种失败可能。
            val skip = elements.firstOrNull { it.id == EBML_ATTACHMENTS && it.start < clusterStart }
            val gap = if (skip != null) clusterStart - skip.start else 0L
            val cut = if (skip != null && gap > 512L * 1024) skip.start else clusterStart
            val headLen = cut.toInt()
            // 数据段起点：Cues 给了正片关键帧就用它，否则退回文件里的第一个 Cluster。
            // 头部始终只到「第一个 Cluster 之前」—— Cues 与目标之间那一大段（正文数据、
            // 附件）全都不读，这正是这条路径只要几百毫秒的原因。
            val bodyStart = if (atCluster in 1L until total) atCluster else clusterStart
            // 首个 Cluster 未必一开头就是关键帧，更重要的是**片头通常是黑场/台标**：
            // 只读 768KB（约 1 秒）时，唯一能取到的时间点就是 0 秒，抽出来必然是一张纯黑图
            // —— 这也是「缩略图一直有，但全黑」的根因。
            //
            // v7：取 4MB（约 8~12 秒）。2MB 只能覆盖片头 4~6 秒，取到的多半是
            // 模糊的演职员表/空镜（用户对照 MX 后明确指出「缩略图越做越不如」）。
            // 4MB 能越过片头进入第一个正片镜头，观感接近 MX。取不到时仍由 extend 续读。
            // 首读上限：**按码率算**，不再写死一个字节数。
            //
            // 实测（1917，22.6GB / 4K HEVC DoVi）：
            //     8MB  → 覆盖约 2.7 秒
            //     40MB → 覆盖约 13.6 秒
            //   → 平均约 2.9 MB/秒（4K 高码率）
            // 而 1080p 剧集大约 0.3 MB/秒，同样 8MB 能覆盖 27 秒 —— 差两个量级。
            // 写死字节数必然一边不够（4K 取到片头黑场/logo）一边浪费（1080p 读十几秒）。
            //
            // 所以按「文件总大小 ÷ 全片时长」得到码率，再换算成
            // 「覆盖 WANT_SECONDS 秒需要多少字节」。这样 6.4GB 还是 40GB
            // 都用同一套逻辑，只跟码率有关，跟文件体积无关。
            //
            // 为什么是 8 秒：ffmpeg 逐秒验证过 1917 从 Cues 20s 处开始的画面，
            //   0~2s 纯黑 → 3~10s 环球/梦工厂 logo → 25s 才是桥与水面（正片）。
            // 8 秒能越过黑场，但未必越过 logo（logo 有十几种，无解），
            // 所以取一点余量，剩下的交给下面的比例点。
            // 12 秒：多覆盖 4 秒，能越过更多片头 logo。
            // 实测 1917 的 UNIVERSAAL/DREAMWORKS 片头长达 25 秒（25 秒处才是桥的镜头），
            // 那种片头无论读多少都得靠运气 —— 但 12 秒比 8 秒能多跨过一批短 logo。
            // **12 → 24 秒**（2026-12-10 真机，4K x265 长 GOP）。
            //
            // 真机数据（怪奇物语 S01/S04，2160p Blu-ray x265 10bit）：
            //   片段 14.5MB 只覆盖 5089ms，而该片源的 GOP 长达 11.5 秒
            //   （诊断：扫过 275 个视频样本，其中关键帧仅 1 个，下标 155）。
            //   也就是说一个片段只装得下**半个 GOP** —— 如果这半个 GOP 恰好是
            //   黑场/转场，片段里根本没有可用画面，多帧解码的 4 个候选全部得分 -1
            //   （真机日志：「候选 pts=7841000us 得分=-1 ... 采用最高分 -1」）。
            // 24 秒能跨过两个以上 GOP，即使第一个 GOP 是黑场，后面的也有画面。
            // 代价是片段大约翻倍（4K 高码率下约 25~40MB），仍远小于原来的 40MB 上限，
            // 且这条路径本来就是「别的路都失败」才会走到的兜底。
            val wantSeconds = 24.0
            val bytesPerSecond = run {
                val durMs = knownDurations[item.id] ?: 0L
                if (durMs > 0L) (total.toDouble() / (durMs / 1000.0)) else 0.0
            }
            val wantBytes = if (bytesPerSecond > 0.0) {
                (bytesPerSecond * wantSeconds).toLong()
            } else {
                // 时长未知（还没播过、也没补过信息）：退回原来的固定值
                8L * 1024 * 1024
            }
            // 夹在 [4MB, 上限]：下限保证 1080p 也能越过片头，
            // 上限防止 8K 高码率文件一次读掉几百 MB 拖垮首屏。
            //
            // **40 → 动态上限**（2026-12-10，全链路复查）：
            // wantSeconds 提到 24 秒后，4K 片源按 2.9MB/s 算需要约 70MB；
            // 但把上限写死 80MB 是危险的 —— REMOTE_THUMB_CONCURRENCY=2 时
            // 两路并发各自持有一个 80MB 的 ByteArray，再加解码样本（48MB）
            // 与帧缓冲，瞬时能到 260MB 以上，在 256MB 堆的机器上必然 GC 风暴。
            // 所以上限改成「按堆的 1/8」：256MB 堆 → 32MB，512MB → 64MB。
            // 4K 片源在 256MB 设备上片段退回约 11 秒，靠 [KEY_TAIL_SAMPLES]
            // 与换档补救；大堆设备才拿到完整的 24 秒。宁可慢一点，不能把堆打爆。
            val maxBodyBytes = (Runtime.getRuntime().maxMemory() / 8)
                .coerceIn(24L * 1024 * 1024, 80L * 1024 * 1024)
            var bodyLen = wantBytes.coerceIn(4L * 1024 * 1024, maxBodyBytes)
                .coerceAtMost(total - bodyStart)
            if (headLen <= 0 || bodyLen <= 0) return@runCatching null

            val t0 = System.currentTimeMillis()
            val headRaw = SmbClient.readRange(server, item.uri, 0L, headLen)
            if (headRaw == null) {
                Log.d(TAG, "探针失败：读头部 ${headLen / 1024}KB ${item.fileName}")
                return@runCatching null
            }
            val body = SmbClient.readRange(server, item.uri, bodyStart, bodyLen.toInt())
            if (body == null) {
                Log.d(TAG, "探针失败：读视频块 ${bodyLen / 1024}KB ${item.fileName}")
                return@runCatching null
            }
            // 头部只留「EBML Header + Segment 头 + Info + Tracks」。
            //
            // **SeekHead 必须扔掉**：它里面记着 Cues 与各顶层元素的绝对偏移，而片段把
            // Cues 截在了外面。解复用器照着 SeekHead 去跳，跳到片段末尾之外，于是反复
            // 重新解析 TrackEntry（实测同一份片段被解析成 16 条轨道），最后连 video 轨的
            // format 都拿不到。丢掉之后它只能顺序读，而 Cluster 就在紧后面，正好。
            val head = compactProbeHead(headRaw, elements, segSizeAt, segDataStart)
            runCatching {
                File(cacheDir(context), "probe.log").appendText(
                    " head压缩 ${headRaw.size}->${head.size}B segSizeAt=$segSizeAt segLen=$segSizeLen\n",
                )
            }
            // 从 Cues 跳过去的片段里，Cluster 的 Timecode 是原文件的绝对时刻（如 20.3 秒），
            // 而这个片段文件只有几 MB、总长可能还不到 20 秒。把 Timecode 原地改写成 0，
            // 片段就成了「从 0 秒开始」的正常短片 —— 解码器按 0 秒取帧就行，不用猜时间轴。
            // 量片段真实时长（趁 Cluster 的 Timecode 还没被归零）。
            //
            // **必须取「Timecode 跨度」与「按字节率反推」的较大者**。
            // 原因：Timecode 是 Cluster 内首帧的时刻，而 x265 的大 GOP 一个 Cluster
            // 能装十几秒的 B 帧引用链 —— 实测 1917 的 8MB 只跨 1.29 秒 Timecode，
            // 但 ffmpeg 能从同一份数据解出整整 6 秒画面。若按 1.29 秒算比例，
            // 95% 只是 1.23 秒，正好停在 DREAMWORKS logo 上，永远碰不到正片。
            // 字节率反推（片段字节 ÷ 全片平均码率）能补上这部分被 Timecode 低估的量。
            val bps = run {
                val durMs = knownDurations[item.id] ?: 0L
                if (durMs > 0L) total.toDouble() / (durMs / 1000.0) else 0.0
            }
            val byTimecode = clipDurationMs(body)
            val byBytes = if (bps > 0.0) ((headLen + body.size) / bps * 1000.0).toLong() else 0L
            val clipMs = maxOf(byTimecode, byBytes)
            // **必须把所有 Cluster 的 Timecode 一起归零**（2026-12-06 的最关键一处）。
            //
            // 原实现只调 zeroClusterTimecode(body)，它仅处理片段开头那一个 Cluster。
            // 后面几个 Cluster 仍保留原文件的绝对时间码，于是片段时间轴变成：
            //     0, 20103, 20354, 20562, 20854 ...   ← 从 0 直接跳 20 秒
            // 取帧请求第 5 秒时，索引里没有覆盖 5~20 秒的 Cluster，解码器只能退回
            // 第一个 Cluster —— 也就是 RELIANCE/DREAMWORKS 片头。这就是「怎么调比例点
            // 都拿到 logo」的真正原因，光改比例点治不好。
            //
            // 全部归零后时间轴是连续的：0, 375, 626, 834, 1126, ...（相邻簇的原始间隔
            // 保留），40MB 片段可跨约 13.6 秒，比例点才真正落到想在的位置。
            val zeroed = if (bodyStart != clusterStart) {
                zeroAllClusterTimecodes(body)
                true
            } else {
                false
            }
            var patched = false
            // 两种模式都要改写：片头片段同样是「声明 1.29GB、实际 4MB」，
            // 不改的话系统解码器一样会在建索引那一步卡住。
            if (segSizeAt in 0 until head.size && segSizeLen in 1..8 && segDataStart > 0L) {
                // 片段拼完只有几 MB，但 Segment 头里仍写着原文件的 1.5GB。
                // 不改的话 MediaExtractor 会按声明长度去找索引，setDataSource 就一直不返回
                // （实测 4 秒超时，正是「快路径读到了却出不了图」的原因）。
                val segOk = patchSegmentSize(head, segSizeAt, segSizeLen, head.size + body.size - segDataStart)
                // Duration 同理：写着整集 41 分钟时，extractor 会按它预建索引并申请 2.45GB。
                val scaleMs = (readTimecodeScaleNs(head) / 1_000_000.0).coerceAtLeast(1.0)
                val durOk = patchInfoDuration(head, clipMs / scaleMs)
                patched = segOk && durOk
            }
            val readMs = System.currentTimeMillis() - t0

            val ext = Formats.extensionOf(item.fileName).ifBlank { "mkv" }
            // 片段与片头两种探针用不同前缀：同一个视频可能先后各生成一份，
            // 交错时不至于互相覆盖（inflight 去重只管同一时刻）。
            val prefix = if (bodyStart != clusterStart) "clip-" else "probe-"
            val file = File(cacheDir(context), "$prefix${keyOf(item)}.$ext")
            file.parentFile?.mkdirs()
            // 两段紧凑拼接：头部在前，第一个 Cluster 紧接着。
            // 不按原偏移留洞（留洞要用 Void 填缺口，实测取不到画面），见 ProbeFile 注释。
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0L)
                raf.seek(0L)
                raf.write(head)
                raf.write(body)
            }
            var bytes = (head.size + body.size).toLong()
            // 诊断落盘：拼出的片段一旦解不出图，光看 logcat 分不清「结构错」还是「解码卡」。
            // 这里把元素表、头部字节、片段本身各留一份，可以直接 pull 出来离线核对。
            runCatching {
                val hex = { a: ByteArray, n: Int ->
                    a.take(n).joinToString("") { "%02x".format(it) }
                }
                File(cacheDir(context), "probe.log").appendText(
                    "file=${item.fileName}\n" +
                        " total=$total clusterStart=$clusterStart bodyStart=$bodyStart " +
                        "headLen=$headLen bodyLen=$bodyLen clipMs=$clipMs zeroed=$zeroed patched=$patched\n" +
                        " elems=" + elements.joinToString(" ") { "${it.id.toString(16)}@${it.start}+${it.size}" } + "\n" +
                        " head=" + hex(head, 96) + "\n" +
                        " body=" + hex(body, 64) + "\n\n",
                )
            }
            Log.d(
                TAG,
                "探针 ${bytes / 1024}KB（头${head.size / 1024}KB" +
                    (if (gap > 512L * 1024) "+跳过${gap / 1024}KB附件" else "") +
                    "+块${body.size / 1024}KB）读 ${readMs}ms " +
                    (if (bodyStart != clusterStart) "从$bodyStart·时长${clipMs}ms" + (if (zeroed) "·归零" else "") + (if (patched) "·改写" else "·未改写") else "片头") +
                    " ${item.fileName}",
            )
            if (bodyStart != clusterStart) {
                // 片段模式**也要续读**（2026-12-06 修正）。
                //
                // 原先这里写死 `extend = { false }`，理由是「4MB 够一个 4K GOP（1~2MB）」。
                // 这个假设在 4K HDR10+ / HEVC 10bit 上不成立：真机日志（史前星球第二季
                // 2160p ATVP WEB-DL HDR10+，单集 6.4~7.7GB）显示
                //   cue=19353ms ebml=true → clip=4099KB（顶到上限）→ 片段取帧无画面，
                // 四集全灭，整屏只剩占位胶片。关键帧被 4MB 边界截断，而片段模式又不许
                // 往后补数据，于是无论重试多少次都是同一个结果 —— 这正是
                // 「大文件缩略图有问题」的根因。
                //
                // 现在允许续读。追加进来的 Cluster 带着原文件的绝对时间戳，而第一个
                // Cluster 已被归零成 0，时间轴会出现一次跳变。对「取一帧画」来说这仍然
                // 可用：解码器解出第一个 Cluster 的关键帧就够了，不需要连续时间轴。
                // 万一真的解不出，上层还有「完整数据源」那条兜底。
                return@runCatching ProbeFile(file, bytes, if (zeroed) 0L else -1L) { want ->
                    val more = minOf(want, total - bodyStart - bodyLen)
                    if (more <= 0L) {
                        false
                    } else {
                        val t1 = System.currentTimeMillis()
                        val chunk = SmbClient.readRange(
                            server,
                            item.uri,
                            bodyStart + bodyLen,
                            more.toInt(),
                        )
                        if (chunk == null || chunk.isEmpty()) {
                            false
                        } else {
                            // 追加进来的 Cluster 时间戳是原文件的绝对时刻（比如 25.4 秒），
                            // 而第一个 Cluster 已被归零成 0。两者相差二十多秒，解码器在
                            // 「片段总长只有几秒」的容器里遇到这个跳变会更容易放弃取帧。
                            // 这里把新块里的 Cluster Timecode 也归零，让整个片段的时间轴
                            // 从 0 开始单调（多段都从 0 起，重复但不会跳变 —— 取一帧画足够）。
                            runCatching { zeroAllClusterTimecodes(chunk) }
                            java.io.FileOutputStream(file, true).use { it.write(chunk) }
                            bodyLen += chunk.size
                            bytes += chunk.size
                            Log.d(
                                TAG,
                                "片段续读 +${chunk.size / 1024}KB " +
                                    "${System.currentTimeMillis() - t1}ms ${item.fileName}",
                            )
                            true
                        }
                    }
                }
            }
            ProbeFile(file, bytes, -1L) { want ->
                // 取不到画面：顺着文件往后补一段视频块再试（追加到探针文件尾部）
                val more = minOf(want, total - clusterStart - bodyLen)
                if (more <= 0L) {
                    false
                } else {
                    val t1 = System.currentTimeMillis()
                    val chunk = SmbClient.readRange(
                        server,
                        item.uri,
                        clusterStart + bodyLen,
                        more.toInt(),
                    )
                    if (chunk == null || chunk.isEmpty()) {
                        false
                    } else {
                        java.io.FileOutputStream(file, true).use { it.write(chunk) }
                        bodyLen += chunk.size
                        bytes += chunk.size
                        Log.d(
                            TAG,
                            "探针续读 +${chunk.size / 1024}KB " +
                                "${System.currentTimeMillis() - t1}ms ${item.fileName}",
                        )
                        true
                    }
                }
            }
        }.onFailure { t ->
            // **IOException 必须放行**（2026-12-10，与 `findCueNear` 同一处修复）。
            //
            // 上面两处 `SmbClient.readRange` 现在会把「建连失败 / 读超时 / 句柄被
            // 看门狗强制回收」抛成 IOException，让 `extractOutcome` 把这一轮记成
            // 「不计失败」。如果这里再用 getOrNull 吞掉，那些本来只是「这次网络
            // 不走运」的文件就会被上层当成「确实没有画面」，连续两次后落
            // `.nothumb3` 永久判死 —— 用户看到的就是「生成几张之后不再新增」。
            // 解析类异常（格式怪、越界）仍然吞掉，那才是真「取不出画面」。
            if (t is java.io.IOException) throw t
            Log.w(TAG, "探针异常 ${t.javaClass.simpleName}: ${t.message}")
        }.getOrNull()
    }

    private class EbmlHead(
        val id: Long,
        val size: Long,
        val dataStart: Long,
        /** ID 字段占几个字节（用来回推 size 字段的位置） */
        val idLen: Int = 0,
        /** size 字段占几个字节（改写长度时用原长度，避免整体位移） */
        val sizeLen: Int = 0,
    )

    /**
     * 把数据段开头那个 Cluster 的 `Timecode`（EBML 0xE7）改写成 0，返回是否改成功。
     *
     * 为什么需要：从 Cues 跳到 20 秒处截出来的片段，头部的 `Info.Duration` 还是整集时长，
     * 而第一个 Cluster 的时间戳是 20320ms —— 片段本身只有几 MB、时长还不到 20 秒，
     * 解码器面对「声称 41 分钟、第一个块却在 20 秒」的容器，取帧行为极不稳定。
     * 把 Cluster 起始时间归零后，它就是一段「从 0 秒开始」的正常短片，按 0 秒取帧即可。
     *
     * 只改值、不改长度：Timecode 的 size 通常写 2 字节，值域缩小到 0 是安全的，
     * 元素头与后续 Block 的相对时间偏移都不用动。
     */
    /**
     * 把 Segment 的 size 字段改写成 [newLen]，字段字节数保持不变（避免整体位移）。
     *
     * 拼接出来的片段只有几 MB，而原文件的 Segment 声明着整个文件的体积。解码器按声明
     * 长度去找索引/末尾 Cues，结果永远等不到数据。这里改写成片段的真实长度；万一超出
     * 该字节数的表示范围，就写满「未知长度」（数据位全 1），让解码器读到文件末尾为止。
     */
    private fun patchSegmentSize(head: ByteArray, sizeAt: Int, sizeLen: Int, newLen: Long): Boolean {
        if (sizeAt < 0 || sizeLen !in 1..8 || sizeAt + sizeLen > head.size) return false
        val capacity = (1L shl (7 * sizeLen)) - 1L
        val value = if (newLen in 0L..capacity) newLen else capacity
        var v = (1L shl (7 * sizeLen)) or value
        for (i in sizeLen - 1 downTo 0) {
            head[sizeAt + i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
        return true
    }

    /**
     * 把 Info 里的 `Duration` 改写成片段的真实时长（单位 = TimecodeScale）。
     *
     * 为什么必须改：拼出来的片段只有几 MB，而 Info 里写的还是整集的 41 分钟。
     * 系统 MediaExtractor 对没有索引的 MKV 会按声明时长预建帧索引 —— 实测它直接
     * 去申请 2.45GB 内存（logcat 里 `malloc(2451898184) failed` 刷屏），随后
     * `getFrameAtTime` 一直不返回。这正是「片段读到了、宽高时长也读到了，却出不了图」
     * 的真正原因，和网速、解码能力都无关。
     *
     * 只写值、不改长度：EBML float 允许 4 或 8 字节，按原长度回写同类型即可。
     */
    /**
     * 从容器头部直接读出全片时长（毫秒）；不是 MKV 或读不到返回 0。
     *
     * MKV 把 Duration 写在 `Segment > Info` 里，位置就在文件开头几十 KB 内
     * （实测某集：EBML 头 35B、SeekHead 64B、Void 4021B、Info 在 4151 处）。
     * 一次 256KB 顺序读就能拿到，几十毫秒。
     *
     * 为什么必须做这件事：之前时长全靠 `MediaMetadataRetriever` 对着 SMB 完整
     * 数据源读，与取帧是同一个瓶颈 —— 实测几十秒都拿不到，于是「清空缩略图」
     * 之后所有卡片的时长一起消失（之前能看到 41:33 只是因为 .dur 早就缓存着）。
     */
    private fun readMkvDurationMs(head: ByteArray): Long {
        var scaleNs = 1_000_000L
        var duration = -1.0
        var p = 0
        var guard = 0
        while (p in 0 until head.size && guard++ < 64) {
            val id = readVint(head, p, true) ?: break
            val sz = readVint(head, p + id.second, false) ?: break
            if (sz.first < 0L) break
            val dataStart = p + id.second + sz.second
            // Segment 声明的是整个文件的体积（1GB 级），必须进它的数据区继续找 Info
            if (id.first == EBML_SEGMENT) {
                if (dataStart <= p) break
                p = dataStart
                continue
            }
            val len = sz.first.toInt()
            if (len < 0 || dataStart + len > head.size) break
            if (id.first == EBML_INFO) {
                var q = dataStart
                val end = dataStart + len
                var g2 = 0
                while (q < end && g2++ < 64) {
                    val cid = readVint(head, q, true) ?: break
                    val csz = readVint(head, q + cid.second, false) ?: break
                    if (csz.first < 0L) break
                    val vs = q + cid.second + csz.second
                    val vl = csz.first.toInt()
                    if (vl < 0 || vs + vl > head.size) break
                    when (cid.first) {
                        EBML_TIMECODESCALE -> if (vl in 1..8) {
                            var v = 0L
                            for (i in 0 until vl) v = (v shl 8) or (head[vs + i].toLong() and 0xFF)
                            if (v > 0L) scaleNs = v
                        }
                        EBML_DURATION -> when (vl) {
                            4 -> {
                                var bits = 0
                                for (i in 0 until 4) {
                                    bits = (bits shl 8) or (head[vs + i].toInt() and 0xFF)
                                }
                                duration = java.lang.Float.intBitsToFloat(bits).toDouble()
                            }
                            8 -> {
                                var bits = 0L
                                for (i in 0 until 8) {
                                    bits = (bits shl 8) or (head[vs + i].toLong() and 0xFF)
                                }
                                duration = java.lang.Double.longBitsToDouble(bits)
                            }
                        }
                    }
                    q = vs + vl
                }
                break
            }
            p = dataStart + len
        }
        if (duration <= 0.0) return 0L
        // Duration 的单位是 TimecodeScale（默认 1ms，单位纳秒）
        val ms = (duration * scaleNs / 1_000_000.0).toLong()
        // 超过 12 小时的值必然是坏数据，宁可当作没读到
        return if (ms in 1..(1000L * 60 * 60 * 12)) ms else 0L
    }

    /**
     * 从 MKV 头部字节里读视频轨的显示宽高（`TrackEntry → PixelWidth / PixelHeight`）。
     *
     * 只扫 Tracks 元素：Video 子元素里 `0xB0` 是 PixelWidth、`0xBA` 是 PixelHeight
     * （都是 uint，常见 2~4 字节）。找不到就返回 null，交给别的来源兜底。
     *
     * 为什么需要它：网络视频在「只浏览、没播放过、抽帧也没走到 MMR」时，
     * `.wh` 缓存从来没被写过，详情页只能显示「未知」。用户点开详情就愿意等
     * 一次小读，读 256KB 头部足够覆盖 Tracks（它一定在 Cues 之前）。
     */
    private fun readMkvPixelSize(head: ByteArray): Pair<Int, Int>? {
        var p = 0
        var guard = 0
        while (p in 0 until head.size && guard++ < 64) {
            val id = readVint(head, p, true) ?: break
            val sz = readVint(head, p + id.second, false) ?: break
            if (sz.first < 0L) break
            val dataStart = p + id.second + sz.second
            if (id.first == EBML_SEGMENT) {
                if (dataStart <= p) break
                p = dataStart
                continue
            }
            val len = sz.first.toInt()
            if (len < 0 || dataStart + len > head.size) break
            if (id.first == EBML_TRACKS) {
                return scanMkvVideoSize(head, dataStart, dataStart + len)
            }
            p = dataStart + len
        }
        return null
    }

    /** 在 Tracks 的数据区里找第一个视频 TrackEntry 的 PixelWidth/Height */
    private fun scanMkvVideoSize(buf: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        var q = start
        var guard = 0
        while (q < end && guard++ < 64) {
            val cid = readVint(buf, q, true) ?: break
            val csz = readVint(buf, q + cid.second, false) ?: break
            if (csz.first < 0L) break
            val vs = q + cid.second + csz.second
            val vl = csz.first.toInt()
            if (vl < 0 || vs + vl > buf.size) break
            if (cid.first == EBML_TRACK_ENTRY) {
                scanMkvVideoSize(buf, vs, minOf(vs + vl, buf.size))?.let { return it }
            }
            if (cid.first == EBML_VIDEO) {
                var w = 0
                var h = 0
                var r = vs
                var g2 = 0
                while (r < vs + vl && g2++ < 32) {
                    val eid = readVint(buf, r, true) ?: break
                    val esz = readVint(buf, r + eid.second, false) ?: break
                    if (esz.first < 0L) break
                    val es = r + eid.second + esz.second
                    val el = esz.first.toInt()
                    if (el < 1 || es + el > buf.size) break
                    if (eid.first == EBML_PIXEL_WIDTH && el in 1..4) {
                        var v = 0
                        for (i in 0 until el) v = (v shl 8) or (buf[es + i].toInt() and 0xFF)
                        w = v
                    }
                    if (eid.first == EBML_PIXEL_HEIGHT && el in 1..4) {
                        var v = 0
                        for (i in 0 until el) v = (v shl 8) or (buf[es + i].toInt() and 0xFF)
                        h = v
                    }
                    r = es + el
                }
                if (w > 0 && h > 0) return w to h
            }
            q = vs + vl
        }
        return null
    }

    /**
     * 从 MP4 / MOV 的字节里读 `moov → mvhd` 的时长。
     *
     * 不遍历整棵 box 树，只在字节里定位 `moov` / `mvhd` 再按 mvhd 的版本算偏移：
     * 不管 moov 在文件头（faststart）还是文件尾，只要它完整落在传入的这段字节里
     * 就能算出来 —— 头部读 256KB、尾部读 2MB，覆盖绝大多数片源。
     *
     * mvhd 布局：
     *   version(1) flags(3)
     *   v0: creation(4) modification(4) timescale(4) duration(4)
     *   v1: creation(8) modification(8) timescale(4) duration(8)
     */
    private fun readMp4DurationMs(bytes: ByteArray): Long {
        val moov = indexOfAscii(bytes, "moov", 0)
        if (moov < 0) return 0L
        val mvhd = indexOfAscii(bytes, "mvhd", moov)
        if (mvhd < 0) return 0L
        // "mvhd" 这 4 个字节是 box type，其后紧跟 version + flags
        val d = mvhd + 4
        if (d + 4 > bytes.size) return 0L
        val version = bytes[d].toInt() and 0xFF
        val timescale: Long
        val duration: Long
        if (version == 1) {
            if (d + 4 + 8 + 8 + 4 + 8 > bytes.size) return 0L
            timescale = readU32(bytes, d + 20)
            duration = readU64(bytes, d + 24)
        } else {
            if (d + 4 + 4 + 4 + 4 + 4 > bytes.size) return 0L
            timescale = readU32(bytes, d + 12)
            duration = readU32(bytes, d + 16)
        }
        if (timescale <= 0L || duration <= 0L) return 0L
        val ms = duration * 1000L / timescale
        return if (ms in 1..(1000L * 60 * 60 * 12)) ms else 0L
    }

    private fun indexOfAscii(bytes: ByteArray, text: String, from: Int): Int {
        val target = text.toByteArray(Charsets.US_ASCII)
        if (target.isEmpty()) return -1
        val last = bytes.size - target.size
        var i = from.coerceAtLeast(0)
        while (i <= last) {
            var j = 0
            while (j < target.size && bytes[i + j] == target[j]) j++
            if (j == target.size) return i
            i++
        }
        return -1
    }

    private fun readU32(b: ByteArray, at: Int): Long {
        if (at < 0 || at + 4 > b.size) return 0L
        return ((b[at].toLong() and 0xFF) shl 24) or
            ((b[at + 1].toLong() and 0xFF) shl 16) or
            ((b[at + 2].toLong() and 0xFF) shl 8) or
            (b[at + 3].toLong() and 0xFF)
    }

    private fun readU64(b: ByteArray, at: Int): Long {
        if (at < 0 || at + 8 > b.size) return 0L
        return (readU32(b, at) shl 32) or readU32(b, at + 4)
    }

    private fun patchInfoDuration(head: ByteArray, durationUnits: Double): Boolean {
        var p = 0
        while (p < head.size) {
            val idInfo = readVint(head, p, true) ?: return false
            val sizeInfo = readVint(head, p + idInfo.second, false) ?: return false
            if (sizeInfo.first < 0L) return false
            val dataStart = p + idInfo.second + sizeInfo.second
            val dataLen = sizeInfo.first.toInt()
            // Segment 的 size 是整个文件的体积（1GB 级），不能拿它和「头部这几 KB」比。
            // 这里必须进入它的数据区继续找 Info —— 旧实现直接判越界返回，于是 Duration
            // 永远改不到，片段始终声明着 41 分钟（extractor 据此申请 2.45GB 内存后卡死）。
            if (idInfo.first == EBML_SEGMENT) {
                if (dataStart <= p) return false
                p = dataStart
                continue
            }
            if (dataLen < 0 || dataStart + dataLen > head.size) return false
            if (idInfo.first == EBML_INFO) {
                var q = dataStart
                val end = dataStart + dataLen
                while (q < end) {
                    val cid = readVint(head, q, true) ?: return false
                    val csz = readVint(head, q + cid.second, false) ?: return false
                    if (csz.first < 0L) return false
                    val vs = q + cid.second + csz.second
                    val vl = csz.first.toInt()
                    if (vl < 0 || vs + vl > head.size) return false
                    if (cid.first == EBML_DURATION) {
                        return when (vl) {
                            4 -> {
                                val bits = java.lang.Float.floatToIntBits(durationUnits.toFloat())
                                for (i in 0 until 4) {
                                    head[vs + i] = ((bits ushr (24 - i * 8)) and 0xFF).toByte()
                                }
                                true
                            }
                            8 -> {
                                val bits = java.lang.Double.doubleToLongBits(durationUnits)
                                for (i in 0 until 8) {
                                    head[vs + i] = ((bits ushr (56 - i * 8)) and 0xFF).toByte()
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    q = vs + vl
                }
                return false
            }
            p = dataStart + dataLen
        }
        return false
    }

    /** 读 Segment 里的 `TimecodeScale`（纳秒），没有则按默认 1ms */
    private fun readTimecodeScaleNs(head: ByteArray): Long {
        var p = 0
        var guard = 0
        while (p < head.size && guard++ < 256) {
            val idInfo = readVint(head, p, true) ?: break
            val sizeInfo = readVint(head, p + idInfo.second, false) ?: break
            if (sizeInfo.first < 0L) break
            val dataStart = p + idInfo.second + sizeInfo.second
            val dataLen = sizeInfo.first.toInt()
            // 同 patchInfoDuration：Segment 的 size 是整个文件，进入其数据区继续找
            if (idInfo.first == EBML_SEGMENT) {
                if (dataStart <= p) break
                p = dataStart
                continue
            }
            if (dataLen < 0 || dataStart + dataLen > head.size) break
            if (idInfo.first == EBML_TIMECODESCALE && dataLen in 1..8) {
                var v = 0L
                for (i in 0 until dataLen) v = (v shl 8) or (head[dataStart + i].toLong() and 0xFF)
                return if (v > 0L) v else 1_000_000L
            }
            p = dataStart + dataLen
        }
        return 1_000_000L
    }

    /**
     * 把片段头部压缩成「EBML Header + Segment 头 + Info + Tracks」。
     *
     * 丢掉 SeekHead 与 Void：SeekHead 记的是原文件里的绝对偏移（尤其是指向 Cues 的那条），
     * 而片段把 Cues 截在了外面，解复用器照它去跳必然落到片段之外，随后反复从头重解析
     * TrackEntry —— 实测同一份片段被解析成 16 条轨道，video 轨连 format 都拿不到。
     *
     * 压缩后 EBML Header 与 Segment 头的位置不变，因此 [segSizeAt] 仍然有效，
     * 后面 patchSegmentSize 照旧按同一个下标改写长度即可。
     */
    private fun compactProbeHead(
        raw: ByteArray,
        elements: List<EbmlElement>,
        segSizeAt: Int,
        segDataStart: Long,
    ): ByteArray {
        val segStart = segSizeAt - 4
        if (segStart < 0 || segDataStart <= segStart || segDataStart > raw.size) return raw
        val out = java.io.ByteArrayOutputStream()
        // EBML Header（Segment 之前）+ Segment 的 ID 与 size 字段
        out.write(raw, 0, segStart)
        out.write(raw, segStart, (segDataStart - segStart).toInt())
        elements.forEach { e ->
            if (e.id != EBML_INFO && e.id != EBML_TRACKS) return@forEach
            val s = e.start.toInt()
            val end = (e.dataStart + e.size).toInt()
            if (s in 0 until raw.size && end in s..raw.size) out.write(raw, s, end - s)
        }
        val compact = out.toByteArray()
        return if (compact.size in 1 until raw.size) compact else raw
    }

    /**
     * 从片段数据里量出真实时长（毫秒）：取首尾 Cluster 的 Timecode 之差。
     * 片段是「若干个连续 Cluster」，各 Cluster 的 Timecode 仍在，相减就是覆盖到的时长。
     */
    private fun clipDurationMs(body: ByteArray): Long {
        var p = 0
        var minT = Long.MAX_VALUE
        var maxT = Long.MIN_VALUE
        var guard = 0
        while (p + 4 <= body.size && guard++ < 1024) {
            if (body[p] != 0x1F.toByte() || body[p + 1] != 0x43.toByte() ||
                body[p + 2] != 0xB6.toByte() || body[p + 3] != 0x75.toByte()
            ) {
                break
            }
            val sizeInfo = readVint(body, p + 4, false) ?: break
            if (sizeInfo.first < 0L) break
            val dataStart = p + 4 + sizeInfo.second
            val tc = clusterTimecodeAt(body, dataStart)
            if (tc >= 0L) {
                if (tc < minT) minT = tc
                if (tc > maxT) maxT = tc
            }
            val next = dataStart + sizeInfo.first.toInt()
            if (next <= p || next > body.size) break
            p = next
        }
        if (minT == Long.MAX_VALUE) return 20_000L
        return (maxT - minT).coerceIn(500L, 600_000L)
    }

    /** 读 Cluster 数据区开头的 `Timecode`（EBML 0xE7）值，读不到返回 -1 */
    private fun clusterTimecodeAt(body: ByteArray, dataStart: Int): Long {
        var q = dataStart
        val limit = minOf(body.size, dataStart + 1024)
        while (q < limit) {
            val cid = readVint(body, q, true) ?: return -1L
            val csz = readVint(body, q + cid.second, false) ?: return -1L
            if (csz.first < 0L) return -1L
            val vs = q + cid.second + csz.second
            val vl = csz.first.toInt()
            if (vl < 0 || vs + vl > body.size) return -1L
            if (cid.first == 0xE7L) {
                var v = 0L
                for (i in 0 until vl) v = (v shl 8) or (body[vs + i].toLong() and 0xFF)
                return v
            }
            q = vs + vl
        }
        return -1L
    }

    private fun zeroClusterTimecode(body: ByteArray): Boolean {        if (body.size < 8) return false
        // Cluster ID = 0x1F 0x43 0xB6 0x75
        if (body[0] != 0x1F.toByte() || body[1] != 0x43.toByte() ||
            body[2] != 0xB6.toByte() || body[3] != 0x75.toByte()
        ) {
            return false
        }
        val clusterSize = readVint(body, 4, false) ?: return false
        if (clusterSize.first < 0L) return false
        var p = 4 + clusterSize.second
        // Timecode 是 Cluster 的第一个子元素，但老文件可能带 Void/CRC-32，往后多找一点
        val limit = minOf(body.size, p + 1024)
        while (p < limit) {
            val idInfo = readVint(body, p, true) ?: return false
            if (idInfo.second == 1 && body[p] == 0xE7.toByte()) {
                val sizeInfo = readVint(body, p + 1, false) ?: return false
                val valueStart = p + 1 + sizeInfo.second
                val valueLen = sizeInfo.first.toInt()
                if (valueLen in 1..8 && valueStart + valueLen <= body.size) {
                    for (i in 0 until valueLen) body[valueStart + i] = 0
                    return true
                }
                return false
            }
            val sizeInfo = readVint(body, p + idInfo.second, false) ?: return false
            if (sizeInfo.first < 0L || sizeInfo.first > 4L * 1024 * 1024) return false
            p += idInfo.second + sizeInfo.second + sizeInfo.first.toInt()
        }
        return false
    }


    /**
     * 把一段字节里**所有** Cluster 的 Timecode 归零。
     *
     * 与 [zeroClusterTimecode] 的区别：那个只处理片段开头的第一个 Cluster（且要求
     * 它恰好在偏移 0），这个用于「续读追加的数据块」—— 块里可能有多个 Cluster，
     * 每个都带原文件的绝对时间戳。
     *
     * 为什么要归零：片段第一个 Cluster 已被改成 0，续读进来的块却是 25 秒、40 秒，
     * 解码器看到时间轴从 0 突然跳到 25 秒，会认为容器损坏而放弃取帧。全部压到 0
     * 后时间轴是"平的"，取一帧画够用。
     *
     * 失败不影响主流程：这只是提高成功率，改不了就让上层兜底。
     */
    private fun zeroAllClusterTimecodes(chunk: ByteArray) {
        // **减去首簇基准、保留簇间间隔**，不是全清 0。
        //
        // 全清 0 会得到 0/0/0/0 的重复时间轴，解复用器无法分辨先后（实测同样取不到
        // 想要的帧）。正确做法是把整段平移到从 0 开始：
        //     原始: 19728, 20103, 20354, 20562, 20854
        //     平移: 0, 375, 626, 834, 1126
        // 这样既让片段"从 0 秒开始"，又保住了簇之间的真实间隔，比例点才有意义。
        val entries = collectClusterTimecodes(chunk) ?: return
        if (entries.isEmpty()) return
        val base = entries.minOf { it.first }
        for ((value, offset, len) in entries) {
            var v = value - base
            if (v < 0L) v = 0L
            // 按大端写回原长度（Timecode 是 uint，长度一般 1~8 字节）
            for (i in len - 1 downTo 0) {
                chunk[offset + i] = (v and 0xFF).toByte()
                v = v shr 8
            }
        }
    }

    /**
     * 扫出一段字节里所有 Cluster 的 (Timecode 值, 字节偏移, 字节长度)。
     * 找不到 Cluster、或某个 Cluster 的 Timecode 解析失败就返回 null。
     */
    private fun collectClusterTimecodes(chunk: ByteArray): List<Triple<Long, Int, Int>>? {
        val out = ArrayList<Triple<Long, Int, Int>>()
        var p = 0
        while (p + 8 < chunk.size) {
            val at = findClusterId(chunk, p)
            if (at < 0) break
            val sizeInfo = readVint(chunk, at + 4, false) ?: return null
            if (sizeInfo.first < 0L) return null
            var q = at + 4 + sizeInfo.second
            val limit = minOf(chunk.size, q + 1024)
            var found = false
            while (q < limit) {
                val idInfo = readVint(chunk, q, true) ?: break
                if (idInfo.second == 1 && chunk[q] == 0xE7.toByte()) {
                    val szInfo = readVint(chunk, q + 1, false) ?: break
                    val valueStart = q + 1 + szInfo.second
                    val valueLen = szInfo.first.toInt()
                    if (valueLen in 1..8 && valueStart + valueLen <= chunk.size) {
                        var v = 0L
                        for (i in 0 until valueLen) {
                            v = (v shl 8) or (chunk[valueStart + i].toLong() and 0xFF)
                        }
                        out += Triple(v, valueStart, valueLen)
                        found = true
                    }
                    break
                }
                val szInfo = readVint(chunk, q + idInfo.second, false) ?: break
                if (szInfo.first < 0L || szInfo.first > 4L * 1024 * 1024) break
                q += idInfo.second + szInfo.second + szInfo.first.toInt()
            }
            p = if (found) maxOf(q, at + 8) else at + 8
        }
        return out
    }

    /** 从 [from] 起找 Cluster ID 的四字节位置，找不到返回 -1。 */
    private fun findClusterId(b: ByteArray, from: Int): Int {
        var i = from
        while (i + 4 <= b.size) {
            if (b[i] == 0x1F.toByte() && b[i + 1] == 0x43.toByte() &&
                b[i + 2] == 0xB6.toByte() && b[i + 3] == 0x75.toByte()
            ) {
                return i
            }
            i++
        }
        return -1
    }

    private suspend fun readEbmlHead(server: SmbServer, url: String, pos: Long): EbmlHead? {
        val buf = SmbClient.readRange(server, url, pos, 16) ?: return null
        if (buf.size < 2) return null

        fun vint(off: Int, keepMarker: Boolean): Pair<Long, Int>? {
            if (off >= buf.size) return null
            val first = buf[off].toInt() and 0xFF
            if (first == 0) return null
            var len = 1
            var mask = 0x80
            while (first and mask == 0) {
                mask = mask shr 1
                len++
            }
            if (off + len > buf.size) return null
            var value = if (keepMarker) first.toLong() else (first and (mask - 1)).toLong()
            for (k in 1 until len) value = (value shl 8) or (buf[off + k].toLong() and 0xFF)
            return value to len
        }

        val id = vint(0, true) ?: return null
        val sizeField = vint(id.second, false) ?: return null
        val unknown = sizeField.first == (1L shl (7 * sizeField.second)) - 1L
        return EbmlHead(
            id = id.first,
            size = if (unknown) -1L else sizeField.first,
            dataStart = pos + id.second + sizeField.second,
            idLen = id.second,
            sizeLen = sizeField.second,
        )
    }

    // ------------------------------------------------------------------
    // MKV Cues 索引：用小流量跳到正片关键帧
    //
    // 背景：片头探针只读前 4MB（extend 后最多 11MB），对 4K 高码率片子
    // 只覆盖几秒，取到的永远是片头演职员表/空镜 —— 这就是用户说的
    // 「别人是剧情画面，你的是糊的」。加大探针会成倍增加流量（一屏十几集
    // 就是上百 MB），不可取。
    //
    // Matroska 的 Cues 元素是一张「时间戳 → Cluster 文件偏移」索引表，
    // 通常在文件尾部、只有几十 KB。读一次 Cues 就能直接跳到 20 秒处的
    // 关键帧 Cluster，只读那一小段，流量与读片头相当，画面却是正片。
    // ------------------------------------------------------------------

    /** 读 EBML VINT；marker=true 保留标记位（元素 ID），false 去掉（size/uint） */
    private fun readVint(buf: ByteArray, pos: Int, marker: Boolean): Pair<Long, Int>? {
        if (pos >= buf.size) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        var len = 1
        var mask = 0x80
        while (first and mask == 0) {
            mask = mask shr 1
            len++
            if (len > 8) return null
        }
        if (pos + len > buf.size) return null
        var value = if (marker) first.toLong() else (first and (mask - 1)).toLong()
        for (k in 1 until len) value = (value shl 8) or (buf[pos + k].toLong() and 0xFF)
        return value to len
    }

    /** EBML uint：按字节拼大端整数（CueTime / CueClusterPosition 都是 uint） */
    private fun readUint(buf: ByteArray, start: Int, end: Int): Long {
        var v = 0L
        for (i in start until end.coerceAtMost(buf.size)) v = (v shl 8) or (buf[i].toLong() and 0xFF)
        return v
    }

    /** 顺序遍历一段 EBML master 元素的直接子元素：(id, dataStart, dataEnd) */
    private class EbmlIter(buf: ByteArray, start: Int, end: Int) {
        private val buf = buf
        private var pos = start
        private val end = end.coerceAtMost(buf.size)

        fun next(): Triple<Long, Int, Int>? {
            if (pos >= end) return null
            val idInfo = readVint(buf, pos, true) ?: return null
            val sizeInfo = readVint(buf, pos + idInfo.second, false) ?: return null
            if (sizeInfo.first < 0L || sizeInfo.first > Int.MAX_VALUE.toLong()) return null
            val ds = pos + idInfo.second + sizeInfo.second
            val de = ds + sizeInfo.first.toInt()
            if (ds >= de || de > end) return null
            pos = de
            return Triple(idInfo.first, ds, de)
        }
    }

    /**
     * 一次读文件头拿到的关键信息：
     * - [segStart]：Segment 数据起点，CueClusterPosition 相对它；
     * - [timecodeScaleNs]：CueTime 的单位（默认 1_000_000ns = 1ms）；
     * - [cuesAbs]：SeekHead 直接给出的 Cues 元素绝对偏移，没找到为 -1。
     *
     * 头只读一次（16KB），Segment dataStart、TimecodeScale、SeekHead 全部从同一块
     * buffer 解析 —— 过去这三个信息各发一次 SMB 读（尾部 4MB + 512B），
     * 而全局 previewLock 会把它们串行化，一屏十几集就是几十秒的来源。
     */
    private class MkvHeadInfo(
        val segStart: Long,
        val timecodeScaleNs: Long,
        val cuesAbs: Long,
    )

    /**
     * SeekHead 里 SeekID 的原始字节就是目标元素 ID（marker 位保留）。
     * Cues 的 ID 0x1C53BB6B 即字节 1C 53 BB 6B。
     */
    private val cuesIdBytes = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)

    /** MKV 头部解析结果缓存：抽帧与时长回填共用，避免同一文件重复读头 */
    private val mkvHeadCache = ConcurrentHashMap<String, MkvHeadInfo>()

    private suspend fun readMkvHead(server: SmbServer, url: String): MkvHeadInfo? {
        // 同一文件的头只解析一次（2026-12-06）。
        // 原来每次抽帧都重读 16KB + 重新解析：一屏 12 张就是 12 次 SMB 往返，
        // 而且时长回填（backfillDuration）也会再读一遍同一个文件。
        // 头里的值是文件级信息（Segment 起点 / TimecodeScale / Cues 偏移），不会变。
        mkvHeadCache[url]?.let { return it }
        val head = SmbClient.readRange(server, url, 0L, 16 * 1024) ?: return null
        // 元素结束位置：size 可能是 unknown（全 1 的 VINT，toInt 会溢出成负数），
        // 统一用 Long 相加再钳到 buffer 范围内，避免负下标或越界。
        fun elemEnd(dataStart: Int, size: Long, limit: Int): Int {
            if (size < 0L || size > Int.MAX_VALUE.toLong()) return limit
            return minOf(dataStart.toLong() + size, limit.toLong()).toInt()
        }
        var pos = 0
        var segStart = -1L
        var scaleNs = 1_000_000L
        var cuesAbs = -1L
        while (pos + 2 < head.size) {
            val idInfo = readVint(head, pos, true) ?: break
            val sizeInfo = readVint(head, pos + idInfo.second, false) ?: break
            val ds = pos + idInfo.second + sizeInfo.second
            if (idInfo.first == EBML_SEGMENT) {
                segStart = ds.toLong()
                // Segment 的直接子元素在 [ds, segEnd)；Cues 位置相对 segStart
                var cpos = ds
                while (cpos + 2 < head.size) {
                    val cid = readVint(head, cpos, true) ?: break
                    val csize = readVint(head, cpos + cid.second, false) ?: break
                    val cds = cpos + cid.second + csize.second
                    if (cid.first == EBML_SEEK_HEAD) {
                        val seekEnd = elemEnd(cds, csize.first, head.size)
                        var spos = cds
                        while (spos + 2 < seekEnd) {
                            val sid = readVint(head, spos, true) ?: break
                            val ssize = readVint(head, spos + sid.second, false) ?: break
                            val sds = spos + sid.second + ssize.second
                            val sde = elemEnd(sds, ssize.first, seekEnd)
                            if (sid.first == EBML_SEEK) {
                                var seekIdBytes: ByteArray? = null
                                var seekPos = -1L
                                var fpos = sds
                                while (fpos + 2 < sde) {
                                    val fid = readVint(head, fpos, true) ?: break
                                    val fsize = readVint(head, fpos + fid.second, false) ?: break
                                    val fds = fpos + fid.second + fsize.second
                                    val fde = elemEnd(fds, fsize.first, sde)
                                    if (fid.first == EBML_SEEK_ID) {
                                        seekIdBytes = head.copyOfRange(fds, fde)
                                    } else if (fid.first == EBML_SEEK_POSITION) {
                                        seekPos = readUint(head, fds, fde)
                                    }
                                    fpos = fde
                                }
                                if (seekPos >= 0L && seekIdBytes != null &&
                                    seekIdBytes!!.size == cuesIdBytes.size &&
                                    seekIdBytes!!.contentEquals(cuesIdBytes)
                                ) {
                                    cuesAbs = segStart + seekPos
                                }
                            }
                            if (cuesAbs >= 0L) break
                            spos = sde
                        }
                    } else if (cid.first == 0x1549A966L && csize.first > 0L && csize.first < 4096L) {
                        // Info 元素：找 TimecodeScale（默认 1ms）
                        val infoEnd = elemEnd(cds, csize.first, head.size)
                        var ipos = cds
                        while (ipos + 2 < infoEnd) {
                            val iid = readVint(head, ipos, true) ?: break
                            val isize = readVint(head, ipos + iid.second, false) ?: break
                            val ids = ipos + iid.second + isize.second
                            val ide = elemEnd(ids, isize.first, infoEnd)
                            if (iid.first == EBML_TIMECODESCALE) {
                                val v = readUint(head, ids, ide)
                                if (v in 1L..1_000_000_000L) scaleNs = v
                            }
                            ipos = ide
                        }
                    }
                    if (cuesAbs >= 0L && scaleNs != 1_000_000L) break
                    val next = elemEnd(cds, csize.first, head.size)
                    cpos = if (next > cpos) next else cds + cid.second + csize.second
                }
                break
            }
            if (sizeInfo.first < 0L || sizeInfo.first > 1024L * 1024L) break
            pos = ds + sizeInfo.first.toInt()
        }
        if (segStart < 0L) return null
        val info = MkvHeadInfo(segStart, scaleNs, cuesAbs)
        mkvHeadCache[url] = info
        return info
    }

    private data class CueHit(val clusterAbs: Long, val timeUs: Long, val timeMs: Long)

    /**
     * Cues 正片取帧的目标时间点（毫秒）：跨过片头演职员表/白闪黑场，落在正片镜头。
     *
     * 不能照搬 NextPlayer 的片长 33%：那是本地文件、解码器随便 seek 不要钱；这里
     * [SmbMediaDataSource] 的读取预算只有 24MB，seek 到片长 25%（一集 41 分钟≈10 分钟）
     * 时，解码器在文件头 moov/Cues 与深处数据之间反复横跳，预算瞬间耗尽 → EOF →
     * 取不到画面（实测沉默的荣耀大目录成片占位就是这么来的）。
     *
     * 所以取「能跨过片头的最浅位置」：片长比例算出的值夹在 [45s, 90s]。
     * 45 秒足以越过绝大多数剧集的台标/演职员表；90 秒仍靠近文件前部，
     * 解码器 seek 成本低、预算够用。手动换图档在此基础上 +30s×档位。
     */
    private fun cuesTargetMs(item: VideoItem, variant: Int): Long {
        // 自动档：**目标时刻随片长走**，不再是固定的 20 秒（2026-12-06 改）。
        //
        // 为什么必须随片长：片头/黑场的绝对长度跟片长强相关。
        //   · 42 分钟的剧集：片头 20~30 秒，20 秒档已经够（原行为，保持不变）
        //   · 2 小时电影：片头 logo + 演职员表常到 30~60 秒
        //   · **242 分钟（扎导正义联盟 / 2001 太空漫游）**：实测 2001 在
        //     25/40/60/80/100/120 秒处**全部是纯黑**（ffmpeg 逐点验证 mean=0），
        //     24 秒长度的片段怎么取都是黑的 —— 这类片源必须跳到几分钟处才有画面。
        //
        // 取「片长 4%」，夹在 [20s, 10min]：
        //   · 42 分钟剧集 → 100s → 被下限压回 20s（与原行为一致，不会回归）
        //   · 2 小时电影 → 288s ≈ 4.8 分钟（越过片头没问题，且不算太深）
        //   · 242 分钟 → 581s ≈ 9.7 分钟（越过 2001 那段超长黑场）
        //
        // 为什么是 4% 而不是 10%：10% 时 242 分钟要跳到 24 分钟处，SMB 随机读
        // 虽然不受文件大小影响，但片头段落之后的画面反而可能已经是片尾字幕。
        // 4% 落点更稳，且对「短剧集」几乎不改变原行为（这是避免回归的关键）。
        val durationMs = displayDuration(item)
        val auto = if (durationMs > 0L) {
            (durationMs * 4L / 100L).coerceIn(20_000L, 10L * 60L * 1000L)
        } else {
            20_000L
        }
        val offset = 30_000L * variant.coerceAtLeast(0)
        return auto + offset
    }

    /** Cues 元素绝对偏移的进程缓存：variant 重试、静默重试不再重复读头 */
    private val cuesAbsCache = ConcurrentHashMap<String, Long>()

    /**
     * 取得 Cues 元素的绝对偏移：
     * ① 读文件头 16KB，从 SeekHead 直接拿（新路径，1 次小读）；
     * ② SeekHead 没有才回退到尾部 4MB 盲扫（老路径，兜底用）。
     * 结果按 url 缓存，同一文件的多次取帧不再重复定位。
     */
    private suspend fun locateCues(
        server: SmbServer,
        url: String,
        total: Long,
    ): Pair<Long, MkvHeadInfo>? {
        val head = readMkvHead(server, url) ?: return null
        val cached = cuesAbsCache[url]
        if (cached != null) return cached to head
        var cuesAbs = head.cuesAbs
        if (cuesAbs < 0L) {
            // 兜底：SeekHead 缺失时扫尾部找 Cues ID（保留兼容老旧/非常规 MKV）
            val tailLen = minOf(4L * 1024 * 1024, total).toInt()
            if (tailLen < 16) return null
            val tail = SmbClient.readRange(server, url, total - tailLen, tailLen) ?: return null
            var idx = -1
            var i = 0
            while (i <= tail.size - cuesIdBytes.size) {
                if (tail[i] == cuesIdBytes[0] && tail[i + 1] == cuesIdBytes[1] &&
                    tail[i + 2] == cuesIdBytes[2] && tail[i + 3] == cuesIdBytes[3]
                ) {
                    idx = i
                    break
                }
                i++
            }
            if (idx < 0) {
                Log.d(TAG, "Cues 未命中：SeekHead 无索引且尾部 ${tailLen / 1024}KB 无 ID")
                return null
            }
            val sizeInfo = readVint(tail, idx + 4, false) ?: return null
            cuesAbs = total - tailLen + idx.toLong() + 4L + sizeInfo.second
        }
        cuesAbsCache[url] = cuesAbs
        return cuesAbs to head
    }

    /**
     * 取最接近 [targetMs] 的关键帧。
     * Cues 是一张稀疏索引（每几秒一个点），只读取目标附近的片段。
     * CueTime 的单位是 TimecodeScale（默认 1ms），乘 [MkvHeadInfo.timecodeScaleNs]
     * 换成纳秒再除 1000 得微秒 —— 之前直接当毫秒用，非默认 scale 的文件会取错点。
     */
    private suspend fun findCueNear(
        server: SmbServer,
        url: String,
        total: Long,
        targetMs: Long,
    ): CueHit? {
        val (cuesAbs, head) = locateCues(server, url, total) ?: return null
        // 读 Cues 元素头，拿数据区起点与长度；最多读 512KB（稀疏索引足够）
        val cueHead = readEbmlHead(server, url, cuesAbs) ?: run {
            Log.d(TAG, "Cues 头读取失败 @$cuesAbs")
            return null
        }
        if (cueHead.id != EBML_CUES) {
            Log.d(TAG, "Cues 偏移校验失败：@$cuesAbs id=${cueHead.id.toString(16)}")
            return null
        }
        val wantBytes = minOf(
            if (cueHead.size > 0L) cueHead.size else 512L * 1024L,
            512L * 1024L,
        ).toInt()
        val cueBytes = SmbClient.readRange(server, url, cueHead.dataStart, wantBytes) ?: return null
        val scaleNs = head.timecodeScaleNs

        var best: CueHit? = null
        var bestDiff = Long.MAX_VALUE
        val iter = EbmlIter(cueBytes, 0, cueBytes.size)
        while (true) {
            val cp = iter.next() ?: break
            if (cp.first != EBML_CUE_POINT) continue
            var timeRaw = -1L
            var clusterPos = -1L
            val sub = EbmlIter(cueBytes, cp.second, cp.third)
            while (true) {
                val e = sub.next() ?: break
                if (e.first == EBML_CUE_TIME) {
                    timeRaw = readUint(cueBytes, e.second, e.third)
                } else if (e.first == EBML_CUE_TRACK_POSITIONS) {
                    val tp = EbmlIter(cueBytes, e.second, e.third)
                    while (true) {
                        val t = tp.next() ?: break
                        if (t.first == EBML_CUE_CLUSTER_POSITION) {
                            clusterPos = readUint(cueBytes, t.second, t.third)
                        }
                    }
                }
            }
            if (timeRaw < 0L || clusterPos < 0L) continue
            val timeMs = timeRaw * scaleNs / 1_000_000L
            val diff = kotlin.math.abs(timeMs - targetMs)
            if (diff < bestDiff) {
                bestDiff = diff
                best = CueHit(head.segStart + clusterPos, timeMs * 1_000L, timeMs)
            }
        }
        if (best == null) {
            Log.d(TAG, "Cues 解析到 ${cueBytes.size / 1024}KB 但无有效 CuePoint")
        } else {
            Log.d(TAG, "Cues 命中：目标 ${targetMs}ms → ${best.timeMs}ms @${best.clusterAbs}（偏差 $bestDiff ms，SeekHead=${head.cuesAbs >= 0L}）")
        }
        return best
    }

    /**
     * 用本地临时文件抽帧：网络视频「先拉片头再解」的主路径。
     *
     * 同样放守护线程 + 超时：Retriever 的 native 实现偶尔会卡住，协程取消打断不了它。
     * 正常情况一个片头文件几十毫秒就能出图，比走 HTTP 中转快一个量级。
     */
    private suspend fun retrieveFromLocalFile(
        context: Context,
        file: File,
        item: VideoItem,
        maxWidth: Int,
        nearStart: Boolean = false,
        timeoutMs: Long = 6_000L,
        extraDepth: Int = 0,
        /** 片段已把 Cluster 时间基准归零时为 0；未归零则传原始时间（微秒） */
        cueTimeUs: Long = -1L,
        /**
         * 是否可以把「这个文件的时长」写进时长缓存。
         *
         * 本地真实文件为 true；**片段一律 false** —— 片段是「头部 + 若干个 Cluster」
         * 拼出来的几 MB 小文件，它读出来的时长是片段的几秒，不是全片时长。
         * 之前没区分，一进 4K 剧集目录，卡片上的 41:33 就全被改成了 00:05。
         */
        trustDuration: Boolean = true,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        // **串行化 + 线程复用**（2026-12-10 真机修复）。
        //
        // 原来每次调用都 `Thread { ... }.start()`，超时后 `join(timeoutMs)` 返回、
        // 判断 `isAlive` 就放弃 —— 但线程本身还活着，`MediaMetadataRetriever`
        // 也还在解 x265。片子越大、抽帧越多，这种「放弃的线程」累积得越多：
        // 真机实测进一个 5.2G/集的目录后进程线程 47→107、`DefaultDispatch` 63 个，
        // 叠加 `HeapTaskDaemon` 96~100% CPU 的 GC 风暴，就是用户说的
        // 「生图后整机卡，必须重启」。
        //
        // 现在所有片头抽帧都在**同一个** `thumb-head` 线程上排队：
        //  · 泄漏上限固定为 1 个线程 + 1 个 retriever；
        //  · 同一时刻只解一路，不再把大核占满；
        //  · 排队带来的延迟由卡片自己的等待预算吸收（超时先显示图标，
        //    后台解完照样落盘，下次命中）。
        val task = java.util.concurrent.FutureTask<Bitmap?>({
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                frameFrom(
                    context, retriever, item, maxWidth, nearStart,
                    extraDepth = extraDepth, cueTimeUs = cueTimeUs,
                    trustDuration = trustDuration,
                )
            } catch (t: Throwable) {
                Log.d(TAG, "片头抽帧异常：${t.javaClass.simpleName} ${t.message}")
                null
            } finally {
                runCatching { retriever.release() }
            }
        })
        try {
            headThread.execute(task)
        } catch (rej: java.util.concurrent.RejectedExecutionException) {
            // 队列满（AbortPolicy 抛出）：立刻返回，别让卡片白等一轮等待预算
            Log.d(TAG, "片头抽帧队列已满，本轮跳过：${item.fileName}")
            task.cancel(false)
            return@withContext null
        }
        return@withContext runCatching {
            task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrElse { err ->
            // 超时/异常：放弃这一轮结果；任务本身会在后台跑完，不占新线程。
            when (err) {
                is java.util.concurrent.TimeoutException -> {
                    Log.w(TAG, "片头抽帧超时，放弃：${item.fileName}")
                    task.cancel(false)
                }
                is java.util.concurrent.ExecutionException ->
                    Log.d(TAG, "片头抽帧失败：${item.fileName} ${err.cause?.javaClass?.simpleName}")
                else -> Log.d(TAG, "片头抽帧失败：${item.fileName} ${err.javaClass.simpleName}")
            }
            null
        }
    }

    /**
     * 片头抽帧专用线程（唯一一个）。
     *
     * 见 [retrieveFromLocalFile] 的说明：一次只解一路，避免线程与解码器无上限累积。
     */
    /**
     * 网络数据源抽帧（[retrieveViaSource]）专用的线程池。
     *
     * 与 [headThread] 分开的理由见该方法的注释：单线程池会让第二个任务
     * 在队列里就把等待预算耗光。2 路即可覆盖 `REMOTE_THUMB_CONCURRENCY=2`，
     * 又不会因为线程无限增长而泄漏（上限固定）。
     */
    private val dsThread: java.util.concurrent.ThreadPoolExecutor by lazy {
        java.util.concurrent.ThreadPoolExecutor(
            2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(4),
            { r -> Thread(r, "thumb-ds").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
        ).apply { allowCoreThreadTimeOut(true) }
    }

    private val headThread: java.util.concurrent.ThreadPoolExecutor by lazy {
        java.util.concurrent.ThreadPoolExecutor(
            // 2026-12-10 K20 Pro 真机：1 线程时 REMOTE_THUMB_CONCURRENCY=2 的
            // 第二个任务在队列里就把 8s 等待预算耗光 —— 日志里 E01/E07、
            // E03/E05、E02/E08 成对同时「片头抽帧超时 9xxxms」，后者根本
            // 没开始执行。改为 2 路（与网络并发一致），泄漏上限仍固定为 2。
            2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
            // 队列要有限：2 路并发时一屏几十张若全排进来，等待预算仍会被
            // 排队吃光。队列满就让调用方直接拿到 RejectedExecutionException，
            // 本轮按无图处理，卡片等下一次滚到再请求（inflight 已去重）。
            java.util.concurrent.ArrayBlockingQueue(8),
            { r -> Thread(r, "thumb-head").apply { isDaemon = true } },
        ).apply {
            // **必须抛异常，不能静默丢**（`DiscardPolicy` 会让 `execute` 正常返回、
            // 任务永远不会跑，调用方的 `task.get` 只能干等到超时，白占一个等待预算）。
            // `AbortPolicy` 让调用方立刻知道「排不进去」，按无图处理即可。
            rejectedExecutionHandler = java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
        }
    }

    /**
     * 用 SMB 随机读数据源直接喂给系统解码器取帧（容器无关）。
     *
     * 为什么需要它：MP4/MOV 的 moov 索引经常写在文件尾部，只读片头永远拿不到画面。
     * 交给 MediaDataSource 后，解码器自己会跳到尾部读 moov、再跳回首个关键帧，
     * 我们只负责把每次随机读做快（1MB 预读窗口 + 句柄复用）。
     *
     * 预算 24MB 是硬上限：解码器偶发抽风时不能让它把整集拖下来。
     */
    private suspend fun retrieveViaSource(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        maxWidth: Int,
        // **7 → 18 秒**（2026-12-10 真机，K20 Pro 实测）。
        //
        // 这条路径是 MP4/MOV 的**唯一**出路：moov 索引常在文件尾部，
        // 解码器必须先跳到 1GB 文件的末尾读索引、再跳回来取帧，两次远距离
        // 随机读。7 秒时真机日志整批都是
        // `数据源抽帧超时 7000ms，放弃本轮`（一集都出不来）。
        // **18 → 38 秒**（2026-12-10 真机二次校准）。
        //
        // 18 秒时日志里 `数据源读取` 一条都没有 —— 说明任务根本没跑完，
        // 是「等不到」而不是「跑失败」。MP4 走本机回环 HTTP 时，MMR 要先拉 moov、
        // 再定位首个关键帧，1GB 的片子在 SMB 上确实要几十秒。
        // 38 秒仍在卡片 45 秒预算内（留 7 秒给收尾）。
        // 2026-12-10 K20 Pro 真机复核：此值当时仍是 18s，日志整批
        // `数据源抽帧超时 18000ms`；按上面已校准的结论改为 38s。
        timeoutMs: Long = 38_000L,
        variant: Int = 0,
        cueTimeUs: Long = -1L,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val ds = SmbMediaDataSource(server, item.uri)
        // **先建好句柄再交给 MMR**（见 SmbMediaDataSource.prepare 的说明）：
        // 建连放在这里，readAt 里就不会有「等全局预览锁 / 等别的文件连完」
        // 这种长耗时操作，也就不会把 MMR 的多线程读挡死。
        runCatching { ds.prepare() }
        // **不再每次 new Thread**（2026-12-10 全链路复查，与片头路径同源的泄漏）。
        //
        // 原来这里 `Thread({...}, "thumb-ds").start()` + `join(timeoutMs)`：
        // 超时后只 close 数据源，线程若卡在 MMR 的 native 调用里就永久存活，
        // 连同一个 SmbMediaDataSource、一份 SMB 句柄一起泄漏。
        // 一屏几十张卡连续超时，就是几十个永不退出的线程 —— 与
        // [retrieveFromLocalFile] 之前那版一模一样的问题，那边已经改成
        // 单线程池串行复用，这里照着做，泄漏上限固定为 1。
        // **优先走本机回环 HTTP**（2026-12-10 真机，MP4 在 SMB 数据源上必超时）。
        //
        // SmbMediaDataSource 的每次 readAt 都要过 SMB 句柄锁 + 1MB 预读窗口，
        // 解码器读 moov 时是「跳着读」的：尾部索引几十次小读、再回跳取帧，
        // 每次都触发新窗口 —— 18 秒都不够（真机整批 18000ms 超时）。
        // LocalStreamServer 把同一文件转成支持 Range 的 HTTP 流，走本机回环，
        // 重试/预读交给系统，实测能显著缩短（HTTP 层不用每次建 SMB 窗口）。
        // 万一服务起不来（端口占用等）再退回原来的数据源，行为不会变差。
        val loopbackUrl = runCatching {
            com.yaoahos.mypureplayer.playback.LocalStreamServer.urlForSmb(context, item, server)
        }.getOrNull()
        val task = java.util.concurrent.FutureTask<Unit>({
            val retriever = MediaMetadataRetriever()
            try {
                var bound = false
                if (loopbackUrl != null) {
                    bound = runCatching { retriever.setDataSource(loopbackUrl) }.isSuccess
                    if (!bound) Log.d(TAG, "回环地址绑定失败，退回 SMB 数据源")
                }
                if (!bound) retriever.setDataSource(ds)
                holder.set(
                    frameFrom(
                        context,
                        retriever,
                        item,
                        maxWidth,
                        nearStart = false,
                        fewProbes = true,
                        variant = variant,
                        cueTimeUs = cueTimeUs,
                    ),
                )
            } catch (t: Throwable) {
                Log.d(TAG, "数据源抽帧异常：${t.javaClass.simpleName} ${t.message}")
                failure.set(t)
            } finally {
                runCatching { retriever.release() }
                runCatching { ds.close() }
            }
        })
        // **不能用 headThread**（2026-12-10 真机回归修正）。
        //
        // headThread 是单线程池（队列 8）：把这条路径也塞进去之后，第二个任务
        // 在队列里干等前面那个跑完，而 `task.get(18s)` 的等待是**从提交时刻**算的
        // —— 队列里排 18 秒就已经超时了，任务压根没开始执行。
        // 真机表现：一屏 28 集全部「失败 18001ms」，`数据源读取` 日志一条都没有。
        //
        // 这里给它独立的小池（2 路），既保留「泄漏上限固定」的好处
        // （不再每张卡 new Thread），又不与片头路径互相排队。
        try {
            dsThread.execute(task)
        } catch (rej: java.util.concurrent.RejectedExecutionException) {
            Log.d(TAG, "数据源抽帧队列已满，本轮跳过：${item.fileName}")
            runCatching { ds.close() }
            return@withContext null
        }
        // 超时只影响本轮的等待，任务本身仍会在池里跑完并自己释放资源
        runCatching { task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        if (!task.isDone) {
            Log.w(TAG, "数据源抽帧超时 ${timeoutMs}ms，放弃本轮：${item.fileName}")
            // close 后 readAt 直接返回 EOF，把还卡在网络读上的那一路放出来
            runCatching { ds.close() }
        }
        Log.d(TAG, "数据源读取 ${ds.bytesRead / 1024}KB ${item.fileName}")
        holder.get() ?: (failure.get() as? java.io.IOException)?.let { throw it }
    }

    /**
     * 按缩略图目标宽度取帧（2026-12-10 真机修复 GC 风暴）。
     *
     * `getFrameAtTime` 对 4K 片源返回**原尺寸** Bitmap：3840×1920 ARGB_8888 一张
     * 29.5MB，外加解码器内部一帧 YUV（约 12MB）。多路并发各取各的帧，瞬时堆
     * 分配过百 MB，`HeapTaskDaemon` 跑满 CPU，其它线程全部卡在
     * `WaitForGcToComplete` —— 真机线程栈实锤（`kill -3` trace）：解码线程在
     * `TrackCollector.sampleData` 分配数组时死等 GC 7 秒，表现就是「缩略图
     * 不再新增」。`getScaledFrameAtTime`（API 27+）让解码输出直接落到目标
     * 尺寸，单帧堆占用从 ~40MB 降到 <1MB；API 27 以下退回原调用。
     */
    private fun scaledFrameAt(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        maxWidth: Int,
    ): Bitmap? {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            // 旋转 90/270 的视频显示宽高互换
            val srcW = if (rotation == 90 || rotation == 270) h else w
            val srcH = if (rotation == 90 || rotation == 270) w else h
            if (srcW > 0 && srcH > 0) {
                val dstW = minOf(maxWidth, srcW).coerceAtLeast(1)
                val dstH = (srcH.toLong() * dstW / srcW).toInt().coerceAtLeast(1)
                return runCatching {
                    retriever.getScaledFrameAtTime(timeUs, option, dstW, dstH)
                }.getOrNull()
            }
        }
        return runCatching { retriever.getFrameAtTime(timeUs, option) }.getOrNull()
    }

    /** 从已设置数据源的 Retriever 里挑一个合适的时间点取帧，并统一裁剪成 16:9 */
    private fun bitmapFromRetriever(
        retriever: MediaMetadataRetriever,
        maxWidth: Int,
        nearStart: Boolean = false,
        // 网络源每多试一个时间点就要多一次 seek + 续读（实测每集 3MB 左右），
        // 只留「片长 10%」和「第一帧」两次，把失败尝试的流量省下来。
        fewProbes: Boolean = false,
        extraDepth: Int = 0,
        /** 0 = 自动挑选；1..5 = 用户手动换图时相对自动档 +30s 的偏移档 */
        variant: Int = 0,
        /** Cues 定位到的正片关键帧时间（微秒），>=0 时优先用它取帧 */
        cueTimeUs: Long = -1L,
    ): Bitmap? {
        val durationMs = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }.getOrNull() ?: 0L

        val primaryUs = if (durationMs > 8_000L) {
            (durationMs * 1_000L / 10L).coerceIn(3_000_000L, 30_000_000L)
        } else {
            0L
        }
        val times = when {
            // Cues 命中：用索引定位到的正片关键帧时间取帧。
            //
            // **分两种数据源，行为必须不同**（2026-12-06 的关键修正）：
            //
            // ① 完整数据源（retrieveViaSource）：cueTimeUs 是原文件里的绝对时刻，
            //    按它 seek 一次就能落到正片，后面的 +2/+5/+10s 是邻近兜底，合理。
            //
            // ② 本地片段（ProbeFile，nearStart 语义）：调用方传进来的 cueTimeUs 是
            //    **片段内的基准**，零值表示"片段时间轴已归零、从 0 开始"。此时片段
            //    实际只有 1~5 秒长，再按 cueTimeUs+2s/+5s/+10s 去取，全部越界，
            //    getFrameAtTime 返回 null。1917 那四集"所有时间点取帧均失败"就是这样：
            //    片段时长 1.1 秒，却拿 0/2/5/10 秒去取，只有 0 秒有效 —— 而 0 秒是
            //    片头黑场（ffmpeg 验证亮度 0.0，第 3 秒才 48.0），被判不可用后整条失败。
            //
            // 所以：片段模式一律按**段落时长比例**挑点，绝不用绝对秒数偏移。
            // 判定用 nearStart —— 调用方在片段归零成功时传 true（见 retrieveFromLocalFile
            // 的调用点），仅在"未归零"时才依赖 cueTimeUs 的绝对时间。
            // K20 Pro 真机（2026-12-10）：这个分支的 4 个点里 0s 常是黑场/台标，
            // 每次 probe 都要 seek+解码，顺序把 0s 放首位会白跑一趟。改为
            // 2s/5s 优先（WEB-DL 关键帧约每 0.8 秒一个，稳定命中正片），
            // 0s/10s 退为兜底，命中即 break，省掉 1~2 次昂贵 probe。
            cueTimeUs >= 0L && !nearStart -> longArrayOf(
                cueTimeUs + 2_000_000L,
                cueTimeUs + 5_000_000L,
                cueTimeUs,
                cueTimeUs + 10_000_000L,
            )
            // 片段且带基准：从基准往后按比例铺开，全部夹在片段时长内
            cueTimeUs >= 0L -> {
                val spanUs = (durationMs * 1_000L).coerceAtLeast(0L)
                longArrayOf(
                    cueTimeUs,
                    (spanUs * 0.45).toLong(),
                    (spanUs * 0.25).toLong(),
                    (spanUs * 0.70).toLong(),
                    0L,
                ).filter { it in 0..spanUs }.distinct().toLongArray()
            }
            // 用户点过「重置缩略图」：以自动挑选取过的那个时间点为基准往后推，每档 +30 秒。
            // 30 秒足够跨过一个镜头、甚至换了场景，换图看得出区别；12 秒时同一场戏里
            // 往往只是人物挪了半步，用户会觉得「点了没变化」。相邻档也不会落在同一关键帧上。
            // 五档合计最多推到 2.5 分钟处，SMB 仍只读片头附近，不会变成深处的随机读。
            // 旧实现按片长的 30%/45%/60%/75%/90% 取，一集剧要跳到十几分钟处，每次都是
            // 一次深处的随机读，几 MB 到十几 MB 全花在换一张封面上（用户反馈「太费流量」）。
            // 每档再带一个 +5s 的邻近点，避开转场与纯色画面；短片按片长一半兜底。
            variant > 0 -> {
                val step = 30_000_000L
                val center = (primaryUs + step * variant)
                    .coerceAtMost(if (durationMs > 0L) durationMs * 500L else Long.MAX_VALUE)
                    .coerceAtLeast(1_000_000L)
                val near = 5_000_000L
                longArrayOf(center, center + near, (center - near).coerceAtLeast(1_000_000L))
            }
            // 片头文件是被截断的前若干 MB：只能取片头几秒的画面，
            // 按「片长 10%」去取必然落在文件之外，所有时间点都会失败。
            // 顺序很关键：先试 3 秒、5 秒（越过黑场与台标），最后才退回第一帧，
            // 避免片头黑场被当成「取到了画面」而直接返回一张黑图。
            //
            // extraDepth > 0 表示这是「前面都不合格、已往后补过数据」的轮次：
            // 补进去的是后续视频块，时间点也要跟着往后走，否则每轮都在重试同一批
            // 片头帧（旧实现就是这样：白闪/发亮的片头永远换不掉）。
            // 片头 / 片段文件：**时间点必须限定在容器实际时长之内**。
            //
            // 2026-12-06 的关键修正。此前这里固定给 15/10/5/2/0 秒，完全不看时长；
            // 而从 Cues 跳到 20 秒处切出来的片段，内部只覆盖 4~5 个 Cluster：
            //   1917（22.6GB / 4K HEVC DoVi）实测 Cluster Timecode =
            //   19728 / 20103 / 20354 / 20562 / 20854 ms
            // 第一个归零后，片段时间轴只剩 0 ~ 1126 ms —— **实际时长 1.1 秒**。
            // 于是 15s/10s/5s/2s 全部越界，MediaMetadataRetriever 直接返回 null，
            // 只有 0s 有效，而 0s 恰好是片头黑场（ffmpeg 验证亮度 0.0，第 3 秒才 48.0）。
            // 两条凑在一起，就成了「片段取帧无画面 → 三条兜底全灭 → 整屏占位胶片」。
            //
            // 这与文件大小毫无关系：40GB 和 22GB 的 Cluster 都是 1.5MB 量级、
            // 关键帧几 KB，差别只在片长。所以修法不是加大读量，而是让时间点
            // 跟着片段实际时长走。
            nearStart -> if (extraDepth <= 0) {
                // 片段可用时长（不足时按 0 保守处理）。
                val spanUs = (durationMs * 1_000L).coerceAtLeast(0L)
                // 在片段内按比例挑点：先取 55% 处（越过片头黑场/台标），
                // 再往前退到 30%、15%，最后才退回 0。
                // 比例点一律夹在 span 之内，越界点直接丢弃 —— 这正是原先的错处。
                // 实测（1917，40MB ≈ 12s，从 Cues 20s 处切，用 compactProbeHead 正确拼接）：
                //   0s  → RELIANCE logo
                //   2s  → DREAMWORKS logo
                //   4s  → 桥（**正片**）
                //   6s  → 桥塔
                //   8s  → 桥面与路灯（**正片**）
                //   10s → 又回到 logo（RELIANCE 重放）
                //
                // 结论：**正片夹在 logo 之间，不在末尾**。所以先取 40%/55%/70%
                // （4.8/6.6/8.4 秒，正好落在桥上），末尾 95% 只作兜底 ——
                // 之前反过来取 95% 优先，正好撞上 10 秒那次 logo 重放。
                fun at(fraction: Double) = (spanUs * fraction).toLong()
                longArrayOf(
                    at(0.40), at(0.55), at(0.70), at(0.30), at(0.95), 0L,
                ).filter { it in 0..spanUs }.distinct().toLongArray()
            } else {
                // 已经续读过数据：时长变长了但 retriever 的 Duration 未刷新，
                // 仍按比例取，并额外往前推一档。
                val spanUs = (durationMs * 1_000L).coerceAtLeast(1L)
                fun at(fraction: Double) = (spanUs * fraction).toLong()
                longArrayOf(at(0.85), at(0.70), at(0.95), at(0.55), at(0.35), 0L)
                    .filter { it in 0..spanUs }.distinct().toLongArray()
            }
            // 完整数据源：先取片长 10%（3~30 秒），片头黑场时再往后跳，最后才退回第一帧
            fewProbes -> longArrayOf(primaryUs, primaryUs + 30_000_000L, primaryUs + 90_000_000L, 6_000_000L, 0L)
            // 多给两个「往后跳」的点：10% 处可能正好是转场/淡入淡出的纯色帧，
            // 这时与它相距 20 秒、40 秒的位置大概率已经进入正片。
            else -> longArrayOf(primaryUs, primaryUs + 20_000_000L, primaryUs + 40_000_000L, 1_500_000L, -1L)
        }
        var raw: Bitmap? = null
        // 全都不合格时的兜底：以前留「第一张不合格帧」（常是黑场），
        // 现在留「信息量最大」的那张 —— 转场中间的低对比帧也比纯黑能看。
        var fallback: Bitmap? = null
        var fallbackScore = Int.MIN_VALUE
        for (timeUs in times) {
            val tProbe = System.currentTimeMillis()
            val frame = runCatching {
                scaledFrameAt(retriever, timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth)
            }.getOrNull()
            Log.d(
                "MPPclip",
                "probe ${timeUs / 1_000_000}s " +
                    "${System.currentTimeMillis() - tProbe}ms ok=${frame != null}",
            )
            if (frame == null) continue
            // 两套判据必须在这里统一，否则会互相拆台（2026-12-11 K20 Pro 真机）：
            //   · frameScore 看「中心区域、亮点占比 >1%」，片头 2s 的暗场也能 >=0；
            //   · 函数末尾的 isNearlyBlank 看「全图均值 <20」，又把它判为空。
            // 旧实现循环里只看 frameScore 就 break，末尾再被 isNearlyBlank 丢弃，
            // 而 5s/10s 的正片点根本没机会尝试 —— 同目录 8 集里 2 集始终无封面。
            // 现在判空帧既不选为 raw 也不留作 fallback，直接回收、继续下一个点。
            val blank = isNearlyBlank(frame)
            val score = frameScore(frame)
            if (score >= 0 && !blank) {
                raw = frame
                break
            }
            if (!blank && score > fallbackScore) {
                fallback?.recycle()
                fallback = frame
                fallbackScore = score
            } else {
                frame.recycle()
            }
        }
        if (raw == null) raw = fallback ?: runCatching { scaledFrameAt(retriever, 0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth) }.getOrNull()
        if (raw == null) {
            Log.w(TAG, "所有时间点取帧均失败")
            return null
        }

        val ratio = maxWidth.toFloat() / raw.width
        val bitmap = if (ratio < 1f) {
            Bitmap.createScaledBitmap(
                raw,
                maxWidth,
                (raw.height * ratio).toInt().coerceAtLeast(1),
                true,
            ).also { if (it !== raw) raw.recycle() }
        } else {
            raw
        }

        // **交出去之前，用与落盘一致的判据复核一遍**（2026-12-09 修复死循环）。
        //
        // 这里曾经直接 `return cropCover16x9(bitmap)`，把「评分不合格但作兜底保留」
        // 的那张（`fallback`）也交出去。而 [load] / [prefetch] 在落盘前会用
        // [isNearlyBlank] 复核，两者判据不同：
        //
        //   · `frameScore` 认为「黑底 + 白字片头卡」不该算黑场（用户看得懂），
        //     但在所有候选都不合格时，它仍会把这张当 `fallback` **返回**；
        //   · `isNearlyBlank` 按「均值 < 20」判它是空白，直接丢弃、不写盘。
        //
        // 结果是：每次进目录都抽到同一张（候选时间点固定）→ 每次都被丢弃 →
        // 磁盘上永远没有这张图，用户看到的就是「第一次没生成，以后再也没有」。
        // 现在在这里就拦住：判为空白就当作「这一轮没取到画面」返回 null，
        // 上层会按失败/换档处理（`recordFailure` 累计、`scheduleQuietRetry` 退避重试、
        // 用户点「重置缩略图」换下一档时间点），而不是把注定被丢的图反复交出去。
        //
        // 注意判的是**裁剪前**的完整画面：竖屏录屏的内容可能只在顶部，
        // 裁完再判会把好好的录屏当成纯白条（2026-12-09 实测的第二个坑）。
        if (isNearlyBlank(bitmap)) {
            Log.w(TAG, "取到的帧判为空白，本轮按无画面处理")
            runCatching { bitmap.recycle() }
            return null
        }

        return cropCover16x9(bitmap)
    }

    /**
     * 给一帧打分：负数表示「不适合当封面」，非负数是信息量（越大越有内容）。
     *
     * 三类要在抽帧阶段就排除的画面：
     *  1) 纯黑场 / 片头黑场 —— 不能用「平均亮度」判（黑底白字的标题卡平均亮度也低），
     *     改看「亮点占比」：亮度 > 40 的采样点不足 1% 才算黑场；
     *  2) 白闪 / 淡入淡出的白场 —— 转场最典型的「白色遮罩」，以前只判黑不判白，
     *     于是被当成正常画面存成封面。这里要求 92% 以上采样点亮度 > 240 才算白场；
     *  3) 近乎纯色的低信息帧（转场中段、渐变过渡）—— 用亮度方差判断，
     *     方差低于 12 基本就是一块单色。
     * 黑底白字 / 白底黑字的标题卡因为有大量反差像素，方差很大，能正常通过。
     */
    private fun frameScore(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return -1
        // 只采中心区域，跳过四周 10%（借 NextPlayer 的 isSolidColor 做法）：
        // 2.35:1 电影装在 16:9 容器里的上下信箱黑边会把方差和亮点占比拉低，
        // 一个正常镜头可能被误判成黑场然后被丢弃。
        val insetX = w / 10
        val insetY = h / 10
        val startX = insetX
        val endX = (w - insetX).coerceAtLeast(startX + 1)
        val startY = insetY
        val endY = (h - insetY).coerceAtLeast(startY + 1)
        val stepX = ((endX - startX) / 32).coerceAtLeast(1)
        val stepY = ((endY - startY) / 32).coerceAtLeast(1)
        var bright = 0
        var white = 0
        var total = 0
        var sum = 0L
        var sumSq = 0L
        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                val p = bitmap.getPixel(x, y)
                val luma = (
                    ((p shr 16) and 0xFF) * 299 +
                        ((p shr 8) and 0xFF) * 587 +
                        (p and 0xFF) * 114
                    ) / 1000
                if (luma > 40) bright++
                if (luma > 240) white++
                sum += luma
                sumSq += luma.toLong() * luma
                total++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return -1
        // 亮度下限从「1% 像素高于 40」放宽到「0.3%」（2026-12-06）。
        //
        // 原判据把「黑底 + 白字」的片头 logo（MGM 狮子、RELIANCE、ACCESS 这类）
        // 一律判成黑场，于是多帧解码虽然拿到了正确的帧，还是被丢弃，
        // 最后退回取帧器拿到一张更差的图。而 black-background logo 是有内容的
        // 画面，用户完全看得懂，不该和纯黑场同罪。
        // 「纯黑场」的特征是几乎**没有**亮像素（<0.05%），与 logo 差一个量级。
        if (bright * 1000L < total * 3L) return -1
        if (white * 100 >= total * 78) return -1
        val mean = (sum / total).toInt()
        val variance = (sumSq / total - mean.toLong() * mean).toInt()
        if (variance < 120) return -1
        // 发亮的过曝帧：整体亮度很高、几乎没有细节（白闪前后、淡入淡出的白场）。
        // 只判「纯白」不够 —— 淡出到一半的画面只有七成像素是纯白，依然刺眼。
        // 有细节的亮场景（雪景、白墙+字幕）方差远大于 2000，不会被误杀。
        if (mean >= 200 && variance < 2_000) return -1
        return variance
    }

    /** 这一帧是否不能当封面（黑场 / 白闪 / 纯色） */
    private fun isUnusableFrame(bitmap: Bitmap): Boolean = frameScore(bitmap) < 0

    /** 抽样平均亮度（0~255），16×16 个采样点，够用且几乎不耗时 */
    private fun averageLuma(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0
        var sum = 0L
        var count = 0
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bitmap.getPixel(x, y)
                sum += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return 0
        return (sum / (count * 3L)).toInt()
    }

    /**
     * 把 content:// 解析成磁盘上的真实路径。
     * 有真实路径时抽帧几乎不会出错，也免得 Retriever 在 provider 上等句柄。
     */
    private fun localFilePath(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        if (uri.scheme != "content") return null
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() && File(it).canRead() }
    }

    /**
     * 本地 MediaStore 视频的系统缩略图。
     *
     * 媒体库在扫描视频时就已经生成好了一张图，取它比自己解析容器快一个数量级；
     * 更重要的是，content:// 交给 MediaMetadataRetriever 有时会一直卡在索引上，
     * 这里先拿现成的，拿不到再退回抽帧。
     */
    private fun mediaStoreThumbnail(context: Context, item: VideoItem, maxWidth: Int): Bitmap? {
        val uri = runCatching { Uri.parse(item.uri) }.getOrNull() ?: return null
        if (uri.scheme != "content") return null
        return thumbnailFromUri(context, uri, maxWidth)
    }

    /** 从 content:// 视频取系统缩略图并裁成卡片比例；失败返回 null */
    private fun thumbnailFromUri(context: Context, uri: Uri, maxWidth: Int): Bitmap? {
        val resolver = context.contentResolver
        val bitmap = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // 按竖屏上限取图：传 16:9 尺寸时 provider 会先裁掉竖屏画面的上下，
                // 录屏的内容在顶部，裁完只剩一片纯白（2026-12-09 实测）。
                // 取回完整画面后由 cropCover16x9 按内容挑一段。
                resolver.loadThumbnail(uri, android.util.Size(maxWidth, maxWidth * 2), null)
            } else {
                @Suppress("DEPRECATION")
                MediaStore.Video.Thumbnails.getThumbnail(
                    resolver,
                    ContentUris.parseId(uri),
                    MediaStore.Video.Thumbnails.MINI_KIND,
                    null,
                )
            }
        }.getOrNull() ?: return null
        val scaled = if (bitmap.width > maxWidth) {
            runCatching {
                Bitmap.createScaledBitmap(
                    bitmap,
                    maxWidth,
                    (bitmap.height * (maxWidth.toFloat() / bitmap.width)).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== bitmap) bitmap.recycle() }
            }.getOrDefault(bitmap)
        } else {
            bitmap
        }
        // 保留完整画面供 isNearlyBlank 判定；裁剪交给调用方在判空之后做
        return scaled
    }

    /** 按真实路径查媒体库行号，再取那一行的系统缩略图 */
    private fun systemThumbnailByPath(context: Context, path: String, maxWidth: Int): Bitmap? {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val id = runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Video.Media._ID),
                "${MediaStore.Video.Media.DATA} = ?",
                arrayOf(path),
                null,
            )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
        }.getOrNull() ?: return null
        return thumbnailFromUri(context, ContentUris.withAppendedId(collection, id), maxWidth)
    }

    /**
     * 判断一张封面是否「无效」：缩到 16×9 后同时看**亮度极差**与**平均亮度**。
     *
     * 为什么不能只看极差：一部暗调影片（夜戏、黑底字幕卡）全画面亮度都在 10~30 之间，
     * 极差可能只有 10 出头 —— 只判 `max-min<12` 会把它**当成正常封面存下来**，
     * 用户看到的是一张几乎全黑的卡片，还清不掉（磁盘命中直接返回）。
     * 这正是「Download 里几部片缩略图一直是黑的」：那些图不是没生成，是被判合格后固化了。
     *
     * 两个判据取并集：
     *  - 极差 < 12：近纯色（白屏首帧、黑场片头、纯色卡）；
     *  - **平均亮度 < 20**：整体极暗，不管极差多大。
     *
     * 为什么平均亮度这一档不能带极差条件（2026-12-09 实测）：
     *   STARS-311 平均亮度 **1**、极差却有 **105** —— 画面是"黑底 + 黑底上一个亮点
     *   （字幕/高光）"，极差被那一个亮点拉得很高，但满屏是全黑。上一版加了
     *   `极差 < 40` 的与条件，正好被这个 105 挡掉，黑图照样被判合格存盘。
     *
     *   反例也验证过：DASS-819 视觉上像黑卡，实测平均亮度 **60**、78.5% 的像素
     *   ≥40，其实是正常的暗场景画面 —— 平均亮度这一档不会误杀它。
     *
     * 阈值取 20：实测两台正常片源分别是 40 与 60，两张黑图是 0 与 1，
     * 中间留足余量；暗调夜景片极少整屏平均低于 20（那已经接近肉眼全黑）。
     */
    private fun isNearlyBlank(bitmap: Bitmap): Boolean {
        val small = runCatching { Bitmap.createScaledBitmap(bitmap, 16, 9, false) }.getOrNull() ?: return false
        var min = 255
        var max = 0
        var sum = 0L
        var count = 0
        runCatching {
            for (y in 0 until small.height) {
                for (x in 0 until small.width) {
                    val p = small.getPixel(x, y)
                    val l = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    if (l < min) min = l
                    if (l > max) max = l
                    sum += l
                    count++
                }
            }
        }
        if (small !== bitmap) runCatching { small.recycle() }
        if (count <= 0) return false
        val range = max - min
        val mean = (sum / count).toInt()
        return range < 12 || mean < 20
    }

    /** 已经记过的失败特征，避免同一张卡来回滚动时重复写盘 */
    private val diagSeen = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 缩略图失败时留一行**可导出**的记录。
     *
     * 「某台设备上就是没有封面」这类问题没法远程看：用户不会一直连着电脑，logcat 只在
     * 缓冲区里转一圈就没了。这里写进 `files/logs/thumb.log`，跟着「更多 → 存储 →
     * 崩溃日志 → 导出」一起交出来，一眼能分出是没给媒体权限、系统没出图，还是解码失败。
     */
    private fun thumbDiag(context: Context, message: String) {
        val line = message.take(240)
        if (!diagSeen.add(line)) return
        if (diagSeen.size > 400) diagSeen.clear()
        runCatching {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            val f = File(dir, "thumb.log")
            if (f.length() > 128L * 1024) f.delete()
            val perm = if (Build.VERSION.SDK_INT >= 33) {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.READ_MEDIA_VIDEO,
                )
            } else {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.READ_EXTERNAL_STORAGE,
                )
            }
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            // 「所有文件访问」也记上：有的机型媒体权限给了、但路径不可读，
            // 表现为「系统图没有、抽帧也打不开文件」，只看媒体权限会误判。
            val allFiles = runCatching {
                android.os.Environment.isExternalStorageManager()
            }.getOrDefault(false)
            f.appendText(
                "$stamp media=${if (perm == 0) "granted" else "denied"} " +
                    "allfiles=$allFiles sdk=${Build.VERSION.SDK_INT} $line\n",
            )
        }
    }

    /** 本地文件在指定时间点取一帧，裁成卡片比例；失败返回 null */
    private fun localFrameAt(
        context: Context,
        item: VideoItem,
        timeUs: Long,
        maxWidth: Int,
        diag: (String) -> Unit = {},
    ): Bitmap? {
        // 数据源按可靠性排一遍再试：content:// 走 MediaStore（Android 10+ 首选），
        // 打不开就退回真实路径，路径也打不开再试原始串。机型差异很大 ——
        // 有的系统上 content:// 授权了但解码器打不开，有的反过来只有路径能读，
        // 只试一种就会出现「同一台设备其它视频都有图，这几个永远是图标」。
        val sources = ArrayList<Pair<String, Any>>(2)
        val uri = runCatching { Uri.parse(item.uri) }.getOrNull()
        if (uri != null && uri.scheme == "content") sources += "uri" to uri
        item.localPath?.takeIf { it.isNotBlank() }?.let { sources += "path" to it }
        if (uri != null && uri.scheme != "content" && item.uri.isNotBlank()) {
            sources += "raw" to item.uri
        }
        if (sources.isEmpty()) {
            diag("no-source")
            return null
        }

        var frame: Bitmap? = null
        for ((kind, source) in sources) {
            val retriever = android.media.MediaMetadataRetriever()
            // 两步分开 catch：不同机型失败的环节不一样（权限不足卡在 setDataSource，
            // 解码器不支持卡在 getFrameAtTime），日志里要能看出是哪一步。
            val opened = runCatching {
                if (source is Uri) retriever.setDataSource(context, source)
                else retriever.setDataSource(source as String)
            }
            if (opened.isFailure) {
                opened.exceptionOrNull()?.let { diag("$kind open ${it.javaClass.simpleName}: ${it.message}") }
                runCatching { retriever.release() }
                continue
            }
            frame = runCatching {
                scaledFrameAt(retriever, timeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth)
            }.onFailure { diag("$kind frame ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
            if (frame == null) {
                // 关键帧解不出来（10bit / 特殊封装）时，按最接近的时间点再解一次：
                // 慢一些，但只在「本来就没有封面」的路径上跑。
                frame = runCatching {
                    scaledFrameAt(retriever, timeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST, maxWidth)
                }.onFailure { diag("$kind closest ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
            }
            runCatching { retriever.release() }
            if (frame != null) break
        }
        if (frame == null) return null
        val scaled = if (frame.width > maxWidth) {
            runCatching {
                Bitmap.createScaledBitmap(
                    frame,
                    maxWidth,
                    (frame.height * (maxWidth.toFloat() / frame.width)).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== frame) frame.recycle() }
            }.getOrDefault(frame)
        } else {
            frame
        }
        // 不在这里裁：判空要基于完整画面（竖屏录屏裁成 16:9 后只剩中间纯白）
        return scaled
    }

    /**
     * 本地视频自行抽一帧当封面。
     *
     * 只用于「系统封面不存在」或「系统封面是整张纯色」的场合 —— 刚录完/刚拷进来的文件
     * 还没被媒体库出图，录屏的首帧又常是白屏或黑场。取 10% 处（上限 10 秒）而不是首帧，
     * 同一段素材抽出来的画面才稳定；取不到再退到 1/3、2/3 处各试一次，很短的文件
     * 10% 可能正好落在过渡帧上。
     *
     * 抽到纯色帧就丢掉继续试，全都纯色才算失败（返回 null，界面退回图标）。
     */
    private fun localFrameFor(
        context: Context,
        item: VideoItem,
        maxWidth: Int,
        /** 与网络侧同一档位规则：每点一次「重置缩略图」往后推 30 秒。 */
        variant: Int = 0,
        diag: (String) -> Unit = {},
    ): Bitmap? {
        val duration = item.durationMs.takeIf { it > 0L }
            ?: cachedDuration(context, item).takeIf { it > 0L }
            ?: 0L
        // 重置后把候选点整体后移，确保每次换到不同画面；上限片长一半，防止越界
        //
        // **时长未知时不能用偏移**（2026-12-09 修正）：新录/新拷的本地文件常常还没
        // 写进 `.dur`，`duration` 为 0，原来的 `if (variant > 0 && duration > 0L)`
        // 会让 offset 恒为 0 —— 用户点「重置缩略图」每次都取同一批时间点，画面纹丝不动，
        // 看着就像按钮坏了。这种情况改为「按档位递增固定的绝对时间点」：
        //   variant 1 → 从 30s 起取，2 → 60s，…… 至少能换到不同位置。
        val offset = when {
            variant <= 0 -> 0L
            duration > 0L -> minOf(30_000L * variant, duration / 2)
            else -> 30_000L * variant
        }
        val candidates = LinkedHashSet<Long>()
        if (duration > 0L) {
            candidates += (duration / 10).coerceIn(300L, minOf(10_000L, duration))
            candidates += (duration / 3).coerceAtLeast(0L)
            candidates += (duration * 2 / 3).coerceAtLeast(0L)
        } else if (offset > 0L) {
            // 时长未知 + 换图档：直接取档位对应的绝对秒数，并给前后各留一个邻近点
            candidates += offset
            candidates += offset + 5_000L
            candidates += (offset - 5_000L).coerceAtLeast(0L)
        } else {
            candidates += 1_000L
            candidates += 5_000L
        }
        for (baseMs in candidates) {
            // 时长未知时不要 coerceAtMost(0) 把候选点压成 0
            val ms = if (duration > 0L) (baseMs + offset).coerceAtMost(duration) else baseMs
            val frame = localFrameAt(context, item, ms * 1_000L, maxWidth, diag) ?: continue
            if (!isNearlyBlank(frame)) {
                Log.i(TAG, "本地抽帧生成封面 位置=${ms}ms")
                // 判空之后才裁成卡片比例，理由同上（竖屏画面的内容可能只在顶部）
                return cropCover16x9(frame)
            }
            runCatching { frame.recycle() }
        }
        return null
    }

    /**
     * 删除进回收站 / 移入保险箱之前，先把「系统那张封面」落到缓存。
     *
     * 本地视频的封面本来就来自 MediaStore（[mediaStoreThumbnail]），而回收站与保险箱的文件
     * 会被搬到应用私有目录，MediaStore 那一行随即消失 —— 之后再想取系统图已经没有了，
     * 只能对着一个 `.trash` 随机名文件重新解容器抽帧（慢，而且清空缩略图后基本补不回来）。
     *
     * 所以在搬运之前调这里：缓存已有就什么都不做；没有就取系统缩略图（几十毫秒，
     * 不抽帧），实在没有才退回 `ThumbnailUtils` 对本地文件取一帧。写进原路径的 key 之后，
     * [moveCacheKey] 会把这张图顺路搬到回收站/保险箱的新 key 下。
     */
    suspend fun warmLocalCover(context: Context, localPath: String) = withContext(Dispatchers.IO) {
        if (localPath.isBlank()) return@withContext
        val app = context.applicationContext
        val key = keyOfStable(localPath)
        val dst = cachedFile(app, key)
        if (dst.exists() && dst.length() > 0L) return@withContext
        val bitmap = systemThumbnailByPath(app, localPath, MAX_WIDTH_LOCAL)
            ?: runCatching {
                @Suppress("DEPRECATION")
                android.media.ThumbnailUtils.createVideoThumbnail(
                    localPath,
                    MediaStore.Video.Thumbnails.MINI_KIND,
                )
            }.getOrNull()
            ?: return@withContext
        val cover = runCatching {
            if (bitmap.width > MAX_WIDTH_LOCAL) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    MAX_WIDTH_LOCAL,
                    (bitmap.height * (MAX_WIDTH_LOCAL.toFloat() / bitmap.width)).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== bitmap) bitmap.recycle() }
            } else {
                bitmap
            }
        }.getOrNull() ?: return@withContext
        // systemThumbnailByPath 现在返回完整画面，落盘前仍按卡片比例裁一次
        val cardCover = cropCover16x9(cover)
        runCatching {
            dst.parentFile?.mkdirs()
            FileOutputStream(dst).use { out ->
                cardCover.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY_LOCAL, out)
            }
            Log.d(TAG, "搬运前预取系统封面 $localPath")
        }
        memory.put(key, cardCover)
    }

    /** NAS 上常见的「视频名.jpg / .png / .webp」封面，命中后直接缓存，不再抽帧 */    private suspend fun loadRemoteSidecar(
        context: Context,
        item: VideoItem,
        server: SmbServer,
        key: String,
        cacheFile: File,
        maxWidth: Int,
        quick: Boolean = false,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val fileName = item.fileName
        val base = fileName.substringBeforeLast('.').ifBlank { return@withContext null }
        val folder = item.uri.substringBeforeLast('/')

        // 回退顺序参考开源播放器 Next Player 的 thumbnail 策略：
        // 同名图片边车 → 群晖 @eaDir 预生成图 → 抽帧。
        //
        // 之前只试 `@eaDir/$base`（不带扩展名）一个固定名字，真机上 12 张卡 9 张
        // 落回灰色占位；群晖的 @eaDir 子目录实际用完整文件名（含扩展名）建目录，
        // 以及 SYNOPHOTO_THUMB_VIDEO_S/M 多档，单一候选命中率太低。
        // 候选并发探测，总耗时≈最慢的一次往返，不会变成 6 次串行 SMB 往返。
        val candidates = buildList {
            // 1) 同名图片边车（Infuse / Kodi / nPlayer 通用约定）
            for (ext in listOf("jpg", "jpeg", "png")) add("$folder/$base.$ext")
            // 2) 群晖 @eaDir：目录名是完整文件名，缩略图有 S/M 两档
            add("$folder/@eaDir/$fileName/SYNOPHOTO_THUMB_VIDEO_M.jpg")
            add("$folder/@eaDir/$fileName/SYNOPHOTO_THUMB_VIDEO_S.jpg")
            // 3) 兼容不带扩展名的目录名（旧版群晖 / 部分第三方 NAS）
            add("$folder/@eaDir/$base/SYNOPHOTO_THUMB_VIDEO_M.jpg")
            add("$folder/@eaDir/$base/SYNOPHOTO_THUMB_VIDEO_S.jpg")
        }
        val probeList = if (quick) {
            // 首屏只并发前三个：同名 jpg + 群晖 M 档（完整名 / 裸名），
            // 这三个覆盖实测绝大多数 NAS；剩下的等进入完整通道再试。
            listOf(candidates[0], candidates[3], candidates[5])
        } else candidates

        val hits: List<Pair<String, ByteArray?>> = coroutineScope {
            probeList.map { url ->
                async(Dispatchers.IO) {
                    val bytes: ByteArray? = withTimeoutOrNull(if (quick) 2_000L else 2_500L) {
                        runCatching {
                            SmbClient.readHead(server, url, if (quick) 512 * 1024 else 2 * 1024 * 1024)
                        }.getOrNull()
                    }
                    url to bytes
                }
            }.awaitAll()
        }
        if (quick) {
            Log.d(TAG, "sidecar 探测 $fileName: ${hits.map { (u, b) -> "${u.substringAfterLast('/')}=${b?.size ?: 0}" }}")
        }
        for ((url, bytes) in hits) {
            if (bytes == null) continue
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            val scaled = runCatching {
                Bitmap.createScaledBitmap(
                    bitmap,
                    minOf(maxWidth, bitmap.width),
                    (bitmap.height * (minOf(maxWidth, bitmap.width).toFloat() / bitmap.width)).toInt().coerceAtLeast(1),
                    true,
                )
            }.getOrDefault(bitmap)
            val cropped = cropCover16x9(scaled)
            memory.put(key, cropped)
            Log.d(TAG, "sidecar 命中 ${url.substringAfterLast('/')} ${bytes.size}B $fileName")
            runCatching {
                cacheFile.parentFile?.mkdirs()
                FileOutputStream(cacheFile).use { it.write(bytes) }
            }
            return@withContext cropped
        }
        null
    }

    /**
     * 裁掉画面四周的黑边（letterbox / pillarbox）。
     *
     * 做法是在一张很小的缩略图上扫亮度包络，再把边界按比例映射回原图裁一刀 ——
     * 64 像素宽的探针几百个像素，比在大图上逐像素扫快两个数量级。
     *
     * 两条保护：
     * - 包络面积小于整图 30% 时**不裁**：说明这本来就是一场暗戏（夜景、黑场开头），
     *   硬裁会把画面放大到只剩一盏灯；
     * - 边界离整图边缘不足 2px 时也不裁：没有黑边可去，白建一张位图。
     *
     * 返回新位图时会把原图回收掉，所有权转移给调用方。
     */
    private fun trimLetterbox(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 32 || h < 32) return src
        val probeW = 64
        val probeH = (h.toLong() * probeW / w).toInt().coerceIn(16, 256)
        val probe = runCatching { Bitmap.createScaledBitmap(src, probeW, probeH, false) }
            .getOrNull() ?: return src
        val px = IntArray(probeW * probeH)
        runCatching { probe.getPixels(px, 0, probeW, 0, 0, probeW, probeH) }
        probe.recycle()
        var minX = probeW
        var minY = probeH
        var maxX = -1
        var maxY = -1
        for (y in 0 until probeH) {
            val row = y * probeW
            for (x in 0 until probeW) {
                val c = px[row + x]
                val sum = ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                // 阈值压得很低：limited range 的黑边是 (16,16,16)，纯黑是 0，
                // 只要比"黑"亮一点点就算画面
                if (sum > 36) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return src
        val boxArea = (maxX - minX + 1).toLong() * (maxY - minY + 1)
        if (boxArea * 100 < probeW.toLong() * probeH * 30) return src
        val left = minX.toFloat() / probeW * w
        val top = minY.toFloat() / probeH * h
        val right = (maxX + 1).toFloat() / probeW * w
        val bottom = (maxY + 1).toFloat() / probeH * h
        val x = left.toInt().coerceIn(0, w - 1)
        val y = top.toInt().coerceIn(0, h - 1)
        val rectW = (right.toInt() - x).coerceIn(1, w - x)
        val rectH = (bottom.toInt() - y).coerceIn(1, h - y)
        if (rectW >= w - 2 && rectH >= h - 2) return src
        val out = runCatching { Bitmap.createBitmap(src, x, y, rectW, rectH) }.getOrNull() ?: return src
        if (out !== src) runCatching { src.recycle() }
        return out
    }

    /**
     * 竖屏画面裁 16:9 封面：不取正中，而是取「细节最多」的一段。
     *
     * 录屏的内容往往集中在顶部（状态栏、文件夹图标），正中是纯白；固定居中裁切会
     * 得到一张看起来像没图的白卡。做法是在 32px 宽的小图上逐行算亮度方差，用滑动
     * 窗口找出 16:9 高度内方差总和最大的起点，再按比例映射回原图。
     * 普通竖屏视频（主要拍摄对象在中间）仍会选中中间那一段。
     */
    private fun cropCover16x9(src: Bitmap): Bitmap {
        val targetRatio = 16f / 9f
        if (src.width.toFloat() / src.height >= targetRatio) return centerCrop16x9(src)
        val probeW = 32
        val probeH = (src.height.toLong() * probeW / src.width).toInt().coerceIn(16, 256)
        val probe = runCatching { Bitmap.createScaledBitmap(src, probeW, probeH, false) }.getOrNull()
            ?: return centerCrop16x9(src)
        val px = IntArray(probeW * probeH)
        val ok = runCatching { probe.getPixels(px, 0, probeW, 0, 0, probeW, probeH) }.isSuccess
        runCatching { probe.recycle() }
        if (!ok) return centerCrop16x9(src)
        // 每行的亮度方差：纯色行 0，有文字/图标的行明显高
        val scores = FloatArray(probeH)
        for (y in 0 until probeH) {
            var sum = 0L
            var sumSq = 0L
            for (x in 0 until probeW) {
                val c = px[y * probeW + x]
                val l = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000L
                sum += l
                sumSq += l * l
            }
            val mean = sum.toFloat() / probeW
            scores[y] = (sumSq.toFloat() / probeW - mean * mean).coerceAtLeast(0f)
        }
        val window = (probeW / targetRatio).toInt().coerceIn(1, probeH)
        var bestStart = 0
        var bestScore = -1f
        var running = 0f
        for (y in 0 until probeH) {
            running += scores[y]
            if (y >= window) running -= scores[y - window]
            if (y >= window - 1 && running > bestScore) {
                bestScore = running
                bestStart = y - window + 1
            }
        }
        // 全是纯色时没有"内容最多"，退回正中裁切
        if (bestScore <= 0.01f) return centerCrop16x9(src)
        val cropH = (src.width / targetRatio).toInt().coerceIn(1, src.height)
        val top = (bestStart.toFloat() / probeH * src.height).toInt().coerceIn(0, src.height - cropH)
        val out = runCatching { Bitmap.createBitmap(src, 0, top, src.width, cropH) }.getOrNull()
            ?: return centerCrop16x9(src)
        if (out !== src) runCatching { src.recycle() }
        return out
    }

    private fun centerCrop16x9(src: Bitmap): Bitmap {
        val targetRatio = 16f / 9f
        val ratio = src.width.toFloat() / src.height
        if (ratio > targetRatio) {
            val w = (src.height * targetRatio).toInt()
            val x = (src.width - w) / 2
            val out = Bitmap.createBitmap(src, x, 0, w, src.height)
            if (out !== src) src.recycle()
            return out
        } else if (ratio < targetRatio) {
            val h = (src.width / targetRatio).toInt()
            if (h <= 0) return src
            val y = (src.height - h) / 2
            val out = Bitmap.createBitmap(src, 0, y, src.width, h)
            if (out !== src) src.recycle()
            return out
        }
        return src
    }

    private fun decodeSampled(file: File, maxWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    /**
     * 把位图压成 JPEG 落盘，不参与调用方时序。
     *
     * 压缩单张 640px 要 8~15ms，原来压在「返回位图给界面」之前，等于每张卡都晚
     * 十几毫秒才出图；首次进一个目录十几张就是两百毫秒的差距。位图已经进内存缓存，
     * 落盘纯属为下次启动留缓存，没有理由让界面等它。
     * 写临时文件再改名，避免进程被杀时留下半张图。
     */
    private fun persistAsync(file: File, bitmap: Bitmap, quality: Int) {
        workScope.launch {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
                try {
                    FileOutputStream(tmp).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    }
                    if (!tmp.renameTo(file)) tmp.delete()
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
        }
    }

    /**
     * 顺手刷新缓存文件的修改时间。
     *
     * [trimDiskCache] 按 lastModified 做 LRU，而「读取」默认不更新它（Android 挂载
     * 用的是 relatime/noatime）。不补这一下，天天看的封面反而是时间戳最老的，
     * 一旦缓存超限就先被删掉，下次进来又得重新生成。
     * 只在超过半天没更新时写一次，避免每次命中都产生一次元数据写。
     */
    private fun touchIfStale(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() < TOUCH_MIN_GAP_MS) return
        runCatching { file.setLastModified(now) }
    }

    private fun cacheDir(context: Context): File = File(context.cacheDir, CACHE_DIR)

    /** 某个 key 对应的磁盘封面文件（不论是否存在） */
    private fun cachedFile(context: Context, key: String): File =
        File(cacheDir(context), "$key.$CACHE_VERSION.jpg")

    /**
     * 缓存版本迁移只跑一次：清掉旧算法留下的黑屏/花屏缩略图。
     * 用 AtomicBoolean 而不是 `@Volatile var`：需要**原子地**「判没跑过 → 占位」，
     * 否则并发首帧会各跑一次全目录遍历。
     */
    private val cacheVersionChecked = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 缩略图磁盘缓存的 LRU 兜底。
     *
     * 每个视频会留下一个 .jpg（约 30~120KiB）和一个 .dur 文本，没有上限时长期使用
     * 会把 cacheDir 养成几百 MB：系统只在存储吃紧时才清理 cache，日常并不会，
     * 于是「设置-缓存占用」越滚越大。这里在进程启动第一次碰缩略图时按总大小淘汰，
     * 保留最近的图，删掉的只是可再生的数据，不影响任何用户内容。
     */
    private fun trimDiskCache(dir: File) {
        // 异步落盘留下的半成品（写到一半进程被杀）：直接清掉，别当作有效缓存
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".tmp")) runCatching { f.delete() }
        }
        // 淘汰对象是目录里**所有可再生的文件**，不再按后缀白名单挑。
        //
        // 过去只认 .jpg / .dur / .wh / probe- 这几种，于是抽帧用的 `clip-<md5>.bin`
        // 成了漏网之鱼：那是 4MB 一段的「头部 + 关键帧 Cluster」片段，取完帧会删，
        // 但进程被杀、任务被取消（清除缓存、切页面）时就留下来了，而且永远不参与淘汰。
        // 几百个视频走下来就是几个 GB，用户只看到「应用占用很大，却找不到地方清」。
        // 用黑名单更稳：新加的缓存产物默认就会被管理，不会再漏一代。
        val files = dir.listFiles()?.filter { f ->
            f.isFile &&
                !f.name.startsWith(".") &&      // `.v9` / `.nothumb-epoch-*` 这类版本标记
                f.name != PLAYED_FILE &&        // 「哪些网络视频播过」，不是缓存，删了封面要重找
                !f.name.contains(".nothumb")    // 判死标记只有几十字节，删掉只会让视频白重抽一次
        } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_CACHE_LIMIT) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_CACHE_LIMIT) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    /**
     * 缓存版本迁移与磁盘清理。
     *
     * **整体挪到后台线程**（2026-12-06）：这里面每一步都是目录遍历 ——
     * `trimDiskCache` 要 `listFiles()` 全目录再 `sumOf { it.length() }`（几百次 stat），
     * 判死标记清理与版本迁移又是两轮 `listFiles()`。
     *
     * 它原本由 [cached] 在**卡片首帧的同步路径**里触发，于是冷启动第一次显示封面时
     * 主线程要干几百次系统调用 —— 实测那一下就是首屏 79ms 慢帧（帧外 64.6ms）的一部分。
     *
     * 现在用 `cacheVersionChecked` 原子占位保证「只跑一次」，真正的活交给 workScope，
     * 调用方立刻返回。清理是惰性的、晚几秒完成没有副作用（它只删废弃产物）。
     */
    private fun ensureCacheVersion(context: Context) {
        if (!cacheVersionChecked.compareAndSet(false, true)) return
        val app = context.applicationContext
        // 让出一帧再动手：冷启动/进目录那一刻 IO 与解压都在抢，挪到下一个调度点
        workScope.launch {
            kotlinx.coroutines.delay(400)
            runCatching { migrateCache(app) }
        }
    }

    private fun migrateCache(context: Context) {
        runCatching {
            val dir = cacheDir(context)
            trimDiskCache(dir)

            // 判死标记单独一代，与 CACHE_VERSION 解耦。
            //
            // 抽帧链路整条换过之后（Media3 解复用 + 压缩头部 + 改写长度/时长），
            // 之前那些「连续两次取不出画面」绝大多数是旧路径的 15s 超时造成的，
            // 对现在的策略完全不成立。不作废的话，用户升级后会发现那些剧集
            // 依旧一片占位图标 —— 修好了却看不出变化。
            // 只删标记、保留已有 .jpg：升 CACHE_VERSION 会连正常封面一起删掉，
            // 本地重抽虽快，网络几百张重来体验很差。
            val deadEpoch = File(dir, ".nothumb-epoch-$DEAD_MARK_EPOCH")
            if (!deadEpoch.exists()) {
                dir.listFiles()?.forEach { f ->
                    if (f.name.contains(".nothumb")) f.delete()
                }
                dir.mkdirs()
                deadEpoch.writeText("1")
            }

            val marker = File(dir, ".$CACHE_VERSION")
            if (marker.exists()) return
            dir.listFiles()?.forEach { f ->
                val name = f.name
                if (name.endsWith(".jpg") || name.startsWith(".nothumb") ||
                    name.endsWith(".nothumb") || name.endsWith(".nothumb2") ||
                    name.endsWith(".nothumb3")
                ) {
                    f.delete()
                }
            }
            dir.mkdirs()
            marker.writeText("1")
        }
    }

    /**
     * 「这个视频取不出帧」的落盘标记。
     *
     * 生成一次要花几秒到几十秒，失败结果必须记住；但网络抖动、解码器忙都可能造成
     * 一次失败，所以改成**连续失败两次**才落盘（见 [recordFailure]）。
     * 文件名带 v3：抽帧策略（深读兜底、更长片头续读）改过之后，旧版本留下的
     * .nothumb2 不再生效，之前被判死的视频会自动重试一次。
     */
    private fun noThumbMark(context: Context, item: VideoItem): File =
        File(cacheDir(context), "${keyOf(item)}.nothumb3")

    /**
     * 标记是否仍然有效。
     *
     * 标记本身不带原因，「连续两次没取到」既可能是容器真的没有可用帧，也可能只是
     * 那两次网络抖动 / NAS 休眠。所以给它一周有效期：过期的标记自动作废并重新抽一次，
     * 避免一次偶发故障让某个视频**永久**只剩图标。
     */
    private fun thumbMarkedDead(context: Context, item: VideoItem): Boolean {
        val f = noThumbMark(context, item)
        if (!f.exists()) return false
        // 早期版本给网络条目也落过这个标记，于是同一批视频被锁了整整一周。
        // 现在的口径是「网络失败不判死」，所以旧标记一律就地作废 ——
        // 升级后的第一轮就能把那些「始终没有缩略图」的条目救回来。
        if (item.source != MediaSource.LOCAL) {
            runCatching { f.delete() }
            unsupported.remove(item.id)
            failCounts.remove(keyOf(item))
            retryCounts.remove(keyOf(item))
            return false
        }
        if (System.currentTimeMillis() - f.lastModified() < NO_THUMB_TTL_MS) return true
        runCatching { f.delete() }
        unsupported.remove(item.id)
        failCounts.remove(keyOf(item))
        retryCounts.remove(keyOf(item))
        Log.d(TAG, "缩略图失败标记已过期，重新尝试 ${item.title}")
        return false
    }

    /**
     * 悄悄排一次重试：延迟 [delayMs] 后让列表重新请求这张缩略图。
     *
     * 只在「任务真的跑完但没拿到图」时调用；排队被预算掐断的不算，
     * 那种情况下任务还在后台跑，跑完自己会自增 thumbVersion。
     */
    private fun scheduleQuietRetry(context: Context, item: VideoItem) {
        // 本地的「新文件」也要重试：刚录完的文件媒体库往往还没有封面，
        // 几秒后系统补上了图，这里再叫醒一次就能拿到，不必等用户重进目录。
        if (item.source != MediaSource.SMB && item.source != MediaSource.LOCAL) return
        if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) return
        val local = item.source == MediaSource.LOCAL
        val key = keyOf(item)
        val n = (retryCounts[key] ?: 0) + 1
        // **超过快重试上限后不放弃，改成慢重试**（2026-12-10 关键修复）。
        //
        // 原来 `n > MAX_QUIET_RETRIES` 就直接 return，注释写的是「保持占位」——
        // 于是额度用光后这张卡**再也不会被叫醒**，除非用户退出目录重进。
        // 而 6 次快重试的退避加起来只有约 31 秒：
        //   1.5 + 3 + 4.5 + 6 + 7.5 + 9 = 31.5s
        // 对 5GB 的 x265 蓝光片源，31 秒里 NAS 稍慢、并发又有别的抢带宽，
        // 六次全超时是很平常的事 —— 结果就是用户看到的
        // **「生成几个图之后就不再新增了」**，而文件完全正常。
        //
        // 现在分两档：前 [MAX_QUIET_RETRIES] 次用短退避（快速补图），
        // 之后继续用**长退避**（30 秒起、递增到 2 分钟）慢慢磨。
        // 上界仍留（[MAX_SLOW_RETRIES]），避免真取不出画面的文件无限重试。
        if (n > MAX_QUIET_RETRIES + MAX_SLOW_RETRIES) {
            Log.d(TAG, "缩略图重试已达硬上限，保持占位 ${item.title}")
            return
        }
        retryCounts[key] = n
        val delayMs = if (n <= MAX_QUIET_RETRIES) {
            // 快档：一屏好几张同时失败时别一起顶上来，把带宽让给正在跑的那张
            if (local) 3_000L * n else 1_500L * n
        } else {
            // 慢档：30 秒起，每轮 +30 秒，封顶 2 分钟
            val step = n - MAX_QUIET_RETRIES
            (30_000L * step).coerceAtMost(120_000L)
        }
        workScope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) return@launch
            bumpItem(item)
        }
    }

    private fun recordFailure(context: Context, item: VideoItem) {
        val key = keyOf(item)
        val count = (failCounts[key] ?: 0) + 1
        failCounts[key] = count
        if (count < 2) return
        // 网络条目**不进 unsupported、也不落盘判死标记**。
        //
        // 真机证据：设备上 9 个 `.nothumb3` 全部是 SMB 视频，时间戳集中在同一分钟
        // （2026-12-05 01:11）—— 那一分钟 NAS 或 Wi-Fi 出了状况，一批卡片同时读取超时，
        // 每个都被记成「这个文件取不出画面」，然后一周内不再尝试。用户看到的就是
        // 「历史 / 播放列表里有些视频始终没有缩略图」，而文件本身完全正常。
        //
        // 网络失败与文件本身无关：同一条目在家里有图、在弱 Wi-Fi 下没图。防雪崩交给
        // 重试上限（[MAX_QUIET_RETRIES]，退避间隔递增）就够了，不需要"永久判死"。
        if (item.source != MediaSource.LOCAL) return
        unsupported.add(item.id)
        runCatching {
            val f = noThumbMark(context, item)
            f.parentFile?.mkdirs()
            if (!f.exists()) f.writeText("1")
            // 顺手清掉探测用的临时文件，别让它们长期占着缓存目录
            File(cacheDir(context), "probe-${key}.bin").delete()
            File(cacheDir(context), "sparse-${key}.bin").delete()
        }
    }

    /**
     * 缩略图缓存的实际占用。
     *
     * 统计目录里**全部**文件，不再按 .jpg / .dur / .wh 白名单累加：
     * 那样算出来的数字把 clip-*.bin（每段 4MB 的抽帧片段）和 probe.log 全漏了，
     * 设置页显示的「缓存占 20MB」与实际占了几百兆对不上 —— 用户提出的
     * 「存储占用很大却没有地方清」里，一半就是这种「看不见的占用」。
     */
    fun diskUsage(context: Context): Long =
        cacheDir(context).listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && it.name != PLAYED_FILE }
            ?.sumOf { it.length() } ?: 0L

    fun clear(context: Context) {
        memory.evictAll()
        // 通知封面字节缓存也要清：它和 memory 同批产生，留着会让「清除缓存」后
        // 通知 / 锁屏仍显示旧封面；且 moveCacheKey 会跟着搬它，清干净才不会把旧字节
        // 带到新路径。
        artwork.evictAll()
        // 内存里的「已知时长 / 取不出帧」也要一起清掉，否则点了清除缓存，
        // 这些视频仍然不会再尝试一次，看着就像清除没生效
        knownDurations.clear()
        knownSizes.clear()
        unsupported.clear()
        // 与「重置缩略图」同理：清缓存后必须清掉取帧失败冷却，否则 10 分钟内
        // load() 入口直接返回 null，卡片又在等定向通知，永久不出图。
        thumbCooldownUntil.clear()
        failCounts.clear()
        retryCounts.clear()
        wakeCounts.clear()
        deepFallbackUsed.clear()
        keyCache.clear()
        durationFailed.clear()
        durationInflight.clear()
        cuesAbsCache.clear()
        // 正在跑的抽帧任务必须**先取消**再清表：只 clear() 不 cancel，后台那批任务
        // 还会继续对着 SMB 读（每张 2.5~4MB，一屏十几张就是十几兆）。用户看到的就是
        // 「点了清除，缩略图没出来，网速却跑满」——流量白花，图也拿不到。
        // cancel 之后 smbj 的阻塞读不一定立刻返回，但不会再排下一张、结果也不会再写回。
        inflight.values.forEach { runCatching { it.cancel() } }
        // 正在跑 / 已完成的抽帧任务也要作废：只清内存位图是不够的，卡片重新 load 时
        // computeIfAbsent 会复用手里的旧 Deferred（结果多为清空前那一轮的超时 null），
        // 于是「清空缓存后再也不出图」。variants 同理，清空后应回到自动档取帧。
        inflight.clear()
        variants.clear()
        // played.txt 是「哪些网络视频播放过」的登记，不是缩略图缓存：
        // 它决定返回列表后要不要去 NAS 找同名封面。清除缩略图时不能顺手删掉，
        // 否则这些视频要再播一次才会恢复封面，用户会以为清除把记录弄坏了。
        // 内存里的集合照常失效（目录要删），下次 ensurePlayedLoaded 从文件重建。
        played.clear()
        playedLoaded = false
        // 只删「可再生」的产物，保留 played.txt 与两个版本标记。
        //
        // 版本标记（`.v9` / `.nothumb-epoch-*`）**不能删**：`ensureCacheVersion` 在进程内
        // 只跑一次，删掉标记后本次运行不会重建；等下次启动它发现标记缺失，会把这一轮
        // 新生成的 .jpg 全部当成「旧版本遗留」再删一遍 —— 用户看到的就是
        // 「清了缓存、缩略图出来了，重启应用后又全没了」。
        cacheDir(context).listFiles()?.forEach { f ->
            val name = f.name
            val keep = name == PLAYED_FILE ||
                name == ".$CACHE_VERSION" ||
                name.startsWith(".nothumb-epoch-")
            if (!keep) runCatching { f.delete() }
        }
        // **必须广播 thumbVersion**：卡片的等待循环监听的是 thumbVersion + itemVersion，
        // 不是 epoch。原来只变 epoch 让卡片丢弃旧图，但那些「正在等图」的卡片
        // 不会重新 load —— 清完缓存后播放列表 / 历史记录永久不出图，就是这个原因。
        // epoch 只负责让手里有图的卡片丢弃旧图，两者职责不同，缺一不可。
        _thumbVersion.value += 1
        // 等待循环同时监听 itemVersion：清缓存必须让每张的定向版本也跳一次，
        // 否则「已经卡在 first{} 上等通知」的卡片收不到全局广播（全局版本虽然也变，
        // 但 combine 只在两者之一变化时放行 —— 全局变了其实就够，这里再补一道保险，
        // 同时把表清掉，避免旧条目一直占着内存）。
        itemVersions.values.forEach { it.value += 1 }
        itemVersions.clear()
        _durationVersion.value += 1
        // 卡片拿到图之后就不再重新取值，必须让 epoch 变化，屏幕上这批卡片才会
        // 重新读一次缓存。没有这一句，清除缓存后当前页仍挂着旧图，直到退出再进来
        // （历史 / 播放列表 / 回收站都停在同一个画面上，看着就像清除没反应）。
        _epoch.value += 1
    }

    /**
     * 缓存「条目 id + 变化标记 → 缓存 key」，避免主线程反复算 MD5。
     *
     * `MessageDigest.getInstance("MD5")` 每次都要新建引擎并做一次完整摘要，
     * 再加上 `joinToString` 的 16 次字符串格式化 —— 单次约几十微秒。列表滚动时
     * 每张卡每次重组都要调一到两次，一屏二十张、滚动每帧都在重算，属于「看不见
     * 但一直在烧」的主线程开销。
     *
     * 条目本身的键只由「稳定路径 + 修改时间 + 大小」决定，这三样不变时结果必然相同，
     * 所以按它们做缓存键是安全的。条目被重命名或文件被替换后键会变，缓存自然失效。
     * 上限 [KEY_CACHE_LIMIT] 条，超出直接清空重来 —— 它是纯派生数据，清空无副作用。
     */
    private val keyCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val KEY_CACHE_LIMIT = 2_000

    private fun keyOf(item: VideoItem): String {
        // SMB 用 smb:// 路径（本身稳定）；本地优先用真实文件路径。
        // 本地 id 是 MediaStore 的 content:// 行号，重新扫描、移动文件或清理媒体库后
        // 会变化 —— 行号一变，缩略图缓存与历史播放同时失效，用户看到的就是
        // 「过段时间记录既不能播、也没有图」。路径不随行号变化。
        val stable = item.localPath?.takeIf { it.isNotBlank() } ?: item.id
        val memoKey = "$stable|${item.dateModified}|${item.sizeBytes}"
        keyCache[memoKey]?.let { return it }
        if (keyCache.size > KEY_CACHE_LIMIT) keyCache.clear()
        return keyOfStable(stable).also { keyCache[memoKey] = it }
    }

    private fun keyOfStable(stable: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(stable.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- 保险箱

    /**
     * 保险箱缩略图跟着条目一起走，不从密文重新抽帧。
     *
     * 为什么不解密抽帧：保险箱里的视频是分块加密的，取一帧要先解密一片，
     * 卡顿不说，还等于把「为了看一眼封面就解密媒体内容」写进代码 ——
     * 与保险箱「内容只在播放时才解密」的前提相冲突。
     *
     * 为什么不用 `cache/thumbs`：那是 LRU 目录，按容量淘汰旧图。保险箱的图
     * 一旦被淘汰就永远补不回来（源文件已经是密文），用户再进来就只剩锁图标。
     * 所以单独放 `filesDir/vault_thumbs`，只有「用户清缓存」「条目被彻底删除」
     * 才动它，占用也很小（一条一张，几十 KB）。
     */
    private fun vaultThumbDir(context: Context): File =
        File(context.applicationContext.filesDir, VAULT_THUMB_DIR)

    private fun vaultKey(storedName: String): String = keyOfStable("vault:$storedName")

    private fun vaultThumbFile(context: Context, storedName: String): File =
        File(vaultThumbDir(context), "${vaultKey(storedName)}.jpg")

    /**
     * 把一条视频当前的缩略图随它一起搬进保险箱。
     *
     * 必须在**明文还在**的时候调用（[VaultRepo.add] 里加密成功、删除原文件之前）：
     * 先取现成缓存，缓存没有就趁原文件可读补一张。取不到就放弃，不阻塞移入。
     *
     * 本地视频不会为封面去抽帧：先走 [warmLocalCover]（系统 MediaStore 那张图，
     * 几十毫秒），拿不到才退回 [load]（load 内部同样先取系统缩略图）。
     */
    suspend fun carryIntoVault(context: Context, item: VideoItem, storedName: String) {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val dst = vaultThumbFile(app, storedName)
            if (dst.exists() && dst.length() > 0L) return@withContext
            item.localPath?.takeIf { it.isNotBlank() && item.source != MediaSource.SMB }
                ?.let { runCatching { warmLocalCover(app, it) } }
            val bitmap = cached(app, item) ?: runCatching {
                withTimeoutOrNull(8_000L) { load(app, item, null) }
            }.getOrNull() ?: return@withContext
            runCatching {
                dst.parentFile?.mkdirs()
                FileOutputStream(dst).use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY_LOCAL, it)
                }
            }
        }
    }

    /**
     * 保险箱内改名（旧版 `h_…mp4` 迁成 `<随机>.vault`）时把图搬到新 key。
     *
     * key 是 storedName 的哈希，不搬的话列表里那条视频会突然退回锁图标。
     * 只是同目录改名，失败就下次重新取，不影响条目本身。
     */
    fun moveVaultThumb(context: Context, oldStoredName: String, newStoredName: String) {
        if (oldStoredName == newStoredName) return
        val app = context.applicationContext
        val oldKey = vaultKey(oldStoredName)
        val src = vaultThumbFile(app, oldStoredName)
        if (!src.exists() || src.length() == 0L) return
        val newKey = vaultKey(newStoredName)
        val dst = vaultThumbFile(app, newStoredName)
        runCatching {
            dst.parentFile?.mkdirs()
            if (!src.renameTo(dst)) {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
            memory.remove(oldKey)
            decodeSampled(dst, MAX_WIDTH_LOCAL)?.let { memory.put(newKey, it) }
        }
    }

    /** 读保险箱条目的缩略图；没有就返回 null，由界面退回锁图标 */
    fun vaultThumb(context: Context, storedName: String): Bitmap? {
        val key = vaultKey(storedName)
        memory.get(key)?.let { return it }
        val file = vaultThumbFile(context, storedName)
        if (!file.exists() || file.length() == 0L) return null
        return runCatching { decodeSampled(file, MAX_WIDTH_LOCAL) }.getOrNull()
            ?.also { memory.put(key, it) }
    }

    /**
     * 移出保险箱时把图搬回本地路径的 key。
     *
     * 不搬的话，用户把视频从保险箱恢复出来，列表里又是一枚默认图标 ——
     * 而这颗文件本身已经没有任何「抽帧成本」问题了，只是图放错了位置。
     */
    fun carryOutOfVault(context: Context, storedName: String, restoredPath: String) {
        val key = vaultKey(storedName)
        memory.remove(key)
        val src = vaultThumbFile(context, storedName)
        if (!src.exists() || src.length() == 0L) return
        val dst = File(cacheDir(context), "${keyOfStable(restoredPath)}.$CACHE_VERSION.jpg")
        runCatching {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    /** 彻底删除保险箱条目时清掉它的图，避免留下无主的明文文件 */
    fun dropVaultThumb(context: Context, storedName: String) {
        memory.remove(vaultKey(storedName))
        runCatching { vaultThumbFile(context, storedName).delete() }
    }

    /** 清空整个保险箱（或重设密码丢弃旧条目）时一次性清干净 */
    fun dropAllVaultThumbs(context: Context) {
        runCatching { vaultThumbDir(context).deleteRecursively() }
    }

    /**
     * 文件换了路径（删除进回收站 / 重命名 / 移动）后，把缩略图缓存从旧 key 搬到新 key。
     *
     * 背景：本地缩略图 key 是 `md5(localPath)`。文件一挪，key 就变，新位置的卡片
     * 读不到旧图、只能重新抽帧 —— 由于抽帧时间点不固定，用户看到的就是「同一部视频
     * 删进回收站后封面变了」。保险箱早已用 [carryIntoVault] 做过同类搬运，这里把它
     * 推广到普通 localPath 之间。文件此刻仍在（rename 已完成、内容不变），直接搬文件
     * 比重新抽帧更快也更保真；没有旧缓存就什么都不做，新位置会按需重新生成。
     *
     * 搬运四类缓存：缩略图 `.jpg`、已知分辨率 `.wh`、失败标记 `.nothumb3`、时长 `.dur`；
     * 并同步内存缓存，避免这一刻界面还挂在旧 key 的位图上。
     */
    fun moveCacheKey(context: Context, fromPath: String, toPath: String) {
        if (fromPath.isBlank() || toPath.isBlank() || fromPath == toPath) return
        val from = keyOfStable(fromPath)
        val to = keyOfStable(toPath)
        if (from == to) return
        val dir = cacheDir(context)
        listOf(
            "$from.$CACHE_VERSION.jpg" to "$to.$CACHE_VERSION.jpg",
            "$from.wh" to "$to.wh",
            "$from.nothumb3" to "$to.nothumb3",
            // 时长也按路径记：不搬的话，改名 / 移动后的条目副标题会退回「未知」，
            // “按时长排序”也要等重新抽帧才有值（本地要重新解一次容器）
            "$from.dur" to "$to.dur",
        ).forEach { (old, new) ->
            runCatching {
                val src = File(dir, old)
                if (src.exists()) src.renameTo(File(dir, new))
            }
        }
        memory.get(from)?.let { bitmap ->
            memory.remove(from)
            memory.put(to, bitmap)
        }
        artwork.get(from)?.let { bytes ->
            artwork.remove(from)
            artwork.put(to, bytes)
        }
        failCounts.remove(from)?.let { failCounts[to] = it }
        retryCounts.remove(from)?.let { retryCounts[to] = it }
        // key 缓存里凡是记着这条旧路径的都要丢掉：文件已经换了位置，旧映射会让
        // 新路径的条目继续算回旧 key（它与 keyOfStable(toPath) 的结果对不上）。
        if (keyCache.isNotEmpty()) {
            val stalePrefix = "$fromPath|"
            keyCache.keys.removeAll { it.startsWith(stalePrefix) }
        }
    }
}
