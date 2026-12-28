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
import com.yaoahos.mypureplayer.data.HiddenScanPolicy
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.SmbMediaDataSource
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.VideoItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    /**
     * 缩略图磁盘缓存总上限，超出后按最近使用时间淘汰。
     *
     * **为什么是 200MB**（2026-12-16 用户提问「缓存上限为什么要设置 200M」）：
     *
     * 这个值从 1.0.0 起就是 200MB，当初的算法是「单张约 30~60KB × 常见库几百集
     * × 留一倍冗余」。按 640px / q88 实测，一张 JPEG 约 25~28KB，
     * 200MB 能放 **7000 张左右** —— 一个几百集的剧集库连十分之一都用不到，
     * 正常浏览根本触发不到淘汰。
     *
     * 它只会在两种情况下真正删图：① 长期积累了几千个不同视频的缩略图；
     * ② 目录里残留了抽帧用的 `clip-*.bin`（4MB 一段，进程被杀时会留下）。
     * 后者才是「反复出图」的常见成因，而不是正常封面太多。
     *
     * **我一度把它提到 400MB，现已收回**：那次改动基于一个错误前提
     * （以为 ARGB_8888 让磁盘 JPEG 变大）。实测（640px/q88）：
     * RGB_565 解码落盘 27.7KB、ARGB_8888 落盘 25.5KB —— **反而小 7.8%**，
     * 因为 565 的色阶跳变在 JPEG 里会变成额外噪点、吃掉码率。
     * 所以画质升级根本没有增加磁盘占用，没必要放宽上限。
     */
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
     * v7：曾尝试探测服务端同名封面（@eaDir 多档），后因探测风暴拖垮进目录而整体移除；
     * 保留版本号不回退，旧图仍按后续 v8+ 规则失效重取。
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
    /**
     * 网络缩略图「跑完但没图」时的快重试上限。
     *
     * **6 → 3**（2026-12-12 用户要求「读得少、不要只见网速不见图」）。
     *
     * 每一次重试都要重新读 8~17MB 片段。6 快 + 8 慢 = 14 次，单片累计可达
     * **200MB 以上**，而真正顽固的片（4K DV/HDR）注定一次也拿不到图 ——
     * 用户看到的就是「网速一直涨，图一张不出」。
     * 3 次足够覆盖「服务端刚休眠 / 首轮排队没轮到」这类真能救回来的情况；
     * 再往后失败一律交给免读标记（见 [HDR_SKIP_FAIL_THRESHOLD]），不再烧流量。
     */
    private const val MAX_QUIET_RETRIES = 3

    /** 网络抽帧并发数。与 [orderGate] 的槽位数一致；等待预算按它估算要排几批 */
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
     * 「这张图已经够好，不必再择优」的分数门槛（2026-12-14，按真机数据标定）。
     *
     * `frameScore` 返回的是「信息量」（图像方差量级），越大越有内容。
     * 真机实测分布：
     *   · 1917 片头雾中战场：`var=6`      —— 判废（负分）
     *   · 1917 士兵特写（择优后）：321    —— 可用但偏素
     *   · A Perfect Planet 择优最高分：2047
     *   · 奥本海默 现图 802 → 择优 3154   —— 现图一般，择优有显著收益
     *
     * 取 **600** 作为「够好」线：
     *   · 高于 600 的画面（如纪录片的 2047）已有充足内容，再挑 3 帧
     *     提升有限，不值得每次多解 0.6~1.8 秒；
     *   · 低于 600 的（如奥本海默 802 附近其实也算够好，321 明显偏素）
     *     才值得花那一次本地解码去换更好的封面。
     *
     * 这个值只影响**是否多花一次择优**，不影响「能不能出图」，
     * 保守取值不会导致缺图；即便判错也只是多/少解 3 帧，不会让卡片卡住。
     */
    private const val GOOD_ENOUGH_SCORE = 600

    /**
     * 进入 MkvClipDecoder 硬解所需的最小剩余预算（毫秒）。
     *
     * 硬解固定要 ~5.5 秒解复用 + 解码，最小 4 秒才有意义；以下都是白耗（2026-12-28）。
     */
    private const val HARD_DECODE_MIN_MS = 6_000L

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
    /**
     * 网络缩略图的并发路数。
     *
     * **3 → 2**（2026-12-12 用户报「出图会导致连接超时或连接失败」后回退）。
     *
     * 曾提到 3，理由是「单张读量已从 14MB 降到 6MB，总在途量相当于旧 2 路 × 16MB」。
     * 但真机反馈：出图时 SMB 会报连接超时/失败。原因是这条 2.4G 链路上，
     * 三条预览句柄虽然共用一个 smbj 会话，带宽一摊薄，每次 `readRange` 的
     * 单块读时间就变长 —— 于是：
     *   · 同一文件被两条路径同时读时，`READ_LOCK_WAIT_MS(3s)` 容易等满 → 抛 IOException；
     *   · 单块读超过 `READ_WATCHDOG_MS(20s)` 的比例上升 → 句柄被强制驱逐。
     * 两者在界面上都表现为「连接超时 / 连接失败」，且会连带列目录、播放首帧一起变慢。
     *
     * **吞吐的正解不是加大并发**：这台设备的链路只有 2.4G，物理吞吐是硬上限。
     * 提高并发只会把单张耗时拉长、把会话压到超时。宁可排队，也要让每条读跑完。
     * 单张读量已经降下来了（6MB），2 路足够把 28 集跑到 65 秒内出齐。
     */
    /**
     * 网络抽帧并发。
     *
     * 2026-12-15 回到 2：用户反馈网速已跑到十几兆每秒、缩略图仍慢。
     * 此前降到 1 是为了严格的完成顺序，但代价是每张「读几 MB + 解码」串行、
     * 且单张失败/超时会占满唯一槽位把整屏堵住。顺序由 [orderGate] 按序号
     * 保证「谁先开始」，两个普通条目可同时在途；重条目（≥8GB）仍占 2 槽独占。
     */
    /**
     * 网络抽帧并发（2026-12-28 按真机对照回到 1：顺序单路）。
     *
     * 3 路抽帧 + 2 路元数据并发时，每路都向 [SmbClient.readRange] 的 7.5MB/s
     * 令牌桶预扣整段 21~37MB，于是几路同时挂在「等令牌」上却仍占着
     * [orderGate] 槽位，后面的卡片排不进来；多个大片段叠加等待后撞 30 秒预算，
     * 表现为「大视频基本出不了图、出图经常卡住、速度反而变慢」。
     *
     * 真机对照 MX：严格按列表顺序单路读，网速稳定 8MB/s 左右，出图反而流畅。
     * 现在抽帧与元数据都串行、共用一条 [orderGate] 全局 FIFO，
     * 带宽由令牌桶稳压在 7.5MB/s（含 [SmbMediaDataSource] 的预览读），
     * 单张 37MB 片段约 5 秒读完，远小于 30 秒预算，大片也能稳定出图。
     */
    private const val REMOTE_THUMB_CONCURRENCY = 1

    /**
     * 「重条目」的体积门槛：≥ 8GB 的片子占 2 个并发许可。
     *
     * 取 8GB 的依据：本机实测 1080p 剧集约 1.5~2GB/h，4K HDR 约 10~25GB/h。
     * 8GB 以上基本可以确定片段会顶到 `maxBodyBytes`（30MB+），
     * 而 30MB×3 路是服务端与 Wi-Fi 的临界点。小于这个体积的条目
     * 单张只要 4MB，三路并行才 12MB，不需要限流。
     *
     * **当前并发为 1，多占的许可会被 `coerceIn(1, slots)` 压平**（不是失效，是
     * 串行下的必然）：串行时「谁是重条目」不再影响排队，重条目靠重试轮 30 秒
     * 的超时预算跑完。保留这个门槛是为了槽位回到 ≥2 时能立刻恢复分级。
     */
    private const val HEAVY_ITEM_BYTES = 8L * 1024 * 1024 * 1024

    /** 「取不出画面」落盘标记的有效期：过期后自动重试，避免偶发网络故障让视频永久没图 */
    private const val NO_THUMB_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * MP4 重排片段「因未出图而回退标记」的最大次数（2026-12-17）。
     *
     * 首次构建 + 最多 2 次回退重建 = 每个文件最多读 3 次约 21MB 片段。
     * 上限是必需的：标记回退能让被外层超时砍断的片子下轮重走最快路径，
     * 但若片子 genuinely 解不出，无限回退会每次滚动都重读 21MB、把 SMB 拖死。
     */
    private const val MAX_MP4_CLIP_REBUILDS = 2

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
    private const val DEAD_MARK_EPOCH = "d6"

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
    // 抽帧输出宽度，**本地与网络统一 640px**（2026-12-16）。
    //
    // 原来的依据是「手机宫格一行 4 格、单格约 84dp ≈ 250px，512 就够」——
    // 那个算法漏掉了**屏幕密度**：250dp 在 2 倍屏上是 500px、3 倍屏上是 750px。
    // 512px 的图被放大到 750px 显示，等于横向插值 1.5 倍，边线发虚、细节糊成一片，
    // 用户看到的「缩略图质量太差、有残影」正是这个（截图里 4 列宫格、密度 3 倍）。
    //
    // 统一到 640px：覆盖到 2.5 倍屏的 4 列宫格；3 倍屏仍有轻微放大，但那已经是
    // 「多读 25% 数据」与「画质」之间最划算的一档 —— 再往上是 768/960，
    // 单张 SMB 读取量会多四成，对一屏二十张来说就是几百 MB 的额外流量。
    //
    // 网络侧之前取 512 是怕费流量，但实测码率分档 + GOP 精确切片之后，
    // 片段读量与输出宽度**无关**（读的是压缩流，解码后再缩放到目标宽度），
    // 所以把网络提到 640 不会多读一个字节，只是多花几毫秒解码。
    private const val MAX_WIDTH_LOCAL = 640
    private const val MAX_WIDTH_REMOTE = 512
    private const val JPEG_QUALITY_LOCAL = 88
    // 网络缩略图质量 82 → 88（2026-12-15 用户反馈「雾蒙蒙」）：
    // 82 在 512px 的暗场剧集上会有可见的块状噪点，配合卡片放大发灰更明显。
    // 88 的文件大小只增加约 15%（单张约 +8KB），对 SMB 与磁盘缓存的压力可忽略。
    private const val JPEG_QUALITY_REMOTE = 88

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
    /** CueTrack：CuePoint 里表示归属哪条 track（0xF7）。同一时刻多个 track 各有一条。 */
    private const val EBML_CUE_TRACK = 0xF7L
    private const val EBML_TIMECODESCALE = 0x2AD7B1L
    private const val EBML_INFO = 0x1549A966L
    private const val EBML_TRACKS = 0x1654AE6BL
    private const val EBML_DURATION = 0x4489L
    // 视频轨的显示宽高：TrackEntry → Video → PixelWidth(0xB0) / PixelHeight(0xBA)。
    // 详情页在「缓存里没有、也没播过」时靠这几个 ID 现读一次文件头。
    private const val EBML_TRACK_ENTRY = 0xAEL
    private const val EBML_TRACK_NUMBER = 0xD7L
    private const val EBML_TRACK_TYPE = 0x83L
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
        // **1/6 而不是 1/8**（2026-12-15）：位图格式从 RGB_565 改成 ARGB_8888 后，
        // 单张 640px 16:9 从约 460KB 涨到约 921KB，同样的额度只能装一半张数。
        // 直接后果是首屏二十几张已占满，滑到底回到顶部要重新从磁盘解码 ——
        // 用户看到的「缩略图生成后又超时、又转圈加载」正是缓存被挤穿。
        // 提到 1/6（24~72MB）把张数补回来；低内存回调里仍会主动裁剪，不会顶爆堆。
        //
        // 为什么用「堆的几分之一」而不是固定 MB：Android 各机型堆上限差异极大
        // （低端机 128MB、旗舰 512MB 以上），固定值要么在小堆上冒 OOM 风险，
        // 要么在大堆上白白浪费。Glide / Coil 等图像库都用同一套比例策略。
        // 1/6 是本项目实测的折中：一屏二十余张（约 20MB）+ 滑动余量（约 2 屏）够用，
        // 又不至于和播放器抢内存（软解 4K 时解码器自身也要几十 MB）。
        (heap / 6).coerceIn(24L * 1024 * 1024, 72L * 1024 * 1024).toInt()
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
        val file = existingThumbFile(context, key)
        return file != null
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
    // 网络抽帧并发的历史：早期定为 2 路（一张封面只要几百 KB，串行也能跑完），
    // 再多会把 SMB 会话挤满、连累列目录与首帧。锁拆到每句柄后已放开为多路真并行，
    // 当前值统一由 REMOTE_THUMB_CONCURRENCY 定义（见下方 KDoc 的演进记录）。
    //
    // **2026-12-14：Semaphore 换成 [orderGate]**。原来的 Semaphore 只能保证
    // 「总数不超」，不能保证「谁先谁后」——`tryAcquire` 抢到的顺序由线程调度决定。
    // 现在由 [orderGate] 按请求序号严格放行，槽位数仍是 `REMOTE_THUMB_CONCURRENCY`。

    /**
     * 请求序号：保证「列表靠前的先出图」（2026-12-14 用户方案）。
     *
     * 为什么不能在 `extractOutcome` 里靠 `acquire()` 的到达顺序：
     * 任务跑在 `Dispatchers.IO.limitedParallelism(4)` 上，几个任务同时启动，
     * 它们调用 `acquire()` 的先后由线程调度决定 —— 于是「第 8 张」可能先于
     * 「第 3 张」拿到许可，用户看到的就是出图顺序乱跳。
     *
     * 序号在**卡片请求的那一刻**（主线程、按列表组合顺序）就分配好，
     * 之后无论线程怎么调度，[orderGate] 都按序号升序放行。
     */
    private val requestSeqCounter = java.util.concurrent.atomic.AtomicLong(0)

    /** 手动「重置缩略图」专用的前置序号：递减，保证 newest 排在最前 */
    private val resetSeqCounter = java.util.concurrent.atomic.AtomicLong(0)

    /** key → 请求序号。卡片每次发起新请求时覆盖写入 */
    private val requestSeqs = ConcurrentHashMap<String, Long>()

    /** 严格按序号的放行闸，槽位数 = 网络抽帧并发 */
    private val orderGate = OrderGate(REMOTE_THUMB_CONCURRENCY)

    /**
     * 严格 FIFO 的放行闸（2026-12-14）。
     *
     * 语义：同时最多 [slots] 个槽在位；**永远放行序号最小的那个**。
     * 队头需要的槽不够时（重条目要 2 槽而只剩 1 槽），后面的**一律不许插队** ——
     * 这正是「按列表顺序依次出图」的实现点：宁可空等一个槽，
     * 也不让第 9 张越过第 5 张先跑。
     */
    /**
     * 「排队项被换目录清理」用的标记异常。
     *
     * 只在内部用：retainOnly / drop 摘掉 Entry 时用它唤醒等待方，
     * 让它立刻退出而不是空等满 90 秒（原因见 retainOnly 的说明）。
     * 故意**不是** CancellationException：那个会被上层当成「协程被取消」，
     * 而这个场景要按「本轮让位、不计失败」处理。
     */
    private class QueuedDroppedException(message: String) : RuntimeException(message)

    private class OrderGate(private val slots: Int) {

        private class Entry(val key: String, var seq: Long, val need: Int) {
            val granted = kotlinx.coroutines.CompletableDeferred<Unit>()
        }

        private val lock = Any()
        private val pending = ArrayList<Entry>()
        private var active = 0
        /**
         * 已入队或正在抽帧的 key（2026-12-16 修复「滑到下方插队」的必要配套）。
         *
         * 整目录一次性入队后，卡片可见时的 load 会与预热链撞同一个 key；若两次都放行，
         * 同一张被抽两遍（反复出图）。谁先到谁认领，后到的本轮让位，等前者出图后
         * bumpItem 唤醒即可。放行期间保持占用，release / 超时 / 取消时归还。
         */
        private val claimed = HashSet<String>()

        fun isQueued(key: String): Boolean = synchronized(lock) { pending.any { it.key == key } }

        /** 是否正在队列/抽取中被认领（含已放行正在跑的那张）——「目录积压补排」去重用 */
        fun isClaimed(key: String): Boolean = synchronized(lock) { claimed.contains(key) }

        /** 队列里还有多少条在等槽位（含正在抽取的那张不算）—— 给「只剩一张」判断用 */
        fun waitingCount(): Int = synchronized(lock) { pending.size }

        /**
         * 换目录时：把不在 [keep] 里、还排在 pending 中的上一目录条目挪到队尾，
         * 而不是丢弃（2026-12-28，对应「出图时切到别的目录，旧的还在生吗」）。
         *
         * 旧实现是 [retainOnly] 直接摘掉，结果用户切走那一刻，旧目录里「还没轮到」
         * 的条目全被掐死、白丢 —— 再切回来还得重新排队。现在给它们分配更大的序号
         * 排在新目录之后（新目录先出，速度不受影响），轮到它们时照常出图并落盘，
         * 下次进旧目录就是磁盘秒出。
         */
        fun demote(keep: Set<String>, nextSeq: (String) -> Long): Int {
            synchronized(lock) {
                var moved = 0
                pending.forEach { entry ->
                    if (entry.key !in keep) {
                        entry.seq = nextSeq(entry.key)
                        moved++
                    }
                }
                if (moved > 0) pump()
                return moved
            }
        }

        /** 取消排队（用户重置、离页清理）：只把还在等的摘掉，已放行的靠 release 归还 */
        fun drop(key: String) {
            synchronized(lock) {
                // 与 retainOnly 同理：摘掉必须唤醒，否则等待方要空等满 90 秒（2026-12-16）
                pending.removeAll { entry ->
                    val matched = entry.key == key
                    if (matched && !entry.granted.isCompleted) {
                        entry.granted.completeExceptionally(
                            QueuedDroppedException("排队项已按 key 清理"),
                        )
                    }
                    if (matched) claimed.remove(entry.key)
                    matched
                }
                pump()
            }
        }

        /**
         * 摘掉 `keep` 之外的所有排队项；`keep` 为空集即「全清」。
         *
         * 与逐 key [drop] 的区别在换目录这条路径上是决定性的：换页时真正要清的是
         * **上一目录**的排队项，新目录自己刚登记的序号必须留下 —— 逐个 drop 既匹配不上
         * （requestSeqs 已被 retainAll 抹过），又可能误删新登记项。
         *
         * 不动 active：正在读的那几张没法取消（阻塞 read 不响应取消），
         * 让它们跑完走 release 归还槽位即可，最多多占几秒。
         */
        fun retainOnly(keep: Set<String>) {
            synchronized(lock) {
                // **摘掉的 Entry 必须被唤醒，不能只在 pending 里删掉就走**（2026-12-16
                // 用户报「打开的视频目录一多，生成一些缩略图后就没反应，很久才新增一两张」）。
                //
                // 这是本轮最隐蔽的一处停摆来源，机制如下：
                //   · 换目录时 retainOnly 把上一目录的 Entry 从 pending 移除；
                //   · 那些协程正卡在 `withTimeoutOrNull(90s) { entry.granted.await() }`；
                //   · Entry 已不在 pending → pump() 再也不会放行它 → granted 永不完成；
                //   · 于是每个被摘掉的协程都要**空等满 90 秒**才超时返回。
                //
                // 单看一张没什么（不占 active、不占槽位），但 `workScope` 只有 4 个线程：
                // 连续切几个目录，每个目录都留下十几二十个这样的「僵尸等待」，
                // 线程池被它们占满 → 新目录的抽帧请求连协程都跑不起来 →
                // 表现就是「开得越多越卡，很久才冒出一两张」。
                //
                // 现在用 completeExceptionally 唤醒它们：await 抛出的异常会走
                // acquire 的 catch 分支（与取消同一套收尾逻辑：摘 pending、还槽位、
                // pump），立刻退出，不再白占 90 秒。
                pending.removeAll { entry ->
                    val dropped = entry.key !in keep
                    if (dropped && !entry.granted.isCompleted) {
                        entry.granted.completeExceptionally(
                            QueuedDroppedException("排队项已被换目录清理"),
                        )
                    }
                    if (dropped) claimed.remove(entry.key)
                    dropped
                }
                pump()
            }
        }

        /**
         * **全清并把账目归零**（2026-12-16，修「切换目录后原目录再也不会出图」）。
         *
         * 换目录 / 清缓存 / 关开关时，所有在跑的任务都已经被 interrupt+cancel，
         * 它们的 finally 会各自 release 一次。
         *
         * 但仍然必须**主动归零 active**，原因是那些 release 未必来得及执行：
         * interruptWorkerOf 打不断所有阻塞读（smbj 的某些路径不响应 interrupt），
         * 被卡住的线程可能几秒甚至几十秒后才走 finally；期间 active 一直是满的，
         * 新请求一进来 active + need > slots 恒成立，pump 一张都放不出来。
         * 用户看到的就是「切走再切回来，原来那个目录再也不出图」。
         *
         * 归零是安全的：此刻 pending 已清空、inflight 已全部取消，
         * 不存在「还有合法占用者」的情况。晚到的 release 会把 active 减到 0（有下限保护），
         * 不会变成负数。
         */
        fun reset() {
            synchronized(lock) {
                pending.forEach { entry ->
                    if (!entry.granted.isCompleted) {
                        entry.granted.completeExceptionally(
                            QueuedDroppedException("队列已整体重置"),
                        )
                    }
                }
                pending.clear()
                claimed.clear()
                active = 0
            }
        }

        suspend fun acquire(key: String, seq: Long, need: Int): Boolean {
            // **同 key 只认领一次**（2026-12-16）：整目录并发入队 + 卡片 load 会撞同一 key。
            // 认领失败 = 已有同一张在队列/在抽帧，本轮直接让位返回 false，
            // 不重复入队（否则两次放行 = 同一张被抽两遍 = 用户说的「反复出图」）。
            // 后到的这张不是失败：它会在前面那张出图后被 bumpItem 定向唤醒取现成的图。
            if (!synchronized(lock) { claimed.add(key) }) {
                Log.d(TAG, "同 key 已认领，本轮让位 $key seq=$seq")
                return false
            }
            val entry = Entry(key, seq, need.coerceIn(1, slots))
            synchronized(lock) {
                pending.add(entry)
            }
            // **静默窗口与 pump 都必须放进 try**（2026-12-16 深度审计发现的漏洞）。
            //
            // 原来 `delay(ORDER_SETTLE_MS)` 与 `synchronized(lock) { pump() }` 在 try 之外，
            // 于是这两行之间被取消（快速连切目录时很常见）会留下一个**永久泄漏的槽**：
            //   · pending 里的 entry 没人摘 —— 因为它本来要等后面 try 里的 catch 处理；
            //   · 但 catch 根本没被进入（异常发生在 try 之前）；
            //   · 更糟的是紧接着的 pump() 会正常放行它（active += need），
            //     而已经没人 await，这笔账永远还不回来。
            // 连切几次目录就漏满 slots，队列彻底停摆。
            //
            // 放进 try 之后，取消路径统一走 catch，判据与超时路径完全一致。
            try {
                // 先等一个静默窗口再放行（2026-12-14 真机修正）。
                //
                // 一屏十几张卡片的 load 是先后到达的（相隔几毫秒到几十毫秒）。
                // 如果第一个到达的恰好是 seq=12，立刻 pump 就会把它放行 ——
                // 真机日志：`seq=12` 在 04:46:59.957 开始抽帧，而 `seq=7`
                // 直到它跑完才轮到，顺序完全反了。
                //
                // 先睡 [ORDER_SETTLE_MS] 让同批请求登记齐，再按序号取队头。
                // 这段延迟（40ms）比单张抽帧（1 秒以上）小两个数量级，用户感知不到。
                kotlinx.coroutines.delay(ORDER_SETTLE_MS)
                synchronized(lock) { pump() }
                val ok = kotlinx.coroutines.withTimeoutOrNull(QUEUE_MAX_WAIT_MS) {
                    entry.granted.await()
                } != null
                if (ok) return true
                // **超时也要归还槽位**（2026-12-16，用户报「生图生完一些就不动了」）。
                //
                // 这里原来只做 `pending.remove(entry)` 就 pump，漏了最关键的一步：
                // 如果 entry 在超时前**已经被 pump 放行**（pending 里早已被摘掉），
                // `remove` 返回 false，`active` 里却还挂着它占的槽 —— 这笔账再也还不回来。
                //
                // 每超时一次就漏 1~2 个槽，累计到 slots（4）之后，
                // pump 的 `active + head.need > slots` 恒成立，队列彻底停摆：
                // 前面出的那几张图之后再无新图，而换目录 / 重启进程又重新计数，
                // 于是表现为「生完一些就不动了，进其它文件夹又能继续」。
                //
                // 判据与取消分支一致：remove 成功 = 它还在排队，什么都没占，直接走；
                // remove 失败且已放行 = 槽已经算给它了，必须归还。
                synchronized(lock) {
                    val wasPending = pending.remove(entry)
                    // **只有「确实被放行过」才归还槽位**（2026-12-16 修正）：
                    // 这里原来只判 isCompleted，而 completeExceptionally 也算 completed ——
                    // 若 Entry 被 retainOnly/drop 异常唤醒，它从未拿到槽（active 没加过），
                    // 再扣一次会把别的任务的槽白送回去，并发数被悄悄放大。
                    // isCompleted 且 !isCancelled 且无异常 = 真正放行过。
                    val wasGranted = !wasPending &&
                        entry.granted.isCompleted &&
                        runCatching { entry.granted.getCompleted() }.isSuccess
                    if (wasGranted) {
                        active = (active - entry.need).coerceAtLeast(0)
                    }
                    claimed.remove(key)
                    pump()
                }
                return false
            } catch (dropped: QueuedDroppedException) {
                // 换目录时被 retainOnly / drop 摘掉（2026-12-16）：
                // 按「本轮让位、不计失败」处理，立刻返回让出线程，
                // 而不是空等满 QUEUE_MAX_WAIT_MS 才超时。
                // `granted` 里被 completeExceptionally 唤醒，槽位从未算给它，
                // 所以这里不需要归还 active（wasPending 必为 false 且 granted 未完成）。
                synchronized(lock) {
                    pending.remove(entry)
                    claimed.remove(key)
                    pump()
                }
                Log.d(TAG, "排队项已随目录切换清理，本轮让位 $key")
                return false
            } catch (c: kotlinx.coroutines.CancellationException) {
                // 协程被取消（离页 / 清缓存）：还在排队就摘掉，已放行就把槽还回去，
                // 否则那几个槽会被僵尸任务永久吃掉，整目录再也不出图。
                synchronized(lock) {
                    // 同超时分支：只有真正放行过才归还（异常唤醒不算）
                    val wasGranted = !pending.remove(entry) &&
                        entry.granted.isCompleted &&
                        runCatching { entry.granted.getCompleted() }.isSuccess
                    if (wasGranted) {
                        active = (active - entry.need).coerceAtLeast(0)
                    }
                    claimed.remove(key)
                    pump()
                }
                throw c
            }
        }

        fun release(key: String, need: Int) {
            val drained: Boolean
            synchronized(lock) {
                active = (active - need.coerceIn(1, slots)).coerceAtLeast(0)
                claimed.remove(key)
                pump()
                drained = pending.isEmpty() && active == 0
            }
            if (drained) {
                // 队列排空：交给上层检查有没有「用尽轮次但还没图」的条目
                runCatching { onDrained?.invoke() }
            }
        }

        /** 队列排空回调（在锁外调用）—— 用来给「出到一半停住」的条目补最后一轮 */
        @Volatile
        var onDrained: (() -> Unit)? = null

        private fun pump() {
            while (true) {
                val head = pending.minByOrNull { it.seq } ?: return
                // 队头槽位不够就停手：顺序优先于利用率
                if (active + head.need > slots) return
                pending.remove(head)
                active += head.need
                head.granted.complete(Unit)
            }
        }
    }

    /**
     * 排队等槽的上限（2026-12-14 定，2026-12-16 为提高）。
     *
     * 原 90 秒是按「一屏 20 张」设的。整目录改为一次性并发入队后（见 prefetch），
     * 一个几百条的目录、3 槽、单张最坏 30 秒，队尾要排十几分钟；90 秒会让
     * 大量条目「排队让位 → 5 秒后 bumpItem 重新排队 → 又排到同一位置 → 再超时」，
     * 陷入空转，图永远轮不到。这里提高到 15 分钟覆盖大目录。
     *
     * 提高是安全的：换目录 / 清缓存 / 离页时 retainOnly / drop / reset 都会
     * completeExceptionally 立即唤醒等待方（不是干等），后台超时也会 dropAllQueued；
     * 不会留下「空等满上限」的僵尸协程。卡片侧仍有自己的 90 秒窗口与磁盘命中兜底，
     * 排队久只是让卡片先返回占位、后台继续按序出图，不阻塞界面。
     */
    private const val QUEUE_MAX_WAIT_MS = 900_000L

    /**
     * 顺序队列的静默窗口（2026-12-14）。
     *
     * 一屏卡片的 load 是先后到达的（相隔几毫秒到几十毫秒）。若第一个到达的
     * 恰好是序号较大的那张，立刻放行就会让它抢在序号最小的前面 ——
     * 真机日志实证：`seq=12` 在 59.957 开始抽帧，`seq=7` 等到它跑完才轮到。
     *
     * 40ms 足以让同屏请求全部登记，又比单张抽帧（1 秒以上）小两个数量级，
     * 用户完全感知不到。
     */
    private const val ORDER_SETTLE_MS = 40L

    /**
     * SMB 连接压力状态（2026-12-12）。
     *
     * 用户报「出图会导致连接超时或连接失败」：抽帧并发把这条 2.4G 链路的会话压满时，
     * `readRange` 会抛 IOException、看门狗会强杀句柄 —— 界面上是「连接失败」，
     * 而且会连带列目录、播放首帧一起卡。
     *
     * 并发曾降回 2（现为 4），但**固定值总是赌**：链路状态会变（服务端忙、Wi-Fi 干扰、
     * 有人同时在播片）。所以再加一层自适应：连续遇到网络类异常就**临时让路**，
     * 冷却几十秒期间不再发起新的抽帧，把带宽和会话还给浏览/播放；
     * 冷却结束后自动恢复。比一路硬顶到超时更稳，也不会像永久降级那样再也快不起来。
     */
    private val networkStrainStreak = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var networkStrainUntil = 0L

    /**
     * 连续几次网络异常后开始让路。
     *
     * **3 → 5**（2026-12-13 用户报「蓝色星球这种高码率视频还是出图不全，
     * 而且特别容易导致连接超时失败」）。
     *
     * 高码率片源（4K HDR，单张要读 26MB）在这台机器上一次抽帧本身就要 6~7 秒，
     * 撞上服务端忙、Wi-Fi 抖一下就会超时 —— 这是**正常波动**，不是链路坏了。
     * 门槛设在 3 时，一个 4K 目录里滚两屏就能凑够 3 次，直接把整条链路冻结：
     * 用户看到的是「前面几张出图、后面全空着」。
     */
    private const val STRAIN_STREAK_LIMIT = 8

    /** 让路时长：足够服务端缓一口气，又不至于让人以为「又不干活了」 */
    private const val STRAIN_COOLDOWN_MS = 5_000L

    private fun noteNetworkStrain() {
        val n = networkStrainStreak.incrementAndGet()
        if (n < STRAIN_STREAK_LIMIT) return
        networkStrainStreak.set(0)
        networkStrainUntil = System.currentTimeMillis() + STRAIN_COOLDOWN_MS
        Log.w(TAG, "SMB 连接压力过大，暂停抽帧 ${STRAIN_COOLDOWN_MS}ms，把带宽让给浏览/播放")
    }

    /** 本轮是否被连接压力挡住（挡住期间不发起新的抽帧） */
    private fun strained(): Boolean {
        if (System.currentTimeMillis() >= networkStrainUntil) return false
        return true
    }

    /** 一次顺利的读：说明链路恢复了，清掉压力记账 */
    private fun noteNetworkHealthy() {
        if (networkStrainStreak.get() != 0) networkStrainStreak.set(0)
    }

    /**
     * 时长探测的并发上限（2026-12-17 由 4 降到 2）。
     *
     * 时长只读 256KB 容器头，但网络片源下每次都是一次同步阻塞的 SMB 往返，和抽帧
     * 的 4MB 片段抢同一条链路带宽。此前 4 路与抽帧 3 槽、尺寸 2 路叠加，把 [workScope]
     * 的线程和 SMB 会话一起压满，出图被严重拖慢。降到 2 路后，同时最多 2 个容器头在读，
     * 给抽帧留出链路余量（探测已回退到 workScope 单一池，靠 8 线程天然限流）。
     * 代价只是副标题的时长晚约 0.5~1 秒出现，用户基本无感 —— 用次要信息的这点延迟
     * 换出图速度，方向正确。
     */
    /**
     * 元数据（时长 + 分辨率）共用的单路闸（1 路）。
     *
     * 原来两者各占 2 路、与抽帧 3 槽叠加是 7 路 SMB 并发；后来合并为 2 路仍会与
     * 抽帧争抢同一条会话。2026-12-28 按 MX 对照统一为「顺序单路」：
     * 抽帧 [orderGate] 1 槽 + 元数据 1 路，总并发 2 路，控制面请求不再被洪峰淹没。
     */
    private val metaSemaphore = Semaphore(1)

    /**
     * 冷门容器分辨率兜底的单路闸（1 路）。
     * MediaMetadataRetriever 在部分 ROM 上构造即卡死，因此只在用户主动打开详情弹窗时
     * 按需触发、且绝不占用 [metaSemaphore]，避免连带堵死时长链与批量尺寸探测。
     */
    private val probeMmrSemaphore = Semaphore(1)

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

    /**
     * 取帧策略的总档位数：0 为自动，1..5 为固定时间点，共 6 档。
     *
     * 声明为 internal（而非 private）：单测要按这个数验证「六档目标点互不相同」
     * 与「重置会遍历全部档位」，别在测试里把 6 写死。
     */
    internal const val VARIANT_COUNT = 6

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

    // ---------------------------------------------------------------- 前后台

    /**
     * App 退到后台：**挂起**出图队列（2026-12-16 用户要求）。
     *
     * 「挂起」与 [pauseRemoteThumbs] 的「暂停」是两件事：
     *   · 本方法只让队列停在当前这一张之前，**已完成的图、排队中的条目全部保留**；
     *   · [pauseRemoteThumbs] 是播放网络视频时给首帧让路，会取消在跑的读。
     *
     * 后台不是「用户不要了」：看一眼消息就切回来是常态，直接取消等于白跑几 MB。
     * 但也不能一直挂在后台占着网络与唤醒 —— 超过 [BACKGROUND_KEEP_MS] 没回来，
     * 由 [dropIfBackgroundExpired] 真正丢弃。
     *
     * 实现上换掉 [foregroundGate]：把旧的 Deferred 换成一个新的未完成实例，
     * 正在 await 的那一批协程会挂在这个旧引用上 —— 它们本就该继续等，
     * 新建的实例才是「下一次放行」的目标。
     */
    fun onAppBackground() {
        if (backgroundSince > 0L) return
        backgroundSince = System.currentTimeMillis()
        foregroundGate = kotlinx.coroutines.CompletableDeferred()
        // **启动 60 秒超时丢弃定时器**（2026-12-16 深度审计）。
        // 上一版 scheduleBackgroundExpiry() 定义了却从未被调用 —— 队列挂起后
        // 永远不丢弃，只在回前台时才按超时判断一次。用户在后台待很久时队列
        // 一直占着，正是「后台出图慢且不全 / 后台占用」抱怨的来源之一。
        scheduleBackgroundExpiry()
        Log.i(TAG, "进入后台，出图队列挂起")
    }

    /**
     * App 回到前台：放行队列。
     *
     * 先判是否已超保留窗口 —— 超了就不该再放行，直接按「丢弃」处理
     * （见 [dropIfBackgroundExpired]）。这里再判一次是因为
     * 超时丢弃依赖定时器，而进程被系统挂起时定时器本身也可能没跑。
     */
    fun onAppForeground() {
        val since = backgroundSince
        backgroundSince = 0L
        if (since > 0L && System.currentTimeMillis() - since >= BACKGROUND_KEEP_MS) {
            Log.i(TAG, "后台超时回前台，丢弃队列")
            dropAllQueued()
            _thumbVersion.value = _thumbVersion.value + 1
            // **等待窗口已耗尽的卡片还要靠 epoch 重启**（2026-12-16）。
            // thumbVersion 只能叫醒仍在等待循环里的卡片；后台期间等满 90s×续期
            // 退出的那些卡片既不订阅 thumbVersion 也不订阅 itemVersion，
            // 只有 epoch 变化才会重启它们的 LaunchedEffect 重新 load。
            // epoch 不进 remember 的 key（见 VideoThumb），旧图先保留不闪回占位。
            _epoch.value += 1
            return
        }
        // **两代闸门都要放行**（2026-12-16 深度审计发现）：
        // 后台期间被换掉的旧 Deferred（正在被 await 的那份）与新的这份，
        // 少放行任何一个都会让对应那一批协程永久挂住。
        listOfNotNull(
            pendingGate as? kotlinx.coroutines.CompletableDeferred<Unit>,
            foregroundGate as? kotlinx.coroutines.CompletableDeferred<Unit>,
        ).distinct().forEach {
            if (!it.isCompleted) it.complete(Unit)
        }
        pendingGate = null
        // **回前台必须自增版本号唤醒被拦下的卡片**（2026-12-16）。
        //
        // load 在后台期间直接返回 null（见那里的说明），那些卡片就停在占位/旧图上。
        // 若不在这里广播一次，它们没有任何理由重新 load —— 用户切回来看到的
        // 就是「切出去再回来，图全不出了」。
        //
        // 只在**真的刚从后台回来**时自增（since > 0L），冷启动与转场都不会走到这里，
        // 也就不会引发请求风暴。
        if (since > 0L) {
            _thumbVersion.value = _thumbVersion.value + 1
            // 同上：后台较久（未超 60s，但已耗尽卡片等待窗口）时，
            // 退出的卡片只有 epoch 能重新唤醒，缺这一句就是「切回来部分卡片永远没图」。
            _epoch.value += 1
        }
        Log.i(TAG, "回到前台，出图队列放行")
    }

    /**
     * 后台待够 [BACKGROUND_KEEP_MS] 就丢弃队列（2026-12-16 用户要求：
     * 「超时后直接删除队列，避免后台占用」）。
     *
     * 由 [onAppBackground] 起一个延时任务调用；回前台时若还没触发，会在
     * [onAppForeground] 里就地判一次并取消这个定时器（见那里）。
     */
    private fun scheduleBackgroundExpiry() {
        workScope.launch {
            kotlinx.coroutines.delay(BACKGROUND_KEEP_MS)
            if (backgroundSince > 0L &&
                System.currentTimeMillis() - backgroundSince >= BACKGROUND_KEEP_MS
            ) {
                Log.i(TAG, "后台超时，丢弃出图队列")
                dropAllQueued()
            }
        }
    }

    /**
     * 真正丢弃所有排队/在跑的出图任务。
     *
     * 与 [cancelPendingThumbs] 的区别：那个用于「换目录/离页」，
     * 会把 inflight 全部打断；这里是「用户已经走了很久」，
     * 语义上等同于一次收工 —— 队列、序号、预热链全部清掉，
     * 但**已落盘的缓存不动**，回来时磁盘命中照样立刻出图。
     */
    private fun dropAllQueued() {
        prefetchJobs.forEach { runCatching { it.cancel() } }
        prefetchJobs.clear()
        prefetchJob = null
        // 这里不重置 extractRounds：后台熔断清队列不是「用户重新进入目录」，
        // 否则网络异常会不断清轮次、让三轮上限形同虚设，形成无限重试与超时风暴。
        cancelPendingThumbs()
        // 放行闸门重建：取消的协程在 finally 里会 await 到它，
        // 让它保持「已完成」状态，避免这些协程在收尾路径上又挂住。
        foregroundGate = kotlinx.coroutines.CompletableDeferred(Unit)
        // 旧的那份也要一起放行，否则还在等它的协程跟着被丢弃却醒不过来（2026-12-16）
        (pendingGate as? kotlinx.coroutines.CompletableDeferred<Unit>)?.let {
            if (!it.isCompleted) it.complete(Unit)
        }
        pendingGate = null
    }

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
     * 投屏期间强制压住网络缩略图：同一台服务器既要给电视供流，又要响应手机端的
     * 目录浏览，抽帧的 4~20MB 大块读会把列目录与供流一起拖到超时。
     *
     * 与 [pauseRemoteThumbs] 不同，这个持锁不会被 [resumeRemoteThumbs] 解除：
     * 进目录（SmbBrowserScreen）、退出播放页（releaseMedia / syncThumbAccess）
     * 等各种路径都会调 resumeRemoteThumbs，单个调用方漏判就会在投屏中重新唤醒抽帧。
     * 所以把「是否处于投屏」收在 Thumbnails 内部，投屏开始置位、断开时由 Playback 统一释放。
     */
    @Volatile
    private var castHold = false

    fun holdForCast(active: Boolean) {
        castHold = active
        if (active) pauseRemoteThumbs()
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
        // 投屏会话期间一律保持暂停：投屏时要在同一 Wi-Fi / 同一台 SMB 服务器上
        // 给电视供流，任何路径（进目录、退出播放页、回前台）都不允许把抽帧放出来
        if (castHold) {
            remotePaused = true
            return
        }
        // 即使 remotePaused 已是 false 也要自增版本号：下拉刷新/进入页面时
        // 卡片可能正停在「等 thumbVersion 再取」的状态，早退会让它永远不出图。
        //
        // **但要节流**（2026-12-09）：全局版本自增会唤醒全屏所有没图的卡片重新 load，
        // 20 张卡就是近 200 次 load + 抽帧任务重建。连续进出多个文件夹时，每次进入
        // 都触发一次风暴，上一轮任务还没跑完又叠一轮 —— 用户感知就是「连进几个目录
        // 之后越来越卡，再点重置缩略图半天没反应」（任务队列被堵死）。
        // 500ms 内只放行一次，连续翻页不会累积。
        remotePaused = false
        // **恢复后补一次排空检查**（2026-12-28 深度自检）：队列在「播放中/投屏」
        // 被暂停时排空的，scheduleRevive 会因 remotePaused/castHold 直接返回，
        // 之后没有任何事件再触发补跑 —— 积压/停滞条目就永远停在占位图标上。
        // 这里顺带调度一次（有明显去抖，无积压时直接返回，不产生开销）。
        runCatching { scheduleRevive() }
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
     * 队列占满，用户再点「重置缩略图」只能排到队尾，
     * 表现就是「连进几个目录越来越卡，重置缩略图半天没反应」。
     *
     * 只取消尚未完成的：已经落盘的图不受影响，下次进入照常磁盘命中直接出图。
     */
    fun cancelPendingThumbs() {
        // **取消全部预热链，而不只是最后一条**（2026-12-16 修）。
        // 目录预热已从 24 条扩到整目录，链存活时间从几秒变成几分钟；
        // 用户连进多个目录时会有多条链并存。这里（播放 / 清缓存 / 后台超时
        // 等全局暂停场景）若只取消 prefetchJob 指向的最后一条，其余链会继续
        // 抽帧、抢 SMB 带宽 —— 播放时表现为起播被拖慢，清缓存后旧链又写回图。
        // prefetchJobs 是全部存活链的集合，必须一并取消清空。
        prefetchJobs.forEach { runCatching { it.cancel() } }
        prefetchJobs.clear()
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
        // **排队条目必须一起清**（2026-12-14）：它们没有对应的 inflight 任务
        // （还没拿到槽，协程挂在 OrderGate 上），只清 inflight 会让这些协程
        // 一直等下去，把队位和序号占死 —— 下一个目录的请求永远排在它们之后。
        // OrderGate 的 acquire 会在协程取消时自动摘除，这里再兜一次底。
        requestSeqs.clear()
        // **pending 必须整体清空，不能按 key 逐个 drop**（2026-12-14 真机定位）：
        // 上一行已经 clear() 了 requestSeqs，此时再遍历它的 key 去 drop 一个都匹配不上，
        // 而 registerQueueOrder 在换目录时还会先 retainAll 把旧 key 抹掉 ——
        // OrderGate 里那些上一目录的 entry 就此变成永久僵尸，它们的序号比新目录小，
        // 新目录的每一张都排在它们后面。
        //
        // **这里必须用 reset() 而不是 retainOnly(emptySet())**（2026-12-16 修正）。
        //
        // 两者都清 pending，差别在 active：retainOnly 刻意不动它（怕影响正在读的
        // 那几张），但这条路径上 inflight 已全部 interrupt+cancel，那些 release
        // 未必来得及跑完 —— 被卡住的阻塞读可能几十秒后才走 finally。
        // 期间 active 一直挂满，换回来的目录每次 pump 都因 active + need > slots
        // 直接返回，一张都放不出来。用户看到的就是
        // **「切换目录后，原来的目录再也不会出图」**。
        orderGate.reset()
        // 这里同样不重置 extractRounds：后台熔断/暂停清队列不是重新进入目录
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
     * 又给 UI 与播放留出余量。真正的读并发仍由 [orderGate] 的槽位与
     * `localSemaphore`(4) 收窄，这里只是防止**线程创建本身**失控。
     *
     * ---
     *
     * 后台任务的异常兜底（2026-12-16，修「打开四个目录回第一个直接闪退到桌面」）。
     *
     * 这一层是**进程级保险**：[workScope] 的所有 launch/async 都是缩略图后台工作，
     * 它们失败的正确结果只是「这一张没出图」，绝不该让整个 App 退出。
     *
     * 为什么必须有：上一轮把 [prefetch] 改成整目录一次性并发 launch 后，
     * 一个几百条的目录会同时挂起上千个子协程；它们内部虽大多包了 runCatching，
     * 但 [isNearlyBlank] / [memory.put] / LruCache 淘汰回调等仍有未捕获路径。
     * `SupervisorJob` 只保证「一个子协程失败不 cancels 兄弟」，却**不吞异常**——
     * 顶层 launch 的未捕获异常照样交给默认 CoroutineExceptionHandler，最终到
     * Thread.UncaughtExceptionHandler → 进程立即退出（用户看到的就是闪退到桌面）。
     * 这种崩溃是 Java 层异常，不会留 native tombstone、也不一定进 DropBox，
     * 所以现场极难拿到。这里用独立 TAG 记栈，下一个包即便再出错也能抓到根因，
     * 同时保证不再闪退。
     */
    private val thumbCrashHandler = kotlinx.coroutines.CoroutineExceptionHandler { ctx, t ->
        Log.e(
            "MPPthumbCrash",
            "后台缩略图异常已拦截（不影响进程）：${t.javaClass.name} ${t.message}",
            t,
        )
    }

    private val workScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(8) + thumbCrashHandler,
    )

    init {
        // 队列排空 → 检查「用尽轮次但还没图」的条目并补跑（2026-12-28「出到一半停住」）。
        // 放在 init 里注册：orderGate 在类初始化时先于本块构造，onDrained 的调用点在锁外，
        // 不会与 here 的构造形成循环。
        orderGate.onDrained = { scheduleRevive() }
    }

    // 2026-12-17 回退「探测剥离到独立池」：probeScope 的 4 线程与 workScope 的 8 线程
    // 叠加成 12 路物理并发，时长(2)+尺寸(2)+抽帧(3) 能同时满额打在 SMB 上。
    // 项目在 12-12 / 12-16 两次实测确认：这条 2.4G 链路吞吐是硬上限，并发一高就把
    // smbj 会话压到「连接超时 / 连接失败」，连列目录和播放首帧一起慢 —— 用户报的
    // 「刚进入就超时」正是这个。现在探测全部回到 workScope 单一池，受 8 线程天然
    // 限流；时长/尺寸各自信号量仍保留（2），不会挤穿抽帧。
    private val inflight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    /** 正在跑的重置任务：连点「重置缩略图」时取消上一轮，避免两轮互相覆盖旧图/新图 */
    private val resetJobs = ConcurrentHashMap<String, Job>()

    /**
     * 正在跑的预热任务。
     *
     * **换目录时不再取消旧的**（2026-12-16 用户反馈：
     * 「目前出图只能在对应文件夹中等待，出去就不生成了」）。
     *
     * 原实现每次 prefetch 都先取消上一条链，于是预热链**只服务于
     * 当前所在的目录**：一离开，正在跑的那张被中断、后面排队的全部丢弃。
     * 用户看到的就是「必须停在这个文件夹里等，切走就再也不生成」——
     * 而抽帧单张要读几 MB、耗时以秒计，一个 30 条的目录站在那儿等完要好几分钟。
     *
     * 现在允许上一条链跑完：队列里每条都是独立的一次抽帧，
     * 多跑一条链不会算错结果（每个 key 的落盘是幂等的）。
     * 并发与顺序统一交给 [orderGate]：预热和可见卡片共用一条全局 FIFO 队列，
     * 按序号先后出图（先见先得），离开目录后旧链继续排队出图。
     */
    @Volatile
    private var prefetchJob: kotlinx.coroutines.Job? = null

    /**
     * 进后台后队列保留多久（2026-12-16 用户要求：
     * 「超时前进入软件可以恢复，超时后直接删除队列，避免后台占用」）。
     *
     * 取 60 秒的依据：
     *   · 用户「切出去看一眼消息/回个微信再切回来」通常在十几秒内 ——
     *     这段时间保留队列，回来时那张正在读的能继续跑，不必从头再读几 MB；
     *   · 超过一分钟还没回来，大概率是「这次不看了」，
     *     此时继续占着网络与 CPU 只是白白耗电，不如直接丢弃（缓存不受影响）。
     *
     * 60 秒也是系统对后台进程开始收紧的临界区附近：再长，进程可能先被冻结，
     * 队列留着也跑不动。
     */
    private const val BACKGROUND_KEEP_MS = 60_000L

    /** 所有仍在跑的预热链（可能同时有多条，见 [prefetchJob] 的说明） */
    private val prefetchJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<kotlinx.coroutines.Job>()

    /**
     * 前后台闸门：App 进后台时挂起队列，回前台放行（2026-12-16 用户要求）。
     *
     * 为什么不是「后台直接取消」：用户切出去看一眼微信就回来是常态，
     * 一取消就等于白跑（每张要读几 MB、几秒起步）。所以进后台只**挂起**，
     * 队列与已读到的进度都留着；超过 [BACKGROUND_KEEP_MS] 没回来才真正丢弃。
     *
     * 用 CompletableDeferred 而不是 Semaphore：挂起期间不应占用许可，
     * 恢复时也不该有「谁先抢到」的顺序问题 —— await 一个未完成的 Deferred
     * 就是纯粹地等，放行时全部一起醒。
     */
    @Volatile
    private var foregroundGate = kotlinx.coroutines.CompletableDeferred(Unit)

    /**
     * 进后台那一刻「正在被等待」的那份闸门（2026-12-16 深度审计补上）。
     *
     * [onAppBackground] 会把 [foregroundGate] 换成一个新的未完成实例，
     * 但已经在 await 的协程手里攥着的是**换之前那一份**。
     * 回前台时只放行新的那一份，旧的那批协程就永远醒不过来
     * —— 表现为「切出去再切回来，队列不动了」。
     * 这里记下它，回前台时两代一起放行。
     */
    @Volatile
    private var pendingGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** 后台已待多久；0 表示在前台。用于判定是否超过保留窗口 */
    @Volatile
    private var backgroundSince = 0L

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
    /**
     * 已因「片段构建成功但没出图」回退过几次标记（itemId → 次数）。
     * 配合 [MAX_MP4_CLIP_REBUILDS] 限制重建次数；重进目录 / 清缓存 / 重置时清零。
     */
    private val mp4ClipRebuilds = ConcurrentHashMap<String, Int>()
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
     * 每次失败都占满抽帧并发（当时 `REMOTE_THUMB_CONCURRENCY=2`），
     * 把同目录其它正常视频的抽帧全堵住 —— 用户体感就是
     * 「连续进出几个大视频目录之后，再点目录要等二十秒才进去」。
     *
     * 冷却只在内存里、10 分钟后自动重试，不落盘、不会永久剥夺，
     * 网络抖动恢复后照样能出图。
     */
    private val thumbCooldownUntil = ConcurrentHashMap<String, Long>()

    /**
     * 「这条视频全部路径都失败过」的冷却时长。
     *
     * **10 分钟 → 3 分钟 → 20 秒**（2026-12-14 用户报「纪录片卡住」后第三次下调）。
     *
     * 真机日志暴露的问题：1917 失败一次后进入冷却，卡片每 2.5 秒来一轮请求，
     * 全部被打回「抽帧冷却中，暂缓 … 剩余=126s」，**持续两分钟界面完全静止**。
     * 用户看到的就是「卡住、没反应、还超时报错」。
     *
     * 3 分钟对「一次网络抖动/一次错误判废」的惩罚过重：这类失败往往是
     * **一次性的**（换档后下一次就能出图，1917 上轮 17MB 就是第二轮才成功）。
     * 20 秒足够避开「进目录瞬间十几张卡同时失败」的放大效应，
     * 又能让换档重试在用户还能接受的时间窗内发生。
     *
     * 真正取不出画面的文件也不怕多试几次：`retryCounts` 有长退避（30s→2min），
     * 且 `.nothumb3` 落盘标记仍然保留（连续两次失败才写），不会无限重读。
     */
    private const val THUMB_COOLDOWN_MS = 20L * 1000

    /**
     * 排队让位后的兜底叫醒间隔（2026-12-14）。
     *
     * 正常路径由 [OrderGate] 在槽位释放时立即放行下一个 —— 纯事件驱动，
     * 没有轮询。这里只兜一种情况：持有槽的任务异常卡死（`withExtractTimeout`
     * 之外的死角），导致队列没人推。到点若它还在队里，就 bump 一次重新请求。
     */
    private const val QUEUE_WAKE_MS = 5_000L

    /**
     * 自动重试计数。
     *
     * 抽帧任务「跑完但没图」（SMB 读超时、容器异常）时，卡片会停在占位图标上；
     * 而卡片自己不会再次发起请求 —— 之前的表现就是「有的缩略图一直没有」，
     * 除非用户退出目录再进来。这里记次数并安排退避重试，最多 [MAX_QUIET_RETRIES] 次。
     */
    private val retryCounts = ConcurrentHashMap<String, Int>()

    /**
     * 本轮因「排队超时让位」而跳过的 key（2026-12-14）。
     *
     * 排队超时让位时 extractOutcome 返回 null，task 立即完成；若外层按「跑完没图」
     * 处理会调 scheduleQuietRetry → bumpItem → 卡片（itemVersion 是 effect key）重启
     * → 再 load → 再排队 → 再 bump，形成每 0.5 秒一次的空转风暴（真机实测）。
     * 占着 claimed 的那一份（真正抽帧者）无论成功还是失败都会统一唤醒这张卡，
     * 让位者不需要也不允许自己再排一次叫醒（2026-12-17 第二层修复）。
     */
    private val queuedSkip = ConcurrentHashMap.newKeySet<String>()

    /**
     * 已为「免读标记到期」排过叫醒的 key（2026-12-14）。
     *
     * 免读命中时卡片仍每 2.5 秒轮询 load，若不去重会排出几十个定时器。
     * 集合保证每条只排一个，到期叫醒后移除。
     */
    private val skipWakeScheduled = ConcurrentHashMap.newKeySet<String>()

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

    /** 正在补时长的视频：同一时刻只跑一个，避免列表滚动时重复请求服务端 */
    private val durationInflight = ConcurrentHashMap.newKeySet<String>()

    /** 本次运行里探测时长失败过的视频：别每次进目录都重跑一遍慢探测 */
    private val durationFailed = ConcurrentHashMap.newKeySet<String>()

    /**
     * 回退 MP4 重排片段的「一生只试一次」标记（2026-12-17）。
     *
     * 片段路径没出图时调用：构建返回 null、或构建成功但取帧失败 / 被外层超时中断。
     * 回退让下一轮重试（含 quiet retry、重进目录）仍能走这条最快路径，而不是永久
     * 退化到容易超时的完整数据源。用 [mp4ClipRebuilds] 限制回退次数——超过上限就
     * 让标记保持消耗，避免真解不出的片源每次滚动都重读约 21MB 把 SMB 拖死。
     */
    private fun rollbackMp4Clip(itemId: String) {
        val used = mp4ClipRebuilds[itemId] ?: 0
        if (used >= MAX_MP4_CLIP_REBUILDS) {
            Log.w(TAG, "MP4 片段回退已到上限，保持标记消耗 $itemId")
            return
        }
        mp4ClipRebuilds[itemId] = used + 1
        val removed = mp4ClipTried.remove(itemId)
        if (removed) Log.w(TAG, "MP4 片段未出图，回退一次性标记（第${used + 1}次）$itemId")
    }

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
    suspend fun probeSize(
        context: Context,
        item: VideoItem,
        server: SmbServer? = null,
        allowMmrFallback: Boolean = false,
    ): Pair<Int, Int>? {
        cachedSize(context, item)?.let { return it }
        return try {
            when (item.source) {
                MediaSource.LOCAL -> withContext(Dispatchers.IO) { probeLocalSize(context, item) }
                MediaSource.SMB -> probeRemoteSize(context, item, server, allowMmrFallback)
                MediaSource.STREAM -> null
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("MPPthumb", "详情分辨率探测失败：${t.javaClass.simpleName} ${t.message}")
            null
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
            // **头部改为渐进读取**（2026-12-12 用户要求「读的数据量越小出图越快」）。
            //
            // 原来一上来就读 8MB。但真机日志自己写着「这批就是 256KB 内命中」——
            // 绝大多数 faststart mp4 的 moov 就在前几百 KB，8MB 里 7.7MB 是白读的，
            // 而服务端上每张卡多读 7.7MB，一屏 20 张就是 150MB 无谓流量。
            // 现在先读 [MP4_HEAD_PROBE_BYTES]，找不到 moov 再补读到 [MP4_HEAD_BYTES]：
            // 常见路径读量降到 256KB（快 30 倍），罕见的大 moov 仍能覆盖。
            val totalLen = total
            val probeLen = minOf(totalLen, MP4_HEAD_PROBE_BYTES.toLong()).toInt()
            // 2026-12-17 三链合一：第一档 0~256KB 走共享头缓存，与时长链(backfillDuration)、
            // 分辨率链(probeRemoteSize)复用同一段字节。冷缓存进目录时这段原本被读三遍。
            // 若并发中别人已读，这里直接命中；若没有，这里读一次、另外两条随后命中。
            var head = sharedMp4Head(server, item.uri, totalLen) ?: run {
                Log.w("MPPthumb", "MP4 片段跳过：读头 ${probeLen / 1024}KB 失败 ${item.fileName}")
                return@runCatching null
            }
            val moovAtProbe = indexOfAscii(head, "moov", 0)
            if (moovAtProbe >= 4 && totalLen > probeLen) {
                // **moov 标记命中 ≠ moov 读全了**（2026-12-14 HND-780 真凶）。
                // 该片 moov 有 9.5MB，标记在偏移 32（落在 256KB probe 内），旧逻辑
                // 一见标记就停读，拼出的片段只剩 250KB 索引（缺 stsz/co64 后半），
                // MMR 打开后读不到有效轨道 → 所有 probe 0ms 失败、数据源读取 0KB。
                // 这里按 box 自己声明的 size 精确补读到 moov 末尾：既读全，又不浪费。
                val moovStartProbe = moovAtProbe - 4
                val rawSizeProbe = readInt32(head, moovStartProbe).toLong() and 0xffffffffL
                val moovSizeProbe = if (rawSizeProbe == 1L) {
                    readInt64(head, moovStartProbe + 8)
                } else rawSizeProbe
                val moovEndProbe = moovStartProbe.toLong() + moovSizeProbe
                if (moovSizeProbe in 8L..MP4_MAX_MOOV_BYTES.toLong() &&
                    moovEndProbe > head.size && moovEndProbe <= totalLen
                ) {
                    // 多带 64KB 覆盖紧随其后的 mdat 头：精简成功会走 assembleMp4，
                    // 它要靠 head 里的 mdat 标记算 body 起点，缺了就直接放弃。
                    val needLen = (moovEndProbe + 64 * 1024L).coerceAtMost(totalLen).toInt()
                    Log.w(
                        "MPPthumb",
                        "moov 补读 ${head.size / 1024}KB→${needLen / 1024}KB " +
                            "(box ${moovSizeProbe / 1024}KB) ${item.fileName}",
                    )
                    SmbClient.readRange(server, item.uri, 0L, needLen)?.let { head = it }
                        ?: Log.w("MPPthumb", "MP4 moov 补读失败 ${item.fileName}")
                }
            } else if (moovAtProbe < 0 && totalLen > probeLen) {
                // **先试尾部 moov，再考虑整读 8MB 头部**（2026-12-28 实测修复）。
                //
                // 士兵突击这批 1080p WEB-DL MP4 全是「非 faststart」：moov 在文件尾部。
                // 旧逻辑前 256KB 没找到 moov 就先把 0~8MB 头部整段读一遍（纯浪费），
                // 读完仍无 moov 才去读尾部，再加 3MB mdat 前缀 —— 每张实际读 12MB、
                // 耗时 2.4~4.7 秒，还经常在 6 秒首轮预算里刚好超时。
                // 现在先用一次尾部探测（buildTailMoovClip 内部最多读 1MB，找到即拼片段），
                // 尾部没有 moov 才退回读头部 8MB（moov 在中间的极少数片源）。
                val tailClip = buildTailMoovClip(context, item, server, head)
                if (tailClip != null) return@runCatching tailClip
                val fullLen = minOf(totalLen, MP4_HEAD_BYTES.toLong()).toInt()
                if (fullLen > probeLen) {
                    SmbClient.readRange(server, item.uri, 0L, fullLen)?.let { head = it }
                        ?: Log.w("MPPthumb", "MP4 片头补读失败 ${item.fileName}")
                }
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
            // **出图时顺手解析时长，省掉一次独立的头部读**（2026-12-16 用户质疑：
            // 「缩略图出图读文件头取不到时长分辨率信息么，为什么要分两次做」）。
            //
            // 答案是一点没错：这两件事本来就该在同一次读取里完成。
            // 出图这条路径读的 `head` 里**已经包含完整 moov**，而
            // `moov → mvhd` 正是时长的唯一来源（见 [readMp4DurationMs]）。
            // 原来分开做的代价：进目录时每条视频都要为时长**再发一次 16KB 顺序读**
            // （`backfillDuration` 的渐进快路径），一屏 20 条就是 20 次额外 SMB 往返 ——
            // 单次虽只有几毫秒，但要排队、要和抽帧抢连接，正是「时长比图出得还慢」的由来。
            //
            // 这里读到 head 就地解析一次（纯内存计算、微秒级，不发请求），
            // 命中就写进 `knownDurations` 并落盘 `.dur`。
            // 关键：**这段 head 是原片自身的 moov**（片段还没被改写），
            // 所以读到的是整片真实时长，不存在「片段时长不可信」的问题。
            if (!knownDurations.containsKey(item.id)) {
                val durMs = runCatching { readMp4DurationMs(head) }.getOrDefault(0L)
                if (durMs > 0L && plausibleDuration(item, durMs)) {
                    recordDuration(context, item, durMs)
                }
            }
            // **分辨率同理，一并解析**（2026-12-16）。
            //
            // probeRemoteSize 为拿宽高要单独读 256KB 头部，而这里的 head
            // 已经包含 moov → trak → tkhd，宽高就在里面（[readMp4PixelSize]）。
            // 同一份字节解析两次纯属浪费，而且那一读还要排在 metaSemaphore(2) 后面。
            if (cachedSize(context, item) == null) {
                runCatching { readMp4PixelSize(head) }.getOrNull()?.let { (w, h) ->
                    if (w > 0 && h > 0) rememberSize(context, item, w, h)
                }
            }
            // 登记 avc3：必须在 fillSampleEntrySize 改写 tag 之前检测（改写后 stsd 变 avc1）。
            // 只在 stsd 之后找，避免 ftyp 品牌串等处的假匹配。
            val stsdAt = indexOfAscii(head, "stsd", 0)
            if (stsdAt >= 0 && indexOfAscii(head, "avc3", stsdAt) >= 0) {
                avc3ClipItems.add(item.id)
            } else {
                avc3ClipItems.remove(item.id)
            }
            // 大 moov 精简（K20 Pro 真机）：moov 超过 512KB 时，sample table 动辄
            // 十几万条。优先用 [rebuildMoovHeadClip] 把视频轨裁到片头 12MB 并重排
            // stts/stsz/stco/stss（moov 降到约 10KB）；失败再回退到仅删音轨的
            // [trimMoovKeepVideo]。两者都交给 assembleMp4 统一平移 stco、回填尺寸。
            //
            // **超大 moov（>2MB）不重建，走原样拼接**（2026-12-14 HND-780）。
            // rebuildMoovHeadClip 只裁 stts/stsz/stco/stss，遇到 ctts 条目数完全不同
            // 的片源（HND 有 21 万条 ctts、avc3 编码）会因表长度不一致写出错位 moov，
            // MMR 判定轨道损坏、probe 0ms 全败。而 moov 补读已经把完整索引读进 head、
            // 且 mdat 紧随其后——直接 head+body 原样拼接就是原文件前缀的精确副本，
            // 偏移天然正确、sample table 天然一致。代价是片段约 12MB、解析稍慢，
            // 用户已明确接受「大视频慢点出图」。
            val moovStart = moovAt - 4
            if (moovStart >= 0) {
                val rawSize = readInt32(head, moovStart).toLong() and 0xffffffffL
                val moovSize = if (rawSize == 1L) readInt64(head, moovStart + 4) else rawSize
                if (moovSize in (512 * 1024L)..(2 * 1024 * 1024L) &&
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
            // **faststart 片段也要回填 stsd 宽高**（2026-12-14 HND-780 的真凶）。
            //
            // 回填（fillSampleEntrySize）此前只在「尾部 moov 重排」那条分支调用，
            // faststart（moov 本就在头部）直接把 head+body 原样拼起来。但这批
            // WEB-DL/压制片即便 faststart，stsd 里的 avc1/hvc1 宽高也常写成 0，
            // 只有 tkhd 有真实尺寸 —— MMR 建解码器读 stsd 拿到 0 就直接放弃，
            // 表现就是「片段生成成功、索引也对，却一帧都取不出」。HND-780（5.8GB
            // 低码率 MP4，moov 在头）自动/手动重置都出不来图，正是这一条。
            // 回填只改 avc1/hvc1 的宽高两个字段，不动偏移、不改结构，对原本
            // 宽高正常的文件是空操作，零风险。
            fillSampleEntrySize(head)
            // 数据段：接着头部往后读一段（顺序，不跳读）。
            // avc3 片源片头黑场长，用 12MB 覆盖到正片（约 14 秒）。
            //
            // **低码率分档**（2026-12-14，借鉴 MX Player）：3MB 片段是按
            // 「1080p ~2MB/s × 约 1.5 秒」估的。低码率片源（≤1.2MB/s）读 2MB
            // 就够覆盖 1.5 秒以上，仍是安全区间（实测 MKV 侧 4 秒档有效，
            // 对应到 MP4 的 mdat 前缀约 2MB），单张读量降三分之一。
            // 高码率不动：3MB 对 4K 只是「刚好够一个 GOP」，再压就取不到帧。
            val bodyStart = head.size.toLong()
            val lowRateMp4 = run {
                val durMs = knownDurations[item.id] ?: 0L
                val bps = if (durMs > 0L) total.toDouble() / (durMs / 1000.0) else 0.0
                bps > 0.0 && bps <= 1.2 * 1024 * 1024
            }
            val clipBytes: Long = when {
                avc3ClipItems.contains(item.id) -> MP4_AVC3_CLIP_BYTES.toLong()
                lowRateMp4 -> 2L * 1024 * 1024
                else -> MP4_CLIP_BYTES.toLong()
            }
            val bodyLen = minOf(clipBytes, (total - bodyStart).coerceAtLeast(0L)).toInt()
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
            // **尾部两级探测**（2026-12-15）：先读 [MP4_TAIL_PROBE_BYTES]，
            // moov 落在其中就到此为止；只有大索引才补读到 [MP4_TAIL_BYTES]。
            // 1080p 剧集的 moov 实测多在 300~800KB，原来无条件读 4MB 属于白读，
            // 一屏十几张就是几十 MB 的 SMB 流量 —— 用户要求「不要给 SMB 大压力」，
            // 减读取量正是既不增压、又能加速的唯一办法（并发数保持不变）。
            val probeLen = minOf(total, MP4_TAIL_PROBE_BYTES.toLong()).toInt()
            var tailLen = probeLen
            var tailStart = total - tailLen
            var tail = SmbClient.readRange(server, item.uri, tailStart, tailLen)
                ?: return@runCatching null
            if (indexOfAscii(tail, "moov", 0) < 4 && total > probeLen) {
                // 首探没找到：扩到 4MB 再读一次（只多读增量部分，不重复整段）
                val fullLen = minOf(total, MP4_TAIL_BYTES.toLong()).toInt()
                if (fullLen > probeLen) {
                    val extraLen = fullLen - probeLen
                    val extraStart = total - fullLen
                    val extra = SmbClient.readRange(server, item.uri, extraStart, extraLen)
                    if (extra != null) {
                        val merged = ByteArray(extra.size + tail.size)
                        extra.copyInto(merged, 0)
                        tail.copyInto(merged, extra.size)
                        tail = merged
                        tailLen = fullLen
                        tailStart = extraStart
                    }
                }
            }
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
                // 与上面同一套两级探测：先 1MB，找不到再补到 4MB（只读增量）
                val probeLen2 = minOf(total, MP4_TAIL_PROBE_BYTES.toLong()).toInt()
                var tailLen = probeLen2
                var tailStart = total - tailLen
                var tail = SmbClient.readRange(server, item.uri, tailStart, tailLen)
                    ?: return@runCatching null
                if (indexOfAscii(tail, "moov", 0) < 4 && total > probeLen2) {
                    val fullLen = minOf(total, MP4_TAIL_BYTES.toLong()).toInt()
                    if (fullLen > probeLen2) {
                        val extraLen = fullLen - probeLen2
                        val extraStart = total - fullLen
                        val extra = SmbClient.readRange(server, item.uri, extraStart, extraLen)
                        if (extra != null) {
                            val merged = ByteArray(extra.size + tail.size)
                            extra.copyInto(merged, 0)
                            tail.copyInto(merged, extra.size)
                            tail = merged
                            tailLen = fullLen
                            tailStart = extraStart
                        }
                    }
                }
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
        // avc3（带带内 SPS/PPS 的 AVC）同样会把 width/height 写成 0：
        // HND-780 的 stsd 就是 avc3 + 0×0（离线解析确认），漏掉它就前功尽弃。
        for (tag in listOf("avc1", "avc3", "hvc1", "hev1", "av01", "vp09", "mp4v")) {
            val at = indexOfAscii(moov, tag, stsd)
            if (at < 4) continue
            val boxAt = at - 4
            val boxSize = readInt32(moov, boxAt)
            if (boxSize !in 16..moov.size) continue
            val whAt = boxAt + 8 + 6 + 2 + 2 + 2 + 12
            if (whAt + 4 > boxAt + boxSize) continue

            // **avc3 → avc1**（2026-12-14 HND-780 真凶）。
            // avc3 = "AVC with in-band SPS/PPS"，K20 Pro 的 MediaMetadataRetriever
            // 对 faststart 片段里的 avc3 轨道识别不了：本地片段/完整数据源两条系统
            // 路径都 0ms 失败、数据源读取 0KB，连一次解码都没尝试。而该片 avc3
            // sample entry 里**带有 avcC box**（离线确认偏移 +86，含 SPS/PPS），
            // 因此直接把 codec tag 改成 avc1 是安全的：解码器从 avcC 拿参数集即可。
            // 4 字节等长改写，不动 box 大小、不动偏移，对 avc1 是空操作。
            if (tag == "avc3") {
                // 安全闸：avc1 靠 avcC 里的 SPS/PPS 初始化解码器。只有这个 avc3
                // entry 内确实带 avcC 才改；纯 in-band（无 avcC）的片子改写后反而
                // 会让解码器找不到参数集，弄坏原本能出的图。子 box 从
                // VisualSampleEntry 固定段（header 8 + 78）之后开始。
                val childStart = boxAt + 8 + 78
                val avcCAt = if (childStart < boxAt + boxSize) {
                    indexOfAscii(moov, "avcC", childStart)
                } else -1
                if (avcCAt in childStart until boxAt + boxSize) {
                    moov[at] = 'a'.code.toByte()
                    moov[at + 1] = 'v'.code.toByte()
                    moov[at + 2] = 'c'.code.toByte()
                    moov[at + 3] = '1'.code.toByte()
                    Log.w("MPPthumb", "avc3 兼容改写为 avc1（含 avcC）")
                } else {
                    Log.w("MPPthumb", "avc3 无 avcC，保持原 tag")
                }
            }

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

    /**
     * 尾部的**首探**读取量：先用它找 moov，找不到再补读到 [MP4_TAIL_BYTES]。
     *
     * 2026-12-15 用户反馈「1G 文件出图慢」且明确要求「不要给 SMB 大压力」。
     * 慢的量不在并发数，而在**单张要读多少**：非 faststart 的剧集 moov 在尾部，
     * 原来每张卡无条件读 4MB 尾巴。而 1080p 剧集的 moov 实测多在 300~800KB，
     * 4MB 里绝大部分是白读的 —— 一屏十几张就是几十 MB 无谓流量。
     *
     * 改成与头部同样的两级探测：先读 1MB，`moov` 落在其中就到此为止；
     * 只有罕见的大索引才补读到 4MB。常见路径读量降到约 1/4，
     * 在**并发数不变**的前提下把出图时间同样压到 1/4 左右。
     */
    private const val MP4_TAIL_PROBE_BYTES = 1 * 1024 * 1024

    /** MP4 片段头部读取量：ftyp + moov + 可选的 mdat 起始覆盖 */
    private const val MP4_HEAD_BYTES = 8 * 1024 * 1024

    /**
     * MP4 片头的**首次探测读取量**（256KB）。
     *
     * 真机日志「这批就是 256KB 内命中」说明绝大多数 faststart mp4 的 moov
     * 就在前几百 KB。先读这么小的一段，找不到 moov 才补读到 [MP4_HEAD_BYTES]：
     * 出图速度与服务端流量都按常见情况走，罕见的大 moov 也不会漏。
     */
    private const val MP4_HEAD_PROBE_BYTES = 256 * 1024

    /**
     * moov box 允许补读的最大长度（24MB）。
     *
     * 2026-12-14 HND-780 的 moov 有 9.5MB：标记落在 256KB probe 内，若只看
     * "标记在不在"就停止补读，拼出的片段索引被截断，MMR 打开后读不到轨道。
     * 这里给出按 box 声明 size 精确补读时的硬上限，防止坏 size 触发超大读取；
     * 24MB 覆盖已见过的最大 moov，超过的极端文件按原逻辑回退。
     */
    private const val MP4_MAX_MOOV_BYTES = 24 * 1024 * 1024

    /**
     * avc3 片源的取帧参数（2026-12-14 HND-780）。
     *
     * avc3（in-band SPS/PPS）改写为 avc1 后 MMR 能解码，但这批压制片片头黑场
     * 很长（HND 前 8 秒全黑），3MB 片段（约 3.6 秒）取到的 0/2/5 秒全是黑帧。
     * 只对 avc3 片源：数据段放大到 12MB（约 14 秒）、取帧基准后移到 8 秒，
     * 一次解码即可落到正片。实测 HND 取帧 5.2 秒出图、score 3617。
     * 其它片源保持 3MB + 原基准，速度/流量不受影响。
     */
    private const val MP4_AVC3_CLIP_BYTES = 12 * 1024 * 1024
    private const val MP4_AVC3_CUE_BASE_US = 8_000_000L

    /**
     * 本轮抽帧识别为 avc3 的条目（item.id → true）。
     * buildMp4Clip 读到完整 moov 后登记，取帧处据此放大片段、后移取帧点。
     * 用完即删，不持久化。
     */
    private val avc3ClipItems = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    /**
     * MP4 片段数据段长度：覆盖片头正片画面。
     *
     * 12MB → **3MB**（2026-12-12 第四次收敛）。
     *
     * 真机（士兵突击 28 集，1GB/1080p H264 WEB-DL，非 faststart）：
     *   12MB mdat → 14.4MB/张、3.5~16.8 秒；
     *    4MB mdat →  6.1MB/张、3.5~4.4 秒（首两张 16.8 秒是首次建会话 + 读尾部 moov）。
     * 这批片码率约 0.36MB/s，取帧点 0/2/5 秒 → 5 秒只需约 1.8MB。
     * 3MB 覆盖 8 秒出头，留足余量，单张读量降到约 5MB（moov 2MB + mdat 3MB）。
     * MMR 解析的样本数也随之减少，这是「取帧慢」里除网络之外的那一半。
     */
    private const val MP4_CLIP_BYTES = 3 * 1024 * 1024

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
        server: SmbServer? = null,
        allowMmrFallback: Boolean = false,
    ): Pair<Int, Int>? {
        // 优先用调用方现成的 server（目录页/load 都有），避免详情页依赖
        // Graph.servers 内存列表是否已加载；都没有才回退全局容器。
        val srv = server ?: runCatching { Graph.servers.byId(item.serverId) }.getOrNull()
            ?: return null
        val ext = Formats.extensionOf(item.fileName).lowercase()
        val ebml = ext == "mkv" || ext == "webm"
        val mp4 = ext == "mp4" || ext == "mov" || ext == "m4v"
        // 只读 256KB 容器头，不抽帧、不写封面：关闭缩略图时也要能拿到分辨率。
        // 远端读走 metaSemaphore，但解析与 MMR 兜底都在闸外，绝不把闸占住。
        val head = metaSemaphore.withPermit {
            if (mp4) sharedMp4Head(srv, item.uri, item.sizeBytes)
            else withContext(Dispatchers.IO) { SmbClient.readRange(srv, item.uri, 0L, 256 * 1024) }
        }
        // ① 头部静态解析（MP4 tkhd / MKV Tracks）
        var size = when {
            ebml -> head?.let { readMkvPixelSize(it) }
            mp4 -> head?.let { readMp4PixelSize(it) }
            else -> null
        }
        // ② MP4 的 moov 在文件尾部时，头 256KB 没有 tkhd，再补读尾部 256KB
        if (size == null && mp4) {
            val tailStart = (item.sizeBytes - 256 * 1024L).coerceAtLeast(0L)
            val tailLen = (item.sizeBytes - tailStart).coerceAtMost(256 * 1024L)
            size = metaSemaphore.withPermit {
                withContext(Dispatchers.IO) {
                    SmbClient.readRange(srv, item.uri, tailStart, tailLen.toInt())
                }
            }?.let { readMp4PixelSize(it) }
        }
        if (size != null) {
            rememberSize(context, item, size.first, size.second)
            return size
        }
        // ③ AVI / FLV / WMV / TS 等能播但头部静态解析不出的冷门容器：
        //    只在用户主动打开详情弹窗 / 视频详情面板时，用已读到的 256KB 头交给
        //    MediaMetadataRetriever 读宽高；单路限流 + 2 秒超时，且不占 metaSemaphore，
        //    不会像之前那样把时长链和后续批量探测一起堵死。
        if (!allowMmrFallback) return null
        return probeRemoteSizeByMmr(context, item, head)
    }

    private suspend fun probeRemoteSizeByMmr(
        context: Context,
        item: VideoItem,
        head: ByteArray?,
    ): Pair<Int, Int>? {
        val bytes = head?.takeIf { it.isNotEmpty() } ?: return null
        return withTimeoutOrNull(2_000L) {
            probeMmrSemaphore.withPermit {
                withContext(Dispatchers.IO) {
                    val tmp = File(cacheDir(context), "probe-${keyOf(item)}.bin")
                    var r: MediaMetadataRetriever? = null
                    try {
                        tmp.writeBytes(bytes)
                        r = MediaMetadataRetriever()
                        r.setDataSource(tmp.absolutePath)
                        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                        if (w > 0 && h > 0) {
                            val size = if (rot == 90 || rot == 270) h to w else w to h
                            rememberSize(context, item, size.first, size.second)
                            size
                        } else null
                    } catch (_: Throwable) {
                        null
                    } finally {
                        runCatching { r?.release() }
                        runCatching { tmp.delete() }
                    }
                }
            }
        }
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
    /**
     * [probeLocalSize] 的后台版本：只负责「读一次真文件头并记住」，不返回结果。
     *
     * 供 [com.yaoahos.mypureplayer.ui.preparePlayerOrientation] 在缓存缺失时调用 ——
     * 那里运行在点击跳转的主线程上，`MediaMetadataRetriever.setDataSource()` 是
     * 实打实的 IO（真机 StrictMode 有记录），不能让转场等它。
     *
     * 本次方向预判会退回条目自带的宽高（可能因旋转未应用而猜错一次，首帧纠正），
     * 但读到的真实尺寸会落盘，**下一次**点开就能一次到位。
     */
    fun probeLocalSizeAsync(context: Context, item: VideoItem) {
        if (item.source != MediaSource.LOCAL) return
        val app = context.applicationContext
        // 内存里已有就不再读；用同一个 key 供 cachedSize 命中
        if (cachedSize(app, item) != null) return
        workScope.launch {
            runCatching { probeLocalSize(app, item) }
        }
    }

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
        // **整个方法挪到后台线程**（2026-12-14 真机 StrictMode 定位）。
        //
        // 它被 LocalScreen / SmbBrowserScreen / HistoryScreen / PlaylistDetailScreen
        // 的 LaunchedEffect 直接调用，也就是**目录列表刚落位那一帧**跑在主线程上。
        // 里面每条都要 `File.exists()` + `lastModified()`（各一次 stat），
        // 命中时还要 `delete()`；一屏几十条、本地目录上百条时是几百次系统调用。
        // 真机 StrictMode 日志里成片出现 `Thumbnails.cacheDir(Thumbnails.kt:8204)`
        // 与 `allowRetry(Thumbnails.kt:2297)`，就来自这里 —— 那是首屏掉帧的直接来源之一。
        //
        // 只读的是缓存标记（可再生），晚几百毫秒没有任何副作用；
        // 唯一有顺序要求的是最后那次 `_thumbVersion` 自增，它留在同一个协程里即可。
        workScope.launch {
            var cleared = false
            // 目录里上百个视频时，这个是进目录那一下的主要开销之一（2026-12-06 优化）：
            //   · 原来每条要算**两次** MD5 —— keyOf(item) 一次，noThumbMark() 内部又调一次；
            //   · 原来每条都执行一次 File.delete()，哪怕标记文件根本不存在（每次都是
            //     一次 stat + 一次系统调用，上百条就是上百次 syscall）。
            // 现在：每条只算一次 key，并**先判存在再删**；只有真的删掉了才算 cleared。
            items.forEach { item ->
                val key = keyOf(item)
                if (item.source == MediaSource.LOCAL) {
                    // 隐藏 / .nomedia 条目一律清掉旧判死标记（它们不在媒体库，旧标记不代表现在取不到）
                    val hiddenItem = isHiddenLocalItem(item)
                    // 只救「近期失败」的：标记越新，越可能是媒体库尚未出图或一次偶发解码失败。
                    val mark = File(cacheDir(context), "$key.nothumb3")
                    if (!mark.exists()) return@forEach
                    val age = System.currentTimeMillis() - mark.lastModified()
                    if (age > LOCAL_RESCUE_WINDOW_MS && !hiddenItem) return@forEach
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
                // **不再 drop / remove 序号**（2026-12-16 先见先得）。
                //
                // 这里原来对每条 SMB 都无条件 `orderGate.drop(key)` +
                // `requestSeqs.remove(key)`，而它在 `workScope` 里异步执行、时机上
                // 晚于列表页组合期的 `registerQueueOrder`：等于刚按列表顺序登记好
                // 的序号与排队项，进页面后又被全部抹掉 —— 上一目录的队列被清空、
                // 新目录重新排队，这正是用户说的「队列变来变去、并没有在排队」。
                //
                // 重进目录的重试机会由失败分支自己负责：真正没出图的条目在
                // outcome=null 时已 `requestSeqs[key]=incrementAndGet()` 换到队末，
                // 下一次 load 会拿新号重新排队，无需在这里全局清理。
                // 清序号反而会破坏跨目录的先见先得，故移除。
                if (deepFallbackUsed.remove(item.id)) had = true
                if (durationFailed.remove(item.id)) had = true
                // **一次性路径标记必须随重进目录一起解锁**（2026-12-17）。
                //
                // `resetThumbnail()` 的入口与每档 prepareVariant 都会清这三个标记，
                // 但这里漏了：首次抽帧时 `mp4ClipTried.add(item.id)` 消耗掉标记后
                // 若因超时/网络抖动没跑完，之后每次重进目录都只能走慢路径，
                // 再超时、再沉底 —— 用户报「这个 MP4 基本每次都被丢到最后」。
                // 手动重置能恢复、自动重进不能恢复，就是这里的不一致。
                if (mp4ClipTried.remove(item.id)) had = true
                if (mp4ClipRebuilds.remove(item.id) != null) had = true
                if (mp4SparseTried.remove(item.id)) had = true
                if (avc3ClipItems.remove(item.id)) had = true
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
     * 网络视频靠「下载片头再解码」出图，代价取决于服务端带宽：实测这台服务器只有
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
        if (memory.get(key) != null || existingThumbFile(context, key) != null) {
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
                writeThumbAtomically(cachedFile(context, key), cropped, JPEG_QUALITY_REMOTE)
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
        val app = context.applicationContext
        // **整段挪到 IO**（2026-12-14 StrictMode 定位）。
        //
        // 这里两个 `File.exists()`（磁盘缓存、判死标记）都发生在退出播放页那一帧，
        // 由 Playback 直接调用。真机 StrictMode 日志里有成片
        // `ensureCoverAfterPlayback(Thumbnails.kt:2489) → cacheDir(8204)`。
        // 它只做「有没有图」的判断，晚几百毫秒没有任何副作用 —— 真要有图，
        // 列表下次 load 照样命中磁盘。
        workScope.launch {
            val key = keyOf(item)
            if (memory.get(key) != null) return@launch
            if (existingThumbFile(app, key) != null) return@launch
            if (inflight.containsKey(key)) return@launch
            if (unsupported.contains(item.id) || thumbMarkedDead(app, item)) return@launch
            runCatching { load(app, item, server) }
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
        // 双后缀探测：新图是 .webp，存量是 .jpg（2026-12-16）
        val file = existingThumbFile(context, key) ?: return null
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
        // **不取消上一条链**（2026-12-16 用户报「出去就不生成了」）。
        //
        // 原来这里无条件 cancel：预热只服务当前目录，一离开就把后半段的条目全丢掉，
        // 用户必须停在文件夹里等着。现在让旧链自己跑完 ——
        // 「换目录」只是换了一批要处理的条目，不是「放弃还没做完的工作」。
        //
        // 并发与顺序不靠 cancel 来控，而是与可见卡片共用 [orderGate] 全局 FIFO：
        // 即使同时有三条链在跑，也按序号先后出图，真正落在网络上的路数由
        // orderGate 的槽位统一限制。唯一需要取消的场景是「关闭缩略图总开关」
        // （见 disableAll）与后台超时丢弃（见 dropAllQueued），那里照旧取消。
        // **进目录即重置这批条目的重试额度**（2026-12-10）。
        //
        // `retryCounts` 原来只在「抽帧成功」或「用户手动清缓存」时清零，
        // 于是上一轮浏览里耗掉的额度会一直留着：某个片子在上次因为服务端慢而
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
            // 保护（10 分钟），它防的是「反复重试把服务端打爆」。用户重进目录不等于
            // 故障已恢复，贸然解除会让刚失败的片子立刻再压一轮。
            // 冷却自己的到期唤醒逻辑仍在（见 `load` 开头），到点会自然重试。
        }
        val job = workScope.launch {
            // **时长与缩略图必须并行，不能串行**（2026-12-16 用户反馈：
            // 「感觉全部时长出来之后才开始出图」「更慢了，等待几十秒才出图」）。
            //
            // 原来这里的顺序是：
            //   ① 串行 for 跑完一屏所有条目的 ensureDuration
            //   ② delay(3_000L) 等分辨率探测
            //   ③ delay(1_500L)
            //   ④ 才开始逐张出图
            //
            // ① 的注释写着「并发 4、约 50ms」，但代码是**串行 for** ——
            // 注释与实现不符：每条 ensureDuration 都要读一次 256KB 容器头，
            // 一屏 20 条串起来就是「20 次串行网络往返」；服务端慢或条目多时
            // 几十秒就耗在这里，期间一张图都没开始。加上 ②③ 的固定 4.5 秒，
            // 用户看到的就是「先等时长全出来，再慢慢出图」。
            //
            // 时长放回 workScope 单一池并发跑（内部 metaSemaphore(2) 限流）。
            // 12-17 曾拆到独立池，导致与抽帧合计 12 路物理并发打满 SMB、进目录超时，
            // 已回退。时长本来就是「副标题先显示」的小优化，信号量收窄后不会挤穿抽帧。
            // 用 launch（外层 job 的子协程），保证 prefetchJobs.cancel() 能一并取消，
            // 不再残留旧目录的时长/尺寸探测占用 metaSemaphore 与 SMB 连接。
            launch {
                coroutineScope {
                    for (item in items) {
                        if (item.source != MediaSource.SMB) continue
                        if (displayDuration(item) > 0L) continue
                        // 内部 metaSemaphore(2) 自己限流；这里**不再包一层**，
                        // 否则会对同一个信号量拿两次许可（历史上踩过死锁）。
                        launch { runCatching { ensureDuration(app, item, server) } }
                    }
                }
            }
            // **分辨率也在这里补**（2026-12-13 用户报「关闭缩略图后时长和分辨率
            // 都不加载了」）。
            //
            // 原来分辨率的唯一写入点是「抽帧成功后 rememberSize」，另一处是
            // 「播完之后」。关掉缩略图就既不抽帧、也没播过，于是信息页永远显示「未知」——
            // 而这两件信息跟封面毫无关系，用户关掉的只是封面。
            //
            // 成本很低，值得单独做：`probeRemoteSize` 只读 256KB 容器头
            // （MKV 解析 Tracks、MP4 解析 tkhd；TS 系走 ffmpeg 切 2~3MB 片段），
            // 相比抽帧要读 12 秒数据 + 4K 解码（2~6 秒），这是低一个数量级的开销。
            // 与时长共用同一批条目、同一轮循环，串行跑一屏 20 条约几十毫秒~几百毫秒。
            // **尺寸探测必须并发、而且不能挡在缩略图预热前面**
            //（2026-12-13 用户报「感觉出图变慢了」）。
            //
            // 上一版写成串行 for：一屏 20 个网络条目，每个都要读 256KB 容器头
            // （TS 系还要切 2~3MB），串起来就是几百毫秒到一两秒 ——
            // 而这段代码就压在 `delay(1_500L)` 之前，等于**把整屏缩略图的预热起点
            // 往后推了一到两秒**。用户看到的就是「进目录后图出得慢了」。
            //
            // 现在：开一个独立协程并发跑（内部有 metaSemaphore 限流到 2 路），
            // 与下面的缩略图预热完全解耦 —— 尺寸晚几百毫秒到不影响看图。
            // **尺寸探测只做前几条、并发压到 2 路、而且排在缩略图之后**
            //（2026-13 实测教训：上一版 20 条全量并发，直接把连接打满，
            //  用户在关闭缩略图的状态下都撞上了「网络位置无法访问：连接超时」）。
            //
            // 成立的理由：分辨率只在**详情弹窗**里显示，用户一次只会点开一两条；
            // 没必要为了「万一他要看」把整屏 20 个文件的容器头都读一遍。
            // 真正会被点开的那几条，缺了就在这里补一次（下面 loop 里也有兜底）。
            // **不再用固定 delay 挡在出图前面**（2026-12-16）。
            //
            // 原来这里有两段固定等待：`delay(3_000L)`（等分辨率探测）与
            // `delay(1_500L)`（等时长）—— 加起来 4.5 秒是**纯白等**，
            // 期间一张缩略图都不开始。用户的第一屏就这么空着 4.5 秒。
            //
            // 两者都是 fire-and-forget 旁路协程：不 await、不 delay，出图循环立刻往下跑。
            // 分辨率与时长都走 workScope 单一池（12-17 回退独立池，避免 12 路并发打满 SMB），
            // 带宽由各自信号量收窄，不会压垮抽帧。
            launch {
                // 错峰 1.2 秒：先让首屏出图与时长把连接占住，再探测分辨率，
                // 避免同一时刻抽帧 + 时长 + 尺寸三路一起压满 SMB 会话。
                kotlinx.coroutines.delay(1_200L)
                coroutineScope {
                    // 只补前 6 条，且共用 metaSemaphore(2)：其余条目在点开详情弹窗 /
                    // 播放页信息面板时按需 probeSize，不随每张卡片 load 发起远端读。
                    for (item in items.take(6)) {
                        if (item.source != MediaSource.SMB) continue
                        if (cachedSize(app, item) != null) continue
                        // 不再包一层 Semaphore：probeRemoteSize 自己已拿 metaSemaphore，
                        // 重复获取同一把闸会死锁。
                        launch { runCatching { probeRemoteSize(app, item, server) } }
                    }
                }
            }
            // **整目录一次性并发提交，在同一条全局 FIFO 里按视觉顺序出图**
            //（2026-12-16 修复用户报的「滑到屏幕下面，下面提前出图 = 纯插队」）。
            //
            // 根因：pump() 只能从 orderGate.pending 里取最小 seq 放行。上一版是**串行 for**：
            // 一次只把一张放进 pending，它一被放行就离开 pending 进入 active。于是任一时刻
            // pending 里只有一两张，序号屏障形同虚设 —— 用户滑到下方、那张卡片 acquire
            // 进来时，若上方条目已经放行离开、中间的条目又还没被串行循环轮到（从未入队），
            // 下方这张就成了 pending 里唯一/最小的 entry，被 pump 立即放行。表现就是
            // 「滑到哪出到哪、下方比上方先出」，而 requestSeqs 里登记的正确序号根本没用上。
            //
            // 修复：先同步筛出整目录所有需要出图的条目，再一次性并发 launch。
            // 每张各自走 extractOutcome → orderGate.acquire(seq)，于是整目录的序号
            // **同时存在于 pending 中**，pump 严格按 seq 从小到大放行 —— 中间的条目
            // 哪怕还没滚到可见，也已占位排队，下方滚进来的卡片必须排在它们后面。
            // 真正的网络读仍由 orderGate 的 slots 限流，不会因为并发 launch 而打满 SMB。
            //
            // 同一 key 撞车（卡片 load 与预热都发起了）由 OrderGate.claimed 去重：
            // 谁先认领谁负责，后到的本轮让位，避免同一张抽两遍（反复出图）。
            val pendingItems = ArrayList<Pair<VideoItem, String>>()
            for (item in items) {
                if (remotePaused) return@launch
                if (item.source != MediaSource.SMB) continue
                val key = keyOf(item)
                if (memory.get(key) != null) continue
                if (existingThumbFile(app, key) != null) continue
                if (inflight.containsKey(key)) continue
                if (unsupported.contains(item.id) || thumbMarkedDead(app, item)) continue
                // **先见先得**：序号按进目录时 registerQueueOrder 登记的全局值复用，
                // 绝不为预热重新分配更大的号。跨目录 FIFO 靠单一序号空间保证。
                if (!requestSeqs.containsKey(key)) nextRequestSeq(key)
                pendingItems.add(item to key)
            }
            kotlinx.coroutines.coroutineScope {
                for ((item, _) in pendingItems) {
                    launch {
                        // **后台挂起**：每张取帧前先等前后台闸门，退到后台即停。
                        foregroundGate.await()
                        // 【2026-12-17 真机实证修复·让位空转风暴】预热必须走 [load]，
                        // 绝不能再直接调 [extractOutcome]。
                        //
                        // 真机日志（大明王朝 40 集冷缓存，PID 14874，14:33:02~14:33:22）：
                        //   118 次「开始抽帧」、96 次「排队超时让位」、仅 4 次成功，
                        //   同一集每 2.501 秒精确重复一次（= Widgets.CARD_THUMB_POLL_MS）。
                        //
                        // 根因：原代码在这里直接 extractOutcome，绕过了 [inflight] 去重。
                        // 于是同一 key 有两条独立链同时抽帧——卡片 load() 的 deferred
                        // 和本预热的协程——它们在 orderGate.acquire 撞 [claimed]，
                        // 后到的一方让位返回 null；卡片的等待循环 2.5 秒后再 load，
                        // 再次撞 claimed、再次让位。让位者虽不占槽，却占 workScope
                        // 线程并反复重建任务，把真正抽帧的那几张拖到十几秒才出。
                        // 这就是「一分钟出不完三十集」里被浪费掉的那部分时间。
                        //
                        // 改走 load() 后：load 内部用 inflight[key] + putIfAbsent 去重，
                        // 卡片与预热撞同一 key 只会有一条 defered 真正抽帧，另一条
                        // await 同一个任务；claimed 不再冲突、让位空转归零。
                        // load 成功时自己会 memory.put + persistAsync + bumpItem，
                        // 这里不需要再写一遍（那正是旧代码重复落盘的来源）。
                        runCatching { load(app, item, server) }
                            .onFailure { t ->
                                Log.w(
                                    TAG,
                                    "预热单张失败已隔离 ${item.title.take(24)}：${t.javaClass.simpleName} ${t.message}",
                                )
                            }
                    }
                }
                // coroutineScope 会等所有子协程结束：整目录按序出完这一链才算完。
                // removed: 旧的串行 delay(80L) 空档 —— 顺序由 orderGate 保证，不再需要。
            }
        }
        job.invokeOnCompletion { prefetchJobs.remove(job) }
        prefetchJobs.add(job)
        prefetchJob = job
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

    /**
     * 缩略图总开关（2026-12-12 用户要求）。
     *
     * 关闭后：
     *  · 不再抽帧、不再读取服务端取封面（`load` 里网络分支直接返回 null）；
     *  · 本地视频**一律退回系统缩略图**（`loadThumbnail`），不再自行解码补帧；
     *  · 缓存与后台任务由 [disableAll] 一次性清干净。
     *
     * 为什么本地也走系统图：关掉这个开关的用户意图就是「别为封面花任何额外代价」。
     * 自行抽帧要开 MediaMetadataRetriever / MediaCodec，成本和网络抽帧是同一量级；
     * 系统图由媒体库预先出好，读取接近零成本，正好符合这个意图。
     */
    @Volatile
    private var thumbsEnabled = true

    /** 由设置页调用：与 DataStore 里的 `thumbnails` 保持一致 */
    fun setEnabled(enabled: Boolean) {
        thumbsEnabled = enabled
    }

    /**
     * 关闭总开关：只停任务、不清除磁盘缓存。
     *
     * 缓存是网络抽帧花流量换来的，关掉开关只是「不再生成新封面」，
     * 下次重新开启应直接命中已有图，不该把之前的流量白烧掉。
     */
    fun disableAll(context: Context) {
        thumbsEnabled = false
        prefetchJob?.cancel()
        prefetchJob = null
        cancelPendingThumbs()
        extractRounds.clear()
        stalledItems.clear()
        reviveAttempts.clear()
        reviveJob?.cancel()
        reviveJob = null
        // 广播一次：让卡片按新开关状态刷新（本地走系统图，但已有磁盘缓存仍优先命中）
        _epoch.value += 1
        _thumbVersion.value = _thumbVersion.value + 1
    }

    /** 打开总开关：只翻标记，缓存由下次浏览时自然重建 */
    fun enableAll() {
        thumbsEnabled = true
    }

    suspend fun load(context: Context, item: VideoItem, server: SmbServer? = null): Bitmap? {
        // 整个 load（含 keyOf 的 MD5、冷却检查、内存查表、磁盘解码）都放到 IO。
        // 调用方 VideoThumb 的 LaunchedEffect 跑在主线程，一屏几十张卡同时组合时，
        // 这些同步碎片不该留在主线程。注：单独下沉这一处未实测到进目录慢帧下降，
        // 卡顿另有主因，此处只是去掉一处已知的主线程负担。
        val appContext = context.applicationContext
        // revive 补跑要用（仅在没存过时写一次，避免每次 load 都写 volatile）
        if (reviveCtx == null) reviveCtx = appContext
        // **序号必须在这里分配，不能挪进 withContext 内部**（2026-12-14 真机验证）。
        //
        // 第一次实现把 `requestSeqs.putIfAbsent(...)` 写在 `withContext(IO)` 里面，
        // 结果出图顺序是 E02→E01→E05→E04→E03→E06 —— 完全乱序。
        // 原因：卡片虽然按列表顺序调用 load，但一旦切到 `Dispatchers.IO`，
        // 六个协程分散到不同线程**同时**执行，谁先跑到那行代码就谁先拿号，
        // 于是拿到的是线程调度顺序，不是列表顺序。
        //
        // 现在在 `load` 的挂起点之前（调用方仍在按列表顺序逐个发起时）同步分配：
        // 这一步只做一次 HashMap 写入与一次自增（微秒级），留在主线程也无负担。
        if (item.source == MediaSource.SMB) {
            val earlyKey = keyOf(item)
            if (memory.get(earlyKey) == null && !requestSeqs.containsKey(earlyKey)) {
                // 兜底：列表页没调用过 [registerQueueOrder] 的场景（历史记录、
                // 播放列表、详情页里单独出现的卡片）。这里只能按到达顺序排，
                // 单张卡片本来也没有「列表顺序」的概念。
                requestSeqs[earlyKey] = requestSeqCounter.incrementAndGet()
            }
        }
        return withContext(Dispatchers.IO) {
            if (item.source == MediaSource.STREAM) return@withContext null
            // **总开关关闭：网络封面一律不做**（不读取服务端、不抽帧）。
            // 本地不在这里返回 —— 本地还要给系统缩略图，那条路径在 loadSlow 里。
            //
            // **但时长必须在这里单独补**（2026-12-13 第三次修复，用户报
            // 「关闭缩略图时时长还是显示不全，只有部分视频显示」）。
            //
            // 之前的两次修复都打在 prefetch 上，漏了最关键的一点：
            // prefetch 只处理 `items.drop(12).take(24)` —— 也就是**第 13~36 条**。
            // 首屏那 12 条的时长从来只靠卡片自己的 load 触发，
            // 而这里一句 return 就把它们全掐了：进目录后**第一屏全部没时长，
            // 往下滚几屏才有**。用户看到的正是「只有部分视频显示」。
            //
            // 时长是极轻的一次容器头读（MKV 的 Duration 在前 64KB，实测 9ms），
            // 与「按需抽帧」完全不是一个量级。开关关的是封面，不是元数据。
            if (!thumbsEnabled && item.source == MediaSource.SMB) {
                // 只补时长（卡片副标题要显示），不在这里逐卡 probeSize：
                // 每张卡都发一次远端头读取会让大量视频进目录时连接打满、转圈超时。
                // 分辨率由 prefetch 的窄闸采样 + 详情弹窗/信息面板按需 probeSize 补齐。
                ensureDuration(context, item, server)
                return@withContext null
            }
            val key = keyOf(item)
            val remote = item.source == MediaSource.SMB
            // 序号已在进入 withContext 之前分配（见方法开头），这里不再重复分配：
            // 在 IO 线程里分配拿到的是线程调度顺序，会让出图顺序彻底乱掉。
            // 总开关关闭时，本地不给「自抽帧」的宽幅（系统图本来就不用大尺寸），
            // 但仍按本地宽度取系统缩略图。
            val maxWidth = if (remote) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL
            memory.get(key)?.let { return@withContext it }
            thumbCooldownUntil[item.id]?.let { until ->
                if (System.currentTimeMillis() < until) {
                    // 诊断（release 可见）：确认「卡片一直占位但没有 cue=」是不是冷却命中。
                    Log.w(TAG, "抽帧冷却中，暂缓 ${item.title} 剩余=${(until - System.currentTimeMillis()) / 1000}s")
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
        val isRemote = item.source == MediaSource.SMB
        val remoteServer = if (isRemote) {
            server ?: Graph.servers.forSmbItem(item.serverId, item.uri)
        } else null
        // 停掉上一轮重置与正在跑的自动抽帧：旧任务不清掉的话，
        // 它要么占着顺序闸唯一槽位让手动重置空等超时，要么稍后把旧画面写回
        // memory/磁盘覆盖新结果 —— 表现就是「自动出图时手动重置有时候不生效」。
        resetJobs.remove(key)?.cancel()
        fun abortInflight() {
            val old = inflight.remove(key) ?: return
            old.cancel()
            if (isRemote) {
                WORKERS[item.uri]?.interrupt()
                remoteServer?.let { runCatching { SmbClient.abortPreviewRead(it, item.uri) } }
            }
        }
        abortInflight()
        nextResetSeq(key)
        // 记下旧图指纹：重置的结论必须基于「画面真的变了」，不能像以前那样
        // 只要 memory 里有一张图（哪怕就是刚才那张）就报「已换一帧画面」。
        // 内存被淘汰时从磁盘缓存补一次指纹，否则 oldSignature 为 null 会把
        // 第一档无条件当成「换了新画面」。
        val memoryOld = memory.get(key)
        val cacheFile = existingThumbFile(context, key)
        val diskOld = if (memoryOld == null && cacheFile != null) {
            runCatching { decodeSampled(cacheFile, if (isRemote) MAX_WIDTH_REMOTE else MAX_WIDTH_LOCAL) }.getOrNull()
        } else null
        val oldFrame = memoryOld ?: diskOld
        val oldSignature = oldFrame?.let { frameSignature(it) }
        if (diskOld != null && diskOld !== memoryOld) runCatching { diskOld.recycle() }
        // **不再「点一次只前进一档」**（2026-12-15 用户要求）。
        //
        // 用户的原话：只要能取到默认缩略图之外的哪怕一个合法画面，就不该报
        // 「取不到其它画面」；只有**所有档位都取不到**时才该报。
        //
        // 旧实现是 `variants = (current + 1) % 6`，点一次只试一档：若那一档
        // 恰好与当前画面相同（短片各档只差几百毫秒、或该位置正好是同一关键帧），
        // 就判定失败直接报错，用户要连点好几次才碰到能换的一档 ——
        // 这正是「会报多次才回到原缩略图」的成因。
        //
        // 现在改为：从下一档开始**遍历本片所有可用档位**，任何一档拿到与旧图
        // 不同的画面就立刻成功返回；全部档位都拿不到才返回 false。
        //
        // 可用档数不固定为 6：按片长算（3 秒视频只有 1~2 档有意义，
        // 见 [effectiveVariantCount]）。所以这里只记「下一个想试的序号」，
        // 真正回绕在下面拿到 slots 之后做。
        val nextVariant = (variants[key] ?: 0) + 1

        memory.remove(key)
        artwork.remove(key)
        unsupported.remove(item.id)
        deepFallbackUsed.remove(item.id)
        // 取帧失败的 10 分钟冷却也要清：不清的话重置后 load() 入口直接命中冷却
        // 返回 null，用户点「重置缩略图」看着毫无反应（上一轮的真凶）。
        thumbCooldownUntil.remove(item.id)
        // 免读标记同样要清掉，否则重置后仍在入口被拦（用户会觉得按钮坏了）
        runCatching { hdrSkipMark(context, item).delete() }
        failCounts.remove(key)
        retryCounts.remove(key)
        skipWakeScheduled.remove(key)
        // **手动重置走队首**（2026-12-14）：序号取递减的负值，
        // OrderGate 按序号升序放行，负值天然排在所有自动请求之前。
        // 用户主动点一下就是要立刻看到结果，不该排在一屏封面后面。
        orderGate.drop(key)
        // **一次性路径标记必须一起清**（2026-12-14）：mp4ClipTried 让每个文件
        // 的「MP4 重排片段」路径一生只试一次。之前重置不清它：若第一次因链路抖动
        // 失败，之后无论自动还是手动重置都不会再走这条最有效的路径，只能反复走
        // 会超时的完整数据源 —— 这正是「HND 手动重置也出不来图」的第二个原因。
        // 用户明确重置即授权「把能试的都重新试一遍」。
        mp4ClipTried.remove(item.id)
        mp4ClipRebuilds.remove(item.id)
        mp4SparseTried.remove(item.id)
        avc3ClipItems.remove(item.id)
        cuesAbsCache.remove(item.uri)
        runCatching { cacheFile?.delete() }
        // 重置时两代后缀都要删：存量 .jpg 与新的 .webp，否则旧图会继续命中
        runCatching { File(cacheDir(context), "$key.$CACHE_VERSION.$LEGACY_THUMB_EXT").delete() }
        runCatching { noThumbMark(context, item).delete() }
        // 不在这里自增全局 epoch：那会让整屏卡片一起重载，而且卡片对同一 key 的
        // 并发 load 会和下面重置循环抢着抽帧/写缓存（旧画面可能盖掉新画面）。
        // 新图在循环成功时用 bumpItem 定向通知这一张，卡片收到后再覆盖显示。

        /**
         * 切到第 [v] 档并清掉「会让 load 直接返回旧结果」的所有痕迹。
         *
         * 每轮都要重做：第 1 档失败后若不清，第 2 档会命中第 1 档留下的
         * 磁盘缓存 / inflight 任务 / 冷却，等于什么都没试。
         */
        fun prepareVariant(v: Int) {
            abortInflight()
            variants[key] = v
            memory.remove(key)
            artwork.remove(key)
            unsupported.remove(item.id)
            deepFallbackUsed.remove(item.id)
            thumbCooldownUntil.remove(item.id)
            failCounts.remove(key)
            retryCounts.remove(key)
            // **不再清 cuesAbsCache**（2026-12-15 用户反馈「重置缩略图等十几秒」）。
            //
            // 这一行是重置慢的主要原因：cues 索引存的是「文件里关键帧的绝对偏移」，
            // 它只跟文件内容有关，与"取第几档画面"完全无关。
            // 每档都清掉它，等于第 2~6 档每次都要重新把 MKV/MP4 的索引读一遍
            // （网络文件上是每档多读几百 KB 到几 MB），6 档就是 6 次完整读取，
            // 十几秒的等待绝大部分耗在这里。
            //
            // 去掉之后：第 1 档建好索引，后续档直接按新时间点查表 + 小范围读取，
            // 单档通常只要几百毫秒。
            // 需要失效的场景（换文件、清缓存）由 clearAll / 单独的清理点负责，
            // 这里不该越权。
            // **一次性路径标记必须每档都清**（2026-12-15）：
            // mp4ClipTried 等是「一个文件只试一次」的开关。重置循环遍历多个档位时
            // 若只在入口清一次，第 2 档起就会因为标记已被第 1 档置上而跳过 MP4
            // 片段路径，退回慢且容易落到同一画面的完整数据源/侧车路径。
            mp4ClipTried.remove(item.id)
            mp4ClipRebuilds.remove(item.id)
            mp4SparseTried.remove(item.id)
            avc3ClipItems.remove(item.id)
            runCatching { cacheFile?.delete() }
            // 重置时两代后缀都要删：存量 .jpg 与新的 .webp，否则旧图会继续命中
            runCatching { File(cacheDir(context), "$key.$CACHE_VERSION.$LEGACY_THUMB_EXT").delete() }
            runCatching { noThumbMark(context, item).delete() }
            orderGate.drop(key)
            nextResetSeq(key)
        }

        // 生成放到后台，点击立即返回。load() 内置 4s 卡片预算（为列表流畅），
        // 大文件 SMB 抽帧常要十几秒 —— 只看它的返回值会误报「取不到画面」，
        // 而后台任务其实还在跑；这里等真正的 inflight 任务结束再给结论。
        val appContext = context.applicationContext
        val resetJob = workScope.async {
            // **遍历所有档位，任一档换到新画面即成功**（2026-12-15）。
            //
            // 循环从 `startVariant` 开始、绕一圈共 [VARIANT_COUNT] 档；
            // 每档独立清缓存再 load，互不干扰。
            // 判断成功的唯一标准是「指纹与旧图不同」—— 只要画面真的变了就算成功，
            // 哪怕它来自第 2 档而不是第 1 档。
            //
            // 这样做解决的是用户报的「会报多次才回到原缩略图」：旧实现每次点击
            // 只试一档，撞上同一帧就报失败。现在一次点击就会把 6 档走完。
            // **档数按片长定，不固定 6 档**（2026-12-15 用户要求）。
            //
            // 3 秒视频切 6 档，每档只差几百毫秒，必然有多档落在同一个关键帧，
            // 多试只是白等。现在只试「真正可能取到不同画面」的那几档。
            val slots = effectiveVariantCount(displayDuration(item))
            var tried = 0
            var lastFrame: Bitmap? = null
            // **总预算必须 >= 单档真实抽帧耗时**（2026-12-17 修复「手动重置经常报
            // 取不到画面、比自动还慢」）。
            //
            // 根因：真机网络 MP4 单档要 6.7~7.5 秒（读 moov 2.5MB + mdat 3MB 重排
            // 片段再解码），内层 [remoteExtractTimeout] 手动档也给了 12 秒；但这里外层
            // 只等 6 秒，任务还在跑就被 `left<=0` 判失败、abort 换档，几档全这样 →
            // 一次点击跑十几秒后报「取不到其它画面」。
            //
            // 为什么自动出图反而更快：load() 内部 budget = waves*5s，一屏十几张卡
            // 同时 load 时 waves 大、budget 到 30~90s，能等到出图；手动重置时
            // prepareVariant 把 inflight 清得只剩当前一张，waves=1、budget 塌到 5s
            // —— 这才是「手动比自动慢」的根因，不是抽帧本身慢。
            //
            // 现在首档给足 15s（覆盖内层 12s + 前置/收尾），后续档复用已缓存的
            // moov/cues/片段只给 4s；总预算封顶 27s。给足预算**不会拖慢普通片源** ——
            // 任务完成立刻返回，6.7 秒出图就 6.7 秒结束，只有真取不出的片源才走到上限。
            val firstVariantMs = if (isRemote) 15_000L else 8_000L
            val followVariantMs = if (isRemote) 4_000L else 3_000L
            val deadline = System.currentTimeMillis() +
                firstVariantMs + followVariantMs * (slots - 1).coerceAtMost(3)
            // 从「当前档+1」开始，绕一圈遍历本片可用的 slots 档
            val startVariant = nextVariant % slots
            var variantTurn = 0
            while (tried < slots) {
                val v = (startVariant + tried) % slots
                tried++
                prepareVariant(v)
                load(appContext, item, server)
                val task = inflight[key]
                // 单档上限：首档给足内层真实耗时，后续档命中缓存给短一些。
                val cap = if (variantTurn == 0) firstVariantMs else followVariantMs
                variantTurn++
                val left = (deadline - System.currentTimeMillis()).coerceIn(0L, cap)
                if (left <= 0L) {
                    // 预算耗尽：把已拿到的结果作为结论
                    break
                }
                val frame = if (task != null) {
                    runCatching { withTimeoutOrNull(left) { task.await() } }.getOrNull()
                        ?: memory.get(key)
                } else {
                    memory.get(key)
                }
                if (frame != null && task != null && task.isCompleted) inflight.remove(key, task)
                if (frame == null) {
                    // 单档等待超时：旧任务还占着 SMB 句柄/顺序闸，必须中止后再试下一档
                    abortInflight()
                    continue
                }
                lastFrame = frame
                // 换到新画面 → 立刻结束；否则继续下一档。
                // 必须允许 JPEG 有损重压的误差：旧图常常是从磁盘缓存解码的，
                // 新图是现解码的，同一帧也会因压缩产生逐像素微小差异。
                if (oldSignature == null || frameChanged(oldSignature, frameSignature(frame))) {
                    bumpItem(item)
                    variants[key] = v
                    return@async true
                }
                // 与旧图相同：这一档没意义，但**保留着作为兜底**，
                // 万一 6 档全是同一张，至少还能显示这张（不是空白）
            }
            // 全部可用档位都试完仍没有不同的画面：
            //  · 有图（都跟旧图一样）→ 说明这个视频只有这一个合法画面，
            //    如实返回 false，界面报「取不到其它画面」；
            //  · 完全没图 → 也返回 false。
            if (lastFrame != null) {
                bumpItem(item)
                variants[key] = startVariant
            }
            false
        }
        resetJobs[key] = resetJob
        resetJob.invokeOnCompletion {
            resetJobs.remove(key, resetJob)
        }
        resetJob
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

        // **磁盘命中检查提到最前**（2026-12-16 用户反馈：
        // 「目前存在反复重复出图的情况，对于已出图的视频不要总是重复检查，
        // 检查应该发生在出图前，而不是出图后还反复出图修改」）。
        //
        // 原来的顺序是：hydrateDuration → ensureDuration（读 256KB 容器头）
        // → ensureCacheVersion（stat 标记文件）→ 才去看磁盘上有没有图。
        // 对一张**早就出好图**的卡片，前面那几步全是白做：
        // 每次 thumbVersion 自增（换目录、熔断恢复、清标记、重置）
        // 都会让全屏卡片重新 load 一遍，而每张都要先读一次服务端头部 ——
        // 一屏二十张就是二十次 256KB 读，用户看到的就是「明明有图还在反复转」。
        //
        // 现在先 stat 缓存文件，命中就直接走解码返回；
        // 时长和版本检查只在**真的需要重新生成**时才跑（见下面 hit 分支之后的代码）。
        val file = cachedFile(context, key)
        val hit = existingThumbFile(context, key)
        if (hit != null) {
            decodeSemaphore.withPermit { decodeSampled(hit, maxWidth) }?.let { cached ->
                // 升级前可能把「黑底广告卡 / 白屏首帧」当成封面存了下来，这种缓存必须
                // 丢掉重生成，否则卡片永远是黑的、用户以为没取到图。
                //
                // **网络也纳入**（2026-12-09 用户要求「尽量减少手动重置」）：
                // 原来只对本地做，理由是"网络重抽要读服务端、代价太大"。但代价其实只落在
                // **真的被判为无效的那几张**上 —— 正常封面命中判定直接返回，不会重抽；
                // 而片头广告卡这类黑图在网络片源里非常常见，不自动清掉就得让用户
                // 一张张手动「重置缩略图」。
                // 黑图判定本身也没有额外开销：位图已经解码在手上，只是多扫 16×9 个像素。
                // **缓存命中时的复查必须比「生成时判空」宽松**
                // （2026-12-13 用户报「下载到本地的 MP4 每次冷启动都重新生图」）。
                //
                // 原来这里直接复用 `isNearlyBlank` —— 而它带着 `mean < 8` 这条为
                // 「生成时拒绝新图」加的下限。后果是：一张**偏暗但正常**的封面
                // （夜景、夜戏、HDR 片源、动漫暗色调）每次冷启动都被判成「空白帧」，
                // 于是删缓存、重新抽帧、重新压缩落盘，用户看到的就是
                // 「明明有图，每次开 App 又转一遍」。
                //
                // 缓存复查的目的只有一个：**清掉历史上真正的坏缓存**
                // （纯黑、纯白、单色块）。那种图的特征是 range 几乎为 0，
                // 不需要 mean 参与判断。门槛从 12 收到 6，只拦「真的没有层次」。
                // **缓存复查只用竖直接缝 + 纯色，不用灰块判据**（2026-12-17）。
                //
                // 生成时落盘的图已经过完整 isTornFrame（含灰块），必然不是灰蒙帧；
                // 而灰块判据会被 JPEG 4:2:0 色度子采样放大：灰调剧集（士兵突击）
                // 的正常封面压成 640px 后大片像素落入中性灰、连通块过 40%，
                // 若在这里复查就会把好图误判花屏删掉 → 每次进目录重抽、选点又不同，
                // 正是用户报的「同一个视频每次图都不一样」+「出图慢」。
                // 竖向硬接缝是解码半帧的硬特征、压缩不会凭空造出，保留复查。
                // 缓存复查只用「纯色/黑屏」+「半帧空白硬接缝」两条很窄的判据。
                // 不能复用生成时的 hasVerticalTear：那个判据只看「有一条竖向亮度跳变」，
                // 色彩条、分屏、明暗强反差画面都会命中，结果每次冷启动都把好图删掉重抽
                // （真机实测 p1.mp4 色彩条每启动必删，日志「缓存封面是空白/残缺帧，丢弃重生成」）。
                val badFlat = isFlatOrBlack(cached) || isHalfDarkFrame(cached)
                val badTear = !badFlat && hasBlankHalfTear(cached)
                if (badFlat || badTear) {
                    Log.d(TAG, "缓存封面是${if (badFlat) "空白帧" else "半帧残缺"}，丢弃重生成 ${item.title}")
                    memory.remove(key)
                    runCatching { cached.recycle() }
                    runCatching { file.delete() }
                    runCatching {
                        File(cacheDir(context), "$key.$CACHE_VERSION.$LEGACY_THUMB_EXT").delete()
                    }
                } else {
                    memory.put(key, cached)
                    // 磁盘命中不再 primeArtwork：图已在磁盘缓存里，再压缩一份 JPEG
                    // 只服务通知栏，而 cachedArtwork() 会按需从 memory 现场压一次，有兜底。
                    // 注：单独去掉这一处未实测到进目录慢帧下降，卡顿另有主因。
                    touchIfStale(file)
                    // 旧缓存可能只有图没有时长：立即返回画面，后台补时长，列表随后自动重排。
                    if (!hydrateDuration(context, item) && item.durationMs <= 0L) {
                        workScope.launch { backfillDuration(appContext, item, server) }
                    }
                    return cached
                }
            }
        }

        // ------------------------------------------------------------------
        // 以下是「必须现生成」的冷路径：取系统缩略图、向服务端抽帧、压缩落盘。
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
        // **App 在后台时不再发起新的抽帧**（2026-12-16 用户问「进入后台，队列是否暂停了」）。
        //
        // 上一版只让**预热链**在 foregroundGate 上挂起，卡片自己走的这条 load
        // 完全没有停工 —— 于是退到后台后，一屏十几张卡片仍在逐张发起 SMB 读，
        // 既耗电又占服务端会话，而用户根本看不见。
        //
        // 这里只拦「需要现生成」的路径（缓存命中已在上面 return 了），
        // 且**不等待闸门**：直接返回 null 让卡片停在占位/旧图，
        // 回前台时 onAppForeground 会自增版本号并由 resumeRemoteThumbs
        // 重新唤醒它们，不必在这里挂住协程（挂住反而会占满线程池）。
        if (item.source == MediaSource.SMB && backgroundSince > 0L) {
            Log.d(TAG, "App 在后台，暂不发起抽帧 ${item.title}")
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
            // 隐藏视频也先走系统图（快）：MediaStore 按路径查得到就用，
            // 拿不到再用 ThumbnailUtils；只有判为黑帧时才落到 localFrameFor 自抽帧。
            // 此前让所有隐藏视频无条件自抽帧，速度慢且占满 localSemaphore，
            // 正是「缩略图生成慢、卡住」的主要来源。
            val hiddenLocal = !remote && isHiddenLocalItem(item)
            val rawSys = if (variantRaw > 0) null else (
                mediaStoreThumbnail(context, item, maxWidth)
                    ?: item.localPath
                        ?.takeIf { it.isNotBlank() }
                        ?.let { path ->
                            systemThumbnailByPath(context, path, maxWidth)
                                ?: systemThumbnailByFile(path, maxWidth)
                        }
                )
            // **总开关关闭时不做判空**（2026-12-13 用户报「关闭缩略图后
            // 还有部分视频没有系统图、只剩占位图」）。
            //
            // 判空（isNearlyBlank / isUnusableFrame）存在的意义是：
            // 「这张图不好看，再换一帧试试」。而关闭开关后**没有「再试」这一步** ——
            // 判空只会把系统图扔掉、直接给图标。用户要的是「本地视频一律用系统图」，
            // 系统给什么就显示什么，哪怕偏暗。
            //
            // 而且系统缩略图天生容易被误判：MediaStore 生成的是小尺寸、
            // 有损压缩的图，暗场景片源（老片、夜戏、HDR 片）取出来的 mean 本来
            // 就低，`mean<8` 或 `range<12` 很容易命中 —— 这正是「部分视频没有图」的由来：
            // 同一批里亮的片有图、暗的片没图，看起来像随机坏掉。
            // **判据必须是 isUnusableFrame，不能用 isNearlyBlank**（2026-13 修）。
            //
            // 这是「修一处没查全类」的典型：`localFrameFor`（自抽帧）早就改用
            // `isUnusableFrame` 了，注释里写着「用户报本地大视频很多黑缩略图」；
            // 而系统缩略图这条路径**一直停在 isNearlyBlank**。
            //
            // 两者差别是决定性的：
            //   · isNearlyBlank 只判 `range<12 || mean<8` —— 「整屏很暗但有噪点」
            //     一律放行（4K 10bit 的暗部噪点能把 range 拉到 20+）；
            //   · isUnusableFrame 走 frameScore，还拒绝「纯色/雾面」，
            //     内部有暗场放行（mean<60 但 range≥40 且中间调≥3% 时算通过），
            //     真夜戏不会被误杀。
            //
            // 真机证据（Download 目录 9 个视频里 4 个是黑图：JUR-910 / MIDV-125 /
            // MIDV-231 / 01）：它们的共同点是「黑底 + 一行白字 logo」或纯黑，
            // range 被压缩噪点和那行字撑到 20 以上，于是被 isNearlyBlank 放进了缓存 ——
            // 而且**下次进目录直接读缓存，永远换不掉**。
            // 隐藏视频的系统图（ThumbnailUtils）常出黑帧，无论总开关是否开启都判废，
            // 判废后走自抽帧拿真实画面（总开关关闭时只内存显示、不落盘）。
            val sysBlank = (thumbsEnabled || hiddenLocal) && rawSys != null && isUnusableFrame(rawSys)
            // **判废时不销毁原图**，留着当兜底（见下面 selfFramed 失败分支）。
            // 原来这里直接 recycle 掉，于是「系统图偏暗 → 自抽帧也失败 → 图标」，
            // 比「显示一张偏暗的图」更糟。
            val sysThumb = if (sysBlank) {
                null
            } else {
                rawSys?.let { cropCover16x9(it) }
            }
            if (sysThumb != null) {
                memory.put(key, sysThumb)
                primeArtwork(context, item, sysThumb)
                // 落盘放到后台：640px JPEG 压缩单张要 8~15ms，压在返回路径上等于
                // 每张卡都晚十几毫秒才出图；先给界面位图，写盘不参与首屏时序。
                // 总开关关闭时系统图也缓存一份，但只缓存「通过缓存复查」的正常图：
                // 否则每次冷启动内存 LRU 清空后都要重新向系统取一遍（本地所有视频都会重来）；
                // 黑帧/半帧不落盘，避免固化坏缓存，也避免关着开关重新生成黑图。
                if (thumbsEnabled || (!isFlatOrBlack(sysThumb) && !hasBlankHalfTear(sysThumb))) {
                    persistAsync(file, sysThumb, JPEG_QUALITY_LOCAL)
                }
                return sysThumb
            }
            if (sysBlank) {
                Log.i(TAG, "系统封面是空白帧，改为自行抽帧")
            }

            // **总开关关闭：本地也不自抽帧，到这里就结束**
            // （2026-12-12 用户要求「本地视频一律使用系统缩略图」）。
            //
            // 放在「系统图判空之后、自行抽帧之前」：系统图能用就用（上面已返回），
            // 不能用就直接给图标，绝不为此开 MediaMetadataRetriever / MediaCodec。
            // 用户关掉缩略图的意图就是「别为封面付任何额外代价」，
            // 自抽帧和网络抽帧是同一量级的开销，不该因为「反正是本地的」就例外。
            // 隐藏视频的系统图被判为黑帧时，即使总开关关闭也允许一次自抽帧拿真实画面
            // （结果只进内存、不落盘）；普通本地视频关着开关仍只用系统图，不抽帧。
            if (!thumbsEnabled && !hiddenLocal) {
                Log.d(TAG, "缩略图总开关已关闭，本地只用系统图 ${item.title}")
                // **但系统图「暂时还没有」时要安排一次重试**（2026-12-13 用户报
                // 「关闭缩略图后还是有部分视频没有系统图、只有占位图」）。
                //
                // 起因：刚下载/刚录完的文件，MediaStore 还没为它生成缩略图，
                // `loadThumbnail` 这时返回 null 或抛 IllegalArgumentException。
                // 上面那句 return null 直接结束，**连重试都没排**：
                // 卡片刻在「系统图这次没拿到」这个瞬时状态上，再也不刷新 ——
                // 而同一目录里几天前的老片系统图早就有了，看起来就是
                // 「有的有图、有的只有图标」，每次进来都一样。
                //
                // 关闭开关只意味着「不自己抽帧」，不意味着「放弃系统图」：
                // 给系统一点时间把图生成出来，再回来读一次就是了。
                if (rawSys == null) scheduleQuietRetry(context, item)
                return null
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
            var framed = runCatching {
                localSemaphore.withPermit {
                    localFrameFor(context, item, maxWidth, variantNow) { frameDiag = it }
                }
            }.onFailure { frameError = "${it.javaClass.simpleName}: ${it.message}" }.getOrNull()
            // 几个隐藏视频的 ThumbnailUtils 系统图恒为黑帧、系统解码器也取不出画面，
            // 于是每次冷启动都要重新生成一遍。补一次本地 ffmpeg 软解兜底，
            // 拿到可用帧就与正常本地视频一样落盘，下次直接命中缓存。
            if (framed == null && hiddenLocal && thumbsEnabled) {
                val path = item.localPath
                if (path != null) {
                    framed = runCatching {
                        localSemaphore.withPermit { FfmpegFrame.grab(java.io.File(path), maxWidth) }
                    }.getOrNull()?.takeIf { !isUnusableFrame(it) }
                    if (framed != null) Log.i(TAG, "隐藏视频 ffmpeg 软解兜底成功 ${item.title}")
                }
            }
            if (framed != null) {
                memory.put(key, framed)
                primeArtwork(context, item, framed)
                // 总开关关闭时不落盘，避免重新生成磁盘缓存；开启时正常缓存
                if (thumbsEnabled) {
                    persistAsync(file, framed, JPEG_QUALITY_LOCAL)
                }
                return framed
            }
            // **自抽帧也失败时，退回那张被判废的系统图**（2026-13）。
            //
            // 判废的初衷是「换一张更好的」，不是「宁可不显示」。
            // 「黑底 + 一行白字 logo」的片头虽然不好看，但它仍然比胶片占位图标有信息量：
            // 用户能一眼认出是哪一部。所以最后一步必须是「有图就用图」。
            if (rawSys != null && !rawSys.isRecycled) {
                val fallback = runCatching { cropCover16x9(rawSys) }.getOrNull()
                if (fallback != null) {
                    memory.put(key, fallback)
                    primeArtwork(context, item, fallback)
                    // 被判废的系统图（隐藏视频常出黑帧）只内存显示、不落盘：
                    // 一旦把黑图写进缓存，下次冷启动命中复查会删掉它并重抽，
                    // 形成「每次冷启动都重新加载隐藏视频缩略图」的循环。
                    if (thumbsEnabled && !isFlatOrBlack(fallback) &&
                        !hasBlankHalfTear(fallback) && !isHalfDarkFrame(fallback)
                    ) {
                        persistAsync(file, fallback, JPEG_QUALITY_LOCAL)
                    }
                    Log.i(TAG, "自抽帧无结果，退回系统图 ${item.title}")
                    return fallback
                }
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
        // 每个视频并发上限由 orderGate 控制，不会一次打满服务端。

        // **免读标记：这里的拦截必须在任何 SMB 读取之前**（2026-12-12 用户要求
        // 「hdr 这类确定出不了图的视频就不要浪费流量去读了」）。
        // 连续 3 次抽不出画面的片子（DV/HDR 片解出黑帧是典型），到这里就返回 null，
        // 不建连接、不读片段、不解码 —— 一屏几张这样的片以前要白烧几十 MB。
        // 只是「这一小时先不试」，过期自动重开，重置缩略图也会立刻清掉。
        if (remote && skipReadMarked(context, item)) {
            Log.w(TAG, "免读标记命中，跳过 ${item.title}")
            // **到期必须叫醒**（2026-12-14 用户「可以慢，但不能再也不出图」）。
            // 原实现命中即 return null，而免读标记 1 小时内 skipReadMarked 恒为 true、
            // 期间没有任何 bumpItem；卡片 90 秒等待窗口一过就退出，之后这张卡
            // 再也不会请求 —— 表现就是「这一集等再久也没图」。
            // skipReadMarked 到期会自动删标记并清 failCounts/retryCounts，
            // 所以到点 bump 一次就能让它走完整抽帧。去重避免每 2.5 秒轮询重复排定时器。
            val wakeKey = keyOf(item)
            if (skipWakeScheduled.add(wakeKey)) {
                workScope.launch {
                    val mark = hdrSkipMark(context, item)
                    val remain = (HDR_SKIP_TTL_MS - (System.currentTimeMillis() - mark.lastModified()))
                        .coerceIn(500L, HDR_SKIP_TTL_MS)
                    kotlinx.coroutines.delay(remain)
                    skipWakeScheduled.remove(wakeKey)
                    // 到期时若标记仍在（skipReadMarked 未路过），主动清掉再叫醒
                    if (mark.exists()) {
                        runCatching { mark.delete() }
                        failCounts.remove(wakeKey)
                        retryCounts.remove(wakeKey)
                    }
                    Log.w(TAG, "免读到期，叫醒重取 ${item.title}")
                    bumpItem(item)
                }
            }
            return null
        }

        // **连接压力让路**（2026-12-12 用户报「出图导致连接超时/失败」）。
        // 连续网络异常后短暂不再发起抽帧：此时继续硬读只会把会话压到超时，
        // 连带列目录与播放首帧一起失败。让路期间这张卡先显示图标，
        // 冷却结束后的下一次 load（滚动/重进目录）会继续补图。
        if (remote && strained()) {
            Log.w(TAG, "连接压力大，暂缓抽帧 ${item.title}")
            // **必须安排一次叫醒**（2026-12-13 用户报「高码率视频出图不全」）。
            //
            // 原来这里直接 return null：卡片拿到 null 就进「等版本号」状态，
            // 而冷却期内没有任何抽帧在跑、版本号不动 —— 这张卡会一直空着到用户
            // 退出目录再进来。高码率目录里熔断几乎必然触发，于是「前面几张有图、
            // 后面全是占位」看起来就像功能坏了。
            //
            // 冷却结束的那一刻叫醒这一张：到点链路已经恢复，它自己会重试。
            val waitMs = (networkStrainUntil - System.currentTimeMillis()).coerceIn(500L, 30_000L)
            workScope.launch {
                kotlinx.coroutines.delay(waitMs)
                bumpItem(item)
            }
            return null
        }

        if (remote && remotePaused) {
            // 正在播网络视频：不去抢同一条 SMB 通道，先让首帧/快进拿到带宽。
            // 返回列表页会 resumeRemoteThumbs()，那时再按需补图。
            Log.w(TAG, "播放中，暂缓网络抽帧 ${item.title}")
            return null
        }

        // 服务器还没从配置里解析出来（冷启动首帧、服务器条目被删）：不发请求。
        // [extract] 拿不到 server 会直接返回 null，但这一轮会被记成一次「取不出画面」，
        // 连续两次就落 .nothumb3 —— 之后一周这个视频只剩图标，而它本身完全没问题。
        if (remote && server == null) {
            Log.w(TAG, "服务器未就绪，暂缓网络抽帧 ${item.title}")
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
                Log.w(TAG, "服务器始终未就绪，停止叫醒 ${item.title} uri=${item.uri}")
            }
            return null
        }

        // 隐藏 / .nomedia 本地条目：清掉任何遗留的内存判死状态与磁盘标记，
        // 它们不在 MediaStore 中、取帧能力与普通本地视频不同，绝不能被旧结论锁死。
        if (isHiddenLocalItem(item)) {
            unsupported.remove(item.id)
            failCounts.remove(key)
            retryCounts.remove(key)
            runCatching { noThumbMark(context, item).delete() }
        }
        // 失败两次才落盘标记；命中标记就不再重试（本次安装内已确认取不出画面）
        if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) {
            Log.w(TAG, "跳过抽帧（此前已判定取不出画面）${item.title}")
            // 缩略图放弃重试，但时长还得补：否则「按时长排序」对这些大文件永远失效
            ensureDuration(context, item, server)
            return null
        }

        // 三轮用尽的条目本轮进目录不再生图，直接返回，避免白建任务与计时
        if (item.source == MediaSource.SMB && (extractRounds[key] ?: 0) >= MAX_EXTRACT_ROUNDS) {
            Log.w(TAG, "已达 $MAX_EXTRACT_ROUNDS 轮上限，跳过 ${item.title}")
            // **记下这一条本轮没出图**（2026-12-28「出到一半停住」修复）：
            // 队列全部跑完后如果它仍没图，由 [reviveStalled] 给它再开一轮。
            //
            // **只在还有补跑额度时登记并排补跑**（2026-12-28 深度自检）：
            // 卡片每 2.5 秒轮询会反复走到这里。① 不判额度 → 已放弃（补跑 2 次仍
            // 失败）的条目每 2.5 秒又被塞回 stalledItems，对着永远没图的片子空转；
            // ② 只在「队列排空」才补跑不够 —— 轮次用尽常常发生在队列排空之后
            // （卡片轮询才发起的那次 load，没有走到 orderGate.release，onDrained
            // 不会再触发），这条就永远停在占位图标。这里主动排一次去抖检查。
            if ((reviveAttempts[key] ?: 0) < 2) {
                stalledItems[key] = item to server
                scheduleRevive()
            }
            return null
        }
        stalledItems.remove(key)

        Log.w(TAG, "开始抽帧 ${item.title} src=${item.source}")

        // 时长与缩略图并行，不必等抽帧结束。
        //
        // 旧逻辑只在「抽不到图」的分支里补时长，于是**有图的条目永远没时长** ——
        // 之前卡片上那些 41:33 全是历史缓存，清一次缩略图就永久消失。
        // 现在时长走「读容器头部 Info>Duration」快路径（几十毫秒、256KB），
        // 内部还有 durationInflight 去重与 durationFailed 短路，这里每次进列表调用都很便宜。
        ensureDuration(context, item, server)

        // 先查、再 putIfAbsent，**不能**把创建过程塞进 inflight.computeIfAbsent：
        // 映射函数内注册 invokeOnCompletion 时，如果任务已经完成，kotlinx.coroutines
        // 会在当前线程**同步**执行回调；回调里 inflight.remove 等于在 computeIfAbsent
        // 持有的桶锁内修改同一个 ConcurrentHashMap，Java 直接抛
        // `IllegalStateException: Recursive update`（2026-12-16 真机导出堆栈确认，
        // 打开多个目录回第一个时闪退）。putIfAbsent + LAZY 启动把回调挪到锁外。
        val existingTask = inflight[key]
        val task = existingTask ?: kotlin.run {
            // 关键：任务结束时必须把自身从 inflight 移除。
            // 原来只有 load() 在「await 返回且 task 已完成」时才 remove —— 但 4s/15s
            // 预算先超时的情况下 load 早已返回，任务稍后跑完就永远留在 map 里。
            // 下次同一张卡 load 时直接复用这个**已完成的旧 Deferred**
            // （结果往往是 null/超时），于是再也不发起新的抽帧 —— 清空缩略图后
            // 列表/历史/播放列表整片不出图，根因就在这里。
            // LAZY：登记成功后再启动，输掉 putIfAbsent 竞争的副本不会白跑一次抽帧。
            val deferred = workScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                // 本次后台任务对应的请求序号：重置会写入新的负序号，
                // 旧任务即便晚到也不能再回写内存/磁盘或推进档位。
                val runSeq = requestSeqs[key]
                val outcome = extractOutcome(context.applicationContext, item, server)
                val raw = outcome?.frame
                // **黑帧不落盘**（2026-12-09）：片头广告卡/审查水印卡在网络片源里很常见，
                // 抽到它们时 extract 会正常返回一张近全黑的图。以前直接 persistAsync，
                // 于是这张黑图被固化，之后每次进目录都命中它 —— 用户只能一张张手动重置。
                // 现在判为无效就当"这一轮没拿到画面"，不写盘、不缓存，让它在后续进目录时
                // 重新抽（extract 的多候选时间点通常会换到正片）。
                val frame = raw?.takeIf { !isNearlyBlank(it) }
                if (raw != null && frame == null) {
                    Log.i(TAG, "抽到黑帧，丢弃重试 ${item.title}")
                    runCatching { raw.recycle() }
                }
                // **旧任务不能覆盖新结果**：用户重置会写入新的负序号并清掉 inflight；
                // 这个任务若在取消边界上晚到，结果必须丢弃，否则旧画面会把新图盖回去。
                if (requestSeqs[key] != runSeq) {
                    Log.d(TAG, "旧抽帧任务已过期，丢弃结果 ${item.title}")
                    frame?.let { runCatching { it.recycle() } }
                    return@async null
                }
                if (frame != null) {
                    failCounts.remove(key)
                    retryCounts.remove(key)
                    if (item.source == MediaSource.SMB) {
                        extractRounds.remove(key)
                        // 出图成功：不再需要补跑（清掉停滞登记与计数）
                        stalledItems.remove(key)
                        reviveAttempts.remove(key)
                    }
                    unsupported.remove(item.id)
                    memory.put(key, frame)
                    primeArtwork(context.applicationContext, item, frame)
                    // 压缩落盘不参与本次等待：位图已进内存，界面可以立刻拿到；
                    // 总开关关闭时的隐藏视频只内存显示，不落盘（避免重新生成缓存）
                    if (thumbsEnabled || remote || !isHiddenLocalItem(item)) {
                        persistAsync(file, frame, if (remote) JPEG_QUALITY_REMOTE else JPEG_QUALITY_LOCAL)
                    }
                    runCatching { noThumbMark(context.applicationContext, item).delete() }
                    // 只通知这一张卡片来重取；用全局版本会把整屏没图的卡片一起唤醒，
                    // 每张又各自重建抽帧任务，越生成越慢（见 [itemVersions] 注释）
                    bumpItem(item)
                } else if (outcome != null) {
                    // **空白剪枝不记失败**（2026-12-14，见 [Outcome.locatedBlank]）。
                    //
                    // 剪枝让空白集从「试满 3 条路径 ≈ 8 秒」变成「1 条路径 ≈ 1 秒返回」。
                    // 若照旧记一次失败，计数会比以前涨得快约 3 倍，
                    // 几个来回就撞上 HDR_SKIP_FAIL_THRESHOLD(3) 被标免读 ——
                    // 而换档到别的时间点本来能出图。所以只换档、不记账。
                    if (!outcome.locatedBlank) {
                        // 真的跑完却没画面：连续两次才判「取不出画面」
                        recordFailure(context.applicationContext, item)
                    }
                    // **失败丢到队末**（2026-12-16 用户再次确认：这条是正确设计）。
                    // 上一轮误删了这里的重排，把失败条目留在原 seq —— 结果一张片头
                    // 抽不出图的片子会一直占着队头反复换档重试，把后面所有正常条目
                    // 全堵住，用户看到的就是「出到某一张就停住、后面的都不出」。
                    // 现在失败后立即把 seq 换成全局最大，它排到队末让正常条目先出；
                    // 它自己在队末换档重试，重试用的也是这个新 seq（bumpItem→load）。
                    // 这与「所见顺序、禁止插队」不冲突：插队是下方越过上方，而这里是
                    // 出不了的片子主动让位，正是用户要的行为。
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
                    if (item.source == MediaSource.SMB) {
                        val round = extractRounds[key] ?: 0
                        // **只剩这一张时也要换档重试**（2026-12-28 修正）。
                        //
                        // 上一版为了「省时间」在只剩一张时一次失败就收手，结果**单集目录
                        // （1917、瞬息全宇宙这类大电影目录只有 1 个视频）失败一次就永远出不了图**：
                        // 真机 1917 实测，Cues 命中的 571 秒处恰好是暗战场面（3 个候选全被判
                        // 「大块中性灰」），offset 换一档（+30s 到正片）本可出图，但被 alone
                        // 一刀切掉 → 卡「已达 3 轮上限」→ 永远占位。
                        // 换档成本很低（一次 ffmpeg 软解约 3~6 秒），比"永远没图"值得多。
                        extractRounds[key] = round + 1
                        if (round + 1 >= MAX_EXTRACT_ROUNDS) {
                            Log.d(TAG, "已用尽 $MAX_EXTRACT_ROUNDS 轮，停止重试 ${item.title}")
                        } else {
                            scheduleQuietRetry(context.applicationContext, item)
                        }
                    } else {
                        scheduleQuietRetry(context.applicationContext, item)
                    }
                } else {
                    // 【2026-12-17 真机实证修复】outcome==null 有两种来源，必须分开：
                    //   · 排队让位：卡片 load 与整目录 prefetch 撞同一 key，后到的一份
                    //     acquire 返回 false，queuedSkip 已在让位分支标记（见 4427）；
                    //   · 真正超时：acquire 成功拿到槽，但 extract 读满预算没返回画面。
                    //
                    // 旧代码把两者都当超时处理，执行「改 seq 到队末 + 换档 + 排重试」
                    // 三件事，形成死循环（真机日志 PID 12138：659 次开始抽帧、
                    // 658 次让位、0 次成功出图，同一集 seq 从 7 一路涨到 684）：
                    //   ① 让位者把 requestSeqs[key] 推到队末 → 先到那份正在抽帧的任务
                    //      在 4178 行因 requestSeqs[key] != runSeq 被判「结果过期」丢弃，
                    //      图永远落不了盘 —— 这是「所有卡片都不出图」的直接原因；
                    //   ② 每让位一次 seq 就 +整目录集数，序号无限膨胀；
                    //   ③ advanceVariant 换档 → 同一片源每次抽到的帧不同（用户报的
                    //      「同一个视频每次缩略图都不一样」）；
                    //   ④ 排两次重试（这里 + 让位分支的 bumpItem）→ 重试风暴 + 超时。
                    //
                    // 让位分支现在既不改 seq/档位，也不自己排 bumpItem（2026-12-17
                    // 第二层修复）。占着 claimed 的那一份成功/失败都会统一唤醒这张卡，
                    // 这里直接让出线程即可，绝不能再动 seq / 档位 / 重试。
                    if (key in queuedSkip) return@async null

                    // 超时：这一轮不算失败（超时是「时间不够 / 网络抖动 / 解码慢」，
                    // 不是「画面位置不对」）。
                    //
                    // **2026-12-28 不再换档**（用户问「为什么有的图始终要过二三轮」）：
                    //
                    // 旧逻辑超时就 advanceVariant + 重试。换档会让片段按 variant 放大：
                    // 第二轮起 `allowGopOptimization` 为 false → 退回 24 秒档，
                    // 4K 直接读 37~43MB（原来是 17MB）、1080p 读 12~17MB ——
                    // 于是每超时一次，下一轮就要读更多、更慢、更大概率再超时，
                    // 像滚雪球一样进第三轮。而超时的真实原因只是**正常链路刚好
                    // 超过预算**（实测：读片段 3.5s + ffmpeg 5s ≈ 9.5s，撞 10s 上限）。
                    // 换档换来的不是更好的画面，而是更没必要的读量与更大的超时。
                    //
                    // 真正需要换档的是「画面位置不对」（黑场/演职员表 → locatedBlank，
                    // 走上面的失败分支换档）；超时只需要**用同一位置再给一轮更宽的预算**。
                    // 分轮预算阶梯（10→18→25 / 重片源 18→28→35）本身会保证第二轮更宽。
                    Log.d(TAG, "抽帧超时，保持当前档原位置重试（不换档，避免片段放大）${item.title}")
                    // 超时丢到队末，让正常条目先出（与失败分支同理，用户 2026-12-16 确认）
                    requestSeqs[key] = requestSeqCounter.incrementAndGet()
                    if (item.source == MediaSource.SMB) {
                        val round = extractRounds[key] ?: 0
                        // 只剩这一张时不再空转三轮：拿槽时已给满预算（alone → 25/35s）
                        // 同失败分支：超时也不因「只剩一张」提前收手（换档 + 放宽预算，
                        // 总比永远占位强；独档目录如电影单集就是 exactly 只剩一张的场景）。
                        extractRounds[key] = round + 1
                        if (round + 1 >= MAX_EXTRACT_ROUNDS) {
                            Log.d(TAG, "已用尽 $MAX_EXTRACT_ROUNDS 轮，停止重试 ${item.title}")
                        } else {
                            scheduleQuietRetry(context.applicationContext, item)
                        }
                    } else {
                        scheduleQuietRetry(context.applicationContext, item)
                    }
                }
                frame
            }
            val winner = inflight.putIfAbsent(key, deferred)
            if (winner != null) {
                // 同一 key 已被别的卡片/预热链登记：自己的任务还是 LAZY，直接复用赢家。
                winner
            } else {
                // 只移除「自己这一份」：清空缓存后可能已经换成新任务，不能误删别人的。
                // 回调在 putIfAbsent 之后、start 之前注册，绝不会在并发映射函数内重入 map。
                deferred.invokeOnCompletion {
                    inflight.remove(key, deferred)
                    // **序号改由列表侧管理**（2026-12-14）：原来这里任务完成就删序号，
                    // 结果删掉了列表页刚为下一轮登记的号，第二次进目录顺序又乱。
                    // 现在序号的生命周期跟着「列表」而不是「单个任务」：
                    // 只有列表变化/离页清理时才清（见 [registerQueueOrder] 与
                    // [cancelPendingThumbs]），任务完成不碰它。
                }
                deferred.start()
                deferred
            }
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
        // 首屏流畅由「滚动到才请求」和并发上限保证。所以按「可能排多少张」给预算。
        //
        // **每张按 5 秒算、上限 90 秒**（2026-12-12 第三版，与卡片等待对齐）。
        // 真机：28 集、并发 3 时全部落盘约需 65 秒（含首屏建会话）。上限 90 秒
        // 覆盖这个最坏情况，让排队靠后的卡片也能等到自己的图，而不是提前退出后
        // 看着「磁盘有图、卡片还是胶片」（那正是被反复报的「出图不全」）。
        val budget = if (remote) {
            val pending = inflight.size.coerceAtLeast(1)
            val waves = (pending + REMOTE_THUMB_CONCURRENCY - 1) / REMOTE_THUMB_CONCURRENCY
            (waves * 5_000L).coerceIn(5_000L, 90_000L)
        } else 15_000L
        val result = runCatching { withTimeoutOrNull(budget) { task.await() } }.getOrNull()
        val finished = task.isCompleted
        if (finished) inflight.remove(key, task)
        if (result == null) {
            // 「取不出画面」只由后台任务里的 recordFailure 判定（连续两次才落盘）。
            // 这里绝不能补一刀：排队超时的卡片本来只是没轮到，之前那样会把整屏永久判死。
            if (finished) {
                ensureDuration(context, item, server)
                // **这里只清理排队标记，不再排 quietRetry**（2026-12-16 深度审计）。
                //
                // 旧实现在这里无条件补一次 scheduleQuietRetry，但 async 任务内部
                // 的「失败分支」「超时分支」已经各自排过一次（见上面的 outcome 处理）。
                // 于是同一张卡被安排两轮延迟唤醒：第一轮出好图、第二轮命中磁盘复查，
                // 复查只要把图判成偏暗/残缺就删图重抽 —— 用户看到的正是「反复出图」。
                // 排队让位也不再自己排 bumpItem（2026-12-17 第二层修复），由占着
                // claimed 的那一份统一唤醒，更不能再排。
                // 现在重试调度权统一归 async 任务，主流程只做标记清理。
                queuedSkip.remove(key)
            }

            // **最后一道兜底：ffmpeg 软解**（2026-12-12）。
            //
            // 前面所有路径（系统取帧器、MediaCodec 硬解、多帧补救）都没出图时，
            // 用自带的 ffmpeg 软解一帧 —— 专门对付 2160p x265 10bit 这类
            // 「关键帧单帧 8MB+、硬解超时」的片源。
            //
            // 只在**本地文件**上跑：网络视频要先把片段落到本地，而这一步
            // 已在后台任务里做过（clip.file），这里拿不到那个临时文件，
            // 所以网络侧仍由后台任务自己走（见 tryMultiFrame 之后的调用）。
            // 这条分支主要覆盖「本地大文件」以及后台已经把片段留下的情形。
            val localFile = item.localPath
            if (localFile != null && !remote) {
                val ff = runCatching {
                    FfmpegFrame.grab(java.io.File(localFile), maxWidth)
                }.getOrNull()
                if (ff != null && !isUnusableFrame(ff)) {
                    Log.w("MPPthumb", "ffmpeg 软解兜底成功 ${item.title}")
                    return ff
                }
                if (ff != null) runCatching { ff.recycle() }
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

    /**
     * 抽帧结果包装。
     *
     * @param frame 取到的画面；null 表示这一轮没出图
     * @param locatedBlank 本轮**解出了帧但判为空白**（位置问题，已提前剪枝）。
     *
     * 为什么要单独标出来（2026-12-14）：剪枝让空白集从「试满 3 条路径 ≈ 8 秒」
     * 变成「1 条路径 ≈ 1 秒就返回」，如果照旧按 `recordFailure` 记一次失败，
     * 失败计数会比以前**涨得快 3 倍**，几个来回就撞上 `HDR_SKIP_FAIL_THRESHOLD`(3)
     * 被标记免读 —— 而换档到别的时间点本来是可以出图的。
     * 所以这种情况**不记失败**，只换档重试。
     */
    private class Outcome(val frame: Bitmap?, val locatedBlank: Boolean = false)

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
        val roundKey = keyOf(item)
        val round = extractRounds[roundKey] ?: 0
        // 关键：先排队拿到并发许可，再开始计时。
        //
        // 之前许可是在 extract 内部拿的，12 秒超时从「进函数」就开始算，
        // 一屏十二张串行时，排在后面的任务光排队就超过 12 秒，还没开始读就被掐断 ——
        // 表现就是「越往后越没有缩略图」，而且一次能空掉六七张。
        // **大文件要占 2 个许可**（2026-13，治「大视频出图导致连接超时」）。
        //
        // 真机实测：土拨鼠之日（28GB / 4K）单张要读 37MB、耗 7.2 秒；
        // 而 1080p 剧集只读 4MB、2.2 秒。早先 3 路重条目并发 = 111MB 同时在读，
        // 服务端吞吐和 Wi-Fi 都吃不住，三路一起变慢、一起撞 soTimeout —— 用户
        // 看到的就是「出图就连接超时」，这正是大文件占 2 许可的由来。
        //
        // 规则：≥ 8GB 的条目占 **2 个槽**（其余占 1 个）。
        // 2026-12-14 顺序队列后，槽位总数 [REMOTE_THUMB_CONCURRENCY]=2：
        //   · 两个普通条目可以并行（顺序仍是先来先占）；
        //   · 一个重条目独占两槽，此时普通条目一律等待 ——
        //     这是刻意的：「大视频慢点出图」可接受，但绝不允许它和普通条目
        //     抢带宽把两边都拖到超时（那是上一轮「大小文件一起不出图」的成因）。
        val permitsNeeded = if (remote && item.sizeBytes >= HEAVY_ITEM_BYTES) 2 else 1
        if (remote) {
            // **严格按列表顺序排队**（2026-12-14 用户方案）。
            //
            // 旧实现是 `tryAcquire()` 抢许可：抢到的顺序由线程调度决定，
            // 一屏十几张时「第 9 张先出图、第 3 张还在等」是常态。
            // 现在按卡片请求时分配的序号 [requestSeqs] 排进 [orderGate]，
            // 队头拿到槽才开始读，后面的绝不许插队。
            //
            // 重条目（≥8GB）仍占 2 槽，但**排队期间不预占**：
            // 队头要 2 槽而只剩 1 槽时，pump 会停手等前一批释放 ——
            // 这是「顺序优先于利用率」的取舍（宁可空一槽，不让后面的越队）。
            val key = permitKey(item)
            // 最多三轮：超过后本轮进目录不再生图，等冷启动或队列清空后重新进入目录
            if (round >= MAX_EXTRACT_ROUNDS) {
                Log.d(TAG, "已达 $MAX_EXTRACT_ROUNDS 轮上限，本轮不再生图 ${item.title}")
                return null
            }
            val seq = requestSeqs[key] ?: nextRequestSeq(key)
            Log.d(TAG, "排队第 ${round + 1} 轮 seq=$seq ${item.title.take(24)}")
            var gateAcquired = false
            try {
                gateAcquired = orderGate.acquire(key, seq, permitsNeeded)
                if (!gateAcquired) {
                    // 【2026-12-17 真机实证修复·第二层】同 key 让位，绝不能再自己排 bumpItem。
                    //
                    // 真机日志（正式包 PID 14025，13:19:34–13:20:10）：400 次「开始抽帧」、
                    // 393 次「排队超时让位」，相邻毫秒成对出现，每个集 36 秒内被尝试 12~18 次。
                    // 相邻毫秒让位只可能是 claimed.add(key) 失败 —— 这个 key 已被「真正抽帧的
                    // 那一份」占着。旧代码在这里排一个 QUEUE_WAKE_MS(5s) 后的 bumpItem：
                    //   · 5 秒后卡片重新 load → 再 acquire → claimed 仍被占（抽帧还没结束）
                    //     → 再让位 → 再排 bumpItem …… 形成自我维持的空转风暴；
                    //   · 每一轮都新建 withExtractTimeout 的看守线程/守卫，把 workScope 与
                    //     SMB 会话一起拖住 —— 正是「出图慢、还超时」的直接来源。
                    //
                    // 让位者不需要自己唤醒：占着 claimed 的那一份无论成功（4195 memory.put+
                    // bumpItem）还是失败/超时（scheduleQuietRetry→bumpItem），都会统一唤醒
                    // 这张卡。这里只标记 queuedSkip 供外层把 null 识别为让位而非真超时。
                    Log.w(TAG, "排队超时让位 ${item.title} seq=$seq")
                    queuedSkip.add(key)
                    return null
                }
                // 拿槽后看一眼队列：没有别的条目在排队就是「只剩这一张」。
                // inflight 里除自己外没有别的任务，且闸门 pending 为空 = 真只剩它。
                val budget = if (remote) {
                    remoteExtractTimeout(
                        item, key, round,
                        alone = orderGate.waitingCount() == 0 && inflight.size <= 1,
                    )
                } else 10_000L
                return withExtractTimeout(
                    timeoutMs = budget,
                    label = item.fileName,
                    registerKey = if (remote) item.uri else null,
                ) {
                    val blank = booleanArrayOf(false)
                    Outcome(
                        extract(
                            context, item, server, blank,
                            deadlineMs = System.currentTimeMillis() + budget,
                        ),
                        blank[0],
                    )
                }
            } finally {
                // 拿到槽才归还：没拿到就 release 会把别的任务的槽算错，
                // 表现为并发越跑越高、最后又回到「抢带宽」。
                if (gateAcquired) orderGate.release(key, permitsNeeded)
            }
        }
        // 本地：条目小、没有会话压力，仍用原来的阻塞许可
        val sem = localSemaphore
        repeat(permitsNeeded) { sem.acquire() }
        try {
            // **必须 runInterruptible，不能只 withTimeoutOrNull**（2026-12-10 关键修复）。
            //
            // `withTimeoutOrNull` 只是「不再等这个协程」，它**打不断**里面阻塞的
            // SMB 读：协程被取消后 `withPermit` 的 finally 立刻把许可还回去，
            // 可线程还卡在 `reader.read()` 上（smbj 的 soTimeout 是 60 秒）。
            //
            // 于是许可数字看着完全正常（当时 `remoteSemaphore=2`），实际却有 N 个线程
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
            // 加上前置的时长读取与收尾，45 秒会被频繁顶掉。
            // 60 秒只在「其余所有路径都没出图」时才会走满，常见场景仍是几百毫秒。
            // **远程 60 → 25 秒**（2026-12-13 用户报「蓝色星球II 出图卡住、
            // 连带历史记录和整个目录都不出图、还提示网络超时」）。
            //
            // 原来给 60 秒的理由是「MP4 走完整数据源这最后一条兜底最多要 38 秒」。
            // 但那条兜底已经被上面更快的路径（Cues 片段、结构探针、ffmpeg）覆盖了，
            // 真正会吃满 60 秒的只剩「这个文件根本取不出画面」的情况 ——
            // 而这类文件（4K HDR 多音轨的 mUHD 压制）**等 60 秒也不会变好**。
            //
            // 代价很具体：它当时占着 2 个远程许可里的 1 个整整 60 秒，
            // 同目录其它视频全在排队；用户体感就是「进了这个目录什么都不出图，
            // 还动不动弹网络超时」。25 秒足够正常 4K 片源走完
            // （实测 1917 是 1.8~5.1 秒），取不出画面的也能尽快认输、让位。
            return withExtractTimeout(
                timeoutMs = 10_000L,
                label = item.fileName,
            ) { Outcome(extract(context, item, server)) }
        } finally {
            repeat(permitsNeeded) { sem.release() }
        }
    }

    /** 下一个请求序号：卡片每次发起新请求时按列表组合顺序递增 */
    private fun nextRequestSeq(key: String): Long {
        val seq = requestSeqCounter.incrementAndGet()
        requestSeqs[key] = seq
        return seq
    }

    /**
     * 按**列表顺序**批量登记缩略图排队序号（2026-12-14 用户方案）。
     *
     * 为什么由列表页调用、而不是卡片自己分配：
     * 卡片走 `LaunchedEffect` 启动，Compose 不保证其执行先后与列表顺序一致；
     * 且一旦进入 `Dispatchers.IO` 就被线程池打散 —— 真机两次实测都得到了
     * 完全乱序的结果（E05→E02→E03→E06→E04→E01）。
     *
     * 这里按 index 顺序一次性登记，**已登记过的条目不动**：
     *   · 同一目录滚动时新出现的条目拿到「当前最大 + 1」，排在已在排队的之后；
     *   · 换目录/改排序时旧序号已在任务完成时清掉，重新登记自然从队头开始。
     *
     * 只登记**还没有图**的条目：有缓存的不需要占排队位置。
     */
    fun registerQueueOrder(items: List<VideoItem>) {
        var base = requestSeqCounter.get()
        var assigned = 0
        // **当前列表的全部 SMB key** —— 换目录清理的 keep 集合（方案 A，2026-12-17）。
        // 用「全部条目」而不是「无图的条目」：已命中的条目虽不入队，但留在 keep 里
        // 可防止上一目录恰好同 key 的在途任务被误当成旧项清掉。
        val liveKeys = HashSet<String>()
        for (item in items) {
            if (item.source != MediaSource.SMB) continue
            val key = keyOf(item)
            liveKeys.add(key)
            if (memory.get(key) != null) continue
            if (requestSeqs.containsKey(key)) continue
            base += 1
            requestSeqs[key] = base
            assigned++
        }
        // **不做整目录积压登记**（2026-12-28 按用户要求改为纯懒加载）：
        // 只有「页面显示到 / 滑到附近」的条目才由卡片 load / prefetch 入队，
        // 屏幕外的条目不进队列、不生成。此前为保证「46 集目录只出到 31 张」而加的
        // directoryBacklog（整目录登记、队列排空后逐条补排）在历史记录/播放列表
        // 几百上千条时会把全部条目都塞进队列、反复拉取 SMB 缩略图 —— 已移除。
        // 失图问题改由「卡片自己滑到就重试 + stalledItems 有限补跑」解决。
        // 一次性把计数器推到最大，避免后续自增的序号与已登记的冲突
        if (base > requestSeqCounter.get()) requestSeqCounter.set(base)

        // **换目录：上一目录还没开始的条目排到新目录后面，不丢弃**（2026-12-28 改）。
        //
        // 旧实现用 retainOnly 把上一目录 pending 里的条目直接摘掉、唤醒让位返回。
        // 那样用户切走那一刻旧目录「还没轮到」的条目全被掐死，之后切回来又得重新
        // 排队重读；如果它们本来只是慢、下一轮就能出，白丢很可惜。
        //
        // 现在用 demote：给旧条目分配比新目录更大的序号，让新目录优先出图（速度完全
        // 不受影响），轮到旧条目时照常抽帧并落盘，下次进旧目录直接磁盘命中秒出。
        // 序号只改 OrderGate 里的 entry.seq，**不动 requestSeqs** —— 任务里记的 runSeq
        // 来自 requestSeqs，改了会让旧条目结果被当「过期任务」丢弃。
        var moved = 0
        if (liveKeys.isNotEmpty()) {
            // 只改 OrderGate 里 entry 的排序号，**不动 requestSeqs**：任务启动时
            // 记下了 runSeq = requestSeqs[key]，中途改它会让这张已开始的图被判
            // 「旧任务过期」而丢掉结果（见 extractOutcome 里的 requestSeqs[key] != runSeq）。
            moved = orderGate.demote(liveKeys) { requestSeqCounter.incrementAndGet() }
        }
        Log.d(
            TAG,
            "登记队列顺序：${items.size} 项，新分配 $assigned，旧目录后移 $moved，keep=${liveKeys.size}",
        )
    }

    /** 真正换目录时调用：重置三轮计数，让重新进入该目录的条目可以再生图 */
    fun resetExtractRounds() {
        extractRounds.clear()
        stalledItems.clear()
        reviveAttempts.clear()
        reviveJob?.cancel()
        reviveJob = null
    }

    /** 手动重置用的前置序号：递减，保证 newest 的一定排在所有自动请求之前 */
    private fun nextResetSeq(key: String): Long {
        val seq = resetSeqCounter.decrementAndGet()
        requestSeqs[key] = seq
        return seq
    }

    /**
     * 网络抽帧的分级超时（2026-12-14，用户方案「出不了的按超时丢到队末」）。
     *
     * 关键洞察：**单张慢不等于这张该失败**。原来一刀切 25 秒，
     * 一张 42MB 的 4K 在拥塞时读满 25 秒被砍断，然后进冷却（3 分钟）——
     * 于是「偶尔慢一次」变成了「这张图长期没有」。
     *
     * 分两档，让「慢」和「坏」分离：
     *   · **首轮 12 秒**：正常 1080p 剧集 2~4 秒、4K 5~8 秒都能过。
     *     过了读不出来的多半是排队/抖动，这一轮先让位，别占着槽。
     *   · **重试轮 30 秒**：已经是第二轮或换过档（说明前面确实没拿到），
     *     这时给它足够时间把 42MB 读完 —— 顺序排队后不会再有并发抢带宽，
     *     30 秒基本能覆盖 42MB/2.4G 的最坏情况。
     *   · **手动重置 12 秒**（2026-12-14，红线「不能超时」）。
     *
     * 原来给 40 秒，理由是「用户主动等，尽量出图」。但它超过了调用方
     * [resetThumbnail] 的单档等待预算 —— 任务还在跑，预算先到期，
     * 用户拿到「还在后台生成」，这就是他说的超时问题。
     *
     * 12 秒配合 [resetThumbnail] 首档 15 秒预算（2026-12-17 由 6 秒上调），
     * 留足前置读取与收尾时间，既能在窗口内出结果，又能覆盖网络单档真实
     * 抽帧耗时（真机 6.7~7.5 秒）。速度靠另外两处补偿，不靠拖时间：
     *   · 手动重置走 A 增强精确切片（见 gopBytes 的 isManualReset 分支），
     *     读量从 24 秒档（23~43MB）降到按真实 GOP（17~38MB）；
     *   · ffmpeg 兜底预算 9 秒（见 FfmpegFrame.BUDGET_MS_THOROUGH）；
     *   · 负序号让重置走 orderGate 队首，不排队。
     *
     * 红线约束：这个值 + 收尾余量必须 < resetThumbnail 的首档等待预算。
     * 改大前务必同步核对，否则重新触发超时。
     */
    /** 同一条目最多抽几轮：超过后本轮进目录不再生图，等冷启动或队列清空后重新进入目录 */
    private const val MAX_EXTRACT_ROUNDS = 3

    /** 每个 key 已尝试的轮次（0 = 第一轮）。成功出图 / 换目录 / 清缓存时清零 */
    private val extractRounds = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * 本轮进目录时「已用尽轮次但还没图」的条目（`出到一半就停住` 的候选）。
     *
     * 只在 [loadSlow] 命中轮次上限时登记，成功出图时移除；队列跑空后由
     * [reviveStalled] 检查：如果它们仍没图，就清掉轮次计数重排一次。
     * 这样不需要「冷启动」才能继续 —— 用户看到的是停住之后过一会儿自动补完。
     */
    private val stalledItems =
        java.util.concurrent.ConcurrentHashMap<String, Pair<VideoItem, SmbServer?>>()

    /** 每个停滞条目已被 [reviveStalled] 补跑的次数（上限 2 次，避免永远解不出的条目无限空转） */
    private val reviveAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * 说明：2026-12-28 起**不再有「整目录积压」表**（原 directoryBacklog）。
     * 缩略图是纯懒加载：只有页面显示/滑到附近的条目才由卡片 load、prefetch 入队，
     * 屏幕外的条目（含历史记录、播放列表几百上千条）不登记、不入队、不生成。
     * 「出到一半停住」改由 [stalledItems] + 卡片滑到自然重试解决。
     */

    /** 最近一次 load 的 Application Context：revive 时用（不改现有调用签名） */
    @Volatile
    private var reviveCtx: Context? = null

    /** 正在排队的 revive 任务（防抖：队列多次排空只触发一次） */
    @Volatile
    private var reviveJob: kotlinx.coroutines.Job? = null

    /**
     * 队列排空后补跑「用尽轮次但还没图」的条目。
     *
     * 用户反馈「出到一半就不出了，冷启动又能继续」：实际上是部分条目在 3 轮
     * 超时/失败后用满了轮次额度，被 [loadSlow] 的 `轮次 >= MAX_EXTRACT_ROUNDS`
     * 静默跳过 —— 队列里剩下的都跑完了，这些条目却永远不会再被请求，
     * 只有重启（清空 `extractRounds`）才会重来。这里在队列排空时检查一遍：
     * 仍然没图的条目把轮次清零、重新登记序号并 `load` 一次（最多补 2 次）。
     */
    private fun scheduleRevive() {
        val ctx = reviveCtx ?: return
        val stalledN = stalledItems.size
        if (stalledN == 0) return
        if (!thumbsEnabled || remotePaused || castHold) return
        if (reviveJob?.isActive == true) return
        // W 级：release 保留，排障时看得到「队列排空后是否真的走到补跑」
        Log.w(TAG, "队列排空：检查补跑（停滞=$stalledN）")
        reviveJob = workScope.launch {
            // 让排空后的最后一次落盘/内存写入先完成，也避免与刚释放的许可争抢
            kotlinx.coroutines.delay(600L)
            runCatching { reviveStalled(ctx) }
        }
    }

    /**
     * 只补跑「已经尝试过、轮次用尽仍没图」的条目（[stalledItems]，最多 2 次）。
     * **不再补跑整目录未见过的条目**（2026-12-28 按用户要求改纯懒加载）：
     * 屏幕外的条目不生成缩略图，滑到自然由卡片 load 触发。
     */
    private suspend fun reviveStalled(ctx: Context) {
        if (stalledItems.isEmpty()) return
        Log.w(TAG, "reviveStalled 开始：停滞=${stalledItems.size}")
        val snapshot = stalledItems.entries.toList()
        var revived = 0
        for ((key, pair) in snapshot) {
            val (item, server) = pair
            if (memory.get(key) != null || existingThumbFile(ctx, key) != null) {
                stalledItems.remove(key)
                reviveAttempts.remove(key)
                continue
            }
            if (!thumbsEnabled || remotePaused || castHold) break
            // **用内容相等而不是引用相等**（2026-12-28 深度自检）：卡片轮询/预热每
            // 2.5 秒会自动再 load 一次，`loadSlow` 命中「轮次用尽」时又会把
            // `stalledItems[key] = item to server` 写成新 Pair —— 引用判断会让
            // 建快照时的旧 pair 永远「已被更新」，这一轮补跑被整个跳过，直到下一次
            // 队列排空才再试；遇网络抖动几次后就会彻底静默。item/server 都是
            // data class，按值比较即可，真正换过条目的（key 相同内容不同）才跳过。
            if (stalledItems[key] != pair) continue
            val tried = reviveAttempts[key] ?: 0
            if (tried >= 2) {
                Log.w(TAG, "补跑已达上限（$tried 次）仍无图，放弃 ${item.title}")
                stalledItems.remove(key)
                continue
            }
            reviveAttempts[key] = tried + 1
            // 轮次清零 → 重新走完整的三轮预算；序号排到队尾（不插队）
            extractRounds[key] = 0
            requestSeqs[key] = requestSeqCounter.incrementAndGet()
            retryCounts.remove(key)
            queuedSkip.remove(key)
            Log.w(TAG, "队列已空，补跑第 ${tried + 1} 次 ${item.title}")
            workScope.launch {
                runCatching { load(ctx, item, server) }
            }
            revived++
        }
    }

    /**
     * 分轮超时（2026-12-28 按用户方案重做）。
     *
     * 之前统一 30 秒，而抽帧是严格单路顺序：一张出不了图的片子独占唯一槽整整 30 秒，
     * 后面全部排队；30 秒超时释放后队列又一下子放行好几张 —— 正是「等几十秒或一分钟
     * 突然出好几张、然后又卡住」的成因。调令牌限速不解决（瓶颈是串行等待轮换）。
     *
     * 现在按轮次递进：第一轮 6 秒，能出的立刻出、慢的马上让位；第二轮 12 秒；
     * 第三轮 25 秒专门留给大体积电影/纪录片。手动重置至少按第二轮预算。
     * 大体积 / 4K 重片源三轮各放宽一档（10 / 20 / 35 秒），避免第一轮就被砍断。
     */
    private fun remoteExtractTimeout(
        item: VideoItem,
        key: String,
        round: Int,
        /** 队列里是否只剩这一张（没有别的条目在排队） */
        alone: Boolean = false,
    ): Long {
        val manual = (requestSeqs[key] ?: 0L) < 0L
        val heavy = item.sizeBytes >= HEAVY_ITEM_BYTES || isHeavyThumbnailSource(item)
        if (manual) {
            // 手动重置外层首档只等 15s（见 resetThumbnail），内层预算不能超过它。
            // 必须先于 alone 判断：手动重置时队列也只有这一张，但外层等不了 25/35s。
            return if (heavy) 14_000L else 12_000L
        }
        // **队列只剩这一张时直接给满预算**（2026-12-28 用户问「只剩一个未出图还需要按三轮吗」）。
        // 队列空着，没有任何条目在等槽位，按三轮一轮轮试只是白耗时间；
        // 一次给到原本第三轮的预算（普通 25s / 重片源 35s），能出就一次出完。
        if (alone) return if (heavy) 35_000L else 25_000L
        // **首轮 6→10 秒 / 重片源 10→18 秒**（2026-12-28 真机定位「为什么老是进第二轮」）。
        // 正常出图链路实测：读片段 0.7~4 秒 + 解码 1~5 秒；重片源 4K x265 实测
        // 「读 3.5 秒 + ffmpeg 5 秒 + 多帧补救」刚好 9.5~10 秒，首轮 10 秒必被砍断，
        // 砍断后又进第二轮 —— 用户看到的「有的图始终过第二轮甚至第三轮」。
        // 首轮预算给到真实链路耗时之上，正常片源一次通过，不再空转重试。
        return when (round) {
            0 -> if (heavy) 18_000L else 10_000L
            1 -> if (heavy) 28_000L else 18_000L
            else -> if (heavy) 35_000L else 25_000L
        }
    }

    /**
     * 是否属于「重片源」：系统取帧器与 MediaCodec 硬解都容易超时，
     * 真正可靠的路径是 ffmpeg 软解。2160p / H265 / HEVC / x265 / 10bit
     * 都在此列（解码成本与文件体积无关，不到 1GB 的 4K 也一样）。
     *
     * 超时分级与「软解提前」共用这一判定，避免两处口径不一致。
     */
    /** 是否 4K/2160p 片源（只按文件名分辨率标记判断，不按体积 —— 1080p 电影也会超 8GB） */
    private fun isUhdSource(item: VideoItem): Boolean {
        val name = item.fileName.lowercase()
        return name.contains("2160p") || name.contains("4k") || name.contains("uhd")
    }

    private fun isHeavyThumbnailSource(item: VideoItem): Boolean {
        val name = item.fileName.lowercase()
        return name.contains("2160p") || name.contains("4k") ||
            name.contains("uhd") || name.contains("h265") ||
            name.contains("hevc") || name.contains("x265") ||
            name.contains("10bit")
    }

    /** 排队队列的 key：与 keyOf 同源，避免版本重置后的旧条目错配 */
    private fun permitKey(item: VideoItem): String = keyOf(item)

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
                    noteNetworkStrain()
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
    private suspend fun extract(
        context: Context,
        item: VideoItem,
        server: SmbServer?,
        /** 出参：本轮是否「解出帧但判为空白」而被提前剪枝（见 [Outcome.locatedBlank]） */
        locatedBlank: BooleanArray? = null,
        /**
         * 本轮预算的截止时刻（`System.currentTimeMillis()` 基准）。
         *
         * 0 表示不限制。给深层补救（尤其 MkvClipDecoder 硬解）用来设「只剩多少就只等多少」，
         * 避免 ffmpeg 软解已失败后再空等 16~30 秒被外层看守硬中断（真机：15 秒无输出
         * →「抽帧超时，中断执行线程」）。
         */
        deadlineMs: Long = 0L,
    ): Bitmap? {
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
                            // **MKV 的时长与分辨率在这里顺手取走**（2026-12-16）。
                            //
                            // findCueNear 为了定位 Cues 必然已经读过 MKV 头部
                            //（readMkvHead 会缓存解析结果，见 mkvHeadCache），
                            // 而 Info>Duration 与 Tracks>PixelWidth/Height
                            // 就在那 16KB 里，已在 readMkvHead 里一起解析好了。
                            //
                            // 直接从这里取， / 
                            // 对 MKV 就完全不必再发请求 —— 这是本片库最主要的格式，
                            // 一屏 20 条能省 40 次头部往返。
                            if (ebml) {
                                mkvHeadCache[item.uri]?.let { h ->
                                    if (h.durationMs > 0L && !knownDurations.containsKey(item.id)) {
                                        recordDuration(context, item, h.durationMs)
                                    }
                                    if (h.pixelWidth > 0 && h.pixelHeight > 0 &&
                                        cachedSize(context, item) == null
                                    ) {
                                        rememberSize(context, item, h.pixelWidth, h.pixelHeight)
                                    }
                                }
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
                                    context, item, srv,
                                    atCluster = cue.clusterAbs, variant = variant,
                                    // A 增强版：带上 Cues 的相邻关键帧信息，
                                    // 片段长度改由真实 GOP 字节跨度决定（见 buildProbeFile 内注释）
                                    cue = cue,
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
                                        // 熔断器只记解码器自身的健康度（2026-12-10 真机修正）：
                                        //   · 出帧（哪怕画面被判废）→ 解码器健康，清零连败；
                                        //   · 真跑了但一帧不出 / 抛异常 → 记一次连败；
                                        //   · 被熔断跳过 → 不记账（避免冷却自我延续）。
                                        // 解码预算 30 秒：4K x265 大 GOP 前导可能上百帧，
                                        // 怪奇物语 S04E07 实测光等第一个输出就要 6 秒以上。
                                        // 硬解的完整实现已下移到 tryHardDecode()，与软解一并
                                        // 由 deep 顺序列表按片源类型调度（2026-12-17）。

                                        //
                                        // 之前是反过来的（先直解）。真机日志：4K 10bit HEVC
                                        // 片段 configure/start 都只要几十毫秒，但 3 秒内一张
                                        // 输出帧都没有；而同一片段交给 MediaMetadataRetriever
                                        // 只要 200~300ms 就出图。先直解等于每张缩略图白扔 4 秒，
                                        // 一屏二十张就是一分多钟 —— 用户看到的「缩略图加载很慢」。
                                        //
                                        // 保留直解做兜底：个别文件的时长改写不被取帧器接受时，
                                        // Media3 解复用 + MediaCodec 还能把它解出来。
                                        //
                                        // 出参容器：记「解出了帧但判为空白」。
                                        // 空白 = 位置问题（切片落在雪景/白雾/过曝），
                                        // 与「一帧都解不出」（解码器能力问题）要分开处理。
                                        val clipBlank = booleanArrayOf(false)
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
                                            blankProbed = clipBlank,
                                        )
                                        val localOk = local?.takeIf { !isUnusableFrame(it) }
                                        if (localOk != null) {
                                            // **只在「现图不够好」时才多点择优**（2026-12-14 性能修正）。
                                            //
                                            // 用户反馈：一处改动让「同一目录几十集的图变得各不相同」
                                            // 且感觉变慢了。真机实测证实前半句 —— 4 次多点取帧
                                            // 里只有 1 次真正替换（3 次白跑，每次白解 3 帧 ≈ 0.6~1.8s）。
                                            //
                                            // 原设计对**每一张**成功出的图都无条件再解 3 帧去比，
                                            // 这在两处都不合理：
                                            //   · 已经够好的图（分数高）再择优是纯浪费；
                                            //   · 违背项目既有原则「自动路径速度优先、用户点重置才追求质量」
                                            //     —— `@param thorough` 那段注释写得很明确。
                                            //
                                            // 现在的判据：只有现图分数低于 [GOOD_ENOUGH_SCORE] 才去择优。
                                            // 该阈值按真机数据标定（见常量注释），高于它说明画面已有
                                            // 足够内容（方差/局部对比度都够），再挑也挑不出更好的。
                                            //
                                            // 「各不相同」本身不是 bug：旧版所有集都退回片头取帧，
                                            // 于是 24 集共用同一个片头画面（看起来全一样）；现在 Cues
                                            // 生效、每集取各自的正片画面，**各不相同才是正确行为**。
                                            //
                                            // **手动重置时无条件择优**。
                                            //
                                            // 判据用「负序号」而不是 `variant > 0`（2026-12-14 修正）：
                                            // `variant` 是 `(v + 1) % VARIANT_COUNT` 循环的，
                                            // 用户点到第 6 次会回绕成 **0**，那一刻会被误判成自动路径，
                                            // 于是「第 6 次重置反而不择优」——行为不一致。
                                            // `resetThumbnail` 通过 `nextResetSeq` 写入负序号，
                                            // 它是用户主动意图的可靠标记（与 remoteExtractTimeout 同源）。
                                            val manualReset = (requestSeqs[keyOf(item)] ?: 0L) < 0L
                                            val curScore = frameScore(localOk)
                                            var picked: Bitmap = localOk
                                            if (manualReset || curScore < GOOD_ENOUGH_SCORE) {
                                                runCatching {
                                                    val better = pickBestFrameFromClip(
                                                        context, clip.file, item, maxWidth,
                                                    )
                                                    if (better != null) {
                                                        val newScore = frameScore(better)
                                                        if (newScore > curScore) {
                                                            Log.w(
                                                                "MPPthumb",
                                                                "多点择优替换封面 $curScore → $newScore " +
                                                                    "${item.fileName}",
                                                            )
                                                            runCatching { picked.recycle() }
                                                            picked = better
                                                        } else {
                                                            runCatching { better.recycle() }
                                                        }
                                                    }
                                                }
                                            } else {
                                                Log.d(
                                                    TAG,
                                                    "现图分数 $curScore 已达标，跳过择优 ${item.fileName}",
                                                )
                                            }
                                            noteNetworkHealthy()
                                            Log.w(
                                                "MPPthumb",
                                                "片段取帧成功 ${System.currentTimeMillis() - tDs}ms " +
                                                    "(${cue.timeMs}ms 读≈${clip.bytes / 1024}KB)",
                                            )
                                            return@run picked
                                        }
                                        if (local != null) runCatching { local.recycle() }
                                        Log.w(
                                            "MPPthumb",
                                            "片段取帧无画面 ${System.currentTimeMillis() - tDs}ms",
                                        )

                                        // **空白剪枝：位置问题就别再试补救路径了**（2026-12-14）。
                                        //
                                        // 真机（BBC Planet Earth III EP04/EP08，4K HDR）：
                                         //   `取到的帧判为空白` → 多帧补救无画面 → 解码器定位失败
                                        //   → `失败 7885ms` / `失败 7479ms`
                                         // 每条空白集都白烧 **7.5~8 秒**，而这 8 秒换来的产出是 0。
                                        //
                                        // 为什么会必然失败：空白（雪景/白雾/过曝/白闪）是
                                        // **切片位置的画面本身**如此。多帧补救与 ffmpeg 软解
                                        // 都从**同一个片段文件**里取帧，位置不变、画面就不会变 ——
                                        // 换解码器解决不了「这里就是白场」。
                                        //
                                        // 真正有用的是换档（换时间点，见 [advanceVariant]）：
                                        // 由上层 `recordFailure` + `scheduleQuietRetry` 触发，
                                        // 缓存已清空（`清空缓存的这次失败`），下一轮会 seek 到别处。
                                        //
                                        // **注意：只剪「空白」这一种。**
                                        // `一帧都解不出`（`所有时间点取帧均失败` / `解码器定位失败`）
                                        // 是解码器能力问题（10bit HEVC 硬解不支持），
                                        // 那种情况多帧补救**真的能救**（怪奇物语 S04 实测），绝不能剪。
                                        if (clipBlank[0]) {
                                            Log.w(
                                                "MPPthumb",
                                                "空白剪枝：位置问题，跳过补救与软解 " +
                                                    "${System.currentTimeMillis() - tDs}ms",
                                            )
                                            locatedBlank?.set(0, true)
                                            return@run null
                                        }

                                        // **两条深层补救路径：MediaCodec 硬解 + ffmpeg 软解**。
                                        // 两条都定义在下面，按片源类型决定先后（2026-12-17）：
                                        // 重片源软解在前，普通片源硬解在前。
                                        //
                                        // 多帧硬解：取帧器判废或完全解不出时启用。补救能连续解到
                                        // 片段中段拿正片画面，代价是要先解复用收样本，所以放在
                                        // 取帧器之后（大多数文件走不到这里）。
                                        suspend fun tryHardDecode(): android.graphics.Bitmap? {
                                            if (!clipDecodeAllowed()) {
                                                Log.w("MPPthumb", "片段直解熔断跳过 ${item.title}")
                                                return null
                                            }
                                            // **把硬解等待压进本轮剩余预算**（2026-12-28 真机）。
                                            //
                                            // 原来固定等 16 秒（MkvClipDecoder.runOnLooperThread）
                                            // / 30 秒（这里），而外层只给 10~18 秒预算：
                                            // 一旦走到硬解，必定「15 秒没输出 → 抽帧超时，中断执行线程」，
                                            // 用户的体感就是"卡住不动"。
                                            // 现在剩余预算不足就不再进硬解：省下来的时间留给下一轮重试，
                                            // 也让卡片有机会在本次预算内拿到结果（或尽快失败）。
                                            val remain = if (deadlineMs > 0L) {
                                                deadlineMs - System.currentTimeMillis()
                                            } else 30_000L
                                            if (remain < HARD_DECODE_MIN_MS) {
                                                Log.w(
                                                    "MPPthumb",
                                                    "硬解预算不足（剩 ${remain}ms < ${HARD_DECODE_MIN_MS}ms），跳过 ${item.title}",
                                                )
                                                return null
                                            }
                                            val wait = minOf(remain - 1_500L, 30_000L).coerceAtLeast(2_000L)
                                            val bmp = withTimeoutOrNull(wait) {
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
                                            val ok = bmp?.takeIf { !isUnusableFrame(it) }
                                            if (ok != null) {
                                                Log.w(
                                                    "MPPthumb",
                                                    "多帧补救成功 ${System.currentTimeMillis() - tDs}ms " +
                                                        "(${cue.timeMs}ms 读≈${clip.bytes / 1024}KB)",
                                                )
                                                return ok
                                            }
                                            if (bmp != null) runCatching { bmp.recycle() }
                                            return null
                                        }

                                        // ffmpeg 软解：系统取帧器与硬解都出不了图时的兜底。
                                        // 专门对付 2160p x265 10bit —— 这类片源关键帧单帧可达 8MB+，
                                        // HEVC 硬解收下后要 6 秒以上才吐第一帧（实测 `解码线程超时未返回`），
                                        // ffmpeg 走纯 CPU 帧级解码，不受那个超时约束。
                                        // 原生层隔若干包评一个候选、按画面方差挑最好的（见 FfmpegFrame）。
                                        // clip.file 是刚生成的本地片段，用完随 finally 删除。
                                        suspend fun trySoftDecode(): android.graphics.Bitmap? {
                                            val thorough = variant > 0
                                            // 用 w 级：release 会裁掉 d/i，而这行是定位大体积视频
                                            // 深层补救链路是否真正执行的关键排障证据
                                            Log.w("MPPthumb", "启动 ffmpeg 软解 thorough=$thorough ${item.title}")
                                            val frame = runCatching {
                                                FfmpegFrame.grab(clip.file, maxWidth, thorough)
                                            }.getOrElse { e ->
                                                Log.w("MPPthumb", "ffmpeg 调用异常：${e.message}")
                                                null
                                            }
                                            val ok = frame?.takeIf { !isUnusableFrame(it) }
                                            if (ok != null) {
                                                Log.w(
                                                    "MPPthumb",
                                                    "ffmpeg 软解成功 ${System.currentTimeMillis() - tDs}ms ${item.title}",
                                                )
                                                return ok
                                            }
                                            if (frame != null) runCatching { frame.recycle() }
                                            Log.w(
                                                "MPPthumb",
                                                "ffmpeg 软解无画面 ${System.currentTimeMillis() - tDs}ms",
                                            )
                                            return null
                                        }

                                        // **重片源把软解提前**（2026-12-17 用户 2160p H265 MKV 实测）。
                                        // 旧顺序是硬解(30s) → 软解(8s)：外层首轮 30s 会在硬解阶段
                                        // 就被吃光、把线程硬中断，排在最后的软解**永远没机会执行** ——
                                        // 而软解才是这类片源唯一可靠的路径。改成软解先，硬解兜底：
                                        // 软解命中通常 200~600ms 就返回，既解了「沉底」也更快。
                                        // 普通片源仍保持硬解在前，避免无谓地先付 8 秒软解开销。
                                        //
                                        // **2026-12-28 真机：软解跑过就不要再进硬解**（用户报
                                        // 「十几G的大视频要四十秒才出图」「出图卡住」）。
                                        //
                                        // 海岸村 E05 / 生命树 E33 的日志：ffmpeg 软解跑完 3.3~5 秒
                                        // 判定无画面后，紧接着进 MkvClipDecoder，**15 秒没有任何日志**，
                                        // 然后「抽帧超时，中断执行线程」——被外层 18s 预算砍断。
                                        // 30GB 的《变相怪杰》更惨：软解 6.8s 失败 → 硬解跑了 22.8 秒
                                        // （`多帧补救无画面 22821ms`）→ 定位失败 27.4s → 整张 32 秒白跑。
                                        //
                                        // 软解是"最宽容"的解码路径（能绕过 MediaCodec 的 10bit 限制），
                                        // 它都拿不到画面，说明这段片段（或这个位置）本身没有可用帧；
                                        // 换硬解只会把预算烧完、把卡片一直吊在占位图标上。
                                        // 因此：软解已判定无画面后，硬解只在**还有足够剩余预算**时才试，
                                        // 且把它的等待压进剩余时间，绝不能再出现"空耗 15 秒然后超时"。
                                        val deep: List<suspend () -> android.graphics.Bitmap?> =
                                            if (isHeavyThumbnailSource(item)) {
                                                listOf({ trySoftDecode() })
                                            } else {
                                                listOf({ tryHardDecode() }, { trySoftDecode() })
                                            }
                                        var rescued: android.graphics.Bitmap? = null
                                        for (attempt in deep) {
                                            val bmp = attempt()
                                            if (bmp != null && !isUnusableFrame(bmp)) {
                                                rescued = bmp
                                                break
                                            }
                                        }
                                        if (rescued != null) return@run rescued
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
                                        // 每次补 2.5MB，**最多补一次**（2026-12-14 收紧）。
                                        //
                                        // 原来是 `extra < 3`（三次、共 ~7.5MB + 3 轮取帧），
                                        // 真机实测这一整段在失败时会把 12 秒预算全吃光：
                                        // 日志是「探针 3325KB 读 680ms」之后**整整 11 秒没有输出**，
                                        // 然后「抽帧超时，中断执行线程」。
                                        //
                                        // 而这一切的产出是 0 —— 因为失败的那几集在
                                        // 「首 Cluster 后 2.5MB」里同样没有关键帧。
                                        // 三次补救的边际收益极低，成本却是把整条队列卡住 11 秒：
                                        // 后面排队的两集只能干等，用户看到的就是「一直转圈不出图」。
                                        //
                                        // 原则是「先让位、后换档重试」，而不是在原地把预算烧完
                                        // （重试保持原视觉序号，只换取帧时间点，绝不重排队末）。
                                        // 补一次足够覆盖「首个 Cluster 刚好不含关键帧」这种真能救的情况。
                                        var extra = 0
                                        var probeBlank = booleanArrayOf(false)
                                        while ((frame == null || isUnusableFrame(frame)) && extra < 1) {
                                            extra++
                                            if (!probe.extend(2_500_000L)) break
                                            runCatching { frame?.recycle() }
                                            probeBlank = booleanArrayOf(false)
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
                                                blankProbed = probeBlank,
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
                                        // **探针补读后的空白剪枝**（2026-12-14）。
                                        //
                                        // 这条路径在片段路径之前，是「首 Cluster 可能不含关键帧」
                                        // 的补救。真机（BBC Planet Earth III EP04/EP08）：
                                        //   `取到的帧判为空白` → 补读 2.5MB → 仍空白
                                        //   → 继续走多帧补救 + 软解 + 解码器定位 → 共 7~8 秒
                                        // 既然补读后仍是空白（位置问题），后面的解码器路线必然同样空白，
                                        // 直接交给上层换档即可。
                                        if (probeBlank[0]) {
                                            Log.w(
                                                "MPPthumb",
                                                "探针空白剪枝：跳过解码器路线 " +
                                                    "${System.currentTimeMillis() - tDs}ms ${item.title}",
                                            )
                                            locatedBlank?.set(0, true)
                                            return@run null
                                        }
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
                            // （TS 系的 ffmpeg 兜底分支已移除：ts/m2ts/mts/m2t/tp/trp
                            //  已从 Formats.VIDEO_EXTS 摘掉，界面上不会再出现这类文件。
                            //  原因见 VIDEO_EXTS 注释 —— 蓝光原盘 .m2ts 的 DoVi 多为 P5，
                            //  TsExtractor 不解析 dvcC，普通 HEVC 解出来整片绿屏、
                            //  且不报任何错误，靠软解也兜不住。）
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
                            //
                            // **2026-12-14 删掉 getprop 开关**：与 MPPtrymp4clip 同理，
                            // 这条会改变取帧逻辑的开关不能依赖进程外残留的系统属性
                            // （真机上已经发现 MPPtrymp4clip=0 残留导致整目录不出图）。
                            // 稀疏片段 + 手工 MediaCodec 这条路在 K20 上证明是有害的，
                            // 直接写死关闭；后续若要在新设备验证，改这行常量即可。
                            val tryMp4Head = false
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
                                        noteNetworkHealthy()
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
                                    runCatching { sparse.delete() }
                                }
                            }
                            // **MP4 本地片段 + MMR**（2026-12-10 定案：faststart 默认启用）。
                            //
                            // 静态解析这批 WEB-DL 的决定性事实（服务端上直接读文件确证）：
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
                            // **非 faststart 的 MP4 也要走片段路径**（2026-12-12 真机定案）。
                            //
                            // 原来 `allowTailMoov` 只在诊断开关 `MPPtrymp4clip=1` 时才为 true，
                            // 于是「moov 在文件尾部」的片源（士兵突击 / 大明王朝 / 模范出租车
                            // 这批老剧）全部打出「MP4 片段跳过：非 faststart」后直接放弃，
                            // 卡片永久占位 —— 这正是「出图不全」在 MP4 片源上的真凶。
                            //
                            // 打开后的真机实测（士兵突击 28 集，非 faststart）：
                            //   `MP4 重排片段 ...（moov2077KB+mdat12288KB）` → `MP4 片段取帧成功`，
                            //   **能出图**，画面正常。风险（改写 stco/co64 偏移）此前担心过头，
                            //   实际这批片全部成功。
                            // 所以默认启用。
                            //
                            // **2026-12-14 删掉 getprop 逃生开关**：真机上残留了
                            // `log.tag.MPPtrymp4clip=0`（调试时设过、从未清掉），于是
                            // whole 目录的非 faststart MP4 全部走回「跳过尾部 moov」的
                            // 旧行为，HND-780 这种低码率 MP4 也永久出不来图 —— 用户报
                            // 「自动/手动重置都不出图」。一个留在系统属性里的调试开关
                            // 能在重装 App 后继续改变核心取帧逻辑，本身就是健壮性缺陷：
                            // 逻辑开关不能依赖进程外的、用户看不见的持久状态。
                            // 尾部重排已在真机验证可靠，直接写死启用，不再读 getprop。
                            // 同时每次抽帧少起一个 getprop 进程（~5ms）。
                            val wantMp4Clip = mp4Container && mp4ClipTried.add(item.id)
                            val mp4Clip = if (wantMp4Clip) {
                                // **未出图就把「一生只试一次」标记退回去**（2026-12-17）。
                                // 原来只在构建返回 null 时退，构建成功但取帧被外层超时
                                // 硬中断时标记已被消耗，剩余重试就永久走不到这条最快路径
                                // —— 正是「这条 MP4 每次都沉底」的成因。回退计入上限，
                                // 防止真的解不出的片源反复重读 21MB（见 rollbackMp4Clip）。
                                buildMp4Clip(context, item, srv, fastStartOnly = false).also {
                                    if (it == null) rollbackMp4Clip(item.id)
                                }
                            } else null
                            var clipHit = false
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
                                    // **手动换图必须换帧**（2026-12-14）：原来固定传 0，
                                    // 于是 variant=1..5 全落到同一组时间点（0/2/5 秒），
                                    // 用户点「重置缩略图」拿到的是同一张画面 —— 正是
                                    // 「已换图但没变化」。片段只覆盖了开头几秒~十几秒，
                                    // 每档往后挪 2 秒（比完整数据源的 30 秒小得多），
                                    // 5 档最多 +10 秒，仍在片段覆盖范围内；越界的点
                                    // MMR 会返回 null，前面的点仍能命中，不会取不到图。
                                    // 6 档落在片段内的不同位置：1.2 秒×档位，最多 +6 秒。
                                    // 旧实现 1.5 秒步进且夹到 6 秒，第 5、6 档都是 6 秒 —— 两档
                                    // 取同一位置，重置到这两档时画面不会变。改成 1.2 秒步进后
                                    // 0/1.2/2.4/3.6/4.8/6.0 六档互异，仍在片段覆盖范围内。
                                    val cueBase = if (avc3ClipItems.contains(item.id)) {
                                        MP4_AVC3_CUE_BASE_US
                                    } else 0L
                                    val clipCueUs = cueBase +
                                        (1_200_000L * (variant.coerceAtLeast(0) % VARIANT_COUNT))
                                            .coerceAtMost(6_000_000L)
                                    val local = retrieveFromLocalFile(
                                        context, mp4Clip, item, maxWidth,
                                        nearStart = false,
                                        cueTimeUs = clipCueUs,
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
                                        clipHit = true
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
                                    // 片段用完即删，不占用户空间。
                                    // 2026-12-14 去掉 getprop 保留开关：排查时可临时把下面
                                    // 这行改成 `if (false)` 留文件，不必依赖进程外属性。
                                    runCatching { mp4Clip.delete() }
                                    // 构建成功但没出图（含被外层超时硬中断、异常跳出 try）
                                    // 时回退一次性标记，让后续重试仍能走这条最快路径。
                                    // 成功路径已 return@run，不会走到这里，故不会误回退。
                                    if (!clipHit) rollbackMp4Clip(item.id)
                                }
                            }
                            // 兜底：直接给数据源（片段都取不出时才有意义）
                            //
                            // **2026-12-28：大文件上这条路径注定白烧十几秒，直接跳过**。
                            // 真机实证（1917 23.6GB 4K DoVi）：Cues 片段失败 → ffmpeg 软解
                            // 明确判「3 个候选全是灰帧」→ 再串一条 retrieveViaSource（完整
                            // 数据源 + MMR）跑 4~9 秒、同样无画面（`解码器定位失败 9709ms`）。
                            // 30GB 的《变相怪杰》更糟：这条路径跑了 22.8 秒。
                            // 原因：MMR 挂在 SmbMediaDataSource 上，4K 片源 10 秒预算只够
                            // 读到 1~2MB（前面注释已记），注定超时；而前面已用 ffmpeg 把
                            // 同一个位置解了一遍、结论相同（全灰/无可用帧）。
                            // 省掉它：大文件单轮失败耗时从 15 秒降到 4~5 秒，换档重试更快。
                            // 小文件 / 4K 以下仍保留这条兜底（成本低、偶尔能捡救）。
                            val skipViaSource = item.sizeBytes >= HEAVY_ITEM_BYTES
                            val shallowUs = (30_000L + 30_000L * variant.coerceAtLeast(0)) * 1_000L
                            val viaSource = if (skipViaSource) {
                                Log.w("MPPthumb", "大文件跳过完整数据源兜底 ${item.title}")
                                null
                            } else {
                                retrieveViaSource(
                                    context, item, srv, maxWidth,
                                    variant = variant, cueTimeUs = shallowUs,
                                )
                            }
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
                            // 所有路径都没出图：短暂冷却，避免同一档位被反复重读（真机曾
                            // 观察到每 2.5 秒重试一次、把同一段 3~17MB 读成雪崩）。
                            //
                            // **2026-12-28：冷却 20 秒 → 3 秒**（用户报「十几G 大视频要
                            // 四五十秒才出图」）。真机 1917（23.6GB 4K DoVi）：首轮 8% 处
                            // 是暗战场面、3 个候选全判灰 → 失败 → 等满 20 秒冷却 → 才换档到
                            // 15% 成功（总 45 秒）。冷却的本意只是"别在同一档连撞"，换档
                            // 本身已换了位置，没必要再等 20 秒；3 秒足够把同档重试挡回去，
                            // 又不至于把人拖在半分钟。
                            thumbCooldownUntil[item.id] =
                                System.currentTimeMillis() + 3_000L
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
                    // 被超时看守中断的读：InterruptedException 说明是「这一轮被取消」，
                    // 不是文件坏了。打成 W 级「抽帧异常」会让人误当成故障（日志里还会
                    // 紧跟着一条 s75 Timed out，看着像超时打架，其实是同一次中断）。
                    if (t is InterruptedException) {
                        Log.d(TAG, "抽帧被中断（超时收尾）${item.uri.substringAfterLast('/')}")
                        Thread.currentThread().interrupt()
                        throw t
                    }
                    if (t is kotlinx.coroutines.CancellationException) throw t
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

    /**
     * 记录一条视频的时长：写内存表、落盘 .dur、必要时广播。
     *
     * 抽出来是因为**有两个来源**都要写它（2026-12-16）：
     *   · 抽帧成功后从容器元数据读到的（原路径）；
     *   · 出图读 moov 时顺带解析出的（见 buildMp4Clip 里的说明）——
     *     有了它就不必为时长再单独发一次头部读。
     * 两处写同一份数据，逻辑必须一致，否则会出现「同一部片两个时长」。
     */
    private fun recordDuration(context: Context, item: VideoItem, durationMs: Long) {
        if (durationMs <= 0L) return
        if (!plausibleDuration(item, durationMs)) return
        val hadDuration = knownDurations.put(item.id, durationMs) != null
        if (!hadDuration) _durationVersion.value += 1
        // 时长同时落盘：杀进程/重装后列表不必等抽帧完成就能显示时长、按时长排序
        runCatching {
            val dur = File(cacheDir(context), "${keyOf(item)}.dur")
            dur.parentFile?.mkdirs()
            dur.writeText(durationMs.toString())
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
                        // TS 系（ts/m2ts/mts/m2t/tp/trp）已从 VIDEO_EXTS 摘掉，
                        // 不会有这类条目进到这里，所以没有专门的时长探测分支。
                        metaSemaphore.withPermit {
                            // 渐进读取：先 16KB，不够再补到 256KB。
                            //
                            // 实测「扎克·施奈德版正义联盟」（40.37GB）的 Info>Duration
                            // 就在第 4241 字节，读 **8KB、3ms** 就拿到整段时长（242:15）。
                            // 原先一律读 256KB —— 单个文件多传 240KB，一屏二十个就是 5MB，
                            // 纯浪费。但 16KB 不能覆盖所有片源（附件/大 Tracks 会把
                            // Duration 往后挤），所以保留 256KB 作为第二档，
                            // 第一次没解析出结果才补读。
                            //
                            // 2026-12-17 三链合一：MP4 的头部读取改走 [sharedMp4Head]，
                            // 与抽帧链、分辨率链共用同一段字节。这里不再自己读 16KB/256KB
                            // —— 那两档的内容完全被共享头（0~256KB）覆盖 —— 冷缓存进目录
                            // 时对同一集只发一次 SMB 读，而不是三条链各读一遍。
                            // MKV 保持原渐进路径（它有 mkvHeadCache 的另一套合并）。
                            var ms = if (mp4) {
                                sharedMp4Head(server, item.uri, item.sizeBytes)
                                    ?.let { readMp4DurationMs(it) } ?: 0L
                            } else {
                                val headSmall = withContext(Dispatchers.IO) {
                                    SmbClient.readRange(server, item.uri, 0L, 16 * 1024)
                                }
                                when {
                                    headSmall == null -> 0L
                                    ebml -> readMkvDurationMs(headSmall)
                                    else -> 0L
                                }
                            }
                            // MKV 第二档：16KB 没解析出来，补读完整 256KB。
                            // MP4 已由 sharedMp4Head 一次读到 256KB，无需再补。
                            if (ms <= 0L && ebml) {
                                val head = withContext(Dispatchers.IO) {
                                    SmbClient.readRange(server, item.uri, 0L, 256 * 1024)
                                }
                                if (head != null) ms = readMkvDurationMs(head)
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

            // SMB 打开数据源在控制请求收紧到秒级后应几秒内失败；这里给 20s 预算，
            // 不再让「时长未知」在后台挂满一分钟。
            withTimeoutOrNull(20_000L) {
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
                        MediaSource.LOCAL -> {
                            // 隐藏文件不在 MediaStore 中，file:// URI 在部分机型上
                            // setDataSource(context, uri) 会失败，优先按真实路径打开
                            val path = item.localPath?.takeIf { File(it).canRead() }
                            if (path != null) retriever.setDataSource(path)
                            else retriever.setDataSource(context, Uri.parse(item.uri))
                        }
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
        /** 出参：解出了帧但判为空白（位置问题，上层据此提前剪枝），见 [bitmapFromRetriever] */
        blankProbed: BooleanArray? = null,
        /** 仅用于日志的条目标识，并发 3 路时分辨是哪一集 */
        label: String = "",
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
        if (trustDuration) recordDuration(context, item, durationMs)

        return bitmapFromRetriever(
            retriever, maxWidth, nearStart, fewProbes, extraDepth, variant, cueTimeUs,
            blankProbed = blankProbed,
            label = item.fileName,
        )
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
        /**
         * 当前取帧档位（0 = 自动，>0 = 用户重置过/自动换过档）。
         *
         * 只用于决定**片段读多长**：自动档 8 秒（够取一帧、数据量最小），
         * 换过档才给 24 秒（那种情况通常是「8 秒里没画面」，需要更长的跨度兜住）。
         * 详见 wantSeconds 处的注释。
         */
        variant: Int = 0,
        /**
         * Cues 命中的结果（2026-12-14 新增，A 增强版）。
         *
         * 非空且带 `nextClusterAbs` 时，片段长度改由「真实 GOP 字节跨度」决定，
         * 不再按「码率 × 秒数」保守估算 —— 这是 4K 读量从 37MB 降下来的关键。
         * 传 null 时行为与旧版完全一致。
         */
        cue: CueHit? = null,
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

            // 附件（字体/封面）在 Cluster 之前时跳过，头部只读到附件起点。
            //
            // **必须无条件剥掉，不再按 512KB 分界**（2026-12-12 修复 4K x265 出不了图）。
            //
            // 原来「附件不大（<512KB）就整段连着读，省一次往返」—— 这条省事的代价是：
            // 怪奇物语 S04（2160p x265 10bit，带 PGS/SSA 字幕字体）的片段里混进了附件，
            // extractor 读到那个尺寸异常的 binary 元素后**单次 sampleData 回调 4MB**，
            // 触发 MkvClipDecoder 的防爆闸 `aborted=true`，随后**一切数据只消费不保存**：
            //   `解析中止：超长 sampleData 回调 4194305 字节 type=2 buffer=37542`
            //   `解码忙，跳过本轮` / `解码线程超时未返回`
            // 于是视频样本 collected 恒为 0、解码器一帧都拿不到 —— 正是那 2 集永久占位的根因。
            //
            // 抽帧只需要视频轨道，字体与封面图一律不带。多读一次（附件几百 KB）
            // 远比「整集出不了图」划算。
            val skip = elements.firstOrNull { it.id == EBML_ATTACHMENTS && it.start < clusterStart }
            val cut = if (skip != null) skip.start else clusterStart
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
            // **有 Cues 定位时不再读 24 秒**（2026-12-12 用户要求「读得少、出得快」）。
            //
            // 上面决定 24 秒的理由是「4K x265 的 GOP 长达 11.5 秒，片段只装半个 GOP
            // 时可能整段是黑场」。但那条论证针对的是**没有索引、从片头第一个 Cluster
            // 开始**的兜底路径。而走 Cues 时 `bodyStart = cue.clusterAbs`，
            // 起点本身就是「片长 20 秒处的一个关键帧（IDR）」——画面是正片，
            // 不需要再靠长度去赌黑场。
            //
            // 真机实测（好久没做 S01，2.1~2.7GB 1080p）：每张读 14~17MB、耗时 5.7~9.1 秒，
            // 而目的只是取**一帧**。8 秒（≈5~6MB）足够覆盖 IDR 及其后的参考帧链，
            // 单张读量降一半以上，出图明显更快。
            // 无 Cues 的片头探针仍保留 24 秒 —— 那条路径确实要跨过片头 logo。
            // **两档都收成 8 秒**（2026-12-13 用户报「感觉出图变慢了」）。
            //
            // 原来无 Cues 那档是 24 秒，理由是「跨过片头 logo / 黑场」。
            // 但那是个别片源的问题，代价却压在所有片源上：
            // 4K HDR 这类 4.5MB/s 的片子，24 秒 = 108MB，被 [maxBodyBytes] 夹到
            // 26.5MB（本机实测），于是**每张缩略图都要读 26MB、耗 6 秒** ——
            // 只为取一帧。用户能感觉到的「变慢」就是它。
            //
            // 8 秒足够覆盖「IDR + 其后的参考帧链」：MP4/MKV 的 GOP 多在 1~2 秒，
            // 8 秒是 4~8 个 GOP，取帧算法本来就会在其中挑最优的一帧。
            // 片头真的是长 logo 的那几条，靠 [cuesTargetMs] 的换档（+30s）绕过去，
            // 而不是让全库每条都多读 3 倍数据。
            //
            // 有 Cues 时本来就只读 8 秒，所以这一档不变；改动只影响无 Cues 的兜底路径。
            // 自动档 8 秒；**用户手动重置过（variant > 0）才给 24 秒**。
            // 这样「长 logo 片源」仍有一条能兜住的路径，而全库的常规出图
            // 只读 1/3 的数据量 —— 快的那部分收益归所有人，慢的那部分只付一次。
            // **自动档 8 秒；换过档才 24 秒**。
            //
            // 2026-13 试过 2 秒（想再快 4 倍），实测**直接打脸**：
            // 1917（2160p x265 DV）在 6.6MB / 1.5 秒内就把片段读回来了，
            // 但「解码器定位失败 19912ms」—— 片段太短，里面没有完整的
            // IDR + 参考帧链，MediaCodec 找不到可解起点，白读一次还多花 20 秒。
            //
            // 8 秒是本机实测的**下限**：4K x265 的 GOP 能到 4~6 秒，
            // 片段必须装得下「一个完整 GOP + 下一个 GOP 的起点」才能稳定出图。
            // 2 秒的读量优势（26.5MB → 6.6MB）被这一次失败彻底抵消 ——
            // 而且失败路径还要再走 20 秒的重试。
            //
            // 换档给 24 秒：那种情况是「8 秒里真的没画面」（长 logo、暗场），
            // 只能靠更长跨度兜住，且此时用户已经在等（手动重置），可以慢。
            val bytesPerSecond = run {
                val durMs = knownDurations[item.id] ?: 0L
                if (durMs > 0L) (total.toDouble() / (durMs / 1000.0)) else 0.0
            }
            // **低码率分档：4 秒**（2026-12-14，借鉴 MX Player）。
            //
            // MX Player 之所以「几乎没有超时、出图又快」，核心是每张封面只碰
            // 几十 KB ~ 一两 MB（ffmpeg 自定义 AVIO 随机读，seek 到 IDR 再解一帧）。
            // 我们的成本全在「读片段」：单张 8 秒档在 1080p 上是 4~8MB、
            // 4K 上被 maxBodyBytes 顶到 26~42MB —— 一屏二十张就是几百 MB。
            //
            // 但**不能压到 2 秒**（真机实测打回）：这一批 1080p x264 剧集按
            // 2 秒读出来只有约 1.1 秒有效数据，`nearStart` 的比例取帧点
            // （25%/40%/55%/70%/85%/95%）全挤在头 1 秒里 —— 而头 1 秒常常是
            // 黑场/片头，于是「片段取帧无画面 1343ms」，一张都出不来。
            // 真实日志：E03/E06/E02 三张全部「片段取帧无画面 1.1~1.3 秒」。
            //
            // 4 秒是实测有效的下限（读量约 3~3.5MB，仍是 8 秒档的一半）：
            // 能装下 2 个以上完整 GOP，比例点才会落到正片。
            // 收益仍然实在：单张从 4~8MB / 2~4 秒降到 3~3.5MB / 0.6~1.5 秒。
            //
            // 分档依据（按码率，不是一刀切 —— 这是前面几轮教训的正确用法）：
            //   · **≤ 1.2MB/s**（1080p x264 剧集、老片、动画）：GOP 1~2 秒 → 4 秒档
            //   · **1.2 ~ 4MB/s**（高码率 1080p / 普通 4K）：保持 8 秒
            //   · **> 4MB/s**（4K HDR / 长 GOP）：8 秒，maxBodyBytes 兜到 26~42MB
            //     用户的定调是「大码率可以慢，但不能不出图」，这一档不动。
            //   · 换过档（variant > 0）：24 秒 —— 用户手动重置或自动换档时给足。
            val lowRate = bytesPerSecond > 0.0 && bytesPerSecond <= 1.2 * 1024 * 1024
            val wantSeconds = when {
                variant > 0 -> 24.0
                lowRate -> 4.0
                else -> 8.0
            }
            // 是否 4K/2160p 片源。切片下限的分档只认分辨率提示：
            // 旧逻辑按「文件体积 ≥8GB」统一兜底 17MB，把 1080p x265 电影也按 4K
            // 对待（实测 9.5GB/118 分钟的 1080p x265 被强制读 17MB = 13 秒视频），
            // 单张光网络就耗 5 秒。1080p 一个 IDR 只有几百 KB，读满 17MB 是纯浪费。
            val uhdSource = isUhdSource(item)
            // 2026-12-28 按 MX 链路对齐：缩略图只需要「一个 IDR + 其后几帧」，
            // 不再把整段 GOP 的几百帧全部读回来。
            //   · 1080p 及以下：按 2.5 秒码率估算、单 GOP 上限 12MB、下限 3MB；
            //   · 2160p：保留原来的 5 秒 / 38MB 上限 / 17MB 下限（4K IDR 单帧可达 8MB，
            //     且 DoVi 等片源需要完整参考帧链，是长期真机验证过的安全线）。
            if (lowRate && variant == 0) {
                Log.d(TAG, "低码率分档 ${"%.2f".format(bytesPerSecond / 1024 / 1024)}MB/s → 4 秒 ${item.fileName}")
            }
            // **按码率算，不要自己压低**（2026-13 实测三次，三次都失败）。
            //
            // 记录一下这三轮踩的坑，免得以后又想着「读少点会更快」：
            //   · 想压到 8 秒：读量仍被 maxBodyBytes 顶满（26.5MB），毫无收益；
            //   · 压到 2 秒（6.6MB / 1.5 秒）：1917 直接「解码器定位失败 19912ms」；
            //   · 压到 12MB（实测 12.3MB / 2.5 秒）：1917「片段取帧无画面」。
            //
            // **注意这三条都是 4K x265 的结论**（`slowRate` 那一档），
            // 不适用于上面的低码率分档 —— 低码率的 GOP 短，2 秒本来就够。
            // 也就是说 **这台设备上 4K x265 稳定出图的下限就是约 26MB**：
            // 4K HDR 的 GOP 能到 4~6 秒，片段必须装下「一个完整 GOP + 下一个的起点」。
            // 12MB 只覆盖约 2.5 秒，常常落在 GOP 中段，解码器找不到可解的起点。
            //
            // 所以这里回到「按码率 × 秒数」，让 maxBodyBytes 自己去兜底；
            // 高码率片源出图不全的真因不是读量，是熔断门槛太低（见 STRAIN_STREAK_LIMIT），
            // 那个已经治了。
            // **A 增强版：有 Cues 相邻关键帧时，按真实字节跨度切片**（2026-12-14）。
            //
            // 这是本轮「A 增强版」的核心。原来的 wantBytes 是「码率 × 秒数」的保守估算：
            //   · 8 秒档 × 4.5MB/s ≈ 36MB（4K HDR）
            //   · 实际只需要「一个完整 GOP + 下一个 IDR 起点」
            //
            // 而 GOP 长度是可以**精确知道**的：Cues 里相邻两个 CuePoint 的时间差就是
            // 一个 GOP 的时长，字节差就是它的真实大小。拿到这个数就不必再赌：
            //   · 片段 = 从目标 IDR 起，到「下一个 IDR 起点 + 一点余量」为止
            //   · 若下一个 IDR 太近（GOP < 1 秒），至少留 1 个完整 GOP 的长度
            //   · 若太远（GOP > 12 秒，极端长 GOP），夹到 12 秒对应的字节量，避免读爆
            //
            // 真机预期（土拨鼠之日 4K，GOP ≈ 4~6 秒）：
            //   原来 37MB（8 秒档）→ 增强版约 25~30MB（按真实 GOP 略加余量）
            //
            // 注意：只有在 `cue.nextClusterAbs > 0` 时才走这条路；拿不到相邻点
            // （稀疏 Cues / 单条 Cues）时自动退回原来的按码率估算 —— 不改变旧行为。
            // **换过档就不省读量**（2026-12-14 真机回归发现）。
            //
            // 真机现象：1917（4K DoVi）在 release 包上
            //   cue=285578ms → clip=17105KB → 片段取帧无画面 → 多帧补救无画面 → 失败
            // 而在 debug 包同一部片子 cue=1071069ms 时成功。
            //
            // 两者的差异不在读量，而在**命中位置本身**：1917 开头是一段
            // 长镜头战场废墟（暗、低对比），A 增强版把片段从 37MB 压到 17MB 后，
            // 那个位置能覆盖到的候选帧变少，`isSubtitleOnBlack`/低分帧全被判废。
            //
            // 换档（variant > 0）的语义本来就是「上一轮没出图，这次要多读一点」。
            // 如果这时还按真实 GOP 省读量，等于把补救机会也省掉了 ——
            // 用户会看到「重试也没用」。所以换档后一律退回按秒数估算（24 秒档）。
            //
            // **但手动重置例外**（2026-12-14 用户定调「手动出图速度优先」）：
            // 手动重置的 variant>0 只表示「用户点了一次重置」，**不代表上一轮失败** ——
            // 当前图可能是好图，用户只是想换一张。让它也走 A 增强的精确切片
            // （按真实 GOP，典型 17~38MB），而不是无条件读 24 秒（23~43MB）。
            // 区分靠负序号（resetThumbnail 通过 nextResetSeq 写入），与 manualReset 同源。
            // 自动换档（advanceVariant，序号为正）仍保持大读量兜底，行为不变。
            val isManualReset = (requestSeqs[keyOf(item)] ?: 0L) < 0L
            val allowGopOptimization = variant == 0 || isManualReset
            val gopBytes: Long = if (!allowGopOptimization) -1L else run {
                val nextAbs = cue?.nextClusterAbs ?: -1L
                val curAbs = cue?.clusterAbs ?: -1L
                val nextMs = cue?.nextTimeMs ?: -1L
                val curMs = cue?.timeMs ?: -1L
                if (nextAbs <= curAbs || nextAbs <= 0L || nextMs <= curMs) return@run -1L
                // 一个 GOP 的真实字节量（同一 track 内相邻关键帧的偏移差）
                val oneGop = nextAbs - curAbs
                // GOP 时长（毫秒）
                val gopMs = (nextMs - curMs).coerceIn(1L, 60_000L)
                // **两个约束取较大值**（2026-12-14 真机修正）：
                //
                // 踩过的坑：土拨鼠之日（4K x265 DV）的 GOP 只有 167~333ms，
                // 但**单个关键帧就有 1.69MB**。若只按「一个 GOP 的字节量」切，
                // 算出 4099KB —— 实际解不出画面（日志「clip=4099KB」后无「取帧成功」），
                // 因为 x265 的 IDR + 参考帧链跨了多个短 GOP，光有 1 个 GOP 不够。
                //
                // 所以取两者的较大值：
                //   · gopFactor：按真实 GOP 的 1.35 倍（覆盖 IDR 与其后紧跟的参考帧）
                //   · secFactor：至少覆盖 minGopSec 秒 × 码率（短 GOP 片源靠这条兜住）
                //
                // 短 GOP（167ms）→ secFactor 主导 ≈ 23MB
                // 长 GOP（5 秒）  → gopFactor 主导 ≈ 30MB
                //
                // **gopFactor 必须夹上限**（2026-12-14 纪录片真机实测，重要修复）：
                //
                // 原来这里是无上限的 `oneGop * 1.35`，遇到**长 GOP 的 4K 纪录片**时：
                //   EP01 单 GOP 42.8MB → 切出 58.3MB（57MB！）
                //   EP05 单 GOP 35.5MB → 切出 48.4MB（48MB）
                // 比原来固定 8 秒档（约 37MB）**还要多读 30%~57%**，
                // 而且真机实测这些集耗时 9~10 秒、读量 43~48MB —— 
                // 完全违背「A 增强版是为了省读量」的初衷，也违背用户
                // 「大视频可以慢，但不能读出天文数字」的容忍范围。
                //
                // 上限取 **38MB**：这是长期实测的稳定安全线（原 8 秒档 4K 约 37MB
                // 在土拨鼠/1917/纪录片上都出过图）。长 GOP 片源即便一个 GOP 就 40MB，
                // 也只读到 38MB —— 够覆盖住 IDR 与其后的参考帧（真机验证 EP01 用 
                // 43MB 能出图，38MB 同量级）。
                val gopFactorRaw = oneGop * 1.35
                val gopFactor = gopFactorRaw.coerceAtMost(
                    if (uhdSource) 38.0 * 1024.0 * 1024.0 else 12.0 * 1024.0 * 1024.0,
                )
                // 1080p 及以下不再按 4K 的标准保底 5 秒：ffmpeg 路径首帧达标即停，
                // 只需要 IDR 所在的头几帧；M4V/普通 h264 的 GOP 本身也在 1~2 秒。
                val secFactor = bytesPerSecond * if (uhdSource) 5.0 else 2.5
                var bytes = (maxOf(gopFactor, secFactor) + 512.0 * 1024.0).toLong()
                // **保底一律 5 秒**（2026-12-14 回退了一次激进改动，教训记在这里）。
                //
                // 曾按「长 GOP 片源只需覆盖 1 个 GOP」把长 GOP 的保底降到 1.5 秒，
                // 依据是离线实验：A Perfect Planet 三段各切 1 秒后截断到 2MB/4MB/8MB
                // **全部能解出正常画面**，完整片段解帧仅 0.62s。
                //
                // 但那个结论**搬到设备上就不成立**：
                //   1917（GOP 2335ms，被判为长 GOP）走 1.5 秒档 → 片段 8.6MB
                //   → MMR「所有时间点取帧均失败」→ ffmpeg「软解失败 code=-4」
                //   →「解码器定位失败」→ 整张卡永久占位（上轮同样的 17MB 是能出图的）。
                //
                // rampup 原因：「离线 ffmpeg 顺序解 2MB」与「设备 MMR 通过
                // MediaDataSource 跳读解析」是两条完全不同的链路 ——
                // MMR 要先读容器头、再定位 track、再 seek 到关键帧，
                // 片段太短时它连 metadata 都拼不齐。离线数据只能证「解码不需要那么多」，
                // 不能证「设备能从这么短的片段里取到帧」。
                //
                // 所以保底统一回 5 秒（≈ 4K 23MB / 1080p 4~8MB），
                // 真正的省读量收益靠 **gopFactor**（长 GOP 天然只切一个 GOP）。
                // **高体积文件下限 17MB**（实测标定，别按码率判 —— 会漏）。
                //
                // 1917（23.6GB / 4K DoVi / GOP 2335ms）真机数据：
                //   · 8620KB(8.6MB)  → 「所有时间点取帧均失败」（MMR 拼不齐 metadata）
                //   · 17105KB(17MB)  → 出图成功（4.7s）
                //
                // 判定必须用**文件体积**而不是码率：1917 是 23.6GB/2 小时 ≈ 3.3MB/s，
                // 低于 4MB/s 阈值会被误判成「非高码率」而跳过这条 —— 这个坑踩过一次。
                // 8GB 与 HEAVY_ITEM_BYTES 同界。
                // **2026-12-28：17MB 下限只留给 4K**。1080p x265 电影（9.5GB）按体积
                // 也会命中 ≥8GB，被强行读 17MB，实测单张网络 5 秒；它一个 IDR 只有
                // 几百 KB，按真实 GOP/2.5 秒读约 4MB 就够同一套 ffmpeg 解出首帧。
                // 4K 一律 17MB 下限：解码成本只跟分辨率有关、跟文件体积无关。
                // 实测怪奇物语 S04E08（5.2GB、3840x1920 x265）按 6MB 下限切出
                // 6145KB 片段，只覆盖到一个白闪淡入镜头的开头，16 个候选帧
                // mean≈127 var=0.9~25 全被 Kotlin 判废，白跑 8 秒后抽帧超时。
                // 同目录 S04E09（8.4GB，17MB 片段）3 个候选就出图。
                val floorBytes = when {
                    uhdSource -> 17L * 1024 * 1024
                    else -> 3L * 1024 * 1024
                }
                if (bytes < floorBytes) {
                    Log.d(TAG, "A增强-下限补足 ${bytes / 1024}KB → ${floorBytes / 1024}KB ${item.fileName}")
                    bytes = floorBytes
                }
                Log.d(
                    TAG,
                    "A增强-真实GOP ${gopMs}ms，" +
                        "单GOP ${oneGop / 1024}KB，取 ${bytes / 1024}KB " +
                        "(gop=${(gopFactor / 1024).toLong()}KB sec=${(secFactor / 1024).toLong()}KB) " +
                        item.fileName,
                )
                bytes
            }
            val wantBytes = if (gopBytes > 0L) {
                gopBytes
            } else if (bytesPerSecond > 0.0) {
                (bytesPerSecond * wantSeconds).toLong()
            } else {
                // 时长未知（还没播过、也没补过信息）：退回固定值
                8L * 1024 * 1024
            }
            // 夹在 [4MB, 上限]：下限保证 1080p 也能越过片头，
            // 上限防止 8K 高码率文件一次读掉几百 MB 拖垮首屏。
            //
            // **40 → 动态上限**（2026-12-10，全链路复查）：
            // wantSeconds 提到 24 秒后，4K 片源按 2.9MB/s 算需要约 70MB；
            // 但把上限写死 80MB 是危险的 —— 当时 REMOTE_THUMB_CONCURRENCY=2，
            // 两路并发各自持有一个 80MB 的 ByteArray，再加解码样本（48MB）
            // 与帧缓冲，瞬时能到 260MB 以上，在 256MB 堆的机器上必然 GC 风暴。
            // 所以上限改成「按堆的 1/8」：256MB 堆 → 32MB，512MB → 64MB。
            // 4K 片源在 256MB 设备上片段退回约 11 秒，靠 [KEY_TAIL_SAMPLES]
            // 与换档补救；大堆设备才拿到完整的 24 秒。宁可慢一点，不能把堆打爆。
            // **堆的 1/6，上限 128MB**（2026-13，为土拨鼠之日这类 4K 老片）。
            //
            // 真机实测（土拨鼠之日，28GB / 4K）：
            //   clip=32771KB（1/8 堆的上限）、elapsed=6613ms
            //   「所有时间点取帧均失败」→「片段取帧无画面 7914ms」
            //   →「多帧补救无画面 25374ms」
            // 日志里还有一行决定性证据：
            //   「大帧回调 8388609 字节（4K 关键帧，继续累积）」
            // —— **这个片源单个关键帧就有 8MB**。32MB 片段里只装得下 4 个大帧，
            // 凑不出「IDR + 一串参考帧」，解码器自然一帧都解不出来。
            //
            // 1/8 堆是当年为「4K 片源 2.9MB/s」估的，对「8MB/帧」这种极端码率完全不够。
            // 1/6 堆在 256MB 设备上是 42MB、512MB 上是 85MB（上限压到 128MB），
            // 足够装下 8~16 个大帧。并发是 2 路，最坏内存 2×128MB + 解码样本，
            // 在 512MB 堆上仍有余量；256MB 设备拿到 42MB，比原来多 10MB，风险可控。
            val maxBodyBytes = (Runtime.getRuntime().maxMemory() / 6)
                .coerceIn(24L * 1024 * 1024, 128L * 1024 * 1024)
            // 下限按档给：低码率档算出来是 3~3.5MB，若仍按 4MB 夹就白算了。
            val minBodyBytes = if (lowRate && variant == 0) 2L * 1024 * 1024 else 4L * 1024 * 1024
            var bodyLen = wantBytes.coerceIn(minBodyBytes, maxBodyBytes)
                .coerceAtMost(total - bodyStart)
            // **4K 重片源首轮只读首个关键帧簇**（2026-12-28 真机：雪国列车 35.8MB 片段读 8.4s）。
            // Cues 现在只命中视频轨真正关键帧，簇就从 IDR 开始；一个 4K x265 簇
            // 实测 1.5~1.6MB（雪国列车 1518811B / 1917 1628713B），离线用 ffmpeg 6.1.1
            // 只切这一簇就能解出正常画面 —— 不必再把后面整个 10 秒 GOP 的 256~400 帧
            // 一起读回来。读量与耗时降到 1/20，且片段里没有后续帧，ffmpeg 不会在
            // 残帧/无效候选上白扫。
            if (uhdSource && variant == 0 && bodyStart != clusterStart && bodyStart > 0L) {
                val ch = SmbClient.readRange(server, item.uri, bodyStart, 16)
                if (ch != null && ch.size >= 8) {
                    val ceId = readVint(ch, 0, true)
                    val ceSz = ceId?.let { readVint(ch, it.second, false) }
                    if (ceId != null && ceId.first == EBML_CLUSTER &&
                        ceSz != null && ceSz.first > 0L
                    ) {
                        val oneCluster = (ceId.second + ceSz.second + ceSz.first)
                        if (oneCluster in 512L * 1024L..bodyLen) {
                            Log.d(TAG, "4K重片源只读首簇 ${oneCluster / 1024}KB（原 ${bodyLen / 1024}KB）${item.fileName}")
                            bodyLen = oneCluster
                        }
                    }
                }
            }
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
                    (if (skip != null) "+跳过附件" else "") +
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

    /**
     * 从 Tracks 里收集所有**视频轨**的 TrackNumber（TrackType == 1）。
     *
     * 只为了 [findCueNear] 筛 Cues：多音轨/PGS 字幕的 MKV 里，Cues 同时给每条
     * 字幕、音轨各记一批 CuePoint，且字幕点通常更密（每 0.5~1 秒一个）。
     * 只按「时间离目标最近」挑点就会落到字幕轨的簇上（实测《雪国列车》606773ms
     * 就是 PGS 字节点，指向 GOP 中间的簇），切出的片段里没有 IDR，ffmpeg 解出的
     * 前几帧全是中灰残缺帧，多轮取帧必失败。筛出视频轨点才是真正的关键帧。
     */
    private fun scanMkvVideoTrackNumbers(buf: ByteArray, start: Int, end: Int): Set<Long> {
        val out = HashSet<Long>()
        var q = start
        var guard = 0
        while (q < end && guard++ < 64) {
            val cid = readVint(buf, q, true) ?: break
            val csz = readVint(buf, q + cid.second, false) ?: break
            val vs = q + cid.second + csz.second
            val vl = csz.first.toInt()
            if (vl < 0 || vs + vl > buf.size) break
            if (cid.first == EBML_TRACK_ENTRY) {
                var num = -1L
                var type = -1L
                var r = vs
                var g2 = 0
                while (r < vs + vl && g2++ < 64) {
                    val eid = readVint(buf, r, true) ?: break
                    val esz = readVint(buf, r + eid.second, false) ?: break
                    val es = r + eid.second + esz.second
                    val el = esz.first.toInt()
                    if (el < 1 || es + el > buf.size) break
                    if (eid.first == EBML_TRACK_NUMBER && el in 1..8) {
                        var v = 0L
                        for (i in 0 until el) v = (v shl 8) or (buf[es + i].toLong() and 0xFF)
                        num = v
                    } else if (eid.first == EBML_TRACK_TYPE && el in 1..8) {
                        var v = 0L
                        for (i in 0 until el) v = (v shl 8) or (buf[es + i].toLong() and 0xFF)
                        type = v
                    }
                    r = es + el
                }
                if (num > 0 && type == 1L) out.add(num)
            }
            q = vs + vl
        }
        return out
    }

    /** 从头部字节里找出全部视频轨号（找不到返回空集，调用方兜底） */
    private fun readMkvVideoTrackNumbers(head: ByteArray): Set<Long> {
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
                return scanMkvVideoTrackNumbers(head, dataStart, dataStart + len)
            }
            p = dataStart + len
        }
        return emptySet()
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
        /**
         * 时长与分辨率：**在同一次读头里顺手解析出来**（2026-12-16）。
         *
         * 原来这两项各自要再读一次头部（backfillDuration 读 16KB、
         * probeRemoteSize 读 256KB），而它们要的 Info>Duration
         * 与 Tracks>PixelWidth/PixelHeight 就在这 16KB 里 ——
         * MKV 的 Info 通常在第 4KB 以内。用户质疑「为什么要分两次做」，
         * 对 MKV 同样是这个道理，而本片库以 MKV 为主，收益比 MP4 更大。
         *
         * 0 表示这次没解析到（比如 Info 被大 Attachments 挤到 16KB 之外），
         * 调用方仍可走原来的补读路径。
         */
        val durationMs: Long = 0L,
        val pixelWidth: Int = 0,
        val pixelHeight: Int = 0,
        /**
         * 视频轨的 TrackNumber 集合（2026-12-28，修「Cues 命中字幕轨点」）。
         * Cues 里每条轨各有一批 CuePoint，只按时间最近挑点会落到 PGS 字幕轨上，
         * 剪出的片段从 GOP 中间起解，ffmpeg 解出中灰残缺帧；必须按它筛出视频轨。
         */
        val videoTrackNumbers: Set<Long> = emptySet(),
    )

    /**
     * SeekHead 里 SeekID 的原始字节就是目标元素 ID（marker 位保留）。
     * Cues 的 ID 0x1C53BB6B 即字节 1C 53 BB 6B。
     */
    private val cuesIdBytes = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)

    /** MKV 头部解析结果缓存：抽帧与时长回填共用，避免同一文件重复读头 */
    private val mkvHeadCache = ConcurrentHashMap<String, MkvHeadInfo>()

    /**
     * MP4 头部字节缓存（2026-12-17 三链合一）。
     *
     * 冷缓存进目录时，时长链(backfillDuration)、分辨率链(probeRemoteSize)、
     * 抽帧链(buildMp4Clip)三条并行协程各自读同一段 0~256KB 头部 —— 一集读三遍。
     * 这段字节在三条链里都是必需的（moov 里有 mvhd 时长、tkhd 宽高、moov 本身是
     * 取帧索引），内容完全相同。这里缓存原始字节，让后到的两条直接复用，物理只读一次。
     *
     * 用 URI 做 key；单条 256KB，上限比 MKV 解析结果小（按字节总量控制）。
     */
    private val mp4HeadCache = ConcurrentHashMap<String, ByteArray>()
    private val mp4HeadInflight = ConcurrentHashMap<String, Deferred<ByteArray?>>()

    /** MP4 头缓存的字节总量上限：256KB × 200 ≈ 50MB，超过就整体清空 */
    private const val MP4_HEAD_CACHE_MAX_BYTES = 50L * 1024 * 1024

    /**
     * MP4 文件头共享读取：三条链都走这里，同一 URI 并发只读一次、之后命中缓存。
     *
     * 读失败返回 null（不缓存），交给调用方原有的补读/兜底逻辑。
     */
    private suspend fun sharedMp4Head(
        server: SmbServer,
        url: String,
        totalLen: Long,
    ): ByteArray? {
        mp4HeadCache[url]?.let { return it }
        // 并发去重：同一 URI 已有在途读取就等它，不重复发 SMB 请求
        val existing = mp4HeadInflight[url]
        if (existing != null) {
            return runCatching { existing.await() }.getOrNull()
        }
        val want = minOf(totalLen, MP4_HEAD_PROBE_BYTES.toLong()).toInt()
        if (want <= 0) return null
        val deferred = workScope.async {
            try {
                withContext(Dispatchers.IO) { SmbClient.readRange(server, url, 0L, want) }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                // SMB 读失败（网络中断/服务端解析异常/超时）只代表这次读头失败，
                // 让调用方降级；绝不能以未捕获异常结束协程（会在主线程崩溃）。
                Log.w("MPPthumb", "MP4头共享读取失败：${t.javaClass.simpleName} ${t.message}")
                null
            } finally {
                mp4HeadInflight.remove(url)
            }
        }
        mp4HeadInflight[url] = deferred
        val head = try {
            deferred.await()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("MPPthumb", "MP4头共享等待失败：${t.javaClass.simpleName} ${t.message}")
            null
        }
        if (head != null) {
            Log.w("MPPthumb", "MP4头共享-读盘 ${head.size / 1024}KB ${url.substringAfterLast('/').take(32)}")
            val cachedBytes = mp4HeadCache.values.sumOf { it.size.toLong() }
            if (cachedBytes + head.size > MP4_HEAD_CACHE_MAX_BYTES) mp4HeadCache.clear()
            mp4HeadCache[url] = head
        }
        return head
    }

    /**
     * 头部缓存上限（2026-12-16 深度审计补的保护）。
     *
     * 这个表按 URI 缓存「Segment 起点 / Cues 偏移 / 时长 / 宽高」，
     * 每条只有几十字节，正常情况下几百个文件也不过几十 KB。
     * 但它**没有淘汰**：用户遍历过几万个条目的巨大媒体库后，
     * 表会一直涨下去且永不释放（进程存活期间）。
     *
     * 超过上限就整体清空而不是逐条淘汰 —— 这些数据全部可从文件重新解析，
     * 清空的代价只是下一次抽帧多读一次 16KB 头，换来内存不会随浏览时长线性增长。
     */
    private const val MKV_HEAD_CACHE_MAX = 2048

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
        // **同一次读头里把时长与分辨率一起解析掉**（2026-12-16）。
        //
        // 这两个函数本来是为「单独补读」准备的，这里直接拿同一个 head 字节喂进去
        // —— 纯内存计算、几微秒，不产生任何网络请求。
        // 由此 ensureDuration 与 probeRemoteSize 在这条路径上都不必再读一次。
        val durMs = runCatching { readMkvDurationMs(head) }.getOrDefault(0L)
        val px = runCatching { readMkvPixelSize(head) }.getOrNull()
        val videoTracks = runCatching { readMkvVideoTrackNumbers(head) }.getOrDefault(emptySet())
        val info = MkvHeadInfo(
            segStart, scaleNs, cuesAbs, durMs,
            px?.first ?: 0, px?.second ?: 0, videoTracks,
        )
        // 超限就整体清空（见 [MKV_HEAD_CACHE_MAX] 的说明）
        if (mkvHeadCache.size >= MKV_HEAD_CACHE_MAX) mkvHeadCache.clear()
        mkvHeadCache[url] = info
        return info
    }

    /**
     * Cues 命中的结果。
     *
     * @param clusterAbs 目标关键帧所在 Cluster 的绝对字节偏移
     * @param timeUs 该关键帧的时间（微秒）
     * @param timeMs 该关键帧的时间（毫秒）
     * @param nextClusterAbs **下一个** CuePoint 的 Cluster 绝对偏移；-1 表示未知（2026-12-14 新增）。
     *   A 增强版用它算「真实 GOP 跨度」：两个相邻关键帧的字节差就是这一段的准确大小，
     *   比「码率 × 秒数」的保守估算精确得多。
     * @param nextTimeMs 下一个关键帧的时间（毫秒）；-1 表示未知
     */
    private data class CueHit(
        val clusterAbs: Long,
        val timeUs: Long,
        val timeMs: Long,
        val nextClusterAbs: Long = -1L,
        val nextTimeMs: Long = -1L,
    )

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
            // 8% 与 [fractions] 首档保持一致（原来 4%，见下面 fractions 的注释）
            (durationMs * 8L / 100L).coerceIn(20_000L, 10L * 60L * 1000L)
        } else {
            20_000L
        }
        // **换档用固定 30 秒递进**（2026-12-13 试过「按片长比例递进」，
        // 当天被用户否掉：观感更差、效率更低，已撤回）。
        //
        // 撤回的理由值得记下来，免得以后再犯：
        //   · 比例递进会把目标时刻推到片长 8%~24%。对 42 分钟剧集，24% 是第 10 分钟，
        //     离文件前部越来越远，每次换档都要重新 seek 到更深处 ——
        //     **多读的字节全是白读**（只为取一帧），观感没有变好、速度反而更慢。
        //   · 固定 30 秒只在前几分钟里挪动，SMB 随机读的落点始终靠近文件头，
        //     命中率与耗时才稳定。
        //   · 「整季封面风格统一」那个诉求靠这个也解决不了（见 [advanceVariant] 注释）。
        // **换档要换「区段」，不能只在片头附近挪**（2026-13 土拨鼠之日实测）。
        //
        // 原来换档是 `auto + 30s × variant`：4% 落在 4 分钟，第 1~5 档就是
        // 4:30 / 5:00 / 5:30 / 6:00 / 6:30 —— **全都在片头演职员表那一段**。
        // 真机日志（土拨鼠之日 28GB / 4K）：
        //   cue=242993ms（4 分钟）→ 所有时间点取帧均失败 → 片段取帧无画面
        //   → 多帧补救无画面（又 25 秒）
        // 换档再怎么加 30 秒都没用，因为那段根本没有可用画面。
        //
        // 现在改成一组**彼此远离**的比例点：4% → 15% → 30% → 50% → 70%。
        // 50% 落在正片中部，基本不会失手；70% 留给「前后都是字幕」的极端片源。
        // 注意这是**只在自动取帧失败后**才走的补救路径，不是日常路径 ——
        // 用户明确否掉过「自动档按片长比例递进」（那会每次都 seek 到更深处、
        // 多读的字节全是白读），这里与那个场景不同：失败后总得换个地方试。
        // **首个比例 4% → 8%**（2026-12-14 用户报「封面难看 + 时好时坏」）。
        //
        // 4% 对电影来说太靠前：2 小时的片子 4% = 第 4.8 分钟，正好落在
        // 「片头 logo / 演职员表 / 雾景 / 标题卡」这一段。
        // 真机实证（1917 4K DoVi）：4% 落在雾中战场长镜头，
        // 三帧候选 `mean=127.7 var=6 local=0.78` 全被判废 → 首轮必失败 →
        // 换档重读 43.7MB → 总计 12~20 秒。用户感受就是「慢 + 难看 + 时好时坏」。
        //
        // 8% 对 2 小时片子是第 9.6 分钟，基本已进正片；
        // 对 42 分钟剧集是 3.4 分钟（也被下面的 20 秒下限兜着，实际取 3.4 分钟）。
        // 对短剧集（<8 分钟）仍由 `coerceIn(20s, dur-60s)` 保护，不会越界。
        //
        // 后面几档保持「彼此远离」，它们是失败后的补救路径。
        val fractions = doubleArrayOf(0.08, 0.20, 0.35, 0.50, 0.70)
        val idx = variant.coerceIn(0, fractions.size - 1)
        val ratio = fractions[idx]
        if (durationMs <= 0L) {
            // 时长未知：退回固定递进，至少别停在原地
            return auto + 30_000L * variant.coerceAtLeast(0)
        }
        // 档数同样按片长算，与 resetThumbnail 遍历的 slots 口径一致；
        // 否则短片按默认 6 档切出的目标点会和重置循环认为的 2~3 档对不上。
        return variantTargetFor(
            durationMs,
            variant,
            auto,
            slots = effectiveVariantCount(durationMs),
        )
    }

    /**
     * **本片实际能用几档**（2026-12-15 用户要求）。
     *
     * 用户原话：「不一定要固定 6 档，应该根据视频长度来决定，例如一个三四秒的
     * 视频按照 6 档来抽帧，档数必定会取不到导致后延，白白增加了等待时间」。
     *
     * 判断依据不是「片长能不能切出 6 段」（那样 3 秒切 6 段每段 500ms 也算切得出），
     * 而是**相邻档位必须落在不同的画面**。帧不是连续的：同一个关键帧（GOP）内的
     * 任意时间点解出来都是**同一张图**。所以两档间隔小于一个 GOP 时，后一档必然
     * 重复前一档的画面 —— 多试只是白等。
     *
     * 因此：档数 = 片长除以「有效间隔」，并夹在 1..[VARIANT_COUNT]。
     *
     * 这里的有效间隔取 [MIN_VARIANT_GAP_MS]（2 秒）：
     *  · 大多数手机录像/屏幕录制 GOP 在 1~2 秒，2 秒间隔能跨过一个关键帧；
     *  · 3 秒视频 → 1 档（只试一个点）；4 秒 → 2 档；10 秒 → 5 档；12 秒以上 → 6 档。
     * 这样短片**一次点击只试真正可能不同的那几个点**，不会为了凑满 6 档空转。
     *
     * 注：网络侧已知真实 GOP 时（[gopMs]）用真实值，比 2 秒的估计更准 —— 大 GOP
     * 片源（4K x265 常见 4~12 秒）会因此只保留很少几档，避免每次都等到超时。
     */
    internal fun effectiveVariantCount(durationMs: Long, gopMs: Long = 0L): Int {
        if (durationMs <= 0L) return VARIANT_COUNT
        val gap = if (gopMs > 0L) gopMs.coerceIn(1_000L, 30_000L) else MIN_VARIANT_GAP_MS
        // 末尾留 0.4 秒安全余量，避免取到 EOF
        val usable = (durationMs - 400L).coerceAtLeast(0L)
        // **两档之间至少要隔一个 gap**，所以 n 档需要 (n-1)*gap 的跨度：
        //   n = floor(usable / gap) + 1 …… 这是「第 1 档在 gap 处」的算法，
        //   但它会让 3 秒视频得到 2 档（2600/2000+1=2），而两档只差 1.3 秒 ——
        //   实际仍可能落在同一个关键帧，属于注水的档数。
        // 改成「n 档总跨度为 usable」反过来算：n = floor(usable/gap) 才是
        // 真正能放下多少个**互不相邻**的档位间隔。
        // 具体：3 秒 → 2600/2000 = 1 段 → 1 档（只试一个位置）；
        //       4.2 秒 → 3800/2000 = 1 段 → 1 档；
        //       6 秒 → 5600/2000 = 2 段 → 3 档写法见下；
        // 为避免「短片只剩 1 档，用户点重置完全没变化」的体验倒退，
        // 这里仍保证短片至少 2 档（可换一次图），但 3 秒以下只给 1 档。
        // **n 档需要 (n-1)*gap 的跨度**，所以 n = usable/gap + 1 只有在
        // 「每档都紧邻 gap」时才成立 —— 而把 n 档均分到 usable 上时，
        // 实际间距是 usable/(n-1)，必须 ≥ gap 才不会落在同一关键帧。
        // 因此上限取 floor(usable/gap) + 1，但**均分后间距不足就少一档**：
        val segs = (usable / gap).toInt()
        var n = segs + 1
        // 均分后的真实间距不足 gap 就减档（避免 12 秒硬塞 6 档、间距只剩 1.9 秒）
        while (n > 1 && (usable / (n - 1).toLong()) < gap) n--
        // 短片（<4 秒）：整段只有 1~2 个关键帧，多给档位纯属白等。
        // 但也不能只给 1 档 —— 那样用户点「重置缩略图」永远不会变。
        // 折中：至少 2 档，让用户能换一次图。
        if (durationMs < 4_000L) n = if (durationMs >= 1_500L) 2 else 1
        return n.coerceIn(1, VARIANT_COUNT)
    }

    /**
     * 相邻两档之间至少要拉开多久，才可能落在不同关键帧上。
     *
     * 2 秒的依据：本机录像（MIUI 相机）GOP 约 1 秒，屏幕录制约 1~2 秒；
     * 取 2 秒能稳定跨过一个关键帧。更小的值会让短片档数变多但都落在同一帧，
     * 等于把「白等」换成了「更多白等」。
     */
    internal const val MIN_VARIANT_GAP_MS = 2_000L

    /**
     * 按片长与档位算取帧目标时刻（**纯函数**，便于单测覆盖短片边界）。
     *
     * 单独抽出来的原因：这里踩过一个会抛异常的边界 ——
     * `coerceIn(20_000L, durationMs - 60_000L)` 在片长 < 60 秒时**上界小于下界**，
     * Kotlin 的 `coerceIn` 直接抛 IllegalArgumentException，整个取帧流程被打断。
     * 5 秒的视频因此「第一次重置成功、后续一律报取不到其它画面」。
     * 抽成纯函数后可以用单测把 1s / 3s / 5s / 59s / 60s / 61s 全部钉住。
     *
     * @param slots 本次实际可用的档数（见 [effectiveVariantCount]）。
     *   [variant] 会按它取模回绕，于是 3 秒视频的「第 4 档」自动等于「第 1 档」，
     *   不会算出一个没人会用的空档。
     */
    internal fun variantTargetFor(
        durationMs: Long,
        variant: Int,
        auto: Long = 0L,
        slots: Int = VARIANT_COUNT,
    ): Long {
        if (durationMs <= 0L) return auto + 30_000L * variant.coerceAtLeast(0)
        val n = slots.coerceIn(1, VARIANT_COUNT)
        // **取模回绕**而不是夹取：序号超出可用档数时回到起点，
        // 这样「第 4 档」对 2 档视频自动等价于「第 0 档」，
        // 不会把所有超额序号都夹到最后一样档、造成重复。
        val v = if (n <= 1) 0 else ((variant % n) + n) % n
        // 上界至少留 0.4 秒安全余量（取到 EOF 必然解不出帧）
        val safeEnd = (durationMs - 400L).coerceAtLeast(150L)
        return if (durationMs < 120_000L) {
            // 短片（<2 分钟）：把 [0, safeEnd] 等分成 n 段、取每段中点。
            // 这样 n 档互不相同，且不会挤在片头。
            val seg = safeEnd / n.toLong()
            val mid = if (seg >= 2L) seg * v.toLong() + seg / 2L else v.toLong()
            mid.coerceIn(0L, safeEnd)
        } else {
            // 长片：按比例落在彼此远离的区段（只取前 n 个比例点）
            val fractions = doubleArrayOf(0.08, 0.20, 0.35, 0.50, 0.70, 0.85)
            val ratio = fractions[v.coerceIn(0, fractions.size - 1)]
            (durationMs * (ratio * 100).toLong() / 100L)
                .coerceIn(20_000L, safeEnd)
        }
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
                Log.w(TAG, "Cues 未命中：SeekHead 无索引且尾部 ${tailLen / 1024}KB 无 ID")
                return null
            }
            // **返回元素起点，不是数据起点**（2026-12-13 地球脉动2 修复）。
            //
            // idx 是 Cues ID（1C 53 BB 6B）首字节在 tail 里的下标，元素起点 =
            // total - tailLen + idx。之前这里错写成 `+ 4 + sizeInfo.second`，
            // 那是**跳过 ID + size 之后的 dataStart**。而 findCueNear 拿到 cuesAbs
            // 后无条件当元素起点调用 readEbmlHead，期待读到 Cues ID 做校验 ——
            // 传 dataStart 进去读到的第一个字节是 0xBB（首个 CuePoint 的 ID），
            // 于是「Cues 偏移校验失败」→ findCueNear 返回 null → cue=nullms。
            //
            // 2026-12-13 用 mkv 离线逐字节验证：地球脉动2 全 6 集的 SeekHead 里
            // 只有一个 Seek（SeekID=114D9B74 即 SeekHead 自己，SeekPos ≈ 文件尾），
            // 没有 Cues 条目 → cuesAbs 全靠这条兜底路径 → 全部中招。改成元素起点后，
            // 6 集都能读到 1C53BB6B、解析出 3700~4400 个 CuePoint、定位到 120s 簇。
            // SeekHead 快路径（cuesAbs=segStart+seekPos）本来就是元素起点，不受影响。
            cuesAbs = total - tailLen + idx.toLong()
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
        // 读 Cues 元素头，拿数据区起点与长度。
        // 上限 512KB → 1MB（2026-12-28）：多字幕/多音轨的发行版 MKV（如 UHD BluRay
        // 原盘片源）每条字幕轨、音轨都往 Cues 里写点，30 万点+ 的 Cues 可达 700KB，
        // 512KB 截断会让目标时刻以后的点全部读不到。
        val cueHead = readEbmlHead(server, url, cuesAbs) ?: run {
            Log.w(TAG, "Cues 头读取失败 @$cuesAbs")
            return null
        }
        if (cueHead.id != EBML_CUES) {
            Log.w(TAG, "Cues 偏移校验失败：@$cuesAbs id=${cueHead.id.toString(16)}")
            return null
        }
        // 上限 2MB（2026-12-28）：实测多字幕 UHD 发行版 Cues 可达 1.4MB
        // （变相怪杰 1405917B / 雪国列车 793KB），512KB 截断会导致目标时刻
        // 之后的 CuePoint 全部读不到，只能选到前面的错点。
        val wantBytes = minOf(
            if (cueHead.size > 0L) cueHead.size else 2048L * 1024L,
            2048L * 1024L,
        ).toInt()
        val cueBytes = SmbClient.readRange(server, url, cueHead.dataStart, wantBytes) ?: return null
        val scaleNs = head.timecodeScaleNs
        val videoTracks = head.videoTrackNumbers

        // （2026-12-14 A 增强版）先把所有 CuePoint 收齐，再统一挑「最接近目标」的那个
        // 和「紧邻它之后」的那个。
        //
        // 之前写成边解析边判断，依赖「best 先确定」才能判 next，循环顺序一错
        // nextClusterAbs 就永远是 -1（真机日志证实：没有任何 A增强 输出）。
        // 收集后再挑没有顺序依赖，也不会因为 Cues 是稀疏/乱序排列而漏。
        val points = ArrayList<LongArray>(64)   // 每项 = [timeMs, clusterAbs]
        val iter = EbmlIter(cueBytes, 0, cueBytes.size)
        while (true) {
            val cp = iter.next() ?: break
            if (cp.first != EBML_CUE_POINT) continue
            var timeRaw = -1L
            var clusterPos = -1L
            var trackNo = -1L
            val sub = EbmlIter(cueBytes, cp.second, cp.third)
            while (true) {
                val e = sub.next() ?: break
                if (e.first == EBML_CUE_TIME) {
                    timeRaw = readUint(cueBytes, e.second, e.third)
                } else if (e.first == EBML_CUE_TRACK_POSITIONS) {
                    val tp = EbmlIter(cueBytes, e.second, e.third)
                    while (true) {
                        val t = tp.next() ?: break
                        if (t.first == EBML_CUE_TRACK) {
                            trackNo = readUint(cueBytes, t.second, t.third)
                        } else if (t.first == EBML_CUE_CLUSTER_POSITION) {
                            clusterPos = readUint(cueBytes, t.second, t.third)
                        }
                    }
                }
            }
            if (timeRaw < 0L || clusterPos < 0L) continue
            // **只收视频轨的点**（2026-12-28 修复「Cues 选中 PGS 字幕轨」）：
            // 字幕/音轨的 CuePoint 与视频点混在同一张索引里，且字幕点更密；不筛轨道时
            // 按「离目标最近」会挑到字幕点 —— 它指向的簇从 GOP 中间开始，没有 IDR，
            // 切出的片段 ffmpeg 解出中灰残缺帧，多轮全废（真机《雪国列车》606773ms
            // 命中字幕轨 1796303147，本地复刻片段解码 mean≈130 与真机日志 128 一致）。
            // 视频轨号解析不到（老/异常文件）时不筛，保持旧行为。
            if (videoTracks.isNotEmpty() && trackNo !in videoTracks) continue
            val timeMs = timeRaw * scaleNs / 1_000_000L
            // 每项 = [timeMs, clusterAbs, trackNo]
            points.add(longArrayOf(timeMs, head.segStart + clusterPos, trackNo))
        }

        var best: CueHit? = null
        if (points.isNotEmpty()) {
            // Cues 一般按时间升序，但别假定：排序一次，几毫秒的事
            points.sortBy { it[0] }
            var bestIdx = 0
            var bestDiff = Long.MAX_VALUE
            for (i in points.indices) {
                val diff = kotlin.math.abs(points[i][0] - targetMs)
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestIdx = i
                }
            }
            val cur = points[bestIdx]
            // **next 必须是「同一 track 内、时间严格更大」的下一个点**（2026-12-14）。
            //
            // 两次真机踩坑：
            //   ① 直接取 `bestIdx + 1`：Cues 同一时刻有多条（多 track 各一条），
            //      next 与当前完全同时间 → GOP 跨度为 0，增强版静默失效。
            //   ② 只要求「时间更大」：结果是「下一关键帧=243034ms@1354003072」——
            //      时间是大了 41ms，但**偏移完全相同**，说明那是另一条 track
            //      在同一个 Cluster 里的条目，字节跨度仍是 0。
            //
            // 只有同一条 track 内的相邻 CuePoint，其 clusterAbs 差才是真实 GOP 大小。
            val curTrack = cur[2]
            var nextIdx = -1
            for (i in bestIdx + 1 until points.size) {
                val p = points[i]
                if (p[2] == curTrack && p[0] > cur[0] && p[1] > cur[1]) {
                    nextIdx = i
                    break
                }
            }
            val next = if (nextIdx >= 0) points[nextIdx] else null
            best = CueHit(
                clusterAbs = cur[1],
                timeUs = cur[0] * 1_000L,
                timeMs = cur[0],
                nextClusterAbs = next?.get(1) ?: -1L,
                nextTimeMs = next?.get(0) ?: -1L,
            )
            Log.d(
                TAG,
                "Cues 命中：目标 ${targetMs}ms → ${cur[0]}ms @${cur[1]}" +
                    "（偏差 $bestDiff ms，共 ${points.size} 点，" +
                    "下一关键帧=${next?.get(0) ?: -1}ms@${next?.get(1) ?: -1}）",
            )
        } else {
            Log.w(TAG, "Cues 解析到 ${cueBytes.size / 1024}KB 但无有效 CuePoint")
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
        /** 出参：解出了帧但判为空白（位置问题，上层据此提前剪枝） */
        blankProbed: BooleanArray? = null,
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
                    blankProbed = blankProbed,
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
     * **在本地片段上多点取帧，挑分数最高的一帧**（2026-12-14，用户报「封面难看 + 时好时坏」）。
     *
     * ## 为什么这件事值得做
     *
     * 用户的两个抱怨其实是同一个根：
     *   · **难看**：片段里取的第一个可解帧未必是好画面（可能正好是雾、暗场、过渡帧）
     *   · **时好时坏**：只有一个采样点，命中「好画面」纯靠运气 —— 同一部片子
     *     有时落在正片、有时落在雾里/演职员表，结果自然不稳定
     *
     * MX Player 的做法就是「多点采样挑最优」。而这件事对我们**几乎免费**：
     * 片段已经从 SMB 读回本地（`clip.file`），每多解一帧只是一次本地解码
     * （实测 4K 单帧 200~600ms，且**不再产生任何网络流量**）。
     * 真正的成本（读 17~23MB 片段）在进入本函数前就付过了。
     *
     * ## 采样策略
     *
     * 沿片段内**时间轴均匀取 [POINTS] 个点**，每个点用 `getFrameAtTime` 取帧并打分，
     * 取分数最高的一张。片段是 GOP 对齐切的（约 1~5 秒），所以这 N 个点
     * 基本覆盖「同一个镜头」的不同时刻 —— 对「挑一张好看的」已经足够。
     *
     * 判废用 [frameScore]（与落盘判据同一个函数，避免两套标准打架）：
     * 0 分表示不可用（黑场/纯色/过曝/字幕黑底）。
     *
     * @return 最高分的图（调用方负责 recycle 落选的那些）；全部判废时返回 null
     */
    private fun pickBestFrameFromClip(
        context: Context,
        clip: File,
        item: VideoItem,
        maxWidth: Int,
        timeoutMs: Long = 5_000L,
        /**
         * 取样中心（微秒）。>=0 时只在它附近取几个邻近点（而不是全片段 0/40/80%）。
         *
         * 为什么必须带锚点（2026-12-15 修复「网络文件重置显示已换但画面没变」）：
         * MP4 片段是从文件头截/重排出来的同一段内容，只靠 cue 偏移请求的不同时间点
         * 取帧；若这里仍无条件扫描整个片段挑「最高分」，每一档都会挑到同一帧，
         * 把按档位刚取到的新画面覆盖回旧画面。锚定到本档目标点才能让每档画面不同。
         */
        anchorUs: Long = -1L,
    ): Bitmap? {
        // 点位数：3 个足够（片段本身只有 1~5 秒，点再多也是同一镜头）
        val points = 3
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(clip.absolutePath)
                val clipDurMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                if (clipDurMs <= 0L) return@runCatching null

                var best: Bitmap? = null
                var bestScore = 0
                // 末尾 5% 不取：片段尾常常是「下一个 GOP 的开头」，画面可能已切换且不完整
                val usable = clipDurMs * 95L / 100L
                val atMsList: LongArray = if (anchorUs >= 0L) {
                    // 本档目标附近：0 / +300ms / +600ms（夹在片段有效区间内）
                    val base = (anchorUs / 1_000L).coerceIn(0L, (usable - 1L).coerceAtLeast(0L))
                    longArrayOf(base, base + 300L, base + 600L)
                        .map { it.coerceIn(0L, usable) }
                        .distinct()
                        .toLongArray()
                } else {
                    // 0% / 40% / 80%：越靠前越安全（片头之后的画面保证是完整 GOP 解出来的）
                    LongArray(points) { i -> usable * (i * 40L) / 100L }
                }
                for (atMs in atMsList) {
                    val frame = runCatching {
                        retriever.getFrameAtTime(
                            atMs * 1_000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        )
                    }.getOrNull() ?: continue
                    // 只取文本轨以外的画面：先缩到目标宽度再打分，省一半像素扫描
                    val scaled = runCatching {
                        if (frame.width > maxWidth) {
                            val h = (frame.height * maxWidth.toFloat() / frame.width).toInt()
                                .coerceAtLeast(1)
                            Bitmap.createScaledBitmap(frame, maxWidth, h, true)
                        } else {
                            frame
                        }
                    }.getOrNull() ?: continue
                    if (scaled !== frame) frame.recycle()

                    val sc = frameScore(scaled)
                    if (sc > bestScore) {
                        bestScore = sc
                        best?.recycle()
                        best = scaled
                    } else {
                        scaled.recycle()
                    }
                }
                Log.d(TAG, "片段多点取帧：${points} 点，最高分 $bestScore ${item.fileName}")
                best
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrElse { e ->
            Log.d(TAG, "片段多点取帧失败：${e.javaClass.simpleName} ${e.message}")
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
     * 在队列里就把等待预算耗光。2 路覆盖网络数据源取帧（4 许可下重条目最多 2 个并行），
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
            // 2026-12-10 K20 Pro 真机：1 线程时第二个任务在队列里就把 8s
            // 等待预算耗光 —— 日志里 E01/E07、E03/E05、E02/E08 成对同时
            // 「片头抽帧超时 9xxxms」，后者根本没开始执行。
            // 固定 2 路（覆盖同时取帧的 2 个重条目），泄漏上限仍固定为 2。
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
        timeoutMs: Long = 10_000L,
        variant: Int = 0,
        cueTimeUs: Long = -1L,
        /** 出参：解出了帧但判为空白（位置问题，供上层剪枝决策） */
        blankProbed: BooleanArray? = null,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        // 2026-12-28：缩略图兜底不再经本机回环 HTTP（LocalStreamServer 走 cast 连接、
        // 独立流线程）。原因：MMR 拿到 HTTP 地址后，超时/取消只能关掉下方这个未被
        // 使用的 ds，回环那一路大约 38 秒还在以全速拉流 —— 成了「生图卡住时网速不降、
        // 目录刷新与播放一起超时」的隐形泄漏源。直接喂 SmbMediaDataSource，超时 close()
        // 能让 readAt 立刻返回 EOF 并释放句柄；预算也从 128MB 收到 32MB。
        // MP4 已有本地片段路径兜底，这里只作为最后的、有界的兜底。
        val ds = SmbMediaDataSource(server, item.uri, budgetBytes = 32L * 1024 * 1024)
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
        val task = java.util.concurrent.FutureTask<Unit>({
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(ds)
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
        // 超时/被外层中断只都应立刻关掉数据源，让阻塞的读与 MMR 线程退出
        var got = false
        runCatching {
            task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            got = task.isDone
        }
        if (!got) {
            Log.w(TAG, "数据源抽帧超时 ${timeoutMs}ms，放弃本轮：${item.fileName}")
            // close 后 readAt 直接返回 EOF，把还卡在网络读上的那一路放出来
            runCatching { ds.close() }
            runCatching { task.cancel(true) }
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
        // **快速路径优先，但取回后必须过撕裂检测**（2026-12-16 用户报
        // 「花屏缩略图仍在、完整帧问题没解决」）。
        //
        // 真机截图（大明王朝 S01E01~E10 的 1080p WEB-DL MP4）是**竖向条带错位 /
        // 半幅撕裂**：这是 `getScaledFrameAtTime` 的已知坑 —— 它让解码器直接输出一个
        // 缩放后的 Surface，在部分 ROM / 部分 H.264 片源上会把**尚未写完的帧**交出来
        // （YUV 只刷了一半、色度平面对不上）。option 明明是 OPTION_CLOSEST_SYNC，
        // 本以为是完整关键帧，残缺却发生在「解码器 → Surface」这一步 ——
        // 上一轮禁 OPTION_CLOSEST 修不到它，这正是花屏久治不愈的原因。
        //
        // 但不能因此全盘弃用 getScaledFrameAtTime：它是为解决 4K 单帧 29MB
        // 引发的 GC 风暴才引入的（见本方法原始注释）。所以这里改成：
        //   ① 先走快路径（缩放取帧，零大位图）；
        //   ② 用 [isTornFrame] 校验 —— 完好就直接用；
        //   ③ 一旦判撕裂，回收该帧，改走 getFrameAtTime（成熟、完整）+ 自己缩放。
        // 正常片源永远停在 ①，不增加内存；只有曾经花屏的那批付一次全尺寸解码的代价。
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val srcW = if (rotation == 90 || rotation == 270) h else w
            val srcH = if (rotation == 90 || rotation == 270) w else h
            if (srcW > 0 && srcH > 0) {
                val dstW = minOf(maxWidth, srcW).coerceAtLeast(1)
                val dstH = (srcH.toLong() * dstW / srcW).toInt().coerceAtLeast(1)
                val fast = runCatching {
                    retriever.getScaledFrameAtTime(timeUs, option, dstW, dstH)
                }.getOrNull()
                if (fast != null && !isTornFrame(fast)) return fast
                runCatching { fast?.recycle() }
                // 快路径解出残缺帧：落到下面的 getFrameAtTime 完整重解
            }
        }
        val raw = runCatching { retriever.getFrameAtTime(timeUs, option) }.getOrNull()
            ?: return null
        return if (raw.width > maxWidth && maxWidth > 0) {
            val scaled = runCatching {
                Bitmap.createScaledBitmap(
                    raw,
                    maxWidth,
                    (raw.height.toLong() * maxWidth / raw.width).toInt().coerceAtLeast(1),
                    true,
                )
            }.getOrDefault(raw)
            if (scaled !== raw) runCatching { raw.recycle() }
            scaled
        } else {
            raw
        }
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
        /**
         * 出参：本函数**解出了帧但被判定为空白**（而不是一帧都解不出）。
         *
         * 上层用它做「提前剪枝」（2026-12-14）：
         *   · 「解出来但空白」= 切片位置的画面本身是白场/雪景/雾 → **位置问题**。
         *     换档（换时间点）才有用，多帧补救与软解在同一条位置上必然也是空白，
         *     继续试只是白烧 8 秒。
         *   · 「一帧都解不出」= 解码器能力问题（如 10bit HEVC 硬解不支持）→
         *     **必须**继续走多帧补救和 ffmpeg 软解，不能剪枝。
         *
         * 用 BooleanArray(1) 作可变容器：不改返回类型（null 的语义保持不变），
         * 也不引入额外的数据类。
         */
        blankProbed: BooleanArray? = null,
        /** 仅用于日志的条目标识，并发 3 路时分辨是哪一集 */
        label: String = "",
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
                // **去掉 +10s**（2026-12-12 用户要求「读得少、出得快」）。
                // MP4 片段截的是 mdat 前 [MP4_CLIP_BYTES]（1~2MB/s 下约 6~12 秒），
                // 10 秒这个点在相当多片源上已经落到片段之外，getFrameAtTime 必然 null，
                // 却仍要付一次 seek + 解码 —— 是纯损耗。前三个点（2/5/0 秒）覆盖了
                // 绝大多数片源，去掉它既省一次昂贵 probe，也能让卡片更早出图。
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
            // **残缺帧（score<0，含撕裂/灰蒙）绝不进 fallback**（2026-12-16）。
            // 原来这里只判 !blank：一张画面有内容、亮度够，但色度平面残缺的
            // 灰蒙帧 score=-1，仍会被留作兜底，在所有时间点都取到同类帧时最终返回、
            // 落盘固化 —— 新加的 isTornFrame 灰蒙判据在循环里拦了它，却又从
            // fallback 这个后门放了出来。现在负分帧一律回收，宁可整轮换档重抽。
            if (!blank && score >= 0 && score > fallbackScore) {
                fallback?.recycle()
                fallback = frame
                fallbackScore = score
            } else {
                frame.recycle()
            }
        }
        if (raw == null) raw = fallback
            ?: runCatching { scaledFrameAt(retriever, 0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth) }.getOrNull()
        // 兜底帧同样要过判据：这张没经过上面的循环（fallback 为空时才取第 0 帧），
        // 若它本身是残缺帧，直接返回等于绕过全部拦截。
        if (raw != null && frameScore(raw) < 0) {
            runCatching { raw.recycle() }
            raw = null
        }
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
            // 标注条目：这条日志原来不带上下文，并发 3 路时无法判断是哪一集，
            // 排查「剪枝为什么没生效」时吃了大亏（2026-12-14）。
            Log.w(TAG, "取到的帧判为空白，本轮按无画面处理 $label")
            // 标记「解出了帧但空白」：这是**位置问题**，上层据此提前剪枝，
            // 不再为同一条位置白烧多帧补救 + 软解的时间（见 blankProbed 注释）。
            blankProbed?.set(0, true)
            runCatching { bitmap.recycle() }
            return null
        }

        return cropCover16x9(bitmap)
    }

    /**
     * 检测**解码残缺帧**（用户说的「花屏」），覆盖两类互不相同的残缺：
     *
     *  ① **竖向撕裂**：画面有内容、亮度方差也够，但存在一条贯穿整幅高度的
     *     硬接缝 —— 解码器只刷新了一部分列，两半拼在一起。缩到 32×18 逐列
     *     求平均亮度，要求「最大列跳变 > 45 级」且「> 中位数的 4 倍」；
     *     正常高反差剧照的跳变分散而均匀，不会被误杀。
     *
     *  ② **整片灰蒙**：色度平面没写全，主体退化成大片中性灰、只残留少量色块。
     *     它的列跳变只有 1 级、亮度方差 2k+，①和 [frameScore] 都识别不了，
     *     由 [hasLargeGrayPatch] 按「最大连通灰块 >= 40%」判据补上。
     *
     * 两类都不是「黑 / 白 / 纯色」—— 那些 [frameScore] 已能识别。
     */
    /**
     * 只判「竖向硬接缝」这一张残缺形态，不含灰块判据。
     *
     * 拆出来的目的（2026-12-17，修「同一个视频每次出的图都不一样 + 出图慢」）：
     * 竖直接缝是解码只刷了一半画面的**硬特征**（某列在全图高度上亮度跳变远超中位数），
     * JPEG 压缩不会凭空造出这种整列阶跃，所以可以安全地用在**缓存复查**路径上。
     * 而灰块判据 [hasLargeGrayPatch] 会被 4:2:0 色度子采样放大 ——
     * 灰调剧集（士兵突击的军装/土地/烟尘）落盘后大片像素变成中性灰、连通块过 40%，
     * 正常封面在复查时被误判成花屏删掉，于是每次进目录重抽、选点又不同，
     * 用户看到的就是「图每次都不一样」+「十秒才出一两张」。
     * 生成路径仍用完整的 [isTornFrame]（含灰块），花屏拦截不放松。
     */
    private fun hasVerticalTear(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return false
        val cols = 32
        val rows = 18
        val lum = IntArray(cols * rows)
        val px = IntArray(cols * rows)
        val ok = runCatching {
            // 用 createScaledBitmap 做区域平均，天然抗噪，避免逐点 JNI
            val small = Bitmap.createScaledBitmap(bitmap, cols, rows, false)
            small.getPixels(px, 0, cols, 0, 0, cols, rows)
            if (small !== bitmap) runCatching { small.recycle() }
            true
        }.getOrDefault(false)
        if (!ok) return false
        for (i in px.indices) {
            val p = px[i]
            lum[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        val jumps = IntArray(cols - 1)
        for (x in 1 until cols) {
            var sum = 0
            for (y in 0 until rows) sum += kotlin.math.abs(lum[y * cols + x] - lum[y * cols + x - 1])
            jumps[x - 1] = sum / rows
        }
        val sorted = jumps.copyOf()
        sorted.sort()
        val median = sorted[sorted.size / 2]
        val max = sorted[sorted.size - 1]
        return max > 45 && max > median * 4
    }

    /**
     * 缓存复查专用：只认「半帧解码残缺」——一侧是一整块近乎无细节的纯色/灰块，
     * 另一侧是正常画面，中间只有一条硬接缝。
     *
     * 与生成时的 [hasVerticalTear] 区别：后者只看单条竖向亮度跳变是否够大，
     * 色彩条、分屏、强反差字幕都会误中；这里额外要求「大跳变不超过 2 条」且
     * 「接缝某一侧至少 6 列（约 20% 宽度）纵向几乎无变化、且整块亮度接近一致」，
     * 那是半帧未刷新的硬特征，正常画面不会同时满足。
     */
    private fun hasBlankHalfTear(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return false
        val cols = 32
        val rows = 18
        val px = IntArray(cols * rows)
        val ok = runCatching {
            val small = Bitmap.createScaledBitmap(bitmap, cols, rows, false)
            small.getPixels(px, 0, cols, 0, 0, cols, rows)
            if (small !== bitmap) runCatching { small.recycle() }
            true
        }.getOrDefault(false)
        if (!ok) return false
        val lum = IntArray(cols * rows)
        for (i in px.indices) {
            val p = px[i]
            lum[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        val mean = IntArray(cols)
        val verticalRange = IntArray(cols)
        for (x in 0 until cols) {
            var lo = 255
            var hi = 0
            var sum = 0
            for (y in 0 until rows) {
                val v = lum[y * cols + x]
                if (v < lo) lo = v
                if (v > hi) hi = v
                sum += v
            }
            mean[x] = sum / rows
            verticalRange[x] = hi - lo
        }
        val jumps = IntArray(cols - 1)
        for (x in 1 until cols) jumps[x - 1] = kotlin.math.abs(mean[x] - mean[x - 1])
        val sorted = jumps.copyOf()
        sorted.sort()
        val median = sorted[sorted.size / 2]
        val peakIdx = (0 until jumps.size).maxByOrNull { jumps[it] } ?: return false
        val peak = jumps[peakIdx]
        if (peak <= 45 || peak <= median * 4) return false
        // 色彩条等图案会有多条强边界；半帧残缺只有接缝这一条
        if (jumps.count { it >= 20 } > 2) return false
        // 接缝任意一侧存在连续 6 列「纵向无细节 + 横向亮度齐平」的空白带
        fun blankBand(from: Int, to: Int): Boolean {
            var run = 0
            var bandLo = 255
            var bandHi = 0
            for (x in from..to) {
                if (verticalRange[x] < 12) {
                    run++
                    if (mean[x] < bandLo) bandLo = mean[x]
                    if (mean[x] > bandHi) bandHi = mean[x]
                    if (run >= 6 && bandHi - bandLo < 12) return true
                } else {
                    run = 0
                    bandLo = 255
                    bandHi = 0
                }
            }
            return false
        }
        return blankBand(0, peakIdx) || blankBand(peakIdx + 1, cols - 1)
    }

    /** 生成路径的完整残缺判据：竖直接缝 + 灰蒙色度残缺。 */
    private fun isTornFrame(bitmap: Bitmap): Boolean {
        if (hasVerticalTear(bitmap)) return true
        // **整片中性灰残缺**（2026-12-16 用户再报花屏，截图 49:09 / 45:24）。
        //
        // 这一类与竖向撕裂是**两种不同的残缺**，上一版只修了撕裂所以没拦住：
        //   · 撕裂 = 一部分列刷新、一部分没刷，画面出现竖直接缝；
        //   · 灰蒙 = 色度平面（U/V）没写全，主体画面退化成一大片中性灰，
        //     只残留少量色块。亮度方差仍然很高（2k+），frameScore 的方差判据
        //     会放行，列跳变也只有 1 级（isTornFrame 上半段测不出来）——
        //     于是这种图一路落盘，用户看到的就是「灰白蒙层的花屏」。
        //
        // 真机截图实测（缩到 48×27，中性灰=三通道差<=14 且亮度 55~215）：
        //   · 两张问题帧：中性灰占 61%~62%，**最大连通灰块也占 61%**（整片连续）；
        //   · 正常帧：中性灰占 5%~20%，但最大连通块只有 0%~6%（零散分布在
        //     衣服、墙面、阴影里）。
        // 关键在「连通」二字：正常画面的灰是散的，残缺画面的灰是**一整块**。
        // 黑白片不会被误杀：它有深黑到亮白的丰富层次，灰像素被黑白交替打断，
        // 形不成 55~215 亮度段里的连续大块。
        return hasLargeGrayPatch(bitmap)
    }

    /**
     * 找图中最大的**中性灰连通块**，占比 >= 40% 判残缺。
     *
     * 缩到 48×27 采样（与真机统计同一分辨率），成本仅一次 getPixels + 一次栈遍历，
     * 且只在快路径取回帧、缓存命中这类低频路径上调用，不在滚动渲染里。
     */
    private fun hasLargeGrayPatch(bitmap: Bitmap): Boolean {
        val g = 48
        val r = 27
        val n = g * r
        val grid = IntArray(n)
        val ok = runCatching {
            val bigger = Bitmap.createScaledBitmap(bitmap, g, r, false)
            bigger.getPixels(grid, 0, g, 0, 0, g, r)
            if (bigger !== bitmap) runCatching { bigger.recycle() }
            true
        }.getOrDefault(false)
        if (!ok) return false
        val isGray = BooleanArray(n)
        var grayCount = 0
        for (i in 0 until n) {
            val p = grid[i]
            val rr = (p shr 16) and 0xFF
            val gg = (p shr 8) and 0xFF
            val bb = p and 0xFF
            val lum = (rr * 299 + gg * 587 + bb * 114) / 1000
            val neutral = Math.max(rr, Math.max(gg, bb)) - Math.min(rr, Math.min(gg, bb)) <= 14
            if (neutral && lum in 55..215) {
                isGray[i] = true
                grayCount++
            }
        }
        // 灰像素本身就少（<40%）时不必做连通计算，直接放行
        if (grayCount * 100 < n * 40) return false
        // 4 邻域 flood fill 找最大连通块，用显式栈避免递归
        val seen = BooleanArray(n)
        val stack = IntArray(n)
        var largest = 0
        var largestSeed = -1
        for (seed in 0 until n) {
            if (!isGray[seed] || seen[seed]) continue
            var top = 0
            stack[top++] = seed
            seen[seed] = true
            var size = 0
            while (top > 0) {
                val cur = stack[--top]
                size++
                val y = cur / g
                val x = cur - y * g
                if (y > 0) { val k = cur - g; if (isGray[k] && !seen[k]) { seen[k] = true; stack[top++] = k } }
                if (y < r - 1) { val k = cur + g; if (isGray[k] && !seen[k]) { seen[k] = true; stack[top++] = k } }
                if (x > 0) { val k = cur - 1; if (isGray[k] && !seen[k]) { seen[k] = true; stack[top++] = k } }
                if (x < g - 1) { val k = cur + 1; if (isGray[k] && !seen[k]) { seen[k] = true; stack[top++] = k } }
            }
            if (size > largest) { largest = size; largestSeed = seed }
        }
        if (largest * 100 < n * 40) return false
        // **灰块内有真实纹理就放行**（2026-12-28，1917 灰雾战场实测）。
        //
        // 原先只要「最大中性灰连通块 >= 40%」一律判色度残缺 —— 这个判据的立论是
        // 「残缺灰帧的灰是一整块、没有纹理」。但灰雾、雪地、烟尘、灰墙这类真实
        // 画面同样是整片中灰：1917 第 98 分钟的解帧（mean 92 / var 794 / 中性灰
        // 占 86%）是有清楚士兵轮廓的正常镜头，却被判「大块中性灰」；旧版靠
        // 「Cues 选错 PGS 字幕轨→解出平灰残帧」的巧合才恰好失败得对，现在 Cues
        // 修正后它反而会把正确帧整批误杀。
        //
        // 区分标准看**块内局部差异**：用与 Kotlin 完全相同的最近邻 48×27 采样复算
        // —— 真机拉回的 7 张判废灰帧（色度残缺、有明显轮廓）实测 0.19~2.81 级，
        // 1917 真实灰雾画面 9.71 级。阈值取 4.5：落在残缺上限 2.81 与真实下限 9.71
        // 之间、两侧余量都足。**必须按最近邻口径测**：之前用双线性缩放测得的数字
        // 偏低（1.86 / 5.71），会把 g5~g7 这类带轮廓的残缺帧误放行。
        if (largestSeed >= 0) {
            // 围绕最大连通块做局部纹理统计：同块内种子邻域采样（整块重心附近 5×5）
            // 更简单可靠的做法是统计「全部中性灰像素之间」的 4 邻域亮度差均值。
            var grad = 0L
            var pairs = 0
            for (y in 0 until r) {
                for (x in 0 until g) {
                    val i = y * g + x
                    if (!isGray[i]) continue
                    val a = lumOf(grid[i])
                    if (x < g - 1 && isGray[i + 1]) { grad += kotlin.math.abs(a - lumOf(grid[i + 1])); pairs++ }
                    if (y < r - 1 && isGray[i + g]) { grad += kotlin.math.abs(a - lumOf(grid[i + g])); pairs++ }
                }
            }
            if (pairs > 0 && grad.toDouble() / pairs >= 4.5) return false
        }
        return true
    }

    /** 单像素亮度（0.299R+0.587G+0.114B，快速近似） */
    private fun lumOf(p: Int): Int =
        (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000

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
        // **残缺帧（花屏）拦截**（2026-12-16 用户报「花屏缩略图仍在、要完整帧」）。
        //
        // 解码器交出「只刷了一半」的帧时，画面会出现一条或几条**竖向硬接缝**：
        // 接缝两侧的亮度阶跃巨大且贯穿整列，而正常剧照即便有高反差边缘，也只是
        // 局部物体轮廓，不会在整幅高度上保持同一条直线跳变。真机截图
        // （大明王朝 S01E01~E10）就是这种：红色帷幔被竖向切成错位条带。
        //
        // 判据：缩到 32 列 × 18 行，统计相邻列的平均亮度差，若某列的差
        // 远超全图中位数（> 4 倍且 > 45 级），判为撕裂帧、直接拒收。
        // orderGate 拿到这张会按「解出但不可用」处理，换档重抽，绝不落盘固化。
        if (isTornFrame(bitmap) || hasBlankHalfTear(bitmap) || isHalfDarkFrame(bitmap)) return -1
        // 「黑底 + 一行字幕/台标」：亮度极值被那行字主导，后面的亮点占比、
        // 方差、中间调判据都可能放行，先用整幅暗像素占比一刀切掉（2026-12-14）。
        if (isSubtitleOnBlack(bitmap)) return -1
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

        // **一次性取回整块像素再采样**（2026-12-12 性能优化）。
        //
        // 原来是 `bitmap.getPixel(x, y)` 逐点读，32×32 就是 1024 次 JNI 调用；
        // 而每张缩略图**都要走一遍这个判决**（生成时、缓存命中时、手动重置时），
        // 是缩略图链路里最容易被忽略的一处固定开销。
        // 改成一次 getPixels 拿回整块、再在本地数组上按步长采样：
        // JNI 调用从 1024 次降到 1 次，判决逻辑与阈值完全不变。
        //
        // 取像素失败（位图已 recycle / 硬件位图不允许整块读）时退回逐点读：
        // 宁可慢一点，也不能因为读不到就误判成「黑场」把好图丢掉。
        val regionW = (endX - startX).coerceAtLeast(1)
        val regionH = (endY - startY).coerceAtLeast(1)
        val block = IntArray(regionW * regionH)
        val blockOk = runCatching {
            bitmap.getPixels(block, 0, regionW, startX, startY, regionW, regionH)
        }.isSuccess

        var bright = 0
        var white = 0
        var total = 0
        var sum = 0L
        var sumSq = 0L
        if (blockOk) {
            var ry = 0
            while (ry < regionH) {
                val rowBase = ry * regionW
                var rx = 0
                while (rx < regionW) {
                    val p = block[rowBase + rx]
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
                    rx += stepX
                }
                ry += stepY
            }
        } else {
            // 兜底：逐点读（老路径，慢但结果一致）
            var y = startY
            while (y < endY) {
                var x = startX
                while (x < endX) {
                    val p = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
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
        // **白占比与过曝两条判据只对横屏生效**（2026-12-11 真机修复）。
        //
        // 真机数据：三条竖屏录屏 score=-1、mean=231~247、range=197~206。
        // 画面是「白底 + 深色文字」（桌面、文件列表）：
        //   · white >= 78% 必然命中（白底本来就超过 78% 白像素）；
        //   · mean >= 200 && variance < 2000 也命中（整体离散度确实低）。
        // 这两条本来是为「电影白闪 / 淡出到白场」设计的（那种画面没有内容），
        // 却把白底带文字的竖屏录屏一起判死 → 录屏永远只剩胶片图标。
        // 竖屏改用 range 兜底：range 足够大就说明有明暗层次，属于有内容的画面。
        val wide = w >= h
        if (wide && white * 100 >= total * 78) return -1
        val mean = (sum / total).toInt()
        val variance = (sumSq / total - mean.toLong() * mean).toInt()
        // **暗场景不能一刀切**（2026-12-12，「现在不是出轨的问题」E02/E05 反复出图）。
        //
        // 判据原来是「variance < 120 就丢弃」。真机：同目录 8 集里恰好 2 集始终没有封面，
        // 日志显示它们抽帧**成功**（`片段取帧成功`）却始终不落盘 —— 因为开场是**夜戏**：
        // 全图很暗（mean 20~30）、像素集中在低亮度区间，方差天然就低，
        // 于是被判成黑场丢掉；下次冷启动再抽一遍，还是同一张暗帧，再丢 —— 无限循环。
        // 用户看到的就是「这集每次进来都在重新出图，但永远出不来」。
        //
        // 现在补一条出口：**亮度低但明暗层次够（有内容）就留下**。
        // 「真黑场」的特征是没有层次（range 极小），与此有量级差异。
        if (variance < 120) {
            // 暗场景的救回线：均值低说明整体暗，但**画面里得有层次**。
            //
            // **不能只看 range**（2026-12-12 用户报「本地大视频很多黑缩略图」后收紧）。
            // range 是「最亮 - 最暗」的极值差，对噪点与字幕极其敏感：
            // 一张本该判死的黑场，只要有一行白字幕、或编码噪点跨了 40 级，
            // range 就能过线 → 这张黑图被当成「有层次的暗场景」落盘缓存，
            // 之后每次进目录都显示它。大文件尤其容易命中（4K 10bit 的暗部
            // 噪点跨度本来就比小文件大）。
            //
            // 真正区分「夜戏」与「黑场」的是**中间调像素的占比**：
            //   · 夜戏：暗部之外有相当一部分像素落在 30~120（人物轮廓、灯光、天空）
            //   · 黑场：绝大多数像素挤在 0~25，只有零星噪点/字幕越界
            // 所以要求「明显亮于暗部的像素」占比够高，才认定有内容。
            // 一次扫描同时收集：极值差、中间调占比
            var lo = 255
            var hi = 0
            var midCount = 0     // 30 <= luma < 160：中间调（有内容的证据）
            if (blockOk) {
                var ry = 0
                while (ry < regionH) {
                    val rowBase = ry * regionW
                    var rx = 0
                    while (rx < regionW) {
                        val p = block[rowBase + rx]
                        val l = (
                            ((p shr 16) and 0xFF) * 299 +
                                ((p shr 8) and 0xFF) * 587 +
                                (p and 0xFF) * 114
                            ) / 1000
                        if (l < lo) lo = l
                        if (l > hi) hi = l
                        if (l >= 30 && l < 160) midCount++
                        rx += stepX
                    }
                    ry += stepY
                }
            } else {
                var y = startY
                while (y < endY) {
                    var x = startX
                    while (x < endX) {
                        val p = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
                        val l = (
                            ((p shr 16) and 0xFF) * 299 +
                                ((p shr 8) and 0xFF) * 587 +
                                (p and 0xFF) * 114
                            ) / 1000
                        if (l < lo) lo = l
                        if (l > hi) hi = l
                        if (l >= 30 && l < 160) midCount++
                        x += stepX
                    }
                    y += stepY
                }
            }
            val darkRange = hi - lo
            // 三条件同时满足才放行：整体暗 + 有明暗层次 + **中间调像素占比够高**。
            // 中间调占比 3% 是实测取的值：真夜戏通常在 8% 以上，
            // 纯黑场带字幕/噪点一般不到 2%。
            val midRatioOk = total > 0 && midCount * 100L >= total * 3L
            if (mean < 60 && darkRange >= 40 && midRatioOk) {
                // 有层次的暗画面：当作可用，分数给一个正数（示意「有内容」）
                return variance + 1
            }
            return -1
        }
        // 发亮的过曝帧：整体亮度很高、几乎没有细节（白闪前后、淡入淡出的白场）。
        // 只判「纯白」不够 —— 淡出到一半的画面只有七成像素是纯白，依然刺眼。
        // 有细节的亮场景（雪景、白墙+字幕）方差远大于 2000，不会被误杀。
        if (wide && mean >= 200 && variance < 2_000) return -1
        return variance
    }

    /**
     * 横向半黑帧：上半或下半整块近乎纯黑，另一半是正常画面（解码半帧 / 黑场+画面）。
     *
     * 与 [hasBlankHalfTear]（左右半帧）互补：用户截图里的半黑封面是「上半全黑、
     * 下半是暗色画面」，既过不了竖向接缝判据，亮度均值又被下半拉高而逃过普通黑场判据。
     * 2.35:1 信箱黑边只占约 1/16 高度，不会让整半幅（4 行）均值低于阈值，不会误杀。
     */
    private fun isHalfDarkFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return false
        val cols = 16
        val rows = 8
        val px = IntArray(cols * rows)
        val ok = runCatching {
            val small = Bitmap.createScaledBitmap(bitmap, cols, rows, false)
            small.getPixels(px, 0, cols, 0, 0, cols, rows)
            if (small !== bitmap) runCatching { small.recycle() }
            true
        }.getOrDefault(false)
        if (!ok) return false
        fun stats(fromRow: Int, toRow: Int): Pair<Int, Int> {
            var sum = 0
            var lo = 255
            var hi = 0
            var count = 0
            for (y in fromRow until toRow) {
                for (x in 0 until cols) {
                    val p = px[y * cols + x]
                    val l = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    sum += l
                    if (l < lo) lo = l
                    if (l > hi) hi = l
                    count++
                }
            }
            return (sum / count.coerceAtLeast(1)) to (hi - lo)
        }
        val top = stats(0, rows / 2)
        val bottom = stats(rows / 2, rows)
        return (top.first < 28 && top.second < 35 && bottom.first > 45) ||
            (bottom.first < 28 && bottom.second < 35 && top.first > 45)
    }

    /**
     * **只认「平」**：判断一张已落盘的封面是否属于历史坏缓存。
     *
     * 与 [isNearlyBlank] / [isUnusableFrame] 的区别是判据宽得多，原因见
     * loadSlow 里缓存复查那段注释：生成时判空是为了「换一帧再试」，
     * 缓存复查只是为了「清掉真正的坏图」，宽松才不会把好图一次次删掉重做。
     *
     * 判据：16×9 缩略采样后 range < 6（整张几乎没有明暗起伏）。
     * 不用 mean —— 夜景、夜戏、HDR 片源本来就暗，实测大量正常封面 mean 在 10~30。
     */
    private fun isFlatOrBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        // 字幕黑图固化后的清缓存判定：与生成时同一套窄判据，
        // 只清「满屏全黑 + 一行字」的历史坏图，正常夜戏不受影响（2026-12-14）。
        if (isSubtitleOnBlack(bitmap)) return true
        var lo = 255
        var hi = 0
        var count = 0
        // **直接按步长在原件上抽样，不再 createScaledBitmap**（2026-12-13）。
        //
        // 原来为了缩到 16×9 先新建一张缩略位图：一次分配 + 一次双线性采样，
        // 而这张图**用完就扔**。它跑在「磁盘缓存命中」这条最高频的路径上
        // （每次冷启动、每次进目录，每一张卡都要过一遍），
        // 单张多花的是几百微秒到几毫秒，一屏二十张就积成可见的延迟 ——
        // 正是用户说的「感觉出图变慢了」。
        //
        // 现在按 1/16 的网格直接读原图（getPixel 命中位图内部缓存，不分配内存），
        // 判据完全等价（只要采样点覆盖整张图就够判 range），零分配。
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 9).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = bitmap.getPixel(x, y)
                val l = (((p shr 16) and 0xFF) * 299 +
                    ((p shr 8) and 0xFF) * 587 +
                    (p and 0xFF) * 114) / 1000
                if (l < lo) lo = l
                if (l > hi) hi = l
                count++
                x += stepX
            }
            y += stepY
        }
        if (count <= 0) return false
        // **只拦「纯色」这一档**（2026-13 回调）。
        //
        // 曾经试过把这里也换成 isUnusableFrame 来清掉「黑底 + 一行白字」的片头封面，
        // 但那条判据对缓存复查太严：cache 里的图是 8bit JPEG、尺寸被压到 640px，
        // 暗部噪点被压缩抹平后 range 常常掉到 30~40，正常夜戏会被判废，
        // 于是每次冷启动都要删缓存重抽 —— 用户看到的是「明明有图，每次开 App 又转一遍」。
        //
        // 所以这里维持「只认纯色」，另开一条专门针对「黑底白字片头」的窄判据（下面）。
        if ((hi - lo) < 6) return true
        // 窄判据：整体很黑（mean 低）且层次很少（range 不大）。
        // 「黑底 + 一行白字 logo」的 range 通常在 40~60（那行字很亮、面积很小，
        // 16×9 抽样能采到但拉不开整体跨度）；真正的夜景/暗场 range 会更大，
        // 或者 mean 更高。两个条件同时满足才判废，误杀概率低。
        val mean = (lo + hi) / 2
        return mean < 40 && (hi - lo) < 60
    }

    /** 这一帧是否不能当封面（黑场 / 白闪 / 纯色） */
    private fun isUnusableFrame(bitmap: Bitmap): Boolean = frameScore(bitmap) < 0

    /**
     * 给 native 挑帧回调用的判帧入口。
     *
     * 与展示/落盘走**同一个** [frameScore]，不另立一套标准 —— 否则会出现
     * native 觉得「达标」提前收工、Kotlin 这边又判无画面，白解一遍还要换档重抽。
     */
    internal fun judgeFrame(bitmap: Bitmap): Int {
        val score = frameScore(bitmap)
        if (score < 0) {
            // 诊断（release 可见）：判废到底卡在哪一条规则。
            // 真机只见「候选帧被 Kotlin 判废 score=744.6」却不知原因 ——
            // 高分帧被否往往意味着某条拦截规则误伤正常画面，ffmpeg 一直扫到预算上限。
            val why = frameRejectReason(bitmap)
            Log.w(TAG, "judgeFrame 判废($why) ${bitmap.width}x${bitmap.height}")
        }
        return score
    }

    /** 诊断用：返回 frameScore 判负的规则名（正常返回空串）。 */
    private fun frameRejectReason(bitmap: Bitmap): String {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return "尺寸无效"
        if (hasVerticalTear(bitmap)) return "竖向撕裂"
        if (hasLargeGrayPatch(bitmap)) return "大块中性灰"
        if (hasBlankHalfTear(bitmap)) return "半帧空白接缝"
        if (isHalfDarkFrame(bitmap)) return "半黑帧"
        if (isSubtitleOnBlack(bitmap)) return "黑底字幕"
        // 亮度/方差判据复算（与 frameScore 同口径）
        val startX = w / 10
        val endX = (w - startX).coerceAtLeast(startX + 1)
        val startY = h / 10
        val endY = (h - startY).coerceAtLeast(startY + 1)
        val stepX = ((endX - startX) / 32).coerceAtLeast(1)
        val stepY = ((endY - startY) / 32).coerceAtLeast(1)
        var bright = 0; var white = 0; var total = 0
        var sum = 0L; var sumSq = 0L
        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                val p = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
                val l = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                if (l > 40) bright++
                if (l > 240) white++
                sum += l; sumSq += l.toLong() * l; total++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return "无采样"
        if (bright * 1000L < total * 3L) return "黑场(亮点不足)"
        val wide = w >= h
        if (wide && white * 100 >= total * 78) return "白闪"
        val mean = (sum / total).toInt()
        val variance = (sumSq / total - mean.toLong() * mean).toInt()
        if (variance < 120) return "低方差(mean=$mean var=$variance)"
        if (wide && mean >= 200 && variance < 2_000) return "过曝(mean=$mean var=$variance)"
        return "未知(mean=$mean var=$variance)"
    }

    /**
     * 画面指纹：给「重置缩略图」判断新图是否与旧图真的不同。
     *
     * 缩到 8×8 逐像素保存亮度，而不是直接做精确哈希。
     *
     * **为什么必须是带容差的比较**（2026-12-15 修复「显示已换、画面没变」）：
     * 旧图经常来自磁盘缓存（有损 JPEG 解码），新图是现解码的原始帧；即便完全是
     * 同一帧，两次解码的像素也会有 ±1~2 的压缩误差。旧的精确 FNV 哈希对任意
     * 一个像素差异都会改变结果，于是同一帧被判成「已换一帧画面」，界面弹出
     * 成功提示却换上同一张图。这里改为保留 8×8 亮度矩阵，由 [frameChanged]
     * 按平均亮度差与显著差异点数判断。
     */
    private fun frameSignature(bitmap: Bitmap): IntArray {
        val small = runCatching { Bitmap.createScaledBitmap(bitmap, 8, 8, false) }.getOrNull()
            ?: return IntArray(64) { ((bitmap.width + it) * 31 + bitmap.height) and 0xFF }
        val out = IntArray(64)
        runCatching {
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val p = small.getPixel(x, y)
                    out[y * 8 + x] = (((p shr 16) and 0xFF) * 299 +
                        ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                }
            }
        }
        if (small !== bitmap) runCatching { small.recycle() }
        return out
    }

    /**
     * 两张 8×8 亮度指纹是否应视为不同画面（纯函数，便于单测）。
     *
     * 8×8 下采样后同一帧经 JPEG 重压的平均亮度差通常 < 2；换镜头/换场景时
     * 平均差远大于 6。取「平均差 ≥ 6 或 ≥ 14 个格点差 ≥ 16」为不同，
     * 同时兼顾整体色调突变与局部主体变化。
     */
    internal fun frameChanged(old: IntArray, now: IntArray): Boolean {
        if (old.size != now.size) return true
        if (old.isEmpty()) return false
        var sumAbs = 0
        var big = 0
        for (i in old.indices) {
            val d = kotlin.math.abs(old[i] - now[i])
            sumAbs += d
            if (d >= 16) big++
        }
        return sumAbs.toDouble() / old.size >= 6.0 || big >= 14
    }


    /**
     * 抽样平均亮度（0~255），16×16 个采样点。
     *
     * **一次性取整块像素再采样**（2026-12-12，与 [frameScore] 同一处优化）：
     * 原实现逐点 `getPixel`，256 次 JNI 调用；改成一次 `getPixels`。
     * 结果完全一致，只是少了 255 次跨越 JNI 边界的开销。
     */
    private fun averageLuma(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var sum = 0L
        var count = 0

        val block = IntArray(w * h)
        if (runCatching { bitmap.getPixels(block, 0, w, 0, 0, w, h) }.isSuccess) {
            var y = 0
            while (y < h) {
                val base = y * w
                var x = 0
                while (x < w) {
                    val c = block[base + x]
                    sum += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                    count++
                    x += stepX
                }
                y += stepY
            }
        } else {
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val c = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
                    sum += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                    count++
                    x += stepX
                }
                y += stepY
            }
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
     * 选择页的只读系统封面兜底：不查自己的磁盘缓存、不抽帧、不写判死标记。
     *
     * 选择页用 allowGenerate=false 避免批量起抽帧，只读 cache/thumbs 里的磁盘缓存。
     * 隐藏 / .nomedia 视频的缓存会随「关闭显示隐藏视频」「保存指定扫描范围」后的
     * 清缓存或 LRU 淘汰一起消失，之后进选择页就只剩占位图标（用户报「隐藏视频
     * 没有缩略图」）。这里按真实文件路径直接向系统要一张，只要文件还在就有封面。
     */
    fun systemThumb(context: Context, item: VideoItem): Bitmap? {
        val path = item.localPath?.takeIf { it.isNotBlank() } ?: return null
        val key = keyOf(item)
        // 优先命中已有磁盘缓存（与列表页同一份），避免每次进选择页都重新向系统取帧
        cached(context, item)?.let { return it }
        memory.get(key)?.let { return it }
        // 与列表页同策略：先取系统图，只有隐藏视频判为黑帧时才自抽帧（慢路径），
        // 不让所有隐藏视频都走自抽帧拖慢选择页；结果只进内存 LRU，不落盘。
        val sys = systemThumbnailByPath(context, path, MAX_WIDTH_LOCAL)
            ?: systemThumbnailByFile(path, MAX_WIDTH_LOCAL)
        val sysCrop = sys?.let { cropCover16x9(it) }
        val bmp = if (isHiddenLocalItem(item)) {
            if (sysCrop != null && !isUnusableFrame(sysCrop)) sysCrop
            else localFrameFor(context, item, MAX_WIDTH_LOCAL)
        } else sysCrop
            ?: return null
        // 写回内存 LRU：选择页来回滚动时不必反复调用系统解码器（IO 开销集中在首次）
        memory.put(key, bmp)
        return bmp
    }

    /** 隐藏 / .nomedia 视频不在 MediaStore 中，直接按真实文件路径向系统取缩略图 */
    private fun systemThumbnailByFile(path: String, maxWidth: Int): Bitmap? {
        val bitmap = runCatching {
            @Suppress("DEPRECATION")
            android.media.ThumbnailUtils.createVideoThumbnail(
                path,
                MediaStore.Video.Thumbnails.MINI_KIND,
            )
        }.getOrNull() ?: return null
        return if (bitmap.width > maxWidth) {
            runCatching {
                Bitmap.createScaledBitmap(
                    bitmap,
                    maxWidth,
                    (bitmap.height * (maxWidth.toFloat() / bitmap.width)).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== bitmap) bitmap.recycle() }
            }.getOrDefault(bitmap)
        } else bitmap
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
    /**
     * 「黑底 + 一行字幕 / 台标」专项判定（2026-12-14 用户报「带一行字幕的黑图」）。
     *
     * 背景：一行白字幕会把 range 拉到 200+、把 mean 抬到 10~25，于是
     * [isNearlyBlank] 的 `range<12 || mean<8` 与 [frameScore] 的暗场放行
     * （中间调占比≥3%）都可能放行，黑图被固化成封面。
     * 极值/均值都被那一行字主导，必须改看**整幅画面里暗像素的占比**：
     * 真黑底画面 90%+ 的像素 luma<25，字幕再亮也只占很小一块；
     * 真·暗场景（夜戏）则有相当比例的中间调（30~120）铺满画面。
     *
     * 判据（在 16×9 缩略图上）：luma<25 的像素占比 ≥ 0.88 且
     * 中间调(25~140)占比 < 0.10 → 判为「字幕黑图」。
     * 只用占比、不用极值，字幕完全无法突破。为避免误杀极暗但均匀的夜戏，
     * 额外要求「亮像素(>140)占比 < 0.08」——夜戏即便暗也不会满屏找不到一块中间调。
     */
    private fun isSubtitleOnBlack(bitmap: Bitmap): Boolean {
        val small = runCatching { Bitmap.createScaledBitmap(bitmap, 16, 9, false) }.getOrNull()
            ?: return false
        var dark = 0
        var mid = 0
        var bright = 0
        var total = 0
        runCatching {
            for (y in 0 until small.height) {
                for (x in 0 until small.width) {
                    val p = small.getPixel(x, y)
                    val l = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    when {
                        l < 25 -> dark++
                        l < 140 -> mid++
                        else -> bright++
                    }
                    total++
                }
            }
        }
        if (small !== bitmap) runCatching { small.recycle() }
        if (total <= 0) return false
        return dark * 100 >= total * 88 && mid * 100 < total * 10 && bright * 100 < total * 8
    }

    private fun isNearlyBlank(bitmap: Bitmap): Boolean {
        // 字幕黑图优先级最高：一行字幕能把 range/mean 都抬过现有阈值
        if (isSubtitleOnBlack(bitmap)) return true
        val small = runCatching { Bitmap.createScaledBitmap(bitmap, 16, 9, false) }.getOrNull() ?: return false
        var min = 255
        var max = 0
        var count = 0
        var sum = 0L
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
        // **暗场景不再一律判空**（2026-12-12，与 frameScore 的暗场放行配套）。
        // 原来 `range < 12 || mean < 20`：夜戏开场（mean 15~19、range 30~50）
        // 会因 mean<20 被判成空白帧丢弃 —— 与 frameScore 的方差判据叠加，
        // 把「现在不是出轨的问题」E02/E05 这类暗开场片永久卡在「反复出图」。
        //
        // **但只看 range 又太松了**（2026-12-12 用户报「本地大视频很多黑缩略图」）。
        // 这里先缩到 16×9 再采样，总共只有 144 个点：一张本该判死的黑图，
        // 只要**任意一个点**偏亮（字幕、噪点、片头 logo 的一角），
        // 极值差 range 就能轻松超过 12，于是被当成「有层次」放行，
        // 然后落盘缓存 —— 之后每次进目录都显示这张黑图。
        // 大文件更容易命中：4K 10bit 暗部噪点的动态范围比小文件宽得多。
        //
        // 补一条**平均亮度下限**：mean < 8 意味着整屏几乎全黑
        // （真夜戏实测在 15~19，留了一倍的余量，不会被误杀）。
        // 这样「全黑 + 一个亮点」和「夜戏」才分得开。
        return range < 12 || mean < 8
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
            // isExternalStorageManager 是 API 30 才有的；minSdk 24 的机器上
            // 直接调用会走 runCatching 的异常路径（每次抽帧都白抛一次 NoSuchMethodError）。
            // 加 SDK 判断从源头避免，lint 的 NewApi 告警也随之消除。
            val allFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { android.os.Environment.isExternalStorageManager() }
                    .getOrDefault(false)
            } else false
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
        /** true 优先按最近帧（OPTION_CLOSEST）解码，用于短片手动换图 */
        exact: Boolean = false,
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
            val primaryOption = if (exact) {
                android.media.MediaMetadataRetriever.OPTION_CLOSEST
            } else {
                android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            }
            // **自动路径绝不回退到 OPTION_CLOSEST**（2026-12-16 用户要求
            // 「出图至少应该是完整的帧，否则会出现画面花屏」）。
            //
            // OPTION_CLOSEST 要的是「这个时刻的**精确帧**」——它不是关键帧，
            // 解码器必须先把前面的 I 帧解出来、再顺着参考链逐帧解到它。
            // 而缩略图链路是在**无播放状态**下临时起一个解码器、只喂一小段数据，
            // 参考链经常凑不全，于是输出一张**缺参考块的残缺帧**：
            // 大片灰绿块、人物边缘糊成一片、整体像蒙了层雾 ——
            // 用户看到的「残影」「花屏」主要就是这条路径产生的。
            //
            // 关键帧（OPTION_CLOSEST_SYNC）是自包含的，单帧即可完整解码，
            // 从原理上不可能花屏。宁可这张图晚一两百毫秒、或换一个时间点重取，
            // 也不能交出一张残缺画面 —— 因为残缺图会被写进磁盘缓存，
            // 之后每次进目录都显示它（这正是「反复出图也修不好」的由来）。
            //
            // exact=true 只用于「短片手动换图」，那条路径用户明确要精确时刻，
            // 且失败时会退回 SYNC，行为保留。
            val fallbackOption = android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            frame = runCatching {
                scaledFrameAt(retriever, timeUs, primaryOption, maxWidth)
            }.onFailure { diag("$kind frame ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
            if (frame == null && exact) {
                // 只有 exact 才回退（且目标仍是关键帧，不会花屏）：
                // 精确帧解不出来时至少给一张完整画面，而不是留空。
                frame = runCatching {
                    scaledFrameAt(retriever, timeUs, fallbackOption, maxWidth)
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
        // 短片（<2 分钟）换档统一走「按可用档数均分取中点」：
        // 原来所有 variant>0 都用 `min(30s×variant, 片长/2)`，5 秒视频全部压成 2.5 秒，
        // 加上候选点 + 偏移后全部落到 duration，几档实际取的是同一画面 ——
        // 这就是「5 秒视频重置只换过一次」在取帧侧的第二层原因。
        val shortTarget = if (variant > 0 && duration > 0L && duration < 120_000L) {
            variantTargetFor(
                duration,
                variant,
                slots = effectiveVariantCount(duration),
            )
        } else null
        // 重置后把候选点整体后移，确保每次换到不同画面；上限片长一半，防止越界
        //
        // **时长未知时不能用偏移**（2026-12-09 修正）：新录/新拷的本地文件常常还没
        // 写进 `.dur`，`duration` 为 0，原来的 `if (variant > 0 && duration > 0L)`
        // 会让 offset 恒为 0 —— 用户点「重置缩略图」每次都取同一批时间点，画面纹丝不动，
        // 看着就像按钮坏了。这种情况改为「按档位递增固定的绝对时间点」：
        //   variant 1 → 从 30s 起取，2 → 60s，…… 至少能换到不同位置。
        val offset = when {
            variant <= 0 -> 0L
            shortTarget != null -> 0L
            duration > 0L -> minOf(30_000L * variant, duration / 2)
            else -> 30_000L * variant
        }
        val candidates = LinkedHashSet<Long>()
        if (duration > 0L) {
            if (shortTarget != null) {
                // 先取该档均分中点；失败再在附近 ±300ms 兜底，仍不跨出本档区段
                candidates += shortTarget
                candidates += (shortTarget + 300L).coerceIn(0L, (duration - 60L).coerceAtLeast(0L))
                candidates += (shortTarget - 300L).coerceAtLeast(0L)
            } else {
                candidates += (duration / 10).coerceIn(300L, minOf(10_000L, duration))
                candidates += (duration / 3).coerceAtLeast(0L)
                candidates += (duration * 2 / 3).coerceAtLeast(0L)
            }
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
            // 短片换档要求精确帧：很多几秒视频只有一个关键帧（GOP 很长），
            // OPTION_CLOSEST_SYNC 无论请求几秒都回到 0 秒那张；短片解码一帧成本很低，
            // 直接用 OPTION_CLOSEST 才能真的换画面。
            val frame = localFrameAt(
                context, item, ms * 1_000L, maxWidth, diag,
                exact = shortTarget != null,
            ) ?: continue
            // **判据用 isUnusableFrame 而不是 isNearlyBlank**（2026-12-12 用户报
            // 「本地大视频很多黑缩略图」）。
            //
            // isNearlyBlank 只判 `range<12 || mean<8`，对「整屏很暗但有噪点」的帧
            // 一律放行 —— mean=15~25、range 被噪点拉到 20+ 的暗帧就这样进了缓存，
            // 用户看到的就是一张黑图，而且**下次进目录直接读缓存，永远换不掉**。
            // 大文件尤其容易命中：4K 10bit 的暗部噪点跨度比小文件宽得多。
            //
            // isUnusableFrame 走 frameScore，除了黑场还会拒绝「纯色/雾面」，
            // 并且内部有暗场放行（mean<60 但 range≥40 且中间调≥3% 时算通过），
            // 真夜戏不会被误杀。不合格就落到下一个候选点，最多试三个位置。
            if (!isUnusableFrame(frame)) {
                Log.i(TAG, "本地抽帧生成封面 位置=${ms}ms")
                // 判空之后才裁成卡片比例，理由同上（竖屏画面的内容可能只在顶部）
                return cropCover16x9(frame)
            }
            Log.d(TAG, "本地抽帧候选不合格，换下一个点 ${ms}ms")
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
        // 已有图就跳过（双后缀探测：新图 .webp、存量 .jpg）
        if (existingThumbFile(app, key) != null) return@withContext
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

    /**
     * 磁盘缓存里是否已有这张封面。
     *
     * 给卡片当「有没有图」的同步判据用（不做解码，只 stat + 读文件头）：
     * 有的话卡片不该退回占位图标，即便位图暂时被内存 LRU 淘汰了。
     * 读取量与一次 stat + 几十字节头部解析，主线程可接受。
     */
    fun diskCached(context: Context, item: VideoItem): Boolean {
        if (item.source == MediaSource.STREAM) return false
        val key = keyOf(item)
        if (memory.get(key) != null) return true
        val f = existingThumbFile(context, key) ?: return false
        return true
    }

    private fun decodeSampled(file: File, maxWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            // **必须 ARGB_8888**（2026-12-15 用户反馈「雾蒙蒙的缩略图」）：
            // RGB_565 每像素仅 16 位、绿色通道只有 6 位，暗部与渐变会被量化成色带，
            // 放大到卡片尺寸后整体发灰、像蒙了一层雾 —— 用户看到的就是这个效果。
            // 用 8888 后色彩与对比度与片源一致；缩略图本身只有 640×360，
            // 内存代价（约 900KB/张）与视觉收益相比完全值得。
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    /**
     * 把位图压成 WebP 落盘（与 [THUMB_EXT]=.webp 后缀一致），不参与调用方时序。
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
                        bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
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
    // **缩略图改用 WebP 落盘**（2026-12-16，用户问「有没有性价比更高的方案」）。
    //
    // 实测同一张 512x288 影片画面（暗场 + 高光 + 细节）：
    //   JPEG q88  19.8 KB
    //   WebP q85  12.9 KB   ← 省 35%，画质肉眼无差
    //   WebP q88  17.7 KB   ← 省 11%
    // 缓存上限固定 200MB 时，单张体积降三分之一就意味着**能多存 50% 的集数**，
    // 这对整季剧库是实打实的收益；而且解码 WebP 的开销只比 JPEG 高一点，
    // 在 512px 这个尺寸上完全感知不到。
    //
    // **不必同时支持两种后缀**（回答用户的疑问）：文件名本身带后缀，
    // 读的时候按「.webp 优先、.jpg 兜底」探测一次即可 ——
    // 旧缓存（v9 的 .jpg）继续照常命中，新生成的写 .webp，
    // 于是**零迁移成本**：不升 CACHE_VERSION、不删任何旧图、也不会出现「全部重抽」。
    private const val THUMB_EXT = "webp"

    /** 旧缓存的后缀（只读，不再写入）：存量图仍要能显示 */
    private const val LEGACY_THUMB_EXT = "jpg"

    /**
     * **原子里落盘缩略图**（2026-12-16 深度审计补上）。
     *
     * 原来所有写入点都是「直接写目标文件」，这在缩略图这条链路上有两个真实风险：
     *
     *  ① **写一半被杀**：落盘发生在后台协程里，用户在压缩过程中退出 App、
     *     或系统回收进程，磁盘上就留下一个**只有半截数据的 .webp**。
     *     下次进目录时 existingThumbFile 只判长度 > 0 就当成有效缓存，
     *     解码出来是**下半截灰块、上半截画面**—— 这正是用户说的「残影 / 花屏」
     *     的另一个来源，而且**重置也不会好**，因为新写的那张同样可能被打断。
     *
     *  ② **并发互相覆盖**：同一 key 可能有两个任务在写（预热与卡片 load 撞车），
     *     两个 FileOutputStream 同时截断同一个文件，内容会交错成一段乱流。
     *
     * 做法是先写 <name>.tmp 再 renameTo 到目标 —— 改名在同一分区上是原子的，
     * 目标文件要么是「上一版的完整图」，要么是「这一版的完整图」，不会出现中间态。
     * 失败时删掉临时文件，目标保持不变。
     */
    private fun writeThumbAtomically(dst: File, bitmap: Bitmap, quality: Int): Boolean {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        val written = runCatching {
            dst.parentFile?.mkdirs()
            tmp.delete()
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
            }
        }.getOrDefault(false)
        if (!written) {
            runCatching { tmp.delete() }
            return false
        }
        // renameTo 在 POSIX 上是原子的 replace，不存在「半截目标」。
        val renamed = runCatching { tmp.renameTo(dst) }.getOrDefault(false)
        if (renamed) return true
        // 少数情况（部分 FAT / 外置存储）rename 会因目标已存在而失败：
        // 退回「删了再改名」，仍比直接写目标安全得多。
        dst.delete()
        val retried = runCatching { tmp.renameTo(dst) }.getOrDefault(false)
        if (!retried) runCatching { tmp.delete() }
        return retried
    }

    private fun cachedFile(context: Context, key: String): File =
        File(cacheDir(context), "$key.$CACHE_VERSION.$THUMB_EXT")

    /**
     * 找到这张图**实际存在**的缓存文件（新后缀优先，旧后缀兜底）。
     *
     * 返回 null 表示这张还没有图；调用方据此决定「命中解码」还是「走冷路径生成」。
     * 只多一次 exists()（一次 stat，微秒级），换来旧缓存零迁移。
     */
    private fun existingThumbFile(context: Context, key: String): File? {
        val dir = cacheDir(context)
        val current = File(dir, "$key.$CACHE_VERSION.$THUMB_EXT")
        if (current.exists() && current.length() > 0L) return current
        val legacy = File(dir, "$key.$CACHE_VERSION.$LEGACY_THUMB_EXT")
        if (legacy.exists() && legacy.length() > 0L) return legacy
        return null
    }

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
                // 两代后缀都要认（2026-12-16）：漏了 .webp，将来真升版本时
                // 旧的 webp 会留下来，与新版本的图混在一起。
                if (name.endsWith(".$THUMB_EXT") || name.endsWith(".$LEGACY_THUMB_EXT") ||
                    name.startsWith(".nothumb") ||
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

    /** 网络条目的「免读」标记（连续多次抽不出画面后写入，见 [recordFailure]） */
    private fun hdrSkipMark(context: Context, item: VideoItem): File =
        File(cacheDir(context), "${keyOf(item)}.skipread")

    /**
     * 这条网络视频是否已被标记「抽不出画面、不要再读」。
     *
     * 只用于**省流量**：命中就直接返回 null，不发起任何服务端读取。
     * 带 [HDR_SKIP_TTL_MS] 有效期，过期自动作废并重新给一次机会；
     * 「重置缩略图」的 forceRefresh 会先删掉它（见 [allowRetry] 之外的 forceRefresh 分支）。
     */
    /**
     * 诊断用：这一条当前是否被「免读标记」拦着。
     *
     * 只给卡片超时的日志用 —— 那是「磁盘有图但界面不显示」时唯一能区分
     * 「后台已放弃」与「卡片等不及」的线索。
     */
    fun debugSkipRead(context: Context, item: VideoItem): Boolean = runCatching {
        skipReadMarked(context, item)
    }.getOrDefault(false)

    /**
     * 这张卡片的等待窗口到期时，后台是否仍在为它努力（2026-12-14）。
     *
     * 真原来窗口一到就无条件退出、之后 bumpItem 无人接收 —— 后台后来出图也白搭。
     * 现在只要后台还有在途任务/排队/冷却/免读到期定时器，卡片就再续一个窗口，
     * 直到图出来或后台真正放弃。终态由后台的免读标记负责，不会无限空转。
     */
    fun hasPendingWork(context: Context, item: VideoItem): Boolean {
        val key = keyOf(item)
        if (inflight.containsKey(key)) return true
        if (orderGate.isQueued(key)) return true
        if (skipWakeScheduled.contains(key)) return true
        thumbCooldownUntil[item.id]?.let { if (System.currentTimeMillis() < it) return true }
        retryCounts[key]?.let { if (it > 0) return true }
        return runCatching { skipReadMarked(context, item) }.getOrDefault(false)
    }

    private fun skipReadMarked(context: Context, item: VideoItem): Boolean {
        if (item.source == MediaSource.LOCAL) return false
        val f = hdrSkipMark(context, item)
        if (!f.exists()) return false
        if (System.currentTimeMillis() - f.lastModified() < HDR_SKIP_TTL_MS) return true
        runCatching { f.delete() }
        failCounts.remove(keyOf(item))
        retryCounts.remove(keyOf(item))
        Log.d(TAG, "免读标记已过期，重新尝试 ${item.title}")
        return false
    }

    /** 连续多少次抽不出画面后开始免读 */
    private const val HDR_SKIP_FAIL_THRESHOLD = 3

    /**
     * 免读标记有效期（1 小时）。
     *
     * 比老的 `.nothumb3`（一周）短得多 —— 它的目的只是「这一轮别反复烧流量」，
     * 不是宣告这个文件永远没图。服务端抖动、休眠这类偶发问题一小时内早已恢复。
     */
    private const val HDR_SKIP_TTL_MS = 60L * 60 * 1000

    /**
     * 标记是否仍然有效。
     *
     * 标记本身不带原因，「连续两次没取到」既可能是容器真的没有可用帧，也可能只是
     * 那两次网络抖动 / 服务端休眠。所以给它一周有效期：过期的标记自动作废并重新抽一次，
     * 避免一次偶发故障让某个视频**永久**只剩图标。
     */
    /**
     * 隐藏 / .nomedia 本地视频不在 MediaStore 中，系统取帧能力与普通本地视频不同；
     * 这类条目不落「永久取不出画面」的判死标记，也忽略旧的判死标记。
     */
    private fun isHiddenLocalItem(item: VideoItem): Boolean {
        if (item.source != MediaSource.LOCAL) return false
        val path = item.localPath?.takeIf { it.isNotBlank() } ?: return false
        if (HiddenScanPolicy.isHiddenPath(path)) return true
        val parent = File(path).parentFile ?: return false
        return HiddenScanPolicy.hasNomedia(parent)
    }

    private fun thumbMarkedDead(context: Context, item: VideoItem): Boolean {
        if (isHiddenLocalItem(item)) {
            val mark = noThumbMark(context, item)
            if (mark.exists()) runCatching { mark.delete() }
            unsupported.remove(item.id)
            failCounts.remove(keyOf(item))
            retryCounts.remove(keyOf(item))
            return false
        }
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
        // 对 5GB 的 x265 蓝光片源，31 秒里服务端稍慢、并发又有别的抢带宽，
        // 六次全超时是很平常的事 —— 结果就是用户看到的
        // **「生成几个图之后就不再新增了」**，而文件完全正常。
        //
        // 现在分两档：前 [MAX_QUIET_RETRIES] 次用短退避（快速补图），
        // 之后继续用**长退避**（30 秒起、递增到 2 分钟）慢慢磨。
        //
        // **不再有次数硬上限**（2026-12-14 用户「可以慢，但不能再也不出图」）：
        // 原来第 6 次起直接 return，这张卡再也不会被叫醒 —— 高码率片偶尔连续
        // 6 次撞上并发/解码忙很常见，结果就是「这一集永久占位」。现在超过慢档后
        // 维持 2 分钟封顶一直试；流量由 [HDR_SKIP_TTL_MS] 免读标记与冷却共同兜底，
        // 真取不出画面的文件也不会每 2.5 秒白读一遍。
        retryCounts[key] = n
        val delayMs = if (local) {
            3_000L * n.coerceAtMost(3)
        } else {
            // 与分轮超时配套：轮次间只等 1.5s / 3s，队列快速轮转，
            // 不再有 30s~2min 的漫长等待；超过 3 轮则由调用方不再排重试。
            1_500L * (extractRounds[key] ?: 1).coerceIn(1, 2)
        }
        workScope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (unsupported.contains(item.id) || thumbMarkedDead(context, item)) return@launch
            // **已经有图就不要再叫醒**（2026-12-16 深度审计，对应用户报的
            // 「对已出图的视频不要总是重复检查，出图后还反复出图修改」）。
            //
            // 这段延迟有 1.5 秒到 2 分钟，其间这张图**很可能已经被另一条路径出好了**
            // （预热链、并发的那一份 load、播放截帧）。原来这里无条件 bumpItem：
            //   · 卡片醒来 → load() → 磁盘命中 → 解码 → isNearlyBlank 复查
            //     一整轮纯浪费；
            //   · 更糟的是，复查若把这张图判成「偏暗/近纯色」，会**删掉好图重抽** ——
            //     用户看到的就是「明明有图，过一会儿又转圈重来、画面还换了」。
            //
            // 重试的本意是「还没图 → 再试一次」，有图了这一轮就自然失去意义。
            // 保留 original 的语义：没图才叫醒。
            if (memory.get(key) != null || existingThumbFile(context, key) != null) {
                Log.d(TAG, "已有图，跳过本次重试 ${item.title}")
                retryCounts.remove(key)
                return@launch
            }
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
        // （2026-12-05 01:11）—— 那一分钟 服务端或 Wi-Fi 出了状况，一批卡片同时读取超时，
        // 每个都被记成「这个文件取不出画面」，然后一周内不再尝试。用户看到的就是
        // 「历史 / 播放列表里有些视频始终没有缩略图」，而文件本身完全正常。
        //
        // 网络失败与文件本身无关：同一条目在家里有图、在弱 Wi-Fi 下没图。防雪崩交给
        // 重试上限（[MAX_QUIET_RETRIES]，退避间隔递增）就够了，不需要"永久判死"。
        if (item.source != MediaSource.LOCAL) {
            // **网络侧新增「免读标记」**（2026-12-12 用户要求：
            // 「hdr 这类确定出不了图的视频就不要浪费流量去读了」）。
            //
            // 与本地判死（.nothumb3）不同，这里的语义是**省流量**而不是"永不尝试"：
            // 同一张卡连续 3 次抽帧都失败（最典型的是 DV/HDR 片：解码器正常产帧，
            // 但画面是黑的，每次都要读 12~17MB 才能发现），之后再请求就**在读
            // 大片段之前直接返回 null**，只留占位图标，不再产生任何服务端流量。
            //
            // 2026-12-28 起改由 [extractRounds] 的三轮上限控制：最多三轮后停止生图，
            // 冷启动或队列清空后重新进入目录即恢复，不再写 1 小时免读标记把重试锁死。
            return
        }
        // 隐藏 / .nomedia 本地条目没有 MediaStore 系统封面可依赖，失败原因多为瞬时；
        // 不写入永久判死标记，交给后续重试或用户手动重来。
        if (isHiddenLocalItem(item)) return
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
        // knownSizes 是内存里的分辨率缓存，随进程结束自然消失；磁盘上的 `.wh`
        // 与封面一起清掉（见下面 keep 列表），否则清理后还会剩几十~几百字节的
        // 残留，占用数字降不到 0（用户反馈清完仍显示 1.9KB）。

        unsupported.clear()
        // 与「重置缩略图」同理：清缓存后必须清掉取帧失败冷却，否则 10 分钟内
        // load() 入口直接返回 null，卡片又在等定向通知，永久不出图。
        thumbCooldownUntil.clear()
        failCounts.clear()
        retryCounts.clear()
        wakeCounts.clear()
        queuedSkip.clear()
        extractRounds.clear()
        stalledItems.clear()
        reviveAttempts.clear()
        reviveJob?.cancel()
        reviveJob = null
        requestSeqs.clear()
        skipWakeScheduled.clear()
        deepFallbackUsed.clear()
        mp4ClipTried.clear()
        mp4ClipRebuilds.clear()
        mp4SparseTried.clear()
        avc3ClipItems.clear()
        keyCache.clear()
        durationFailed.clear()
        durationInflight.clear()
        cuesAbsCache.clear()
        // MP4 共享头缓存（时长/分辨率/抽帧三链共用）也要清，否则清缓存后
        // 三条链仍命中旧的文件头字节，moov 变了也不会重读。
        mp4HeadCache.clear()
        mp4HeadInflight.clear()
        // 正在跑的抽帧任务必须**先取消**再清表：只 clear() 不 cancel，后台那批任务
        // 还会继续对着 SMB 读（每张 2.5~4MB，一屏十几张就是十几兆）。用户看到的就是
        // 「点了清除，缩略图没出来，网速却跑满」——流量白花，图也拿不到。
        // cancel 之后 smbj 的阻塞读不一定立刻返回，但不会再排下一张、结果也不会再写回。
        // **后台预热链也必须取消**（2026-12-16 深度审计补上）。
        //
        // 预热链跑在独立协程里、且从上一轮起「换目录不再取消旧链」，
        // 于是这里若不显式取消，清缓存之后它还会继续抽帧并**重新写盘** ——
        // 用户点了「清除缓存」，几秒后图又回来了，看起来就像清除没生效。
        // 它同时也占着 orderGate 的槽位，不清会让新一轮预热一直排队。
        prefetchJobs.forEach { runCatching { it.cancel() } }
        prefetchJobs.clear()
        prefetchJob = null
        inflight.values.forEach { runCatching { it.cancel() } }
        // 正在跑 / 已完成的抽帧任务也要作废：只清内存位图是不够的，卡片重新 load 时
        // computeIfAbsent 会复用手里的旧 Deferred（结果多为清空前那一轮的超时 null），
        // 于是「清空缓存后再也不出图」。variants 同理，清空后应回到自动档取帧。
        inflight.clear()
        variants.clear()
        // played.txt 是「哪些网络视频播放过」的登记，不是缩略图缓存：
        // 它决定返回列表后要不要去服务端找同名封面。清除缩略图时不能顺手删掉，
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
            // 2026-12-28：`.wh`（分辨率记录，每份几十字节）也不保留 —— 之前保留它，
            // 用户清完缓存看到“缩略图缓存 1.9KB”清不掉（占用统计算上了它们）。这些
            // 分辨率本来就是详情页按需重读容器头即可恢复的元数据，和封面一起清干净。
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
        // **不在这里掺版本号**（2026-12-15）。
        //
        // 原本想用「键 + v2」让 RGB_565 生成的旧图失效，但代码里已有
        // [CACHE_VERSION]（v9）专管缓存失效，两套机制并存只会让人分不清谁生效。
        // 而升 CACHE_VERSION 的历史代价很明确（见它的 KDoc：v10 曾让整目录变空占位），
        // 旧图里坏掉的只是画质偏好，不是错误 —— 强行作废所有好图得不偿失。
        // 所以：沿用 v9，新抽的图按新参数（ARGB_8888、JPEG 88）落盘，
        // 旧图保留显示；用户想换某一张画质，用「重置缩略图」按需替换即可。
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
        // 恢复出来的图按当前格式落盘（.webp），不再写死 .jpg（2026-12-16）
        val dst = cachedFile(context, keyOfStable(restoredPath))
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
            // 两代后缀都要搬：存量是 .jpg、新图是 .webp（2026-12-16）
            "$from.$CACHE_VERSION.$THUMB_EXT" to "$to.$CACHE_VERSION.$THUMB_EXT",
            "$from.$CACHE_VERSION.$LEGACY_THUMB_EXT" to "$to.$CACHE_VERSION.$LEGACY_THUMB_EXT",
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
