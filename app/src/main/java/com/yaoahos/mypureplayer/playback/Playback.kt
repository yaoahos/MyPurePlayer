package com.yaoahos.mypureplayer.playback

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.yaoahos.mypureplayer.R
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.HistoryRepo
import com.yaoahos.mypureplayer.data.LocalVideoRepo
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.NetworkState
import com.yaoahos.mypureplayer.data.PlaybackProgressRepo
import com.yaoahos.mypureplayer.data.QueueRepo
import com.yaoahos.mypureplayer.data.ServerRepo
import com.yaoahos.mypureplayer.data.SettingsRepo
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbErrors
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.StreamRepo
import com.yaoahos.mypureplayer.data.SubtitleFile
import com.yaoahos.mypureplayer.data.SubtitleTrack
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.data.PlayerUiState
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.ui.FileLocation
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS
import com.yaoahos.mypureplayer.ui.components.Notice
import androidx.media3.extractor.DefaultExtractorsFactory
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * 全局播放控制器：一个 Media3 ExoPlayer 实例，贯穿整个应用生命周期。
 *
 * 播放列表 = [queue]，播放位置 = [state].queueIndex。
 * 打开任意视频时由界面层决定「同目录全部视频一起入队」，控制器本身只负责按队列播放。
 *
 * 投屏走独立的 DLNA / UPnP 链路（见 [DlnaRenderer]），不依赖 Media3 Cast 或 Google Play
 * 服务；播放内核就是 Jetpack Media3，UI 层（PlayerScreen 等）只消费这里的 StateFlow。
 */
object Playback {

    private const val TAG = "Playback"
    private const val HISTORY_TICK_MS = 30_000L

    /**
     * 起播后最多在地后台校正多少条队列条目的显示宽高。
     *
     * 每条要读一次文件元数据（约 20~50ms），只修当前这一条的话，切到下一集
     * 又会按旧快照先横一下。取 12 条与一屏可见量相当，再多就会和缩略图、
     * 起播本身抢 IO。
     */
    private const val QUEUE_SIZE_PROBE_LIMIT = 12
    /** 换片时应用的起点位置容差；偏差内不再补 seek */
    private const val START_TIME_TOLERANCE_MS = 2_000L
    /** 字幕外挂轨道的最小自定义 id，避开媒体内嵌轨道 id */
    private const val EXTERNAL_SUBTITLE_ID_BASE = 128

    /** cue 先于轨道选择到来时的占位轨道 id（负值不可能是真实轨道） */
    private const val PROVISIONAL_TRACK = -2

    /**
     * 进小窗后仍然认「刚才的自动暂停是误判」的时间窗。
     *
     * 只覆盖 onStop 与 onPictureInPictureModeChanged 的先后颠倒，取值不必大；
     * 太长会把「用户手动回列表后退、又马上点小窗」这种真实离场一起吞掉。
     */
    private const val PIP_PAUSE_GRACE_MS = 2_000L

    /**
     * 有视频轨但首帧迟迟不来时，最多再等这么久。
     *
     * 早先这里没有区分有没有视频轨，一律 1.2s 撤圈 —— 网络视频（SMB / HTTP）
     * 在 READY 之后解码出首帧常常要好几秒，于是出现用户描述的那一幕：
     * 「转圈只转一下，然后黑屏，等几秒画面才出来」。
     * 转圈时长必须覆盖到真正出画面为止，只有到这条硬上限才放弃等待。
     */
    private const val FIRST_FRAME_MAX_WAIT_MS = 12_000L

    /**
     * 暂停态起播（调字幕、开镜像后保持暂停）等首帧的上限。
     *
     * 这种起播不要求"开始播"，撤圈只认首帧回调；回调一旦丢失（Surface 复用，
     * 渲染器不会重发 RenderedFirstFrame），圈会一直挂到 12 秒。暂停态用户
     * 盯着静态画面，1.5 秒没出画面也已经能判断"不对劲"，不必等那么久。
     */
    private const val FIRST_FRAME_PAUSED_WAIT_MS = 1_500L

    /**
     * 播放中重新缓冲时，延迟这么久才把转圈画出来。
     *
     * seek 到未缓冲位置时 Media3 一定会走一次 STATE_BUFFERING，但网络/本地缓存
     * 往往两三百毫秒就恢复。立刻显示转圈就是「每次快进都闪一下圈」——
     * 延迟到这个阈值，短暂重缓冲根本不会上屏，真卡住了才提示。
     */
    private const val BUFFERING_UI_DELAY_MS = 400L

    /**
     * 静默重开窗口的上限。
     *
     * 换字幕 / 开镜像要重新 prepare 一次，SMB 片源上这一下要一两秒。这段时间
     * 不该出加载圈、也不该被当成"起播"。设上限只是兜底：正常在首帧回调里就关掉了，
     * 万一首帧一直不来（纯音频、解码异常），也不能永远压着缓冲提示。
     */
    private const val SILENT_RESTART_MAX_MS = 6_000L

    /**
     * 字幕延迟的合并窗口。
     *
     * 调延迟每点一下都要重写一份偏移字幕并重开媒体，连点五档就是五轮 prepare。
     * 把重开合并到"最后一次点击之后 320ms"：读数仍然是点一下变一下（手感不变），
     * 但底层只重开一次 —— 这就是「调字幕不再转圈/卡一下」的关键。
     * 320ms 取在"人手连点的间隔"与"等一下也不觉得迟"之间。
     */
    private const val SUB_SHIFT_DEBOUNCE_MS = 320L

    /**
     * 续播提示的门槛，两个条件满足其一即提示：
     *
     * 1. 绝对门槛 40 秒：长视频即使只看了很短的比例也提示，避免长片永远没通知；
     * 2. 比例门槛：进度达到片长的 25%，让几十秒的短视频也能提示。
     *
     * 比例门槛另设 10 秒片长下限 —— 总时长几秒的短片即使看完大半也不提示，
     * 否则点开一个 3 秒的小视频就弹「从 00:01 继续」，纯属噪音。
     *
     * 用户看两秒就退出去的情形很常见（点错了、跳着找片），所以比例与绝对门槛都要过，
     * 单靠任何一条都不够：只看绝对门槛则短视频永远没通知，只看比例则长视频漏通知。
     */
    private const val RESUME_HINT_MIN_MS = 40_000L
    private const val RESUME_HINT_RATIO = 0.25f
    private const val RESUME_HINT_MIN_DURATION_MS = 10_000L

    /** 首帧上屏后等这么久再截缩略图：跳过片头黑场、台标与开场字幕 */
    private const val THUMB_CAPTURE_DELAY_MS = 2_500L

    /**
     * 同一视频的重复起播请求在这个窗口内被丢弃。
     *
     * 比转场（300ms）略长：用户真实意图里的"再点一次"不会是 300ms 内的事，
     * 而连点全落在这个区间。
     */
    private const val PLAY_GUARD_MS = 700L
    /** 截到黑场（夜景/淡入）时补截一次的间隔 */
    private const val THUMB_RETRY_DELAY_MS = 6_000L

    private lateinit var app: Context
    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var attachedContainer: android.view.ViewGroup? = null
    private var attachedLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var lastAttachedWidth = 0
    private var lastAttachedHeight = 0

    /**
     * 设备当前的音频直通能力，与 [AppRenderersFactory] 交给 AudioSink 的是同一份判定。
     *
     * 用来在「视频详情」里说明当前音轨是位流直通还是解码成 PCM 输出 ——
     * 接没接功放、Atmos 能不能完整传出去，看这一行就知道。
     */
    private var audioCapabilities: androidx.media3.exoplayer.audio.AudioCapabilities? = null

    private var lastHistoryTick = 0L
    private var retriedNetwork = false
    private var localStrategy = 0

    /**
     * 在这个时刻之前不弹「已播放完毕」。
     *
     * 切换镜像会按当前位置重开媒体；停在片尾时重开会立刻再走一遍播完流程，
     * 于是同一条提示连弹两次，还会把镜像提示顶掉。
     */
    private var finishNoticeQuietUntil = 0L

    /**
     * 本次起播的首帧是否已经渲染。
     *
     * 只用于诊断与几何自检，**不再决定转圈的关闭时机**（见 [awaitingPlayStart]）。
     */
    private var firstFrameShown = false
    /**
     * 当前这块 Surface 上是否真的有画面（不只是"首帧回调来过"）。
     *
     * 与 [firstFrameShown] 分开维护：转屏/重建画面层会把 SurfaceControl 整个换掉，
     * 新 Surface 在收到新帧之前是一整片黑，但首帧回调可能不会再来（复用同一渲染器）。
     * 字幕层是普通 View、不依赖 Surface，若不跟着藏，就会「视频黑着、字幕先播」。
     */
    private var videoFrameLive = false
    /**
     * 本次起播是否还在等「真的开始播」。
     *
     * 转圈曾经在首帧那一刻就撤掉，但首帧只是第一张画面：音频轨起振、A/V 同步建立
     * 可能还要几秒（DTS/TrueHD 走扩展解码器、网络片源等首包时尤其明显）。
     * 那几秒里画面是冻住的、没有声音、也没有任何提示 —— 用户说的
     * 「转圈结束了还是要等几秒才能播放」就是这一段。
     *
     * 所以撤圈的条件改成「isPlaying 真的变 true（或位置真的开始前进）」，
     * 首帧只作为一个诊断节点。
     */
    private var awaitingPlayStart = false
    /** 首帧落地时刻：给「首帧后迟迟不播」的兜底计时用 */
    private var firstFrameAt = 0L
    /** 本轮起播的起点位置：位置真的越过它，才算"开始播了" */
    private var startBaselinePos = 0L
    /**
     * 起播后位置连续前进的次数（每次 200ms 轮询 +1）。
     *
     * 撤圈不能只认 [firstFrameShown]：`onRenderedFirstFrame` 只在渲染器 flush 后
     * 渲染**第一帧**时回调一次。退出播放页再进来、或复用已有 Surface 时这次回调
     * 可能不再来，于是「画面已经在播、圈一直转到 12 秒兜底」。位置时钟连续两次
     * 都在前进，说明解码与 A/V 同步真的在跑，是比回调更硬的事实。
     */
    private var playAdvanceStreak = 0
    /** 上一次轮询到的位置：用相邻两次的差分辨「自然播放」和「跳转」，-1 表示还没采过 */
    private var lastPolledPos = -1L
    /**
     * 换片窗口：`_state.item` 已换成新条目、但播放器还是上一条的媒体。
     *
     * 这段时间里 `player.currentPosition` 属于上一条，若被 [recordHistory] 读到，
     * 就会把上一条的位置记到新条目名下。见 [recordHistory] 开头的说明。
     */
    private var switchingItem = false
    /** 本轮起播是否已经做过「首帧后几何自检」，防止重建 → 首帧 → 重建的循环 */
    private var firstFrameGeomChecked = false
    /** 本次起播的代号：首帧/READY 回调回来时核对，避免上一集的迟到回调误关本次转圈 */
    private var startSeq = 0
    /** 本轮起播的起始时刻（elapsedRealtime），只用于首帧耗时日志 */
    private var startElapsedRealtime = 0L
    /** 本轮起播是否已经打过「进度首次前进」的日志（诊断起播时间线用） */
    private var firstProgressLogged = false

    /**
     * 本次起播要提示的续播位置（0 表示不提示）。
     *
     * 只在首帧渲染后消费：起播失败时用户看到的应该是错误，而不是「从 12:34 继续播放」。
     */
    private var pendingResumeHintMs = 0L

    /** 进入画中画后 Activity 仍在前台，不能按「离开播放页」处理 */
    @Volatile
    var pictureInPicture = false
        private set

    /**
     * 最近一次「因离开播放页而自动暂停」的时刻（elapsedRealtime，0 表示没有）。
     *
     * 唯一用途是识别进小窗时的误暂停：机型差异会让 onStop 的离场判定早于 PiP 回调，
     * 把刚起播的小窗停掉。进小窗 2 秒内发现是它造成的就还原，用户手动暂停不写这个值。
     */
    private var autoPausedAt = 0L

    /**
     * 播放页是否正显示在屏幕上（由 PlayerScreen 的 DisposableEffect 维护）。
     *
     * 系统自动进小窗只应在「看着播放页」时生效。原来只要起播过一次就把
     * autoEnter 写死为 true，用户退回列表/暂停后按 Home 仍会被拉成小窗，
     * 小窗里显示的甚至是列表页 —— 看起来就像在软件内进了画中画。
     */
    @Volatile
    var playerScreenVisible = false

    /** 画中画状态流：界面需要据此收起控制条，避免小窗里挤满按钮 */
    private val _pictureInPicture = MutableStateFlow(false)
    val pictureInPictureState: StateFlow<Boolean> = _pictureInPicture.asStateFlow()

    fun setPictureInPicture(active: Boolean) {
        pictureInPicture = active
        _pictureInPicture.value = active
        // 进出小窗窗口尺寸都会变，比例框跟着重测，避免退回全屏后画面停在旧尺寸
        requestVideoRelayout()
        if (!active) {
            autoPausedAt = 0L
            return
        }
        // 进小窗前有个时序坑：部分机型（MIUI 等）onStop 的「是否离场」判定会抢在
        // onPictureInPictureModeChanged 之前，把刚进小窗的播放按「离开播放页」停掉。
        // 那不是用户意图 —— 进小窗 2 秒内发生的自动暂停一律还原，否则用户把窗口
        // 展开回全屏时看到的仍是暂停态，就是「切回应用只会停止播放」。
        // 用户自己点的暂停不走这条路径（autoPausedAt 只由 onScreenLeave 写入）。
        if (autoPausedAt > 0L && SystemClock.elapsedRealtime() - autoPausedAt < PIP_PAUSE_GRACE_MS) {
            autoPausedAt = 0L
            // 投屏/建连期间绝不能把本机解码器拉起来，否则手机电视双出声
            if (!isCastingOrConnecting()) {
                player?.let { p ->
                    if (!p.isPlaying && p.playbackState != Player.STATE_ENDED) p.play()
                }
            }
        }
        // Media3 的 TextureView 在 PiP 尺寸变化时会自行重建 Surface，无需像 VLC 那样
        // 手动 updateVideoSurfaces；但暂停态小窗 Surface 重建后可能没有可显示的帧，
        // 短 seek 到当前位置补一帧。只在「进入」小窗时做，退出时不能动播放进度。
        scope.launch {
            delay(120L)
            val p = player ?: return@launch
            if (!p.isPlaying && p.mediaItemCount > 0) {
                val target = p.currentPosition.coerceAtLeast(0L)
                runCatching { p.seekTo(target + 1L) }
            }
        }
    }

    // 兜底异常处理器：persistQueue 这类写盘任务抛异常（磁盘满等）不能直接崩进程
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, t -> Log.e(TAG, "播放器后台任务异常", t) },
    )

    /**
     * 用户清掉进度后，正在播的那一条仍留在队列里，30 秒轮询会把记录原样写回来。
     * 这里记下被清掉的 id，起播同一条时再放行 —— 清完立刻消失，重新点开才会继续记。
     * 历史页 / 本地 / 播放列表 / 回收站 / 保险箱的清除入口都走这里。
     */
    private val clearedProgressIds = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 清除进度时调用：抑制当前会话对这几条的任何回写，直到用户再次起播 */
    fun suppressProgressRewrite(ids: Collection<String>) {
        if (ids.isNotEmpty()) clearedProgressIds.addAll(ids)
    }

    private var serverRepo: ServerRepo? = null
    private var historyRepo: HistoryRepo? = null
    private var localRepo: LocalVideoRepo? = null
    /** 串流条目是否还在配置里；「删了串流还能点进播放页」的判据，见 [StreamRepo.isAlive] */
    private var streamRepo: StreamRepo? = null
    private var progressRepo: PlaybackProgressRepo? = null
    private var queueRepo: QueueRepo? = null

    /**
     * 临时队列：回收站里的视频播完不该出现在「正在播放」里。
     * 只影响落盘，内存队列照常工作（上一集/下一集仍可用）。
     */
    private var ephemeralQueue = false
    /** 回收站/保险箱的临时播放列表：只供 startAt 取片，不替换「正在播放」展示队列 */
    private var ephemeralItems: List<VideoItem> = emptyList()
    private var settingsRepo: SettingsRepo? = null
    private lateinit var playbackPrefs: com.yaoahos.mypureplayer.data.PlaybackPrefsRepo

    @Volatile
    var settings: AppSettings = AppSettings()
        private set

    /**
     * 当前队列所在「位置」的目录键（本地 bucketId / SMB 目录地址）。
     *
     * 播放页里调的顺序/倍速/解码/字幕/比例/音量都按这个键分组保存（见 PlaybackPrefsRepo），
     * 只在同目录内生效，不写全局设置。空串表示这一组视频没有目录归属（串流、临时单条），
     * 此时调节只服务本轮播放，不落盘。
     */
    private var currentFolderKey: String = ""

    /**
     * 是否正在退出播放页、方向已交还给系统。
     *
     * 退出转场一开始（route 离开 PLAYER）就放开方向，但 PlayerScreen 的看门狗每秒
     * 还会校正一次方向；用这个标志让看门狗在退出期间停手，避免刚放开又被掰回横屏。
     * 重新进入播放页时由方向决策逻辑复位为 false。
     */
    @Volatile
    var orientationReleaseRequested = false

    /** 当前目录的播放调节覆盖；每次 setQueue 时同步刷新。 */
    private var folderPref = com.yaoahos.mypureplayer.data.FolderPlaybackPrefs()

    private fun folderPrefs(): com.yaoahos.mypureplayer.data.FolderPlaybackPrefs = folderPref

    /** 把当前目录的某项调节落盘；只改这一份目录覆盖，绝不写全局 AppSettings。 */
    private fun saveFolderPref(block: (com.yaoahos.mypureplayer.data.FolderPlaybackPrefs) ->
        com.yaoahos.mypureplayer.data.FolderPlaybackPrefs) {
        val key = currentFolderKey
        // **先更新内存里的本轮覆盖，再决定是否落盘**（2026-12-15 修复）：
        // 原来空 key（外部应用 content:// 打开、串流、临时单条）直接 return，
        // 内存也不更新 —— 切换解码后 `_state` 先短暂变成新方式，紧接着
        // `releasePlayer()` + `startAt()` 用 `effectiveHardwareDecode()` 重建状态，
        // 读回的仍是全局默认值；重建的播放器也按旧方式选解码器，首帧一到
        // 还弹「已切换为软件解码」。用户看到的就是「提示成功但没变」。
        // 空 key 的语义是「本轮生效、不落盘」，不是「不生效」。
        folderPref = block(folderPref)
        if (key.isEmpty()) return
        scope.launch { playbackPrefs.update(key) { block(it) } }
    }

    /**
     * 本次播放会话的字幕外观覆盖。
     *
     * 播放页里调字号 / 颜色 / 描边 / 位置，只影响「这一轮播放」（当前视频与它所在的
     * 播放列表），**不写全局设置**：设置页那四项是默认值，不该被一次临时调整改掉。
     * 退出播放页时 [clearSessionOverrides] 把它清掉，下次仍从全局默认值起。
     */
    data class CaptionOverride(
        val size: Int,
        val color: Int,
        val edge: Int,
        val liftPct: Float,
        /** 仅图形字幕生效的亮度增强（0..100） */
        val brightness: Int = 0,
    )

    private val _captionOverride = MutableStateFlow<CaptionOverride?>(null)

    /** 界面订阅这个流来回显当前读数；null 表示跟随全局设置 */
    val captionOverride: StateFlow<CaptionOverride?> = _captionOverride.asStateFlow()

    /**
     * 界面实际显示用的字幕外观：本轮覆盖 / 目录调节 / 全局默认三者合并后的结果。
     *
     * 与 [captionOverride] 的区别：后者只表示「本轮是否手动调过」，退出会被清空；
     * 而目录调节在退出重进后仍生效，面板必须跟着显示目录里的值，否则用户看到的是
     * 画面用了目录的字号、面板却显示全局默认，两处对不上。
     */
    private val _effectiveCaption = MutableStateFlow<CaptionOverride?>(null)
    val effectiveCaption: StateFlow<CaptionOverride?> = _effectiveCaption.asStateFlow()

    /**
     * 重算「当前真正生效的字幕外观」。
     *
     * 只更新 flow 是不够的：字幕层（SubtitleView）里存的是上一次 applyCaptionStyle 写进去
     * 的样式，跨目录换集时目录调节变了、flow 也变了，但画面上的字号颜色要等下一次
     * 手动调节才跟上。这里顺手把新值写进正在显示的字幕层。
     */
    private fun refreshEffectiveCaption(applyToView: Boolean = true) {
        _effectiveCaption.value = captionStyle()
        if (applyToView && player != null) applyCaptionStyle()
    }

    /**
     * 当前真正生效的字幕外观，优先级：本轮会话覆盖 > 当前目录的调节 > 全局设置。
     *
     * 目录调节只作用于同一位置的视频（见 PlaybackPrefsRepo），不写全局设置页；
     * 之前直接写全局会让历史里别的目录跟着变，正是用户明确禁止的。
     */
    fun captionStyle(): CaptionOverride {
        _captionOverride.value?.let { return it }
        val f = folderPrefs()
        if (f.subtitleSize != null || f.subtitleColor != null || f.subtitleEdge != null ||
            f.subtitleLiftPct != null || f.subtitleBitmapBrightness != null
        ) {
            val s = settings
            return CaptionOverride(
                f.subtitleSize ?: s.subtitleSize,
                f.subtitleColor ?: s.subtitleColor,
                f.subtitleEdge ?: s.subtitleEdge,
                f.subtitleLiftPct ?: s.subtitleLiftPct,
                f.subtitleBitmapBrightness ?: s.subtitleBitmapBrightness,
            )
        }
        val s = settings
        return CaptionOverride(
            s.subtitleSize, s.subtitleColor, s.subtitleEdge, s.subtitleLiftPct,
            s.subtitleBitmapBrightness,
        )
    }

    fun setSessionCaption(
        size: Int? = null,
        color: Int? = null,
        edge: Int? = null,
        liftPct: Float? = null,
        brightness: Int? = null,
    ) {
        val cur = captionStyle()
        val next = CaptionOverride(
            size = size ?: cur.size,
            color = color ?: cur.color,
            edge = edge ?: cur.edge,
            liftPct = liftPct ?: cur.liftPct,
            brightness = (brightness ?: cur.brightness).coerceIn(0, 100),
        )
        _captionOverride.value = next
        // 字幕外观按目录保存：同一位置的下一次播放仍用这套值，退出重进不丢；
        // 但绝不写全局设置，历史里别的目录不受影响。
        saveFolderPref {
            it.copy(
                subtitleSize = next.size,
                subtitleColor = next.color,
                subtitleEdge = next.edge,
                subtitleLiftPct = next.liftPct,
                subtitleBitmapBrightness = next.brightness,
            )
        }
        refreshEffectiveCaption()
        applyCaptionStyle()
    }

    /** 当前生效的音量增强：目录调节优先，没调过跟随全局 */
    fun effectiveVolumeBoost(): Float =
        (folderPrefs().volumeBoost ?: settings.volumeBoost).coerceIn(0f, 2f)

    /** 播放页音量增强：按目录保存，不写全局设置 */
    fun setSessionVolumeBoost(value: Float) {
        val v = value.coerceIn(0f, 2f)
        saveFolderPref { it.copy(volumeBoost = v) }
        applyVolumeBoost(v)
    }

    /** 退出播放页：丢掉本轮临时覆盖，回到「当前目录调节 / 全局默认」 */
    fun clearSessionOverrides() {
        _captionOverride.value = null
        refreshEffectiveCaption()
    }

    private val _queue = MutableStateFlow<List<VideoItem>>(emptyList())
    val queue: StateFlow<List<VideoItem>> = _queue.asStateFlow()

    /**
     * 播放页「播放列表」面板用的队列：普通播放 = 正在播放队列；
     * 回收站/保险箱临时播放 = 当前那一条。
     *
     * 不能直接给面板用 [queue]：临时播放刻意不替换 _queue（否则会清空「正在播放」），
     * 面板就会显示之前的队列，与正在播的对不上。
     */
    private val _ephemeralDisplay = MutableStateFlow<List<VideoItem>?>(null)
    // 由 _queue 与临时覆盖派生：_queue 任何一处变化都会自动反映，无需逐个同步
    val displayQueue: StateFlow<List<VideoItem>> = kotlinx.coroutines.flow.combine(
        _queue, _ephemeralDisplay,
    ) { q, ephemeral -> ephemeral ?: q }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 临时播放开始/结束时设置面板队列覆盖 */
    private fun syncDisplayQueue() {
        _ephemeralDisplay.value = if (ephemeralQueue && ephemeralItems.isNotEmpty()) {
            ephemeralItems
        } else null
    }

    /** 递增计数：界面观察到变化就跳到播放页（用于「用其它应用打开」） */
    /** 上一次起播请求的条目与时刻，用于丢弃转场期间的连点（见 playChecked） */
    private var lastPlayRequestId: String? = null
    private var lastPlayRequestAt = 0L

    /**
     * 起播请求代次。只增不减，[playChecked] 进入时自增并记下自己的编号，
     * 每个挂起点之后核对；不是最后一次的请求直接放弃（见 playChecked 里的说明）。
     * 只在主线程读写。
     */
    private var playRequestSeq = 0L

    private val _openPlayerSignal = MutableStateFlow(0)
    /**
     * 本次打开播放页是**外部应用发起**的（文件管理器点「用本软件打开」）。
     *
     * 这种播放不该叠在用户之前残留的内层页面上：典型场景是从保险箱页切到别的应用
     * （onStop 会把保险箱上锁），再从那个文件管理器点视频播放 —— 回来时保险箱页
     * 仍在返回栈顶，它的「锁定中」验证面板会和播放页抢同一块屏幕。
     * 由 AppNav 读到这个标记后先把返回栈清到底栏（见 openPlayerSignal 的处理）。
     */
    var openFromExternal = false
        private set

    fun markOpenFromExternal() {
        openFromExternal = true
    }
    val openPlayerSignal: StateFlow<Int> = _openPlayerSignal.asStateFlow()

    fun requestOpenPlayer() {
        _openPlayerSignal.value += 1
    }

    /**
     * 打开播放页后立刻消费掉信号。否则这个 StateFlow 的旧值会在
     * AppRoot 重组（退出软件再进入、切任务返回）时重放，导致冷启动自动跳回播放页。
     */
    fun consumeOpenPlayer() {
        if (_openPlayerSignal.value != 0) _openPlayerSignal.value = 0
        // 一次性标记：每次消费后复位，避免下一次普通播放也去清返回栈
        openFromExternal = false
    }

    /** 递增计数：播完且用户开了「播完退出播放界面」时，让导航层返回上一页 */
    private val _exitPlayerSignal = MutableStateFlow(0)
    val exitPlayerSignal: StateFlow<Int> = _exitPlayerSignal.asStateFlow()

    private fun requestExitPlayer() {
        _exitPlayerSignal.value += 1
    }

    /** 与打开信号一样是一次性事件；不在播放页时也要消费掉，避免下次进页被旧信号踢走 */
    fun consumeExitPlayer() {
        if (_exitPlayerSignal.value != 0) _exitPlayerSignal.value = 0
    }

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /**
     * 「马上要播的这一条」，在 [play] / [playChecked] 被点中的那一刻就写好，
     * 比 [state] 里的 item 早一步。
     *
     * 为什么需要它：点开视频到真正起播之间有一段异步（文件存在性检查、队列构造），
     * 这期间 [state] 里的 item 还是**上一条**。播放页的方向逻辑读到的若是上一条，
     * 就会先按上一条的比例转一次，等本次真正起播再转回来 —— 用户看到的就是
     * 「打开视频时方向不对、还转了两次」。方向判定必须以即将播的这条为准。
     */
    private val _pendingItem = MutableStateFlow<VideoItem?>(null)
    val pendingItem: StateFlow<VideoItem?> = _pendingItem.asStateFlow()

    /**
     * 播放页里临时改的播放顺序，只服务当前这个队列。
     * 设置页改的是全局默认值（[AppSettings.playMode]），换一批视频重新 setQueue 时这里自动清空，
     * 不会把「这次想单集循环」带到下一个文件夹。
     */
    private var sessionPlayMode: Int? = null

    /**
     * 随机播放本轮的确定性顺序（[ShuffleDeck]）。
     *
     * 一轮开始就把所有下标洗成固定顺序且当前集排首位，之后只移动游标：
     * 手动切歌与自动连播共用同一次序，「上一曲 / 下一曲」的可用性与实际播放顺序
     * 严格一致，也不会出现播完一集就结束或反复循环。
     * 队列结构变化（换列表、增删、重排）会让下标失效，必须重置本轮。
     */
    private val shuffleDeck = ShuffleDeck()

    private fun syncShuffleState() {
        _state.update {
            it.copy(
                shuffleHasPrevious = shuffleDeck.hasPrevious,
                shuffleHasNext = shuffleDeck.hasNext,
            )
        }
    }

    /** 重置随机播放的一轮：以当前集为首位，其余打乱。 */
    private fun resetShuffleRound(playingIndex: Int = _state.value.queueIndex) {
        shuffleDeck.reset(activeItems.size, playingIndex)
        syncShuffleState()
    }

    /** 起播后按真实下标对齐随机轮次；startAt 重建 PlayerUiState 后必须调用。 */
    private fun ensureShuffleRound(playingIndex: Int) {
        if (effectivePlayMode() != com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) return
        shuffleDeck.ensure(activeItems.size, playingIndex)
        syncShuffleState()
    }

    private fun effectivePlayMode(): Int = sessionPlayMode ?: settings.playMode

    /** 播放页 / 播放列表面板里的播放顺序：按目录保存，只作用于同一位置的视频。 */
    fun setSessionPlayMode(mode: Int) {
        sessionPlayMode = mode
        saveFolderPref { it.copy(playMode = mode) }
        _state.update { it.copy(playMode = mode) }
        if (mode == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        Notice.success("已设为${com.yaoahos.mypureplayer.data.PlayModes.label(mode)}（仅当前文件夹）")
    }

    /**
     * 播放进度独立成流：Media3 的 position 每 200ms 刷新一次，若和 _state 放一起会让
     * 整个播放页（标题、按钮、字幕列表……）每秒重组 3~4 次。现在只有进度条与
     * 时间文本订阅这个流，其余 UI 只在真正状态变化时重组。
     */
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /**
     * 位置读数最后一次被写入的时刻（单调时钟）。
     *
     * 投屏同步时用「本机外推位置 = positionMs + 距上次写入的流逝」和电视回读值比较：
     * 电视的 RelTime 只有整秒精度且到达有延迟，直接和 positionMs 比会每轮都差出
     * 几百毫秒到一秒，阈值卡 350ms 就会反复往回写，界面表现为进度条和实际播放来回跳。
     */
    private var positionStampAt = SystemClock.elapsedRealtime()

    private fun setPosition(ms: Long) {
        positionStampAt = SystemClock.elapsedRealtime()
        if (_positionMs.value != ms) _positionMs.value = ms
        // 注意不要把进度镜像进 _state：_state 的 positionMs 只在换片/seek 完成等
        // 离散事件写入。这里每 200ms 刷一次，镜像过去会让整个播放页每秒重组 5 次，
        // 独立进度流就白拆了（进度条与时间文本只订阅 _positionMs）。
    }

    private val _subtitleTracks = MutableStateFlow<List<SubtitleTrack>>(emptyList())
    val subtitleTracks: StateFlow<List<SubtitleTrack>> = _subtitleTracks.asStateFlow()

    private val _subtitleFiles = MutableStateFlow<List<SubtitleFile>>(emptyList())
    val subtitleFiles: StateFlow<List<SubtitleFile>> = _subtitleFiles.asStateFlow()

    /** DLNA/UPnP 渲染器（独立 SSDP 发现，与播放内核无关） */
    private val _dlnaDevices = MutableStateFlow<List<DlnaDevice>>(emptyList())
    val dlnaDevices: StateFlow<List<DlnaDevice>> = _dlnaDevices.asStateFlow()
    private var dlnaDiscoveryJob: Job? = null
    @Volatile
    private var activeDlnaDevice: DlnaDevice? = null
    /** 投屏期间是否持有低延迟 Wi-Fi 锁（避免重复 acquire/release 打乱引用计数） */
    private var castWifiHeld = false
    /** 投屏期间的 CPU 唤醒锁：保证本地流服务一直在供数据 */
    private var castWakeLock: android.os.PowerManager.WakeLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val scaleModes = intArrayOf(
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL,
    )
    private val scaleLabels = arrayOf("适应屏幕", "铺满裁切", "强制 16:9")

    fun scaleLabel(index: Int): String = scaleLabels.getOrElse(index) { scaleLabels[0] }

    // ---------------------------------------------------------------- 播放增强

    /**
     * A-B 循环区间：[first]=A 点毫秒，[second]=B 点毫秒。
     *
     * 只活在本次播放会话里：换片、退播都会清掉。它是个"就这段再看一遍"的临时动作，
     * 持久化反而会让下次打开别的视频莫名其妙地从中间开始循环。
     * B 为 0（还没设 B）时不循环，只记住 A。
     */
    private val _abRepeat = MutableStateFlow<Pair<Long, Long>?>(null)
    val abRepeat: StateFlow<Pair<Long, Long>?> = _abRepeat.asStateFlow()

    /** [setAbPoint] 的结果：设了 A / 设了 B / 取消了循环 */
    const val AB_SET_A = 0
    const val AB_SET_B = 1
    const val AB_CLEARED = 2

    /**
     * 点一次 A-B 按钮：无区间设 A，有 A 无 B 设 B，已有完整区间则取消。
     *
     * 这个顺序和 MX 一致：连点两下就圈定一段，再点一下退出循环，
     * 不必再记住"要先点清除"。
     */
    fun setAbPoint(): Int {
        val pos = positionMs.value
        val current = _abRepeat.value
        return when {
            current == null -> {
                _abRepeat.value = pos to 0L
                AB_SET_A
            }
            current.second <= current.first -> {
                if (pos <= current.first + 500L) {
                    // 两下点得太近（或者用户其实想取消），当取消处理，不留一个空区间
                    _abRepeat.value = null
                    AB_CLEARED
                } else {
                    _abRepeat.value = current.first to pos
                    AB_SET_B
                }
            }
            else -> {
                _abRepeat.value = null
                AB_CLEARED
            }
        }
    }

    fun clearAbRepeat() {
        _abRepeat.value = null
    }

    /**
     * 音量增强（界面读数 100% = +6 dB、200% = +12 dB，不是线性音量倍数）。
     * 走 LoudnessEnhancer，只影响解码后的 PCM，位流直通不经过这条链路。
     */
    private var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var loudnessSessionId = 0
    private var loudnessRatio = 0f

    private fun applyVolumeBoost(ratioOverride: Float? = null) {
        val ratio = (ratioOverride ?: folderPrefs().volumeBoost ?: settings.volumeBoost).coerceIn(0f, 2f)
        loudnessRatio = ratio
        val p = player ?: return
        val session = runCatching { p.audioSessionId }.getOrDefault(0)
        if (ratio <= 0.01f) {
            runCatching {
                loudnessEnhancer?.enabled = false
                loudnessEnhancer?.release()
            }
            loudnessEnhancer = null
            loudnessSessionId = 0
            return
        }
        if (loudnessEnhancer == null || loudnessSessionId != session) {
            runCatching {
                loudnessEnhancer?.release()
            }
            loudnessEnhancer = null
            loudnessEnhancer = runCatching {
                android.media.audiofx.LoudnessEnhancer(session).apply {
                    // setTargetGain 单位是 mB（100 mB = 1 dB）：100% → 600 mB = +6 dB（约 2 倍采样幅度），
                    // 200% → 1200 mB = +12 dB（约 4 倍采样幅度，主观响度约翻倍）。
                    // AOSP 的 LoudnessEnhancer 内置自适应动态范围压缩/限幅，会压住超出采样范围的峰值；
                    // 增益越高对高电平素材的动态压缩越明显，因此上限取 +12 dB。
                    setTargetGain((ratio * 600).toInt())
                    enabled = true
                }
            }.onFailure { Log.w(TAG, "音量增强不可用：${it.javaClass.simpleName}") }.getOrNull()
            loudnessSessionId = session
            return
        }
        runCatching {
            loudnessEnhancer?.setTargetGain((ratio * 600).toInt())
            loudnessEnhancer?.enabled = true
        }
    }

    /** 给媒体会话换用新的 audioSessionId 时重建增强器（切音轨、重建内核都会换） */
    private fun onAudioSessionChanged() {
        loudnessEnhancer?.let { runCatching { it.release() } }
        loudnessEnhancer = null
        loudnessSessionId = 0
        applyVolumeBoost()
    }

    /**
     * 拖动滑杆时的即时试听：只作用于内存里的播放器，不落盘。
     * 松手后界面再写设置，设置流回来时走同一条 applyVolumeBoost。
     */
    fun previewVolumeBoost(ratio: Float) {
        applyVolumeBoost(ratio)
    }

    /**
     * 静音：只把播放器音量置 0，系统媒体音量保持不动（与右侧下滑手势互不干扰），
     * 音轨也不禁用 —— 禁用音轨会触发重选轨、重建音频链路，切回来会顿一下。
     */
    private fun applyMuted() {
        val muted = settings.muted
        player?.volume = if (muted) 0f else 1f
        if (_state.value.muted != muted) _state.update { it.copy(muted = muted) }
    }

    fun setMuted(next: Boolean) {
        if (settings.muted == next) return
        settings = settings.copy(muted = next)
        player?.volume = if (next) 0f else 1f
        _state.update { it.copy(muted = next) }
        scope.launch { settingsRepo?.setMuted(next) }
        Log.i(TAG, "静音：${if (next) "开" else "关"}（播放器音量，不动系统媒体音量）")
    }

    fun toggleMute() = setMuted(!settings.muted)

    /**
     * 用户双指缩放/平移后的变换。空表示原样显示。
     *
     * SurfaceView 是独立硬件层，Compose 的 graphicsLayer 带不动它；但给 View 本身设
     * scaleX/translationX 时，ViewRootImpl 会把变换同步到它自己的 SurfaceControl 上，
     * 所以这条路径是生效的。缩放比例与位移在界面层按容器尺寸夹紧后再传进来。
     */
    fun applyUserTransform(scale: Float, dx: Float, dy: Float) {
        playerView?.let { view ->
            view.scaleX = scale
            view.scaleY = scale
            view.translationX = dx
            view.translationY = dy
        }
    }

    fun resetUserTransform() {
        applyUserTransform(1f, 0f, 0f)
    }

    /**
     * 抓一帧当前画面，用于退出播放页时的位图承接。
     *
     * 目的不是截图留念，是"把最后一帧从 SurfaceView 搬到普通位图上"：只要画面还挂在
     * SurfaceView 上，页面转场就只能淡出（独立图层不跟随缩放/位移），一旦换成位图，
     * 整页就能像普通页面一样缩放滑出，也不会在合成器里留下半透明残影。
     *
     * 回调可能立刻返回 null（没有画面、视图尺寸为 0）。像素格式固定 ARGB_8888，
     * 调用方用完必须 recycle。
     */
    fun captureExitFrame(onResult: (Bitmap?) -> Unit) {
        val host = playerView?.videoSurfaceView
        if (host == null || host.width <= 0 || host.height <= 0) {
            Log.i(TAG, "退出抓帧跳过：视图不可用 host=${host?.javaClass?.simpleName}")
            onResult(null)
            return
        }
        val width = host.width
        val height = host.height
        when (host) {
            is SurfaceView -> {
                val target = runCatching {
                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                }.getOrNull()
                if (target == null) {
                    onResult(null)
                    return
                }
                runCatching {
                    PixelCopy.request(
                        host,
                        target,
                        { result ->
                            if (result == PixelCopy.SUCCESS) {
                                Log.i(TAG, "退出抓帧成功 ${width}x$height")
                                onResult(target)
                            } else {
                                Log.w(TAG, "退出抓帧失败 result=$result")
                                runCatching { target.recycle() }
                                onResult(null)
                            }
                        },
                        Handler(Looper.getMainLooper()),
                    )
                }.onFailure {
                    Log.w(TAG, "退出抓帧异常 ${it.javaClass.simpleName}: ${it.message}")
                    runCatching { target.recycle() }
                    onResult(null)
                }
            }

            is android.view.TextureView -> onResult(runCatching { host.bitmap }.getOrNull())
            else -> onResult(null)
        }
    }

    /**
     * 退出时是否已经抓到承接帧。
     *
     * 导航层用它决定播放页退出转场：有位图才敢做缩放（位图跟随图层变换），
     * 没有就走原来的纯淡出 —— 否则 SurfaceView 不跟缩放，会看到画面不动、
     * 黑底缩走。
     */
    @Volatile
    var exitSnapshotReady = false
        private set

    /** 退出前把画面层藏起来：位图已经接管显示，再让 SurfaceView 参与合成就会看到两层叠加 */
    fun hideVideoForExit() {
        exitSnapshotReady = true
        val view = playerView ?: return
        view.visibility = View.INVISIBLE
        // 抓到承接帧后就把画面层藏了。若这时返回被取消（手势返回中断、导航被拦），
        // 页面还在、声音还在，画面却永远不可见 —— 用户看到的就是「有声无画，
        // 退出来再进才恢复」。正常退出时 view 会被摘下（parent == null），不会误恢复。
        view.postDelayed({
            if (view.parent != null && view.visibility == View.INVISIBLE) {
                Log.w(TAG, "退出转场未完成，恢复画面层")
                showVideoAgain()
            }
        }, 600L)
        // 更长的兜底：慢转场 / 返回手势被系统拖住时，600ms 那一次可能发生在
        // SurfaceView 已被 blankVideoSurface 置 INVISIBLE 之后。只看外层 View 的
        // parent，条件放宽；showVideoAgain 会把两层一起恢复（见下方注释）。
        view.postDelayed({
            val v = playerView
            if (v != null && v.parent != null &&
                (v.visibility != View.VISIBLE ||
                    (v.videoSurfaceView as? View)?.visibility != View.VISIBLE)
            ) {
                Log.w(TAG, "退出转场超时，二次恢复画面层（含 SurfaceView）")
                showVideoAgain()
            }
        }, 1_500L)
    }

    /**
     * 退出被取消（例如返回手势中途取消）时恢复画面。
     *
     * 必须同时恢复两层：外层 PlayerView（[hideVideoForExit] 隐藏）和内层
     * SurfaceView（[unmountPlayerView] 里的 [blankVideoSurface] 隐藏）。
     * 只恢复外层时，声音照常、画面却是黑的 —— 用户描述的「有声无画，
     * 重新进入才恢复」正是这条路径：重进走 [attach] 的完整分支才会把
     * SurfaceView 一起设为 VISIBLE。
     */
    fun showVideoAgain() {
        val view = playerView ?: return
        view.visibility = View.VISIBLE
        runCatching { view.videoSurfaceView?.visibility = View.VISIBLE }
        // 画面层刚恢复，Surface 上还什么都没有：字幕层等首帧再亮（见 syncSubtitleLayer）
        videoFrameLive = false
        syncSubtitleLayer()
        if (view.isAttachedToWindow) {
            // Surface 曾被销毁过，光改 visibility 不够：让它按当前窗口重新建一次，
            // 否则可能拿到旧矩形（画面缩在左上角那一类问题）。
            scheduleSurfaceResync(delayMs = 80L)
        }
    }

    /** 外挂字幕的整体时间偏移（毫秒）。正数 = 字幕往后推 */
    private val _subtitleShiftMs = MutableStateFlow(0L)
    val subtitleShiftMs: StateFlow<Long> = _subtitleShiftMs.asStateFlow()

    /** 偏移的基准文件：每次调整都从它重算，不在偏移副本上叠加 */
    private var subtitleBasePath: String? = null
    private var subtitleBaseName: String? = null

    /** 当前挂载的是不是偏移生成的副本 */
    private fun isShiftedCopy(path: String): Boolean =
        path.substringAfterLast('/').startsWith("shift_")

    /**
     * 调整外挂字幕的时间轴。
     *
     * 返回 false 表示当前没有可偏移的外挂字幕（内嵌轨道、或格式不支持）。
     *
     * 两条路：
     * 1. **文本字幕（SRT / VTT）走实时偏移**：文件解析成时间表，显示哪一句由
     *    「播放位置 − 偏移」决定。播放器一行都不碰，所以调延迟没有重载、没有停顿，
     *    连正在显示的那一句都会立刻跟着挪。见 [LiveSubtitle]。
     * 2. **ASS / SSA 只能改写副本再挂载**：libass 在原生层按视频时间渲染，
     *    Media3 与 libass 都没有对外的时间偏移接口。这条路仍然会 prepare 一次，
     *    只是把连点合并、并用静默窗口把转圈藏起来。
     */
    /** 找到我们安装的文本渲染器；字幕延迟直接写在它上面，立即生效、不重开媒体 */
    private fun offsetTextRenderer(): OffsetTextRenderer? {
        val p = player ?: return null
        for (i in 0 until p.rendererCount) {
            val renderer = runCatching { p.getRenderer(i) }.getOrNull()
            if (renderer is OffsetTextRenderer) return renderer
        }
        return null
    }

    /** 把当前偏移应用到渲染器。播放器重建后必须重新调一次，否则偏移丢失 */
    private fun applySubtitleOffset() {
        val target = _subtitleShiftMs.value
        offsetTextRenderer()?.offsetMs = target
        Log.i(TAG, "字幕延迟写入渲染器：$target ms")
    }

    fun shiftSubtitle(deltaMs: Long): Boolean {
        val base = subtitleBasePath?.takeIf { it.isNotBlank() }
        val name = subtitleBaseName
        val next = (_subtitleShiftMs.value + deltaMs).coerceIn(-60_000L, 60_000L)
        // 读数/时间轴状态先改，界面立刻有反馈
        _subtitleShiftMs.value = next
        val expectedId = _state.value.item?.id

        if (base == null || name == null || !SubtitleShift.supports(name)) {
            // 内嵌字幕：在渲染器层平移时间轴，对所有 Media3 能解析的文本轨都生效。
            // 之前靠 MediaExtractor 读容器文字轨自己拼时间表，指定 4K 片源只有
            // video/hevc + audio/mp4a-latm，读不到文本 sample，延迟点了没反应。
            if (next == 0L) {
                if (liveSubtitleActive) exitLiveSubtitle(restoreTrack = true)
            }
            applySubtitleOffset()
            return true
        }

        if (liveSubtitle.supports(name) && File(base).isFile) {
            // SRT/VTT 交给渲染器平移：与内嵌字幕同一条路径，连点不重开媒体。
            // 旧的自解析+贴字幕旁路只在渲染器不可用时兜底。
            subtitleShiftJob?.cancel()
            if (offsetTextRenderer() != null) {
                if (liveSubtitleActive) exitLiveSubtitle(restoreTrack = true)
                applySubtitleOffset()
                return true
            }
            applyLiveSubtitleShift(base, name, next, expectedId)
            return true
        }

        // ASS：连点合并成一次 prepare，避免点五档重开五轮
        subtitleShiftJob?.cancel()
        subtitleShiftJob = scope.launch {
            delay(SUB_SHIFT_DEBOUNCE_MS)
            if (_state.value.item?.id != expectedId) return@launch
            val target = if (next == 0L) {
                base
            } else {
                // 平移整份字幕是文件 IO（读入、逐条改时间轴、写回），不能占主线程
                withContext(Dispatchers.IO) {
                    runCatching { buildShiftedSubtitle(base, name, next) }.getOrNull()
                }?.absolutePath ?: return@launch
            }
            restartWithSubtitle(
                target, name,
                expectedItemId = expectedId,
                resetShift = false,
            )
        }
        return true
    }

    // ------------------------------------------------------------ 实时字幕偏移

    /** 文本字幕的实时时间表；偏移为 0 或 ASS 时不参与显示 */
    private val liveSubtitle = LiveSubtitle()
    private var liveSubtitleActive = false
    private var liveSubtitleTicker: Job? = null

    /**
     * 字幕能否调外观：轨道格式判定与渲染器实测取交集。
     *
     * 只按 MIME 判会漏掉被改写成 `application/x-media3-cues` 的 ASS 位图 cue，
     * 用户看到的就是「点了描边没反应」。渲染器真正送出 cue 时再确认一次，
     * 位图 cue 一律把字号/颜色/描边三项置灰（位置走 SubtitleView 整体平移，仍可调）。
     */
    @Volatile
    private var bitmapCueSeen = false
    private var trackAdjustable = true
    /** 当前选中的字幕轨描边是否可调；与 [trackAdjustable] 分开，ASS 只灰描边 */
    private var trackEdgesAdjustable = true

    /**
     * [bitmapCueSeen] 这个结论是哪条轨道给出的。
     *
     * 这个字段是「描边一会灰一会不灰」的真正原因所在：`bitmapCueSeen` 原来是一个
     * 全局布尔，**换集、换轨都不重置**。于是——
     *  - 上一集是 ASS（位图 cue）→ `true`；换到内嵌 SRT 的一集，第一句文本 cue
     *    到来之前那段时间，四项仍然灰着，用户看到的就是「刚才还能调，怎么又变灰了」；
     *  - 反过来，切到 ASS 轨后要等到第一句字幕出现才置灰，中间那几秒是**可点的假象**，
     *    点了当然没反应。
     *
     * 现在把结论和轨道绑在一起：只有「给出这个结论的轨道」正是当前选中轨时才生效，
     * 换轨/换集一律作废重判。这样任何一个时刻的置灰状态都只有一种解释。
     */
    private var cueKindTrackId = -1


    private fun noteSubtitleCueKind(bitmap: Boolean) {
        // 轨道还没选出来（Tracks 尚未回调）时先用 -2 占位：cue 是真实观测结果，
        // 丢了它就只能靠 MIME 猜。等轨道确定后由 refreshSubtitleTracks 认领。
        val trackId = _state.value.activeSubtitleId.let { if (it < 0) PROVISIONAL_TRACK else it }
        if (cueKindTrackId == trackId && bitmapCueSeen == bitmap) return
        cueKindTrackId = trackId
        bitmapCueSeen = bitmap
        // I 级：留一行日志便于确认置灰判定是否真的触发。
        // 文案要区分两种位图 cue，否则日志本身会误导排查：
        //  · 图形字幕（PGS/VobSub/DVB）：字号/颜色/描边三项全灰，位置仍可调；
        //  · ASS/SSA：字号与颜色仍由我们排版（生效），只有描边被 cue 自带样式接管。
        Log.i(
            TAG,
            "字幕 cue 形态：轨道=$trackId " +
                if (bitmap) {
                    "位图（图形字幕：外观三项全灰，位置可调）"
                } else {
                    "文本（四项可调）"
                },
        )
        syncSubtitleAdjustable()
    }

    /**
     * 换了视频或换了字幕轨：之前那条轨的 cue 形态结论作废。
     *
     * 不作废就会出现「同一部剧里，播过 ASS 那集之后，SRT 那集也灰着」这种串味，
     * 而这正是用户反复看到的「一会灰一会正常」。
     */
    private fun resetCueKind() {
        bitmapCueSeen = false
        cueKindTrackId = -1
    }

    /**
     * 合成最终的可调状态。
     *
     * 两个依据，优先级不能混：
     *  1. **观测**（[bitmapCueSeen]）：真的送出了位图 cue —— 这是硬事实，外观三项全灰；
     *  2. **格式**（[trackAdjustable] / [trackEdgesAdjustable]）：只用来在观测到来前
     *     给出初始值，并解释「为什么灰」。
     *
     * 旧实现把两者用 `&&` 直接叠加，等于「猜的」也有权置灰。结果是同一部剧里
     * 只要有一集被判成 ASS，后面几集在观测到来前一直灰着 —— 用户看到的就是
     * 「一会儿能调一会儿不能」。现在的规则是：**看到位图就灰，没看到就按格式说**。
     */
    private fun syncSubtitleAdjustable() {
        // **位图 cue 的字号/颜色/描边一律置灰**（位置不受此限，见下）。
        //
        // ASS / SSA 已在 [AdjustableAssParserFactory] 改成文本 cue，不再落到这里；
        // 仍然送到位图 cue 的只剩 PGS / VobSub / DVB 这类真·图形字幕。
        // media3-ui 1.11.1 的 SubtitlePainter.draw() 中：
        //
        //     Cue.bitmap != null  →  isTextCue = false  →  只走 cueBitmap 分支
        //     textPaint（字号/颜色/描边）在这条分支里**一次都没被读到**
        //
        // 所以外观三项无效，必须置灰；但位图与文本都画在同一个 SubtitleView 上，
        // [applyCaptionStyle] 用 view.translationY 整体平移，图形字幕的位置照样能调，
        // 且不用清除位图 cue 自带的 cue.line（保留片源排版）。
        val resolvedAdjustable = trackAdjustable && !bitmapCueSeen
        val resolvedEdge = trackEdgesAdjustable && !bitmapCueSeen
        if (_state.value.subtitleAdjustable != resolvedAdjustable ||
            _state.value.subtitleEdgeAdjustable != resolvedEdge
        ) {
            _state.update {
                it.copy(
                    subtitleAdjustable = resolvedAdjustable,
                    subtitleEdgeAdjustable = resolvedEdge,
                )
            }
        }
        return
    }

    /** 实时字幕的刷新间隔。比进度轮询（200ms）细，免得一句台词晚小半拍才出来 */
    private const val LIVE_SUBTITLE_TICK_MS = 100L

    /**
     * 把 [shiftMs] 直接作用到显示时间表上：不 prepare、不 seek、不动播放状态。
     *
     * 偏移归零时把播放器自带的字幕轨还回去 —— 那时它的时间轴本来就是对的，
     * 交给 Media3 渲染比我们逐帧重设更稳（内嵌样式、双向文本都由它处理）。
     */
    private fun applyLiveSubtitleShift(
        base: String,
        name: String,
        shiftMs: Long,
        expectedItemId: String?,
    ) {
        val itemId = expectedItemId ?: return
        if (shiftMs == 0L) {
            exitLiveSubtitle()
            return
        }
        scope.launch {
            // 每次都过一遍 load：它按「路径 + 修改时间 + 长度」缓存，同一份文件是纯返回，
            // 换了字幕文件才会重新解析。原来只在"刚开始实时偏移"时读一次，
            // 中途换字幕就会一直拿旧时间表显示新文件之外的句子。
            val ok = withContext(Dispatchers.IO) { liveSubtitle.load(File(base), name) }
            if (!ok) {
                // 解析不出时间轴（空文件、编码异常）：退回"改写副本再挂载"，
                // 至少保证延迟能用，只是会有一次重载
                Log.w(TAG, "实时字幕解析失败，退回重挂载：$name")
                restartWithSubtitle(base, name, expectedItemId = itemId, resetShift = false)
                return@launch
            }
            if (_state.value.item?.id != itemId) return@launch
            enterLiveSubtitle()
            liveSubtitleTick()
        }
    }

    private fun enterLiveSubtitle() {
        if (liveSubtitleActive) return
        liveSubtitleActive = true
        val p = player ?: return
        // 关掉播放器自带的文字渲染：它按原时间轴出句，会和叠加层重复一份
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        }
        Log.i(TAG, "字幕改为实时偏移（不重开媒体）：${_subtitleShiftMs.value}ms")
        liveSubtitleTicker?.cancel()
        liveSubtitleTicker = scope.launch {
            while (liveSubtitleActive) {
                liveSubtitleTick()
                delay(LIVE_SUBTITLE_TICK_MS)
            }
        }
    }

    /**
     * 退出实时偏移。
     *
     * [restoreTrack] 为 false 时不碰播放器（换片、停止、关字幕）：那些路径要么
     * 马上要重建媒体，要么用户已明确不要字幕，恢复轨道只会闪一下。
     */
    private fun exitLiveSubtitle(restoreTrack: Boolean = true) {
        if (!liveSubtitleActive) return
        liveSubtitleActive = false
        liveSubtitleTicker?.cancel()
        liveSubtitleTicker = null
        liveSubtitle.clear()
        liveCaptionGeometryText = null
        runCatching { playerView?.getSubtitleView()?.setCues(null) }
        if (!restoreTrack) return
        val p = player ?: return
        val activeId = _state.value.activeSubtitleId
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        }
        if (activeId >= 0) applyTrackOverride(C.TRACK_TYPE_TEXT, activeId, subtitleTrackIdMap)
    }

    /** 把文字轨还给播放器。实时偏移是唯一会关掉它的地方，收尾时一定要还回去 */
    private fun reenableTextTrack() {
        val p = player ?: return
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        }
    }

    /**
     * 重开媒体（换字幕、换音轨、切解码、开镜像、失败重试）之后，把实时偏移接回去。
     *
     * 叠加层不依赖播放器的轨道状态：它只是按「当前位置 − 偏移」往 SubtitleView 贴文字，
     * 所以哪怕媒体刚 prepare 过也照样成立。条件是偏移还在、文件还在、格式还是文本字幕。
     */
    private fun restoreLiveSubtitle(itemId: String) {
        val base = subtitleBasePath ?: return reenableTextTrack()
        val name = subtitleBaseName ?: return reenableTextTrack()
        if (_subtitleShiftMs.value == 0L || !liveSubtitle.supports(name) || !File(base).isFile) {
            return reenableTextTrack()
        }
        applyLiveSubtitleShift(base, name, _subtitleShiftMs.value, itemId)
    }

    /** 把当前该显示的那句字幕贴到播放器自带的字幕层上（样式/位置沿用用户设置） */
    private fun liveSubtitleTick() {
        if (!liveSubtitleActive) return
        // 字幕层 SubtitleView 不依赖 SurfaceView，画面还没出来时它也能贴字——
        // 用户看到的就是「视频没出、字幕先出」。两种空窗都要挡：
        //  ① 转屏重建 Surface / 退出转场：画面层被置 INVISIBLE；
        //  ② 起播 prepare 之后、首帧到达之前：Surface 是 VISIBLE 的，但还没有画面，
        //     restoreLiveSubtitle 在 prepare 后立刻启动 ticker，字幕就抢在画面前面。
        // 画面层不可见或本轮首帧未渲染时撤掉字幕，等条件满足后下一个 100ms tick
        // 自然补回来，不会丢句。firstFrameShown 在每次 startAt 重新 prepare 时都会
        // 被重置、首帧回调一定会来（Media3 每次 flush 后都回调），不会永久卡住；
        // 万一回调丢失，超过 3 秒兜底放行，避免字幕整段消失。
        val pv = playerView ?: return
        val surfaceVisible = (pv.videoSurfaceView as? android.view.View)?.visibility == android.view.View.VISIBLE
        // 画面是否真的在这块 Surface 上（转屏重建后要用 videoFrameLive 判，光看
        // firstFrameShown 会把"首帧回调来过"当成"现在有画面"，字幕就提前亮出来）
        val firstFramePending = !videoFrameLive &&
            SystemClock.elapsedRealtime() - startElapsedRealtime < 3_000L
        if (pv.visibility != android.view.View.VISIBLE || !surfaceVisible || firstFramePending) {
            runCatching { pv.getSubtitleView()?.setCues(null) }
            return
        }
        // 走到这里说明画面已经在这块 Surface 上（或已过 3 秒兜底）：把字幕层放出来
        if (!videoFrameLive) {
            videoFrameLive = true
            syncSubtitleLayer()
        }
        val view = runCatching { pv.getSubtitleView() }.getOrNull() ?: return
        val pos = player?.currentPosition ?: _positionMs.value
        val text = liveSubtitle.textAt(pos, _subtitleShiftMs.value)
        // 每条 tick 都重设：播放器在状态切换/轨道更新时会清空字幕视图，
        // 只在"文字变了"时更新，会让字幕在某些时刻整段消失
        runCatching {
            view.setCues(
                if (text.isNullOrEmpty()) emptyList()
                else listOf(androidx.media3.common.text.Cue.Builder().setText(text).build()),
            )
        }
        // 实时偏移同样贴在这层字幕上：字幕行数/字号变化时同步刷新可调范围与位移，
        // 否则大字号多行字幕会在旧区间里被推出屏幕。
        if (!text.isNullOrEmpty()) {
            if (text != liveCaptionGeometryText) {
                liveCaptionGeometryText = text
                captionGeomCues = listOf(androidx.media3.common.text.Cue.Builder().setText(text).build())
                applyCaptionPosition()
            }
        } else {
            liveCaptionGeometryText = null
        }
        if (liveSubtitleTickCount++ % 50 == 0) {
            Log.i(
                TAG,
                "实时字幕 tick pos=$pos shift=${_subtitleShiftMs.value} " +
                    "text=${text?.take(10)} 内含=${cuesInSubtitleView(view)}",
            )
        }
    }

    /** SubtitleView 内部真正持有的 cue 条数（反射读私有字段，仅排查用） */
    private fun cuesInSubtitleView(view: android.view.View): Int = runCatching {
        val f = view.javaClass.getDeclaredField("cues").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(view) as? List<Any?>)?.size ?: -1
    }.getOrElse { -1 }

    private var liveSubtitleTickCount = 0

    private var subtitleShiftJob: Job? = null

    /** 生成/复用偏移副本；同一份字幕只保留一个偏移档，避免反复微调把缓存撑大 */
    private fun buildShiftedSubtitle(basePath: String, name: String, offsetMs: Long): File {
        val source = File(basePath)
        val ext = name.substringAfterLast('.', "srt").lowercase()
        val baseKey = MessageDigest.getInstance("SHA-1")
            .digest(basePath.toByteArray()).joinToString("") { "%02x".format(it) }
        val out = File(app.cacheDir, "subs/shift_${baseKey}_$offsetMs.$ext")
        if (out.exists() && out.length() > 0L) return out
        // 同一份字幕的上一个偏移档已经没用了：它的时间轴是旧值，留着只会占地方
        runCatching {
            out.parentFile?.listFiles()?.forEach { old ->
                if (old.name.startsWith("shift_${baseKey}_") && old.name != out.name) old.delete()
            }
        }
        out.parentFile?.mkdirs()
        // 字幕文件通常是 UTF-8，但国内片源不少是 GBK。先按 UTF-8 严格解码，
        // 失败再退 GBK —— 直接当 UTF-8 读会把整片字幕变成问号。
        val raw = source.readBytes()
        val text = decodeSubtitle(raw)
        val shifted = SubtitleShift.shiftText(text, offsetMs, name)
        out.writeText(shifted, Charsets.UTF_8)
        return out
    }

    private fun decodeSubtitle(raw: ByteArray): String {
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8
        return runCatching { String(raw, Charset.forName("GBK")) }.getOrDefault(String(raw, Charsets.ISO_8859_1))
    }

    private fun resetSubtitleShift() {
        _subtitleShiftMs.value = 0L
        subtitleBasePath = null
        subtitleBaseName = null
        // 偏移量记在渲染器实例上。换集时如果没有把渲染器里的值也归零，
        // 新的一集（尤其内嵌字幕）会沿用上一集调过的延迟 —— 用户看到的是
        // 「换了个视频，字幕还是对不上，得再点一次归零」。
        offsetTextRenderer()?.offsetMs = 0L
    }

    /**
     * 把「画面内的高度比例」换算成「相对播放器容器的底部留白」。
     *
     * 只在「适应屏幕」（上下或左右有黑边）时补偿：铺满 / 强制比例模式画面本来就填满容器，
     * 换算没有意义。拿不到尺寸（还没布局、刚起播）时按原值走，不会抖。
     */
    private fun captionBottomFraction(inner: Float): Float {
        val pv = playerView ?: return inner
        val s = _state.value
        if (s.scaleMode != 0) return inner
        val pvW = pv.width
        val pvH = pv.height
        if (pvW <= 0 || pvH <= 0 || s.videoWidth <= 0 || s.videoHeight <= 0) return inner
        val shownH = pvW.toFloat() * s.videoHeight / s.videoWidth
        if (shownH >= pvH) return inner
        // 画面居中：上下各留同样高的黑边
        val gap = (pvH - shownH) / 2f / pvH
        return (gap + (1f - gap) * inner).coerceIn(0f, 0.9f)
    }

    /**
     * 让字幕层跟着画面层一起显隐。
     *
     * SubtitleView（含 libass 的 OVERLAY 绘制面）是普通 View，**不依赖 Surface**：
     * 起播 prepare 之后、首帧到达之前，字幕已经能按时间轴往上贴字。用户看到的就是
     * 「视频还没出来，字幕先播了一句」。转屏重建画面层时同理 —— 新 Surface 是黑的，
     * 字幕却已经亮着。
     *
     * 所以显隐条件只有一个：画面层真的在屏幕上、并且这块 Surface 上有帧
     * （[videoFrameLive]）。画面恢复时由首帧回调打开，不丢句；重建后若一直没新帧
     * （暂停态转屏），由 [resyncVideoSurfaceIfStale] 里的补帧逻辑兜底。
     */
    private fun syncSubtitleLayer() {
        val pv = playerView ?: return
        val view = runCatching { pv.getSubtitleView() }.getOrNull() ?: return
        val surface = pv.videoSurfaceView as? View
        val show = videoFrameLive && pv.visibility == View.VISIBLE &&
            (surface == null || surface.visibility == View.VISIBLE)
        val target = if (show) View.VISIBLE else View.INVISIBLE
        if (view.visibility != target) view.visibility = target
    }

    /**
     * 把 SubtitleView 从 Media3 的 AspectRatioFrameLayout 移到 PlayerView 根容器。
     *
     * 反编译 media3-ui 1.11.1 的 `exo_player_view.xml` 证实：`exo_subtitles` 是
     * `exo_content_frame`（AspectRatioFrameLayout）的子 View，match_parent 铺满该容器。
     * FIT 模式下 AspectRatioFrameLayout 按视频宽高比收缩自身，上下黑边在它外面 ——
     * 于是 SubtitleView 的高度只等于**视频画面高**：字幕往上最多推到上黑边沿、
     * 往下越过画面底沿即被父容器裁掉，正是「上方不能到顶、下方会被黑边遮挡」。
     *
     * 移到根容器后 SubtitleView 覆盖整个播放器（含上下黑边），且仍位于控制条之下；
     * 默认位置由 [captionBottomFraction] 换算进画面内，用户位移则可以自由推到黑边上。
     * 仍是同一个 SubtitleView 实例，Media3 的 cue 投递与 libass 绘制宿主都不受影响。
     */
    private fun relocateSubtitleView(pv: PlayerView) {
        val sub = runCatching { pv.getSubtitleView() }.getOrNull() ?: return
        val oldParent = sub.parent as? android.view.ViewGroup ?: return
        if (oldParent === pv) return
        val index = (pv.indexOfChild(oldParent) + 1).coerceAtMost(pv.childCount)
        oldParent.removeView(sub)
        sub.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        )
        pv.addView(sub, index)
        appliedCaptionBottomFraction = Float.NaN
        // SubtitleView 铺满根容器后，屏幕旋转 / 进入全屏 / 分屏都会改它的高宽；
        // 字幕位移与可调区间都按实际像素几何算，尺寸一变必须立刻重算并重新定位，
        // 否则会留在旧屏幕的像素位移上（旋转后不是越界就是到不了边）。
        sub.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) applyCaptionPosition()
        }
    }

    /** 原始 cue 组（未经亮度增强）：改档位时从原图重算，避免在已增强的位图上反复叠加 */
    private var lastCueGroup: androidx.media3.common.text.CueGroup? = null

    /**
     * 图形字幕亮度增强：在 PlayerView 内部的 onCues 监听**之后**注册，
     * 保证增强后的 cue 是最后写入 SubtitleView 的（Media3 按注册顺序回调 listener）。
     *
     * mpv / Kodi 对 PGS 位图只做色彩/亮度映射（像素已烘焙，无法改字形），这里同样只做
     * 可逆的颜色矩阵增益 + 偏移：把片源里偏灰的字色与抗锯齿灰边提亮，不加描边或光晕。
     * 纯白（255）已到 8-bit 上限，物理亮度仍由屏幕背光决定。
     */
    private fun attachGraphicSubtitleEnhancer() {
        val p = player ?: return
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                lastCueGroup = cueGroup
                // 几何记录由 applyGraphicSubtitleBrightness 统一写入（位图 cue 已按
                // 视频显示区重映射，直接记原始 cue 会让可调区间的尺寸用错一档）。
                applyGraphicSubtitleBrightness()
                // 换句即换行高：立刻按这一句的实际排版重算可调区间，并把位移夹回安全范围
                applyCaptionPosition()
            }
        })
    }

    private fun applyGraphicSubtitleBrightness() {
        val group = lastCueGroup ?: return
        val view = runCatching { playerView?.getSubtitleView() }.getOrNull() ?: return
        val level = captionStyle().brightness
        // 0 档=保持片源原样。图形字幕是烘焙位图（RGBA），亮度调节只做颜色矩阵
        // 变换（增益 + 偏移），不改字形、不描边、不加光晕。参考 mpv（gpu-next
        // 位图字幕按输出色彩/亮度映射）与 Kodi（PGS 调色板/色彩空间映射）的做法：
        // 接收端/播放器对图形字幕只能改像素亮度，不能凭空加笔画。
        // 纯白像素已到 255 上限，提亮主要作用于偏灰字色与抗锯齿灰边；0 档原样。
        val cues = group.cues.map { cue ->
            val bmp = cue.bitmap
            if (bmp == null) {
                cue
            } else {
                // 位图字幕（PGS/VobSub/DVB）的坐标要重新映射到「视频显示区」：
                // SubtitleView 被移到根容器后铺满整个播放器（含上下黑边），而 painter
                // 用 parentWidth × cue.size / parentHeight × cue.bitmapHeight 定宽高 ——
                // 竖屏播放 16:9 视频时父容器是竖屏高度，宽度按最大宽算，图片变得高而窄，
                // 看起来就是「图形字幕被压窄」。这里按视频实际显示矩形重算 size /
                // bitmapHeight / position / line，让它和画面等比。
                val adjusted = remapBitmapCueToVideoArea(cue)
                if (level <= 0) {
                    adjusted
                } else {
                    adjusted.buildUpon().setBitmap(enhanceGraphicBitmap(bmp, level)).build()
                }
            }
        }
        runCatching { view.setCues(cues) }
        // 记录实际写入 SubtitleView 的 cue（位图已按视频显示区重映射）：
        // 位置可调区间的计算必须用**真实排版尺寸**，否则竖屏时仍按旧 size 算，
        // 上下边界会差一大截（字幕贴不到沿 / 越界被裁）。
        if (cues.isNotEmpty()) captionGeomCues = cues
    }

    /**
     * 把位图字幕的归一化坐标从「整块 SubtitleView（含黑边）」换算到「视频实际显示区」。
     *
     * 根因：SubtitleView 是 match_parent 铺满 PlayerView 的，竖屏播放横屏视频时
     * 上下有大片黑边；`SubtitlePainter.setupBitmapLayout` 却用 W = view 宽、
     * H = view 高 去乘 `cue.size` / `cue.bitmapHeight`。PGS 的 size 本来就是
     * `bitmapWidth / videoPlaneWidth`（横屏里是 1/3 左右），乘到窄而高的竖屏上，
     * 宽度被压缩、高度却按竖屏高度算，于是字幕又细又长 —— 这就是「图形字幕被压窄」。
     *
     * 修法：求出视频画面在 SubtitleView 里的矩形 [left, top, w, h]（适应屏幕时
     * 上下黑边不算；铺满/强制比例时就是整块），再把 cue 的归一化量换到该矩形：
     *   size' = size × (视频宽 / 视图宽)
     *   bitmapHeight' = bitmapHeight × (视频高 / 视图高)
     *   position' = (left + position × 视图宽) / 视图宽  (= 视频左沿比例 + 相对视频的位置)
     *   line' = (top + line × 视图高) / 视图高
     * 左右锚点按 cue.positionAnchor 保留，上下锚点按 cue.lineAnchor 保留。
     */
    private fun remapBitmapCueToVideoArea(cue: Cue): Cue {
        val bmp = cue.bitmap ?: return cue
        val pv = playerView ?: return cue
        val viewW = pv.width.toFloat()
        val viewH = pv.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return cue
        val s = _state.value
        if (s.videoWidth <= 0 || s.videoHeight <= 0) return cue
        // 与 PlayerView 的 resizeMode 对齐：适应屏幕 = 等比缩小居中；铺满裁切 = 等比放大
        // 超出裁切（画面矩形比容器还大，可能负坐标）；强制 16:9 = 直接拉伸填满容器，坐标不用换。
        val scaleMode = s.scaleMode.coerceIn(0, 2)
        if (scaleMode == 2) return cue
        val videoAspect = s.videoWidth.toFloat() / s.videoHeight
        val viewAspect = viewW / viewH
        val rectW: Float
        val rectH: Float
        if (scaleMode == 1) {
            // ZOOM / cover
            if (videoAspect > viewAspect) {
                rectH = viewH
                rectW = viewH * videoAspect
            } else {
                rectW = viewW
                rectH = viewW / videoAspect
            }
        } else {
            // FIT / contain
            if (videoAspect > viewAspect) {
                rectW = viewW
                rectH = viewW / videoAspect
            } else {
                rectH = viewH
                rectW = viewH * videoAspect
            }
        }
        if (rectW <= 0f || rectH <= 0f) return cue
        val left = (viewW - rectW) / 2f
        val top = (viewH - rectH) / 2f
        // 画面本来就铺满容器：换算没有意义，也避免舍入误差反复改写 cue。
        if (kotlin.math.abs(rectW - viewW) < 0.5f && kotlin.math.abs(rectH - viewH) < 0.5f) return cue
        val size = cue.size
        val line = cue.line
        if (size == Cue.DIMEN_UNSET || !size.isFinite() || size <= 0f) return cue
        if (line == Cue.DIMEN_UNSET || !line.isFinite()) return cue
        // **换算的是归一化量本身，不是像素**：PGS 解析出来的 size / bitmapHeight /
        // position / line 本身就是按「视频平面」归一化的比例（bitmapW / planeW 等），
        // 在铺满的横屏里 W×size 就是对的像素宽。竖屏时整块 SubtitleView 比视频
        // 窗口窄而高：把每一维的比例乘上「该维在视图里的占比」，就得到视图坐标下
        // 等价的像素尺寸：
        //   视频区宽 rectW、高 rectH，视图宽 viewW、高 viewH
        //   size' = size × (rectW / viewW)     → 像素宽 = viewW×size' = size×rectW ✓
        //   bitmapHeight' = bh × (rectH / viewH) → 像素高 = bh×rectH ✓
        // 位置：视频内归一化坐标 x 在视图里位于 (left + x×rectW) / viewW；
        // SubtitlePainter 的 position / line 语义（见 setupBitmapLayout）正是
        // 「锚点(左/中/右沿、上/中/下沿)在父容器里的归一化位置」，所以同一线性映射即可。
        val ratioW = rectW / viewW
        val ratioH = rectH / viewH
        val newSize = (size * ratioW).coerceAtMost(1f)
        val bhRatio = cue.bitmapHeight
        val newBitmapHeight = if (bhRatio != Cue.DIMEN_UNSET && bhRatio.isFinite() && bhRatio > 0f) {
            (bhRatio * ratioH).coerceAtMost(1f)
        } else {
            // 没给 bitmapHeight（只给 bitmap）时按位图自身比例反推视频内高度比
            if (bmp.width <= 0) return cue
            val pxW = size * rectW
            val pxH = pxW * bmp.height / bmp.width
            (pxH / viewH).coerceAtMost(1f)
        }
        val newPos = left / viewW + cue.position * ratioW
        val newLine = top / viewH + line * ratioH
        return cue.buildUpon()
            .setSize(newSize)
            .setBitmapHeight(newBitmapHeight)
            .setPosition(newPos.coerceIn(0f, 1f))
            .setLine(newLine.coerceIn(0f, 1f), Cue.LINE_TYPE_FRACTION)
            .build()
    }

    /**
     * 位图字幕提亮：纯亮度变换，同尺寸输出、不改变字形几何与透明度。
     *
     * 只做一次颜色矩阵：`out = clamp(rgb * gain + lift)`，alpha 保持原值。
     * 不再做模糊晕影/白色外扩描边 —— 那类增强会改变字形粗细，观感是加描边
     * 而不是调亮度，且与 mpv / Kodi / VLC 的处理方式不一致（见调用处说明）。
     */
    private fun enhanceGraphicBitmap(source: android.graphics.Bitmap, level: Int): android.graphics.Bitmap {
        val fraction = level.coerceIn(0, 100) / 100f
        val out = android.graphics.Bitmap.createBitmap(
            source.width, source.height, android.graphics.Bitmap.Config.ARGB_8888,
        )
        val gain = 1f + 1.5f * fraction
        val lift = 24f * fraction
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = true
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply {
                    setScale(gain, gain, gain, 1f)
                    // 第 5 列是平移分量，范围 0..255
                    array[4] = lift
                    array[9] = lift
                    array[14] = lift
                },
            )
        }
        android.graphics.Canvas(out).drawBitmap(source, 0f, 0f, paint)
        return out
    }

    private fun applyCaptionStyle() {
        val view = playerView?.getSubtitleView() ?: return
        // 会话覆盖优先：播放页的临时调整只作用在这一轮播放上
        val s = captionStyle()
        // 每次应用都重申一次：一次性在 buildPlayer 里设过，但重开字幕 / 换轨之后
        // SubtitleView 可能按片源重置，内嵌样式一旦生效就会把 CaptionStyleCompat 顶掉。
        runCatching { view.setApplyEmbeddedStyles(false) }
        runCatching { view.setApplyEmbeddedFontSizes(false) }
        val sizeDp = when (s.size) {
            0 -> 14f
            1 -> 18f
            2 -> 22f
            else -> 27f
        }
        runCatching {
            view.setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, sizeDp)
            val fg = when (s.color) {
                1 -> 0xFFFFF176.toInt() // 淡黄：浅色画面里比纯白更不刺眼
                2 -> 0xFF80DEEA.toInt() // 青
                3 -> 0xFFA5D6A7.toInt() // 绿
                else -> android.graphics.Color.WHITE
            }
            val edgeType = when (s.edge) {
                0 -> androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE
                2 -> androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
                else -> androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE
            }
            view.setStyle(
                androidx.media3.ui.CaptionStyleCompat(
                    fg,
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                    edgeType,
                    android.graphics.Color.BLACK,
                    null,
                )
            )
            Log.i(
                TAG,
                "字幕样式应用：字号=${sizeDp}dp 颜色=${s.color} 描边=${s.edge}" +
                    " → edgeType=$edgeType directDir=${view.hashCode()}",
            )
        }
        // 底部留白只定「默认位置」：文字按画面内 8% 排，避开控制条与上下黑边。
        // 16:9 的片子放在 20:9 的手机上时，上下各有约 1/4 屏高的黑边，字幕如果按
        // 容器底边排，默认位置正好落在下方黑边里、还压住进度条（实测就是这样）。
        // 字号/描边写完后，立即按当前字幕的实际排版重算位移与可调区间。
        applyCaptionPosition()
        // 改档位/跨目录/换片尺寸时立刻按当前亮度重绘已显示的位图字幕
        applyGraphicSubtitleBrightness()
    }

    /** 最近一组有内容的字幕（两句之间的空档不清空），供真实排版几何计算使用 */
    private var captionGeomCues: List<Cue>? = null

    /** 实时偏移叠字最近一次用于几何计算的文本，避免每个 100ms tick 重复排版 */
    private var liveCaptionGeometryText: String? = null

    /** 最近一次写进 SubtitleView 的底部留白，避免每条 cue 重复 set 触发整层重排 */
    private var appliedCaptionBottomFraction = Float.NaN

    /** 字幕位置读数可用区间（含两端），随字幕实际排版与容器尺寸实时更新 */
    private val _captionLiftRange = MutableStateFlow(-20..40)
    val captionLiftRangeFlow: StateFlow<IntRange> = _captionLiftRange.asStateFlow()

    /** 仅用于量字幕文本行高的画笔：参数与 SubtitlePainter 的 textPaint 一致 */
    private val captionMeasurePaint = TextPaint().apply {
        isAntiAlias = true
        isSubpixelText = true
    }
    private var measuredTextKey: String? = null
    private var measuredTextHeight = 0

    private fun resetCaptionGeometry() {
        captionGeomCues = null
        lastCueGroup = null
        liveCaptionGeometryText = null
        measuredTextKey = null
    }

    /**
     * 把「默认留白 + 用户位移」落到字幕层，并按当前字幕的真实排版几何刷新可调区间。
     *
     * 这里不再用估算行高与固定底栏留白：
     *  · 文本 cue 按 SubtitlePainter 的同一套 StaticLayout 参数（字号、内边距、宽度、
     *    行距）量出实际块高，默认位置就是 painter 的 parentBottom − height − H×base；
     *  · 位图 cue（PGS / VobSub / DVB）按 painter 的 line/lineAnchor/size/bitmapHeight
     *    算出真实上下边；
     *  · 位移直接以「字幕块最上沿/最下沿贴到视图边缘」反推上下界，到界即停，
     *    不再留保守余量，也不会把字推出屏幕看不见。
     *  · 每次换句或容器尺寸变化都会重新夹取位移：上一条短、下一条长时也不会越界。
     */
    private fun applyCaptionPosition() {
        val pv = playerView ?: return
        val view = runCatching { pv.getSubtitleView() }.getOrNull() ?: return
        val base = captionBottomFraction(CAPTION_DEFAULT_INNER)
        if (appliedCaptionBottomFraction != base) {
            runCatching { view.setBottomPaddingFraction(base) }
            appliedCaptionBottomFraction = base
        }
        val heightPx = view.height
        if (heightPx <= 0) return
        val range = computeCaptionLiftRange(view, base)
        val oldRange = _captionLiftRange.value
        if (oldRange != range) _captionLiftRange.value = range
        val lift = captionStyle().liftPct.coerceIn(range.first.toFloat(), range.last.toFloat())
        val step = captionLiftStep()
        val target = -(step * lift * heightPx)
        val changed = view.translationY != target
        if (changed) view.translationY = target
        if (changed || oldRange != range) {
            Log.i(
                TAG,
                "字幕位置应用：读数=${captionStyle().liftPct}% 夹取=$lift% 区间=$range" +
                    " 平移=${target}px 高度=${heightPx}px",
            )
        }
    }

    /**
     * 当前字幕几何下允许的位移读数区间（含两端）。
     * 正数向上、负数向下，单位与 [captionLiftStep] 一致（每 1% 为 step × 视图高）。
     */
    private fun computeCaptionLiftRange(view: View, base: Float): IntRange {
        val viewH = view.height.toFloat()
        if (viewH <= 0f) return _captionLiftRange.value
        val step = captionLiftStep()
        if (step <= 0f) return 0..0
        val bounds = captionCueBoundsPx(view, base)
        val density = view.resources.displayMetrics.density
        // 2dp 只防描边/抗锯齿被父容器裁掉，视觉上就是贴住屏幕上下沿
        val edgeInset = 2f * density
        val topLimit = edgeInset
        val bottomLimit = viewH - edgeInset
        val pixelPerPct = step * viewH
        if (pixelPerPct <= 0f) return 0..0
        val maxUp = kotlin.math.floor(((bounds[0] - topLimit) / pixelPerPct).toDouble()).toInt()
        val minDown = kotlin.math.ceil(((bounds[1] - bottomLimit) / pixelPerPct).toDouble()).toInt()
        val lo = minDown.coerceIn(-200, 200)
        val up = maxUp.coerceIn(-200, 200)
        return if (lo <= up) lo..up else 0..0
    }

    /**
     * 按 SubtitlePainter（media3-ui 1.11.1）的实际排版公式，求出当前字幕在未平移时
     * 覆盖的上下包络 [minTop, maxBottom]，坐标为 SubtitleView 局部像素。
     *
     * 文本 cue 已被 AppRenderersFactory.normalize 重置为 line/position/size 未指定，
     * 走 painter 的「底部留白」分支：top = parentBottom − textHeight − (int)(H×base)。
     * 同时兼容显式 line 的 cue（按 fraction/number 与 anchor 计算并夹在父容器内）。
     */
    private fun captionCueBoundsPx(view: View, base: Float): FloatArray {
        val density = view.resources.displayMetrics.density
        val sizeDp = when (captionStyle().size) {
            0 -> 14f
            1 -> 18f
            2 -> 22f
            else -> 27f
        }
        val textSizePx = sizeDp * density
        val paddingX = (textSizePx * 0.125f + 0.5f).toInt()
        val parentLeft = view.paddingLeft.toFloat()
        val parentTop = view.paddingTop.toFloat()
        val parentRight = (view.width - view.paddingRight).toFloat()
        val parentBottom = (view.height - view.paddingBottom).toFloat()
        val w = parentRight - parentLeft
        val h = parentBottom - parentTop
        // 与 SubtitlePainter 默认分支一致：parentBottom - height - (int)(H * fraction)
        val defaultBottom = parentBottom - (h * base).toInt()
        var minTop = Float.POSITIVE_INFINITY
        var maxBottom = Float.NEGATIVE_INFINITY
        fun include(topPx: Float, bottomPx: Float) {
            if (topPx < minTop) minTop = topPx
            if (bottomPx > maxBottom) maxBottom = bottomPx
        }

        for (cue in captionGeomCues.orEmpty()) {
            val bmp = cue.bitmap
            if (bmp != null) {
                // setupBitmapLayout：宽度=round(W×size)，高=round(H×bitmapHeight) 或按位图比例
                val size = cue.size
                val line = cue.line
                if (size == Cue.DIMEN_UNSET || line == Cue.DIMEN_UNSET) continue
                if (!size.isFinite() || !line.isFinite() || size <= 0f) continue
                val bw = kotlin.math.round(w * size)
                if (bw <= 0f) continue
                val bh = when {
                    cue.bitmapHeight != Cue.DIMEN_UNSET && cue.bitmapHeight.isFinite() ->
                        kotlin.math.round(h * cue.bitmapHeight)
                    bmp.width > 0 -> kotlin.math.round(bw * bmp.height / bmp.width)
                    else -> kotlin.math.round(h * 0.06f)
                }
                val lineY = parentTop + h * line
                val yTop = when (cue.lineAnchor) {
                    Cue.ANCHOR_TYPE_END -> lineY - bh
                    Cue.ANCHOR_TYPE_MIDDLE -> (2f * lineY - bh) / 2f
                    else -> lineY
                }.let { kotlin.math.round(it) }
                include(yTop, yTop + bh)
                continue
            }
            val text = cue.text
            if (text.isNullOrEmpty()) continue
            val availWidth = w.toInt() - 2 * paddingX
            if (availWidth <= 0) continue
            val layoutWidth = if (cue.size != Cue.DIMEN_UNSET && cue.size.isFinite() && cue.size > 0f) {
                (availWidth * cue.size).toInt()
            } else {
                availWidth
            }
            if (layoutWidth <= 0) continue
            val plain = text.toString()
            val alignment = cue.textAlignment ?: Layout.Alignment.ALIGN_CENTER
            val key = "$layoutWidth|$textSizePx|$alignment|$plain"
            val textHeight = if (key == measuredTextKey) {
                measuredTextHeight
            } else {
                val layout = StaticLayout.Builder.obtain(
                    plain, 0, plain.length,
                    captionMeasurePaint.apply {
                        this.textSize = textSizePx
                        typeface = null
                    },
                    layoutWidth,
                )
                    .setAlignment(alignment)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(true)
                    // 与 SubtitlePainter 的 legacy StaticLayout 构造保持同一断行策略
                    .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build()
                layout.height.also {
                    measuredTextKey = key
                    measuredTextHeight = it
                }
            }
            if (textHeight <= 0) continue
            var cueTop = when {
                cue.line == Cue.DIMEN_UNSET -> defaultBottom - textHeight
                cue.lineType == Cue.LINE_TYPE_NUMBER -> {
                    // 与 painter 的数字行号分支一致（正常文本 cue 已被 normalize 成未指定）
                    val firstLineHeight = textHeight.coerceAtLeast(1)
                    if (cue.line >= 0f) {
                        kotlin.math.round(cue.line * firstLineHeight) + parentTop
                    } else {
                        kotlin.math.round((cue.line + 1f) * firstLineHeight) +
                            parentBottom - textHeight
                    }
                }
                else -> {
                    val lineY = kotlin.math.round(h * cue.line) + parentTop
                    when (cue.lineAnchor) {
                        Cue.ANCHOR_TYPE_END -> lineY - textHeight
                        Cue.ANCHOR_TYPE_MIDDLE -> (2f * lineY - textHeight) / 2f
                        else -> lineY
                    }.let { kotlin.math.round(it) }
                }
            }
            if (cue.line != Cue.DIMEN_UNSET) {
                // painter 会把显式定位的文本夹回父容器内
                if (cueTop + textHeight > parentBottom) cueTop = parentBottom - textHeight
                if (cueTop < parentTop) cueTop = parentTop
            }
            include(cueTop, cueTop + textHeight)
        }
        if (minTop == Float.POSITIVE_INFINITY || maxBottom == Float.NEGATIVE_INFINITY) {
            // 还没有字幕时按当前字号单行高 + 默认底部位置估算，量到真字幕后再覆盖
            captionMeasurePaint.apply {
                textSize = textSizePx
                typeface = null
            }
            val fm = captionMeasurePaint.fontMetrics
            val lineH = kotlin.math.ceil((fm.descent - fm.ascent).toDouble())
                .toFloat().coerceAtLeast(1f)
            return floatArrayOf(defaultBottom - lineH, defaultBottom)
        }
        return floatArrayOf(minTop, maxBottom)
    }

    /**
     * 每档位移占播放器容器（含黑边）高度的比例，上下同一步长，长按手感一致。
     * 固定 1% 屏高/档，真正的上下界由 [computeCaptionLiftRange] 按当前字幕几何算。
     */
    private fun captionLiftStep(): Float {
        val base = captionBottomFraction(CAPTION_DEFAULT_INNER)
        return (1f - base) / 100f
    }

    /** 兼容旧调用：当前可调区间（实时值见 [captionLiftRangeFlow]） */
    fun captionLiftRange(): IntRange = _captionLiftRange.value

    /** 字幕默认留白（相对视频画面底边） */
    private const val CAPTION_DEFAULT_INNER = 0.08f

    fun init(
        context: Context,
        servers: ServerRepo,
        history: HistoryRepo,
        queueStore: QueueRepo,
        settingsRepo: SettingsRepo,
        progress: PlaybackProgressRepo,
        local: LocalVideoRepo,
        folderPrefs: com.yaoahos.mypureplayer.data.PlaybackPrefsRepo,
        streams: StreamRepo,
    ) {
        if (::app.isInitialized) return
        app = context.applicationContext
        DlnaRenderer.setContext(app)
        serverRepo = servers
        historyRepo = history
        localRepo = local
        streamRepo = streams
        progressRepo = progress
        queueRepo = queueStore
        this.settingsRepo = settingsRepo
        this.playbackPrefs = folderPrefs

        // 媒体会话服务在进入播放页时启动（见 attach），这里不做：应用冷启动就拉起
        // 前台服务既无必要，也会让「还没播放就出现媒体通知」。

        scope.launch {
            settingsRepo.settings.collect {
                val previousMode = settings.playMode
                val captionChanged = settings.subtitleSize != it.subtitleSize ||
                    settings.subtitleColor != it.subtitleColor ||
                    settings.subtitleEdge != it.subtitleEdge ||
                    settings.subtitleLiftPct != it.subtitleLiftPct ||
                    settings.subtitleBitmapBrightness != it.subtitleBitmapBrightness
                val boostChanged = settings.volumeBoost != it.volumeBoost
                settings = it
                // 字幕外观与音量增强都直接作用于已创建的播放器，设置一变就立刻生效，
                // 不用退出重进播放页
                if (captionChanged) {
                    refreshEffectiveCaption()
                    applyCaptionStyle()
                }
                if (boostChanged) applyVolumeBoost()
                // 静音是应用内播放器音量，不改系统媒体音量；设置变更立即落到当前播放器
                applyMuted()
                if (sessionPlayMode == null) {
                    _state.update { s -> s.copy(playMode = it.playMode) }
                    // 全局顺序切到随机、或冷启动时本来就是随机（previousMode 同为 SHUFFLE）；
                    // 其余设置变化不能打断正在进行的随机轮次。
                    if (it.playMode == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE &&
                        (previousMode != com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE ||
                            (!_state.value.ended && shuffleDeck.roundSize != activeItems.size))
                    ) resetShuffleRound()
                }
            }
        }
        scope.launch {
            val restored = queueStore.load()
            if (_queue.value.isEmpty()) {
                // 上次退出前删掉的内容可能还留在队列里（旧版本删除不清队列、或用户在
                // 系统相册里删了文件、或删掉了串流）：恢复时按「这条记录还指向一个
                // 存在的东西吗」过滤一次，别留给用户一个播到就报错的播放列表。
                // content:// 条目没有 localPath 的保持原样（问不到就算在）。
                //
                // 串流必须一起过滤：队列里存的是**加入那一刻的快照**，删掉串流不会
                // 回头清理队列，以前这里只查本地文件，于是「正在播放」里留着已删的串流，
                // 恢复后点进去一直失败。判据与起播时的 [missingReasonForNavigation] 同源。
                val alive = withContext(Dispatchers.IO) {
                    restored.filterNot { item ->
                        when (item.source) {
                            MediaSource.LOCAL ->
                                item.localPath?.let { p -> !File(p).exists() } == true
                            MediaSource.STREAM ->
                                !(streamRepo?.isAlive(item.id, item.uri) ?: true)
                            MediaSource.SMB -> false
                        }
                    }
                }
                _queue.value = alive
                if (alive.size != restored.size) queueStore.save(alive)
            }
        }
    }

    // ---------------------------------------------------------------- 播放器构建

    /**
     * 懒加载 Media3 ExoPlayer。用 ass-media 的 withAssSupport 构建：
     * 保留其 Matroska 图形字幕提取能力，ASS/SSA 走 CUES 模式重排为可调样式文本
     * （卡拉OK / 矢量绘图等高级特效不保留，换取字号/颜色/描边/位置可调）。
     *
     * Media3 是纯 Java/Kotlin 实现，不存在 libVLC 那种「加载 .so 失败即 System.exit」的坑，
     * 因此这里不需要 native 探测；唯一可能失败的是 libass 原生库缺失，用 runCatching 兜住。
     */
    /**
     * 供媒体会话服务取播放器实例。
     *
     * 播放器归本单例所有（跨页面复用，投屏与字幕都挂在上面），会话只借用、不持有所有权。
     * 应用尚未初始化时返回 null，让服务自行退出，而不是拿空 context 去建播放器。
     */
    fun playerForSession(): ExoPlayer? {
        if (!::app.isInitialized) return null
        return ensurePlayer()
    }

    /**
     * 当前**实际生效**的解码方式（true=硬解），UI 开关必须读它而不是目录偏好。
     *
     * 2026-12-14 修复「假切换」：自动回退会置位 forcingSoftware/HardwareForCurrent
     * 覆盖目录偏好，但 `startAt` 重建 state 时只写了目录偏好 ——
     * 于是播放器**实际在软解播**、开关却显示「硬件解码」。UI 与实际两张皮。
     * 这个函数与 [ensurePlayer] 里的 softwareDecode 判定用同一套优先级：
     *   本条强制硬解 > 本条强制软解 > 目录偏好 > 全局设置。
     */
    private fun effectiveHardwareDecode(): Boolean =
        !(!forcingHardwareForCurrent &&
            (forcingSoftwareForCurrent ||
                !(folderPrefs().hardwareDecode ?: settings.hardwareDecode)))

    @Synchronized
    private fun ensurePlayer(): ExoPlayer? {
        player?.let { return it }
        // 与 AppRenderersFactory 用同一份判定，保证信息面板里的「直通/解码」与真实输出一致
        audioCapabilities = runCatching {
            androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(app)
        }.getOrNull()
        val created = runCatching {
            // 先建 PlayerView，把它的 SubtitleView 交给 libass 作为 OVERLAY 的绘制宿主。
            // 从 view_player.xml 充气：surface_type=surface_view（HDR 必需，原因见该布局注释）。
            // 配套改动：播放页转场已从水平滑动改成淡入淡出，否则 SurfaceView 不跟随位移。
            if (playerView == null) {
                playerView = (android.view.LayoutInflater.from(app)
                    .inflate(R.layout.view_player, null) as PlayerView).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    resizeMode = scaleModes[_state.value.scaleMode.coerceIn(0, scaleModes.lastIndex)]
                }
                relocateSubtitleView(playerView!!)
            }
            val subtitleView = playerView?.getSubtitleView()
            // 字幕渲染走 CUES：外挂 ASS/SSA 由 AdjustableAssParser 解析成文本交给
            // SubtitleView 排版；MKV 内嵌 ASS/SSA 仍由 libass（AssHandler）按片源样式
            // 渲染成位图 cue，外观不可调。
            //
            // 之前用 OVERLAY_OPEN_GL：libass 把整帧字幕画成纹理叠在画面上，字幕的
            // 字号、颜色、描边、字距全部来自字幕文件本身 —— `setApplyEmbeddedStyles`
            // 在这个模式下根本不参与（cue 被 AssNoOpSubtitleParser 丢掉了），
            // 于是「设置里调字号完全没反应」；同时 ASS 的 PlayRes / `\fsp` / ScaleX
            // 原样生效，在非 16:9 的屏幕上就是字被拉开、行宽超过画面。
            // 这两条正是用户反馈的「字幕不能调节 + 字幕拉宽」。
            //
            // CUES 模式下这两条一起消失：字号/颜色/描边/位置统一走 applyCaptionStyle，
            // 文本也不再带 ASS 的坐标与缩放。代价是 ASS 的高级排版（卡拉OK、绘图、
            // 定位到画面里的标语）会退化成居中的普通字幕 —— 与「看得清、调得动」相比，
            // 这个取舍与设置项本身的设计意图一致。
            subtitleView?.setApplyEmbeddedStyles(false)
            subtitleView?.setApplyEmbeddedFontSizes(false)
            applyCaptionStyle()
            // 手工装配 ass-media 的三块，而不是用 buildWithAssSupport：后者把外挂
            // 字幕的 SubtitleParser.Factory 写死成库自己的 AssSubtitleParserFactory，
            // 那条路把外挂 ASS 也渲染成位图 cue，字号/颜色/描边/位置四项全部失效。
            // 这里保留它的 Matroska 提取器（内嵌 ASS/SSA 与 PGS 位图字幕仍正常），
            // 把外挂 ASS/SSA 的 parser 换成 AdjustableAssParserFactory：文本由
            // SubtitleView 排版，四项设置才真正作用到画面上（见 AdjustableAssParser）。
            val assHandler = AssHandler(AssRenderType.CUES, AssHandlerConfig())
            val baseExtractors: androidx.media3.extractor.ExtractorsFactory =
                DefaultExtractorsFactory()
            val extractorsFactory = baseExtractors.withAssMkvSupport(
                AssSubtitleParserFactory(assHandler),
                assHandler,
            )
            // （这里原来有一段「把 TsExtractor 插到最前 + 强制 sniff」的补丁，
            //  2026-13 已删除：TS 系（ts/m2ts/mts/m2t/tp/trp）从 VIDEO_EXTS 摘掉后，
            //  界面上不会再有这类文件，补丁也就没有服务对象。
            //  它当时要解决的问题是「TsExtractor.sniff 认不出 192 字节包长的 BDAV」，
            //  而 BDAV 恰恰是蓝光原盘 .m2ts 的形态 —— 见 Formats.VIDEO_EXTS 注释。）

            val mediaSourceFactory = DefaultMediaSourceFactory(
                SmbRoutingDataSource.Factory(app),
                extractorsFactory,
            ).setSubtitleParserFactory(AdjustableAssParserFactory())
            val baseRenderers: androidx.media3.exoplayer.RenderersFactory = AppRenderersFactory(
                app,
                // 三级判定：本条强制硬解 > 本条强制软解 > 目录偏好 > 全局设置。
                // forcingSoftware/HardwareForCurrent 由「解码失败自动回退」置位 ——
                // 那一条片子某种解码已证明放不出画面，重建时必须直接走另一种。
                softwareDecode = !effectiveHardwareDecode(),
            ) { bitmap -> noteSubtitleCueKind(bitmap) }
                .setExtensionRendererMode(
                    androidx.media3.exoplayer.DefaultRenderersFactory
                        .EXTENSION_RENDERER_MODE_ON,
                )
            val renderersFactory = baseRenderers.withAssSupport(assHandler)
            // smb:// 走直连数据源（复用 SMB 句柄、seek 不重新握手），其余走默认源。
            ExoPlayer.Builder(app)
                .setMediaSourceFactory(mediaSourceFactory)
                .setRenderersFactory(renderersFactory)
                .setLoadControl(
                    // 内网高带宽场景的缓冲策略：起播、seek 恢复都要快，不需要弱网那套大缓冲。
                    // - bufferForPlayback=500ms / AfterRebuffer=750ms：seek 后只要 0.75 秒数据就恢复播，
                    //   配合 1MB 预读与 SMB 吞吐（实测 17-19MB/s），快进/快退不再转几秒圈；
                    // - minBuffer=5s：50Mbps 视频约 31MB，够抗抖动又不会过度预读抢带宽；
                    // - maxBuffer=30s：上限兜底，避免长时间挂着吃内存。
                    // 若以后要兼顾弱网，可按网络探测结果动态切一组更大阈值。
                    androidx.media3.exoplayer.DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            /* minBufferMs = */ 5_000,
                            /* maxBufferMs = */ 30_000,
                            /* bufferForPlaybackMs = */ 500,
                            /* bufferForPlaybackAfterRebufferMs = */ 750,
                        )
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build(),
                )
                // 系统解码器不够用时才走 FFmpeg（DTS / DTS-HD / TrueHD）：
                // EXTENSION_RENDERER_MODE_ON 把扩展排在所有系统渲染器之后，
                // AAC/AC3 这些设备自带的编码仍然走硬解，功耗与延迟不变。
                // 解码方式在建播放器时就得定下来：渲染器只在构造时挑一次 codec，
                // 切换开关由 toggleHardwareDecode() 重建播放器生效。
                .build()
                .apply {
                    assHandler.init(this)
                    playWhenReady = true
                    addListener(playerListener)
                    addAnalyticsListener(decoderInitListener)
                }
        }.getOrElse { e ->
            Log.e(TAG, "创建 Media3 播放器失败", e)
            _state.update {
                it.copy(engineMissing = true, error = "播放内核初始化失败，请重启应用后重试。")
            }
            return null
        }
        player = created
        playerView?.setPlayer(created)
        attachGraphicSubtitleEnhancer()
        // 播放器可能是刚为切换解码方式重建的：会话还绑着旧实例，换过去
        PlaybackSessionService.swapPlayer(created)
        // 播放器一建好就把音量增强接着用上：优先当前目录的调节，没调过再用全局；
        // 静音是全局偏好。两者都不该每次起播重设
        applyVolumeBoost()
        applyMuted()
        // 新建的播放器带全新渲染器，把当前字幕偏移重新写进去，否则换片后延迟丢失
        applySubtitleOffset()
        // 画面层是新的 View，镜像状态要重新落一次
        applyMirror()
        startPositionPoller()
        return created
    }

    // ---------------------------------------------------------------- 视图挂载

    /**
     * Media3 的比例框在窗口尺寸变化后偶发只按旧尺寸测量：画面缩在左上，
     * 右侧和底部留黑。切一次比例能强制重测，但过一会又被宽高比回调拉回去。
     * 这里在容器尺寸变化与视频尺寸变化时主动重测，保证内容框始终居中铺满可用区域。
     *
     * 分四次重测（立即 / 120ms / 320ms / 800ms）：进入播放页时窗口正在做转屏动画，
     * 容器这一帧量到的还是旧尺寸；转场落位（300ms）之后 Surface 还可能再被重建一次。
     * 最后一档 800ms 是「转场结束后的兜底自检」，专门抓 Surface 几何没跟上窗口的情况。
     */
    /**
     * 退出小窗后强制重排画面层。
     *
     * PIP 期间 PlayerView 挂在小窗容器里（SurfaceControlViewHost，尺寸只有几百像素）。
     * 系统把 Activity 还原成全屏时，Compose 会重新给 AndroidView 布局，但 SurfaceView
     * 的 SurfaceControl 有可能仍按小窗矩形合成 —— 真机实测画面停在左上角约 540×300，
     * 右下整片黑，而字幕层按全屏算，两者位置完全脱节，看起来就像「黑屏」。
     *
     * 这里把重建次数清零并按当前容器重排一次、再强制重建一次画面层。
     * 延迟与窗口还原动画错开，等容器真正拿到全屏尺寸后再动手。
     */
    fun forceVideoRelayout() {
        surfaceResyncCount = 0
        lastSurfaceResyncAt = 0L
        lastMismatchAt = 0L
        requestVideoRelayout()
        val sv = playerView?.videoSurfaceView
        sv?.postDelayed({
            if (sv.isAttachedToWindow) resyncVideoSurfaceIfStale(force = true)
        }, 260L)
    }

    private fun requestVideoRelayout() {
        val view = playerView ?: return
        for (delayMs in longArrayOf(0L, 120L, 320L, 800L)) {
            view.postDelayed({
                if (!view.isAttachedToWindow) return@postDelayed
                val frame = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
                (frame?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    if (lp.gravity == Gravity.NO_GRAVITY) {
                        lp.gravity = Gravity.CENTER
                        frame.layoutParams = lp
                    }
                }
                frame?.requestLayout()
                view.requestLayout()
                view.videoSurfaceView?.requestLayout()
                // 视图重排不发生效的那一类失真，在这里兜住
                resyncVideoSurfaceIfStale()
            }, delayMs)
        }
    }

    /**
     * 视频层几何失真自愈。
     *
     * 转屏后 SurfaceView 的画面可能只占内容框的一部分：真机实测视频区 1094×605 贴在
     * 左上角，正好是 1920×1080 内容框的 0.5625 倍 —— 也就是**竖屏窗口宽度 1080**
     * 除以横屏宽度。这一层失真在 View 上完全看不出来：
     * - `view.width/height` 是对的（1920×1080）；
     * - `holder.surfaceFrame` 也是对的（它报的是「请求的」尺寸，不是 SurfaceControl 实际矩形）。
     *
     * 所以不能靠比对尺寸来发现，只能**在方向翻转时无条件重建一次**：把可见性翻一下会让
     * SurfaceView 销毁并按当前窗口重建 SurfaceControl。代价是丢两三帧，因此只在
     * 「横竖属性变了」或「明确检测到失真」时做，且每次挂载有次数上限。
     */
    private fun resyncVideoSurfaceIfStale(force: Boolean = false) {
        val sv = playerView?.videoSurfaceView as? android.view.SurfaceView ?: return
        if (!sv.isAttachedToWindow || sv.width <= 0 || sv.height <= 0) return
        // Surface 本身还没就绪（刚 attach、正在创建）：这时候拆了重挂没有意义，
        // 只会把 SurfaceView 卡在"一直在建"的状态里。等它建好后的自检再来判断。
        if (runCatching { sv.holder.surface?.isValid != true }.getOrDefault(true)) {
            // 强制重建是一次性判定（首帧后只判一次），跳过就再也没机会补 —��
            // 这里等 Surface 建好再试一次，次数仍受 surfaceResyncCount 约束。
            if (force && surfaceResyncCount < 8) {
                sv.postDelayed({
                    if (sv.isAttachedToWindow) resyncVideoSurfaceIfStale(force = true)
                }, 200L)
            }
            return
        }
        if (surfaceResyncing || surfaceResyncCount >= 8) return
        // 这里的去抖交给 [scheduleSurfaceResync]（removeCallbacks + postDelayed 天然合并），
        // 不再自己按 600ms 卡：转屏时容器尺寸会连续变好几次，按时间窗卡会让最后一次
        // 落定后的那次重建被前面的记录挡掉 —— 正是「画面停在左半边」一直修不掉的原因。
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force) {
            // 判据一（主）：Surface 创建时的 View 尺寸 vs 现在的 View 尺寸。
            //
            // 这是唯一可靠的信号。surfaceFrame 报的是「请求的尺寸」，重建后永远看着
            // 是新的，但 SurfaceControl 的真实矩形可能仍停在创建那一刻 —— 真机日志
            // 里就是「重建视频层 view=2001x1080 → Surface 就位 view=1080x582」，
            // 画面缩在竖屏尺寸里（用户说的「视频缩小播放」）。只看 surfaceFrame
            // 会把这种情况判成正常，于是再也不会纠第二次。
            val bornStale = surfaceBornW > 0 && surfaceBornH > 0 &&
                (sv.width != surfaceBornW || sv.height != surfaceBornH)
            // 判据二（兜底）：surfaceFrame 与 View 尺寸不一致（老路径，保留给
            // 没走过重建、只在中途改了容器尺寸的场景）。原点不参与判定，
            // 居中布局本来就有左右黑边。
            val frame = runCatching { sv.holder.surfaceFrame }.getOrNull()
            val frameStale = frame != null && frame.width() > 0 && frame.height() > 0 &&
                (frame.width() != sv.width || frame.height() != sv.height)
            // Surface 还没建出来时 surfaceFrame 是 0×0（起播的头几百毫秒、刚 attach 时都是）。
            // 这不是失真，是"还没到时候"：此时重建只会把正在创建的 Surface 反复拆掉，
            // 白白拖慢首帧（实测把 275ms 拖到 745ms），甚至让 SurfaceControl 真的错位。
            if (frame != null && frame.width() <= 0 && frame.height() <= 0 && !bornStale) return
            if (!bornStale && !frameStale) {
                lastMismatchAt = 0L
                return
            }
            // 起播头一秒不判：这一秒里比例框、内容框、Surface 都还在各自落位，
            // 单次采样很容易"看着不一致、下一帧又对了"。在这里动手，就是
            // 「圈刚消失又黑一下」—— 重建本身要拆挂 Surface，代价比等一帧大得多。
            //
            // 但**不能就这样 return**：首帧后那次自检（+160ms）正好落在窗口里，
            // 一 return 这一轮就再也没人采样了。真机复现的「视频缩在左上角」
            // （11:23:04 Surface 就位 1080x607 → .563 容器 1920x1080，之后再无日志）
            // 走的就是这条路。窗口里先忍着，到点必须把采样约回来。
            if (now - startElapsedRealtime < START_SURFACE_QUIET_MS) {
                scheduleQuietWindowRecheck(START_SURFACE_QUIET_MS - (now - startElapsedRealtime))
                return
            }
            // **连续两次都量到同一组错误尺寸**才动手。一次采样不足以证明失真，
            // 而重建会丢两三帧，宁可多测一次。两次之间隔 200ms，转屏动画
            // （300ms）落位后的那次复检正好能确认。
            // 连续两次都量到「同一组 View 尺寸仍与基线不符」才动手：一次采样不足以
            // 证明失真，而重建会丢两三帧，宁可多测一次。两次之间隔 200ms，转屏动画
            // 落位后的那次复检正好能确认。
            val sameAsBefore = lastMismatchAt > 0L && now - lastMismatchAt in 80L..1_500L &&
                lastMismatchW == sv.width && lastMismatchH == sv.height
            if (!sameAsBefore) {
                lastMismatchAt = now
                lastMismatchW = sv.width
                lastMismatchH = sv.height
                Log.d(
                    TAG,
                    "画面层待确认 view=${sv.width}x${sv.height} " +
                        "born=${surfaceBornW}x${surfaceBornH}",
                )
                val view = playerView
                view?.postDelayed({
                    if (view.isAttachedToWindow) resyncVideoSurfaceIfStale()
                }, 200L)
                return
            }
            lastMismatchAt = 0L
            Log.i(
                TAG,
                "画面层失真 view=${sv.width}x${sv.height} " +
                    "born=${surfaceBornW}x${surfaceBornH}",
            )
        }
        lastSurfaceResyncAt = now
        surfaceResyncing = true
        surfaceResyncCount++
        Log.i(
            TAG,
            "重建视频层：force=$force view=${sv.width}x${sv.height} 次数=$surfaceResyncCount",
        )
        // 翻可见性、setPlayer(null)/setPlayer(p) 在真机上**都不够**：media3 复用同一个
        // SurfaceView 实例，图层矩形不会重算。SurfaceFlinger 里能看到真相：
        //   bounds={210,0,607,1290}  toDisplayTransform scale x=0.5625
        // —— 1920×1080 的画面被按竖屏坐标塞进一小块，所以只能从"重新挂到父容器"入手：
        // removeView + addView 会走 onAttachedToWindow，SurfaceControl 按当前窗口重建。
        val parent = sv.parent as? android.view.ViewGroup
        val lp = sv.layoutParams
        if (parent != null) {
            val index = parent.indexOfChild(sv)
            // 重建前先藏字幕：新 Surface 从空的开始，字幕层不能抢在画面前面亮。
            videoFrameLive = false
            syncSubtitleLayer()
            runCatching {
                parent.removeView(sv)
                parent.addView(sv, index.coerceAtLeast(0), lp)
            }
        } else {
            sv.visibility = View.INVISIBLE
            sv.postDelayed({ if (sv.isAttachedToWindow) sv.visibility = View.VISIBLE }, 48L)
        }
        surfaceResyncing = false
        // 新建后比例框要按新 Surface 再排一次
        playerView?.requestLayout()
        // 新 Surface 上没有旧画面：暂停态转屏时解码器没有新帧可出，画面会一直黑着
        // 直到用户点播放 —— 这是「横屏切竖屏黑屏」最常见的形态（暂停着转一下屏）。
        // 播放中偶尔也会遇到 flush 后迟迟不出帧（网络抖动、渲染器换面）。
        // 400ms 后这块 Surface 还没有画面，就主动 seek 回当前位置让渲染器重吐一帧
        // （本地/网络都只读关键帧附近一小段），代价远小于让用户对着黑屏手动点一次播放。
        sv.postDelayed({
            if (!videoFrameLive) {
                val pl = player
                if (pl != null && pl.playbackState == Player.STATE_READY) {
                    runCatching { pl.seekTo(pl.currentPosition) }
                }
            }
        }, 400L)
        // 兜底：1.2 秒内还没有新帧（个别 ROM 的 flush 回调丢失），也把字幕层放出来，
        // 宁可字幕早一帧，也不能整段消失。
        sv.postDelayed({
            if (!videoFrameLive && player?.isPlaying == true) {
                videoFrameLive = true
                syncSubtitleLayer()
            }
        }, 1_200L)
        // 重建后隔一帧复检：**必须用 born 基线判定，不能走 force=false 的 surfaceFrame
        // 分支** —— 第一次重建常常发生在窗口刚转、布局还没落位的那一帧，Surface 会按
        // 竖屏尺寸（实测 1080x582）创建，而窗口已经是 2001x1080。这时 surfaceFrame
        // 报的是请求尺寸、看着正常，只有「Surface 创建时的 View 尺寸」能发现还差一次。
        sv.postDelayed({
            if (sv.isAttachedToWindow) {
                val stillStale = surfaceBornW > 0 && surfaceBornH > 0 &&
                    (sv.width != surfaceBornW || sv.height != surfaceBornH)
                resyncVideoSurfaceIfStale(force = stillStale)
            }
        }, 96L)
    }

    private var surfaceResyncing = false
    /** 每次挂载最多重建几次：正常一两次就够，多了说明另有原因，继续翻只会闪屏 */
    private var surfaceResyncCount = 0
    private var lastSurfaceResyncAt = 0L

    /** 落位窗口到点后的那次补采样是否已经排上（避免同一轮里排出一串回调） */
    private var quietRecheckPending = false

    /**
     * 起播落位窗口（[START_SURFACE_QUIET_MS]）结束的那一刻回来再采样一次。
     *
     * 窗口内不动手是对的，但"这一轮没人再来看"就是漏洞：首帧后的自检通常落在窗口里，
     * 于是渲染成小窗的 SurfaceControl 一直没人纠正。这里只排一次，不叠加。
     */
    private fun scheduleQuietWindowRecheck(delayMs: Long) {
        val view = playerView ?: return
        if (quietRecheckPending || surfaceResyncCount >= 8) return
        quietRecheckPending = true
        view.postDelayed({
            quietRecheckPending = false
            if (view.isAttachedToWindow) resyncVideoSurfaceIfStale()
        }, delayMs.coerceAtLeast(60L) + 60L)
    }

    /**
     * 这块 Surface **创建那一刻**的 View 尺寸。
     *
     * SurfaceControl 的矩形是在 Surface 创建时按当时窗口算死的，之后窗口转了它不会跟着改；
     * 而 `holder.surfaceFrame` 报的是「请求的尺寸」，永远看起来是对的 —— 所以不能靠它判定。
     * 唯一可靠的信号是：首帧到达时 View 的尺寸已经和创建时不同，说明窗口在 Surface 建好
     * 之后变过（竖屏列表点开横屏视频就是这条路），必须强制重建一次。
     */
    private var surfaceBornW = 0
    private var surfaceBornH = 0

    private val surfaceSizeWatcher = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(holder: android.view.SurfaceHolder) = recordSurfaceBirth()

        // 关键：surfaceChanged **不能**更新基线。
        // 窗口转过去之后平台会回调 surfaceChanged(2001x1080)，但 SurfaceControl 的矩形
        // 仍是创建时（竖屏 1080 宽）那一份，画面因此缩在左上角 —— 真机上就是这么复现的。
        // 所以基线只认 surfaceCreated；下一个 surfaceChanged 之后的画面是否正确，
        // 由下一次重建后新的 surfaceCreated 重新确立。
        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = Unit
    }

    private fun recordSurfaceBirth() {
        val sv = playerView?.videoSurfaceView ?: return
        surfaceBornW = sv.width
        surfaceBornH = sv.height
        Log.i(TAG, "Surface 就位 view=${surfaceBornW}x${surfaceBornH}")
    }
    /** 上一次量到「几何对不上」的时刻与尺寸，用来确认不是采样抖动 */
    private var lastMismatchAt = 0L
    private var lastMismatchW = 0
    private var lastMismatchH = 0

    /** 起播后这段时间内不做「判定式」几何重建：布局还在落位，判不准 */
    private const val START_SURFACE_QUIET_MS = 1_000L

    /**
     * 起播后多久算「画面几何已经落定」。
     *
     * 在这之前 seek 会把比例框按半路尺寸重算，SurfaceControl 停在 0.5625 倍的矩形上。
     * 8 秒覆盖了转场、比例框落位、首帧后重测这几件事；之后 seek 与它无关，不必重建。
     */
    private const val SURFACE_UNSETTLED_MS = 8_000L

    /**
     * 延迟重建画面层。
     *
     * 不能在「尺寸刚变」的那一帧立刻重建：那一刻窗口还在做转屏动画，SurfaceControl
     * 按半路的窗口矩形建出来，等窗口落位它又过期了 —— 用户看到的要么是缩在角落的一小块
     * 画面（比例框尺寸变了但图层矩形没变），要么是画面还带着上一次的旋转。
     * 统一延后到落位之后（400ms 左右）再做一次，才是「按最终窗口重建」。
     */
    private var resyncForce = true
    private val resyncRunnable = Runnable { resyncVideoSurfaceIfStale(force = resyncForce) }

    /**
     * @param force true 表示"不问几何、直接重建"。只给真出过问题的场景用（横竖翻转、
     *              首帧迟到）：重建本身要拆挂一次 Surface、重新出一帧，画面会顿一下，
     *              能靠判定发现的问题就不要强制。
     */
    private fun scheduleSurfaceResync(delayMs: Long = 400L, force: Boolean = true) {
        val view = playerView ?: return
        resyncForce = force
        view.removeCallbacks(resyncRunnable)
        view.postDelayed(resyncRunnable, delayMs)
    }

    /**
     * 把播放器视图挂到 Compose AndroidView 提供的容器上。
     * 签名从旧版 VLCVideoLayout 改为通用 ViewGroup；PlayerScreen 已同步适配。
     * 画面宿主是 SurfaceView（HDR 需要独立硬件层）：它在画中画窗口里是系统推荐做法，
     * 但页面级的位移动画不会带动它 —— 所以播放页的转场是淡入淡出，不是水平滑动。
     */
    fun attach(container: android.view.ViewGroup) {
        if (ensurePlayer() == null) return
        // 重新进播放页：上一次退出留下的承接帧标记必须清掉，
        // 否则这次退出会被当成"已抓帧"去做缩放，而画面其实还挂在 SurfaceView 上。
        exitSnapshotReady = false
        surfaceResyncCount = 0
        lastSurfaceResyncAt = 0L
        // 有了播放器就拉起媒体会话服务：通知、锁屏控制、蓝牙耳机与车机按钮都由它托管。
        // Media3 的会话在开始播放时才把这个服务提到前台，这里只是把会话建好。
        // 投屏中/连接中不建会话：投屏期间只保留一条投屏通知，避免播放通知的
        // 播放键去驱动本机 ExoPlayer 造成手机与电视双出声。
        if (!isCastingOrConnecting()) PlaybackSessionService.start(app)
        // 容器还没测量出尺寸时**绝不能挂**：SurfaceView 一 attach 就会建 Surface，
        // 0×0 建出来的 SurfaceControl 之后无论怎么布局都可能停在错误的矩形上 ——
        // 这正是「冷启动后视频缩在左上角」最常走的那条路（进播放页的第一帧里，
        // Compose 的 AndroidView 容器还没有尺寸）。等它首次 layout 拿到尺寸再挂。
        if (container.width <= 0 || container.height <= 0) {
            waitForContainerSize(container)
            return
        }
        if (attachedContainer === container && playerView?.parent === container &&
            playerView?.visibility == android.view.View.VISIBLE
        ) {
            // 容器还是同一个，但窗口尺寸可能转过：主动重测一次，防止画面缩在左上。
            // 同时兜底恢复内层 SurfaceView：退出转场被取消时它可能被 blankVideoSurface
            // 置成 INVISIBLE，而外层 PlayerView 已被 600ms 兜底改回 VISIBLE ——
            // 这个提前 return 若不检查内层，就会停在「有声无画」。
            val surface = playerView?.videoSurfaceView as? View
            if (surface != null && surface.visibility != View.VISIBLE) {
                Log.w(TAG, "attach 提前返回前恢复内层画面层")
                runCatching { surface.visibility = View.VISIBLE }
            }
            requestVideoRelayout()
            return
        }
        // 从旧容器摘下（同样走清屏路径：横屏 → 竖屏时旧容器可能正随窗口转场）
        unmountPlayerView()
        val view = playerView ?: return
        view.visibility = android.view.View.VISIBLE
        // 退出时画面层被置为不可见（见 blankVideoSurface），这里必须恢复，
        // 否则重进播放页是一块黑底、只有控制条。
        runCatching { view.videoSurfaceView?.visibility = android.view.View.VISIBLE }
        // 新挂上来的画面层是空的：字幕层先藏，等首帧回调再亮
        videoFrameLive = false
        syncSubtitleLayer()
        // 首帧回调在「Surface 被复用、渲染器没 flush」时可能不再来（退出播放页再进来
        // 就属于这一类）。900ms 后只要播放器已经 READY，就认定画面已经在这块 Surface 上，
        // 否则字幕会整段消失 —— 宁可早一帧，也不能没有字幕。
        // 暂停态也放行：那说明这一页拿到的就是解好码的那一帧，不是起播前的黑屏。
        view.postDelayed({
            if (!videoFrameLive && player?.playbackState == Player.STATE_READY) {
                videoFrameLive = true
                syncSubtitleLayer()
            }
        }, 900L)
        runCatching { container.addView(view, android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT) }
        attachedContainer = container
        // 画面层的生命周期必须跟随可见性，不能跟随 attach（见 relaxSurfaceLifecycle）
        relaxSurfaceLifecycle(view.videoSurfaceView)
        // 记录 Surface 创建/重建时的 View 尺寸，作为「SurfaceControl 是否按旧窗口建」的基线
        // 同一个 SurfaceView 再次挂载时 holder 还是同一个实例：先摘再挂。
        // 直接 add 会抛 IllegalStateException，被 runCatching 吞掉后回调就没装上
        // （之前退出播放页再进来，尺寸基线再也记不到，只剩凭空重建）。
        runCatching {
            val holder = (view.videoSurfaceView as? SurfaceView)?.holder
            holder?.removeCallback(surfaceSizeWatcher)
            holder?.addCallback(surfaceSizeWatcher)
        }
        lastAttachedWidth = container.width
        lastAttachedHeight = container.height
        attachedLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            val width = container.width
            val height = container.height
            if (width != lastAttachedWidth || height != lastAttachedHeight) {
                val hadSize = lastAttachedWidth > 0 && lastAttachedHeight > 0
                val wasLandscape = lastAttachedWidth > lastAttachedHeight
                val isLandscape = width > height
                lastAttachedWidth = width
                lastAttachedHeight = height
                requestVideoRelayout()
                // 窗口尺寸变了 = 视频显示矩形与 SubtitleView 的宽高比都变了：
                // 图形字幕的坐标映射（remapBitmapCueToVideoArea）要按新尺寸重算，
                // 否则转屏/分屏后字幕仍用旧的 size/bitmapHeight，又会出现压窄或撑满。
                runCatching { applyGraphicSubtitleBrightness() }
                // 容器尺寸一变就自检一次画面层几何，不再只限「横竖翻转」。
                //
                // 冷启动首次布局、系统栏显隐、分屏拖动、PIP 展开，都会让比例框在窗口里
                // 换一个位置/尺寸，而 SurfaceControl 的矩形可能停在上一次算出来的地方 ——
                // 用户看到的就是「视频缩在左上角」。自检本身很便宜：比对一次 surfaceFrame，
                // 对得上就什么都不做；对不上才重建（重建会丢两三帧，只在尺寸真变时发生）。
                if (hadSize && width > 0 && height > 0) {
                    // 横竖翻转必须强制重建（SurfaceControl 一定按旧窗口算的）；
                    // 其它尺寸变化（系统栏显隐、分屏拖动、PIP 展开）只做判定式自检 ——
                    // 几何对就不动。以前这里一律强制，冷启动时系统栏一隐藏容器变高，
                    // 就平白拆挂一次 Surface，画面刚亮又黑一下。
                    scheduleSurfaceResync(
                        delayMs = if (wasLandscape != isLandscape) 400L else 200L,
                        force = wasLandscape != isLandscape,
                    )
                }
            }
        }
        runCatching { container.viewTreeObserver.addOnGlobalLayoutListener(attachedLayoutListener) }
        requestVideoRelayout()
        // 挂载后**不重建**画面层，也不做任何"延时校正"。
        //
        // 几何正确性由播放页保证：那里把窗口尺寸做成了画面宿主的 key，窗口一变就换一个
        // 新宿主（SurfaceView 被摘掉再挂上，SurfaceControl 按新窗口重建）。所以走到这里时
        // 的 Surface 一定是按当前窗口建的，再在这里补一次重建只会把首帧往后推两三百毫秒
        // （用户抱怨过「圈转完了还要卡一下」），换不来任何正确性。
        applyScale()
        // 画面层是新建的，镜像状态要重新落一次（换集后 PlayerView 复用，但 Surface 会重建）
        applyMirror()
    }

    /**
     * 把画面层的生命周期改回「跟随可见性」。
     *
     * Media3 从 1.4 起在 Android 14+ 主动把 SurfaceView 设成
     * `SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT`（见 `PlayerView$Api34`），本意是转屏时
     * 不销毁 Surface、少闪一下黑。代价是**一次 attach 期间只有这一个 Surface**：
     * 无论窗口怎么变、比例框怎么重新布局，SurfaceControl 的矩形都停在首次创建时
     * 算出来的那一份。真机表现就是画面缩在左上角一块、右侧和底部留黑，而且
     * View 的宽高与 `holder.surfaceFrame` 往往都报着"正确"的值，从 View 层查不出来。
     *
     * 改回跟随可见性之后，[blankVideoSurface] 翻不可见、以及重新 attach，都会真正
     * 销毁并按当前窗口重建 SurfaceControl —— 这正是 [resyncVideoSurfaceIfStale] 与
     * 播放页宿主 key 所依赖的重建路径。画中画窗口里画面始终可见，不受影响。
     */
    private fun relaxSurfaceLifecycle(host: View?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val sv = host as? SurfaceView ?: return
        // 只有 setter、没有 getter，没法先读再比；重复设置同一个值是幂等的。
        runCatching {
            sv.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_VISIBILITY)
        }.onFailure { Log.d(TAG, "设置画面层生命周期失败：${it.javaClass.simpleName}") }
    }

    /** 等容器拿到尺寸再 attach：见 [attach] 里那段说明 */
    private var pendingAttachContainer: android.view.ViewGroup? = null
    private var pendingAttachListener: View.OnLayoutChangeListener? = null

    private fun waitForContainerSize(container: android.view.ViewGroup) {
        if (pendingAttachContainer === container) return
        clearPendingAttach()
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (container.width <= 0 || container.height <= 0) return
                container.removeOnLayoutChangeListener(this)
                pendingAttachContainer = null
                pendingAttachListener = null
                attach(container)
            }
        }
        pendingAttachContainer = container
        pendingAttachListener = listener
        container.addOnLayoutChangeListener(listener)
    }

    private fun clearPendingAttach() {
        pendingAttachListener?.let { listener ->
            runCatching { pendingAttachContainer?.removeOnLayoutChangeListener(listener) }
        }
        pendingAttachListener = null
        pendingAttachContainer = null
    }

    private fun unmountPlayerView() {
        clearPendingAttach()
        attachedLayoutListener?.let { listener ->
            runCatching { attachedContainer?.viewTreeObserver?.removeOnGlobalLayoutListener(listener) }
        }
        attachedLayoutListener = null
        lastAttachedWidth = 0
        lastAttachedHeight = 0
        blankVideoSurface()
        playerView?.let { view ->
            view.visibility = android.view.View.INVISIBLE
            runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
        }
        attachedContainer = null
    }

    private fun blankVideoSurface() {
        // 不能 lockCanvas 涂黑：Surface 已经交给 MediaCodec 当输出，lockCanvas 会直接抛
        // "Surface has already been connected to a producer"，异常被 runCatching 吞掉，
        // 于是**从来没擦掉过**——用户看到的就是退出/重进后角落里残留上一帧的小画面。
        //
        // 正确做法是让这一层消失：把 SurfaceView 置为不可见，SurfaceControl 随之销毁；
        // 重新可见时按当前窗口尺寸新建，不会带着旧矩形。
        val surfaceView = playerView?.videoSurfaceView as? SurfaceView ?: return
        runCatching { surfaceView.visibility = android.view.View.INVISIBLE }
        // 画面层没了，字幕层也必须跟着消失，否则退出转场里会出现「字幕浮在黑底上」
        videoFrameLive = false
        syncSubtitleLayer()
    }

    /**
     * 从播放页的宿主容器上摘下画面。
     *
     * [container] 是发起这次释放的宿主。Compose 在 `key(hostKey)` 变化（转屏）时
     * 会先销毁旧宿主、再建新宿主，两者的顺序在某些版本上不保证：
     * 旧宿主的 onRelease 晚于新宿主的 attach 时，无条件的 detach 会把刚挂好的
     * PlayerView 从**新**容器里摘掉，画面直接变黑 —— 而且要等到下一次重组
     * 才会重新挂上，用户看到的就是「转屏后黑屏，过几秒画面才回来」。
     * 所以这里按归属判断：不是我挂的那个容器，就当没这回事。
     */
    fun detach(container: android.view.ViewGroup? = null) {
        if (container != null && attachedContainer !== container) {
            Log.d(TAG, "忽略过期宿主的 detach")
            return
        }
        // 只从当前 UI 容器摘下视图，不释放播放器（它是跨页面复用的全局单例）。
        unmountPlayerView()
        // 通知不在这里收：Media3 的会话随播放状态走 —— 还在播就保留（可点回画面），
        // 停止播放后自动收起。旧实现在这里手动 cancel，反而会在播放中把媒体栏撤掉。
    }

    private fun applyScale() {
        val mode = scaleModes[_state.value.scaleMode.coerceIn(0, scaleModes.lastIndex)]
        playerView?.resizeMode = mode
        requestVideoRelayout()
        // 比例模式换了 = 视频显示矩形变了：图形字幕的坐标映射要跟着重算，
        // 否则竖屏/铺满/16:9 切来切去会把字幕尺寸留在上一种模式上（又窄又高/又宽又扁）。
        runCatching { applyGraphicSubtitleBrightness() }
    }

    /** 延迟显示的缓冲提示：短促的 seek/重缓冲不画转圈，避免每次快进都闪一下 */
    private var bufferingHintJob: Job? = null

    private fun scheduleBufferingHint() {
        Log.d(
            TAG,
            "BUFFERING 事件 silent=${inSilentRestart()} preparing=${_state.value.preparing} " +
                "+${SystemClock.elapsedRealtime() - startElapsedRealtime}ms",
        )
        // 静默重开期间不显示加载圈：换字幕、开镜像都会重开一次承载媒体，
        // 但用户眼里只是"调了个参数"，不该看到转圈。
        if (inSilentRestart()) return
        bufferingHintJob?.cancel()
        bufferingHintJob = scope.launch {
            delay(BUFFERING_UI_DELAY_MS)
            // cancel() 拦不住「刚越过 delay、还没到下一个挂起点」的这一次执行：
            // 取消来晚一步，下面照样会把 buffering 置回 true，而 READY 回调早已过去，
            // 再没人把它清掉 —— 用户看到的就是「画面已经在播，圈一直在转」。
            // 所以这里必须自己复核：任务还活着、播放器也还在缓冲，两个条件都成立才上屏。
            ensureActive()
            if (inSilentRestart()) return@launch
            val p = player ?: return@launch
            if (p.playbackState != Player.STATE_BUFFERING) return@launch
            _state.update { if (it.error == null && !it.preparing) it.copy(buffering = true) else it }
        }
    }

    /**
     * 静默重开窗口：这段时间里的缓冲不上屏、也不改播放状态。
     *
     * 「换字幕」和「开镜像」都属于**改渲染参数**，不是换片。用户明确要求：
     * 视频原来是播放就继续播放，原来是暂停就保持暂停，中间不要转圈。
     * 但这两件事底层都必须让播放器重新 prepare 一次（视频 sink 与字幕轨只在
     * prepare 时建立），所以只能把这一次重开的副作用藏起来。
     */
    private var silentRestartUntil = 0L
    /**
     * 静默窗口还没走完「首帧 + 位置开始前进」这道门槛。
     *
     * 以前窗口在首帧那一刻就关了，但首帧只是"第一张画面"，重开后的定位缓冲、
     * 解码器重建、音频 sink 重启都还在后面 —— 那时候再来一次 STATE_BUFFERING，
     * 圈就冒出来了（用户：「调字幕又转圈」）。所以窗口要留到播放真的恢复。
     */
    private var silentRestartAwaitingResume = false

    private fun inSilentRestart(): Boolean =
        SystemClock.elapsedRealtime() < silentRestartUntil

    private fun beginSilentRestart(durationMs: Long = SILENT_RESTART_MAX_MS) {
        silentRestartUntil = SystemClock.elapsedRealtime() + durationMs
        silentRestartAwaitingResume = true
    }

    private fun endSilentRestart() {
        silentRestartUntil = 0L
        silentRestartAwaitingResume = false
        // 窗口期间被吞掉的那次 BUFFERING 不会重发（只在状态变化时回调）：
        // 如果此刻仍然在缓冲，补一次提示，否则会"卡住但一点反应都没有"。
        val p = player ?: return
        if (p.playbackState == Player.STATE_BUFFERING) scheduleBufferingHint()
    }

    private fun clearBufferingHint() {
        bufferingHintJob?.cancel()
        bufferingHintJob = null
    }

    /**
     * 结束「起播等待」并撤掉加载圈。
     *
     * 唯一入口，免得三处（开播 / 首帧 / 超时 / 暂停 / 暂停轮询）各写一份，
     * 各自的判断条件慢慢跑偏 —— 这类"状态由好几处分别收尾"的代码正是
     * 前几轮「圈已经没了但画面还没出」「圈一直在转」反复出现的来源。
     */
    private fun finishStartupWaiting(reason: String) {
        awaitingPlayStart = false
        clearBufferingHint()
        val s = _state.value
        if (s.buffering || s.preparing) {
            Log.i(
                TAG,
                "起播等待结束：$reason +${SystemClock.elapsedRealtime() - startElapsedRealtime}ms",
            )
        }
        _state.update { it.copy(buffering = false, preparing = false) }
        // 续播提示跟着「起播等待结束」走：首帧回调、位置前进兜底、首帧超时三条路径
        // 都会到这里，不会有的起播给提示、有的不给；此时 seek 已完成，位置也不会再弹。
        val resumeMs = pendingResumeHintMs
        if (resumeMs > 0L) {
            pendingResumeHintMs = 0L
            Notice.info("从 ${Formats.formatDuration(resumeMs)} 继续播放")
        }
    }

    private var positionPoller: Job? = null

    /** 每 200ms 把播放器进度同步到独立 flow；比整秒细腻，进度条不会一格一格跳 */
    private fun startPositionPoller() {
        positionPoller?.cancel()
        positionPoller = scope.launch {
            while (true) {
                val p = player
                if (p == null || p.mediaItemCount == 0) {
                    // 空闲时降到 1s 一跳：单例存活期间这个协程不会退出，
                    // 没有媒体可同步时没必要每 200ms 唤醒一次主线程
                    delay(1000L)
                    continue
                }
                delay(200L)
                // 投屏中/连接中本机播放器只是暂停占位，进度由 DLNA 同步循环回写；
                // 这里若继续把 paused player 的旧位置写进 _positionMs，会每 200ms
                // 覆盖掉投屏 seek 结果（表现就是进度条回弹、永远拖不动）。
                // 连接阶段也必须跳过：否则建连失败的这几秒里本机进度会持续回写，
                // 与「连接中」界面的状态读数打架。
                if (isCastingOrConnecting()) {
                    // 投屏中/连接中本机播放器只是暂停占位：降到 1s 一跳，别每 200ms
                    // 空转主线程（投屏期间界面由 CastingView 自己外推进度）。
                    delay(800L)
                    continue
                }
                val pos = p.currentPosition
                // 这一跳相对上一跳前进了多少。用来区分「自然播放」与「跳转」：
                // 200ms 轮询、最高 4 倍速时正常前进 0~800ms；快进/拖动会让位置瞬间
                // 跳出几秒到几十分钟。两种情况对"是否在播"的证据力完全不同。
                val step = if (lastPolledPos < 0L) 0L else pos - lastPolledPos
                lastPolledPos = pos
                val naturalStep = step in 1L..1_400L
                // 「开始播了」只认位置真的越过起点：续播片源一进来 pos 就等于起点，
                // 用它判断会把"停在第一帧"也算成已开播（首帧后等几秒的那种场景）
                val advanced = pos > startBaselinePos + 150L
                // 只有自然播放的连续前进才算"时钟在跑"。跳转造成的跳变不能计入，
                // 否则用户刚快进到新位置、缓冲圈刚上屏，这边立刻把它误判成"已恢复"撤掉。
                if (advanced && naturalStep) playAdvanceStreak++ else playAdvanceStreak = 0
                if (advanced && !firstProgressLogged) {
                    firstProgressLogged = true
                    Log.i(
                        TAG,
                        "进度首次前进 pos=${pos}ms +${SystemClock.elapsedRealtime() - startElapsedRealtime}ms",
                    )
                }
                if (pos >= 0L) setPosition(pos)
                // 起播等待：位置真的在走，才算"能看了"。isPlaying 不可靠 ——
                // ExoPlayer 在 READY 时就把它置 true，而音频轨真正出声、时钟开始走
                // 可能还要几百毫秒；那几百毫秒里画面是冻住的，此时撤圈就是
                // 用户说的「圈结束了还要等几秒」。
                if (awaitingPlayStart && advanced &&
                    (firstFrameShown || playAdvanceStreak >= 2) &&
                    p.playWhenReady && p.playbackState == Player.STATE_READY
                ) {
                    finishStartupWaiting(
                        "位置前进 pos=${pos}ms base=${startBaselinePos}ms " +
                            "streak=$playAdvanceStreak firstFrame=$firstFrameShown",
                    )
                }
                // 换字幕/开镜像的重开窗口：等"画面已回来"才算恢复。
                // 播放态看进度真的往前走；暂停态位置不会动，原来只能等 6 秒硬超时，
                // 这期间真正卡住也不提示（"卡住但没反应"）。暂停态改为认首帧：
                // startAt 会重置 firstFrameShown，重开的首帧到了就说明画面已回来。
                // 到这一步之后如果还有缓冲，那是片源自己在等数据，应该照常提示。
                if (silentRestartAwaitingResume && p.playbackState == Player.STATE_READY &&
                    ((p.playWhenReady && pos > 0L) || (!p.playWhenReady && firstFrameShown))
                ) {
                    endSilentRestart()
                }
                // 残留转圈兜底：位置连续三次（≈600ms）都在前进，说明解码时钟确实在跑、
                // 画面在动。这时还挂着圈只有两种来路 ——
                //   ① 首帧回调丢了一次，READY 里的 `buffering && !firstFrameShown` 把它留着；
                //   ② 播放中重新缓冲已经恢复，但 READY 回调没再发。
                // 两种都该把圈撤掉：用户能看见画面在播，圈就是噪音。
                if (playAdvanceStreak >= 3 && _state.value.buffering) {
                    finishStartupWaiting("位置持续前进，撤掉残留的加载圈")
                }
                // A-B 循环：到 B 点就回 A 点。精度取决于这条 200ms 的轮询，
                // 对"反复看同一段动作/台词"完全够用，也不必额外的定时器。
                val ab = _abRepeat.value
                if (ab != null && ab.second > ab.first && pos >= ab.second) {
                    runCatching { p.seekTo(ab.first) }
                    setPosition(ab.first)
                }
                val now = System.currentTimeMillis()
                if (now - lastHistoryTick > HISTORY_TICK_MS) {
                    lastHistoryTick = now
                    recordHistory(force = false)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 队列操作

    /**
     * 播放队列中的视频。
     *
     * [startPositionMs] 为空时自动从观看历史续播——本地页、网络页、主界面等入口都只传
     * 队列与下标，若在这里不补读进度，每次点开同一视频都会从第 0 秒开始，等于「记忆播放
     * 进度失效」。调用方显式传 0L（关掉「记忆播放进度」或单集循环）时必须原样尊重，
     * 不能被自动续播覆盖。
     */
    fun play(
        items: List<VideoItem>,
        startIndex: Int,
        startPositionMs: Long? = null,
        ephemeral: Boolean = false,
    ) {
        ephemeralQueue = ephemeral
        ephemeralItems = if (ephemeral) items else emptyList()
        syncDisplayQueue()
        if (items.isEmpty()) return
        val index = startIndex.coerceIn(0, items.lastIndex)
        val original = items[index]
        // 保险箱在 `play()` 之后**立刻**导航（`openPlayer()` 是同一段同步代码），
        // 没有留给协程的窗口，所以这里同步读一次文件方向（解密出的临时文件通常
        // 20ms 内读完）。其它入口走 [playChecked]，那边在 IO 协程里做同一件事。
        val size = probeDisplaySize(original)
        val target = if (size != null && (size.first != original.width || size.second != original.height)) {
            original.copy(width = size.first, height = size.second)
        } else {
            original
        }
        _pendingItem.value = target
        val playItems = if (target === original) items else items.map { if (it.id == target.id) target else it }
        if (ephemeral) {
            // 临时播放：只更新自己的列表，不碰「正在播放」展示队列
            ephemeralItems = playItems
            syncDisplayQueue()
        } else {
            setQueue(playItems)
        }
        warmUpSmbHandle(target)
        val start = startPositionMs ?: resumePositionOf(target)
        requestStart(index, start)
        correctQueueSizesAsync()
    }

    /**
     * 预热 SMB 句柄：把「服务端往返」挪到起播之前。
     *
     * 打开网络视频这条链路上最贵的三步全是往返：建连（TCP + SMB 协商 + 会话）、
     * 打开文件句柄（CREATE）、问文件长度（QUERY_INFO）。它们逐个排在首帧之前，
     * 冷启动时占 300~800ms —— 用户看到的就是「网速明明很快，打开还是要转一会」。
     *
     * 这里在「决定要播」的一刻就先做一遍，句柄与长度都留在池子里；ExoPlayer 的
     * 加载线程稍后 open(DataSpec) 时直接命中，这几百毫秒就被藏进页面转场里了。
     * 失败静默：预热不成说明服务器真有状况，起播会再走一次并把真实原因报到错误态。
     */
    private fun warmUpSmbHandle(item: VideoItem) {
        if (item.source != MediaSource.SMB) return
        val server = serverFor(item) ?: return
        val url = SmbClient.nativeUrl(
            SmbClient.playableUrlWithoutCredentials(SmbClient.playableUrl(server, item)),
        )
        scope.launch(Dispatchers.IO) {
            runCatching {
                val entry = SmbHandlePool.acquire(url, server)
                // finally 归还引用：length() 失败（服务器刚睡醒、句柄刚失效）时若不归还，
                // refs 会永远大于 0，这个句柄之后再也回收不掉
                try {
                    // 顺手把长度问一次：mp4 解析 moov 要文件总长，open 时就能省掉这个往返
                    SmbHandlePool.sizeOf(entry)
                } finally {
                    SmbHandlePool.release(entry)
                }
            }.onFailure { Log.d(TAG, "SMB 预热失败 ${it.javaClass.simpleName}") }
        }
    }

    fun playSingle(item: VideoItem, startPositionMs: Long? = null) {
        play(listOf(item), 0, startPositionMs)
    }

    /**
     * 用户主动点开一条视频的入口：先确认文件还在，再起播并打开播放页。
     *
     * 历史记录与播放列表存的是「加入那一刻的快照」。文件被删除、改名，或所在的共享
     * 目录已从网络位置里移除之后，直接进播放页只会得到一屏「播放失败」——
     * 用户还得先退出来才能换一条。这里就地拦下，顶部提示一句，正在播的内容不受影响。
     *
     * 只拦「确定不存在」：服务器没响应、网络超时这类不确定的失败照常进播放页，
     * 那里有重试与更完整的说明，拦下来反而会让人以为视频坏了。
     *
     * [onStart] 默认走 [requestOpenPlayer]（界面层统一监听并跳转），需要自己控制跳转时传进来。
     */
    fun playChecked(
        items: List<VideoItem>,
        startIndex: Int,
        startPositionMs: Long? = null,
        /** 回收站播放：不写入「正在播放」队列 */
        ephemeral: Boolean = false,
        onStart: () -> Unit = { requestOpenPlayer() },
    ) {
        ephemeralQueue = ephemeral
        ephemeralItems = if (ephemeral) items else emptyList()
        syncDisplayQueue()
        if (items.isEmpty()) return
        val index = startIndex.coerceIn(0, items.lastIndex)
        val target = items[index]
        // **同一条视频的重复起播请求直接丢弃**。
        //
        // 这是「连续点击进入视频」的根因所在：列表卡片在转场那两三百毫秒里仍可点，
        // 每点一次都会完整走一遍「预检 → setQueue → requestStart → 导航」。
        // 而播放页那边 `route != PLAYER` 的判断在转场途中可能还是"不在播放页"，
        // 于是第二次点击又压一层播放页 —— 屏幕上是两层播放页叠着（录屏里有重影，
        // 返回还得按两次）。之前只在 `navigateOnce` 里挡导航，挡不住"状态被重入"。
        //
        // 判定用「同一个 id + 短时间内」：换集（不同 id）不受影响，
        // 用户真的想重播同一条（隔了一会儿再点）也不受影响。
        val now = android.os.SystemClock.elapsedRealtime()
        if (target.id == lastPlayRequestId && now - lastPlayRequestAt < PLAY_GUARD_MS) {
            Log.i("MPPplay", "起播请求去重（${now - lastPlayRequestAt}ms 内重复）· ${target.fileName}")
            return
        }
        // 请求代次：预检是挂起操作（本地读旋转角、SMB 列目录都可能几百毫秒）。
        // 用户连着点两条视频时，先发出的那次可能在后一次之后才恢复执行，把队列与
        // 起始位置写回成「上一条」。每次进入都自增，协程里每个挂起点之后都要核对一遍，
        // 只剩最后一次请求有权继续往下走。
        val requestSeq = ++playRequestSeq
        // **在协程启动前捕获外部标记**：AppNav 一收到导航信号就会消费掉它，
        // 异步预检里再读就晚了。捕获到局部变量才靠得住。
        // 2026-12-21 起 networkGate 也要用（外部链接不在已保存服务器表里，
        // 会被误判成「所属网络位置已移除」），所以捕获点再提前到两道闸之前。
        val externalThisTime = openFromExternal
        // 网络条目先做两条「不发请求就能确定」的判断：断网、或当前网段里根本没有这台服务器。
        // 结论在发请求之前就成立，读本机状态只要毫秒级，所以放在同步段 —— 弹窗与点击
        // 同帧出现，这两种情况连转圈都不需要给。
        //
        // 以前是直接进播放页：列表页先顿 2.5 秒（预检超时被当成「判断不了」放行），
        // 黑屏再转 3 秒（播放侧建连超时），最后才报错。同一段等待被拆成两截，
        // 中间还多赔上一次进出播放页。
        networkGate(target, externalThisTime)?.let { reason ->
            Log.i("MPPplay", "起播被拦下（网络）：$reason · ${target.fileName}")
            Alerts.error(reason, Alerts.Title.PLAYBACK)
            return
        }
        // 去过重标记要写在真正放行之后：拦下时若也写了，用户关掉弹窗马上重试
        // （「网又通了」之后立刻再点）会被 700ms 去重静默吞掉，界面毫无反应。
        lastPlayRequestId = target.id
        lastPlayRequestAt = now
        // 必须在进入协程之前写：文件检查可能要几百毫秒，播放页早就开始按方向排版了
        _pendingItem.value = target
        // 预热放在协程之前：这一句只是起个 IO 任务，不阻塞点击反馈，
        // 却能在导航转场那几百毫秒里把 SMB 建连/打开文件先做完
        warmUpSmbHandle(target)
        scope.launch {
            // 远程条目每次都要过一次预检（可达 + 文件还在不在）：局域网里命中已有连接
            // 是毫秒级，冷连接 200~600ms。只有超过 250ms 才出现「正在连接」——
            // 秒连的场景不该闪一下提示条。
            val connecting = showConnectingNotice(target)
            try {
                val missing = missingReasonForNavigation(target, externalThisTime)
                if (requestSeq != playRequestSeq) {
                    Log.i("MPPplay", "起播请求已被后一次取代，放弃 · ${target.fileName}")
                    return@launch
                }
                if (missing != null) {
                    // info 级、release 也保留：用户导出的日志里能直接看出是哪一步把播放拦下的
                    Log.i("MPPplay", "起播被拦下：$missing · ${target.fileName}")
                    // 先撤转圈再弹窗：clearProgress 只清进度那一条，不会把错误一起清掉
                    Notice.clearProgress()
                    // 弹窗而不是顶部提示：提示条在屏幕顶上两秒就没了，用户正看着列表中部，
                    // 很容易以为自己「点了没反应」；弹窗必须点一次才会消失。
                    // 文案直接来自 missingReasonForNavigation，与「在文件夹中显示」
                    // 逐字一致 —— 同一条记录不该在两张入口说两种话。
                    Alerts.error(missing, Alerts.Title.PLAYBACK)
                    return@launch
                }
                // 本地条目：读一次文件自身的旋转角，把「显示宽高」校正后再入队。
                // 必须赶在 onStart（导航）之前完成 —— 播放页第一帧就会按 pendingItem 的宽高
                // 决定方向，晚一步就又变成「先横一下再竖过来」。
                //
                // 为什么不能只靠扫描：MediaStore 的 WIDTH/HEIGHT 是编码尺寸（竖屏视频记成
                // 1920×1080），而 MediaStore.ORIENTATION 在部分 ROM 上缺失或恒为 0，
                // 扫描时换不过来；播放列表里存的还是加入时的快照。这里直接问文件本身，
                // 与数据来源无关，历史、播放列表、本地目录三条入口一次覆盖。
                val corrected = correctLocalDisplaySize(target)
                // 读旋转角是同步 IO，之后才恢复到这里；期间用户可能已经点了另一条
                if (requestSeq != playRequestSeq) {
                    Log.i("MPPplay", "起播请求已被后一次取代，放弃 · ${target.fileName}")
                    return@launch
                }
                val playItems = if (corrected != null) {
                    _pendingItem.value = corrected
                    items.map { if (it.id == corrected.id) corrected else it }
                } else items
                if (ephemeral) {
                    // 临时播放：不替换「正在播放」展示队列
                    ephemeralItems = playItems
                    syncDisplayQueue()
                } else {
                    setQueue(playItems)
                }
                requestStart(index, startPositionMs ?: resumePositionOf(target))
                onStart()
                // 队列里接下来几条也修好，切集时才不会再横一下
                correctQueueSizesAsync()
            } finally {
                connecting?.cancel()
                // 成功时播放页自己会转圈，失败时错误弹窗已经接管；进度条不该留到下一屏
                Notice.clearProgress()
            }
        }
    }

    /**
     * 不联网就能回答的两类失败，返回拦下的整句；null 表示可以继续。
     *
     * 只覆盖「结论确定」的情况：没连局域网、以及服务器是私有 IPv4 但不在当前网段。
     * 主机名、公网地址、VPN 一律放行，交给真实的连接去判断 —— 宁可多试一次，
     * 也不能把可用配置误判成不可用。
     */
    private fun networkGate(item: VideoItem, fromExternal: Boolean = false): String? {
        // 外部应用直接给的 smb:// 链接：服务器可能不在已保存列表里，也不在当前网段，
        // 但连接参数（含临时 user:pass@）随 URI 一起带来，由 SmbDataSource 起播时自行建连。
        // 这道闸只针对「应用内已保存的服务器」的离线判断，不该拦外部链接。
        if (fromExternal) return null
        if (item.source != MediaSource.SMB) return null
        val server = serverFor(item) ?: return "${item.fileName} 所属网络位置已移除"
        // 与网络位置页、加入列表共用同一条合并判定，三处口径完全一致。
        return NetworkState.unreachableReason(server.name, server.host)
    }

    /**
     * 预检超过 [BUSY_SHOW_DELAY_MS] 才出现的「正在连接」提示。
     *
     * 返回的 Job 由调用方在预检结束（成功或失败）时取消，取消即表示「这一条还没发出去」。
     * 本地条目直接返回 null，不给进度条 —— 读文件不需要等网络。
     */
    private fun showConnectingNotice(item: VideoItem): Job? {
        if (item.source != MediaSource.SMB) return null
        val server = serverFor(item) ?: return null
        return scope.launch {
            delay(BUSY_SHOW_DELAY_MS)
            Notice.progress("正在连接「${server.name}」")
        }
    }

    /**
     * 同步读一次文件的显示宽高。只给「读完必须立刻导航」的入口用（保险箱在
     * `play()` 之后紧跟 `openPlayer()`，没有异步窗口）。
     */
    private fun probeDisplaySize(item: VideoItem): Pair<Int, Int>? {
        if (item.source != MediaSource.LOCAL) return null
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            if (!item.localPath.isNullOrBlank()) {
                retriever.setDataSource(item.localPath)
            } else {
                retriever.setDataSource(app, android.net.Uri.parse(item.uri))
            }
            val w = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
            )?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
            )?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
            )?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) {
                null
            } else if (rotation % 180 != 0) {
                h to w
            } else {
                w to h
            }
        } catch (t: Throwable) {
            // 读不出来就沿用快照：宁可方向按老数据排，也不能因此起播失败
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun correctLocalDisplaySize(item: VideoItem): VideoItem? =
        withContext(Dispatchers.IO) {
            val size = probeDisplaySize(item) ?: return@withContext null
            if (size.first == item.width && size.second == item.height) {
                null
            } else {
                item.copy(width = size.first, height = size.second)
            }
        }

    /**
     * 起播后顺手校正队列里接下来几条本地视频的显示宽高（不阻塞导航）。
     *
     * 只修当前这一条的话，切到下一集仍会按加入队列时的旧快照先横一下。
     * 写回前比对队列引用，期间用户换了队列（切目录、清空重排）就直接丢弃结果。
     */
    private fun correctQueueSizesAsync() {
        scope.launch(Dispatchers.IO) {
            if (ephemeralQueue) return@launch
            val snapshot = _queue.value
            if (snapshot.size <= 1) return@launch
            var changed = false
            val fixed = snapshot.mapIndexed { i, item ->
                if (i >= QUEUE_SIZE_PROBE_LIMIT || item.source != MediaSource.LOCAL) {
                    return@mapIndexed item
                }
                val size = probeDisplaySize(item) ?: return@mapIndexed item
                if (size.first == item.width && size.second == item.height) {
                    item
                } else {
                    changed = true
                    item.copy(width = size.first, height = size.second)
                }
            }
            if (changed && _queue.value === snapshot) {
                _queue.value = fixed
                persistQueue()
            }
        }
    }

    /**
     * 只校验、不改动当前播放队列。
     *
     * 「正在播放」详情顶部的封面点一下是**回到播放器**，不是重新起播；但同样要先
     * 确认视频还在，否则就会进播放页再看到失败。以前这里直接 openPlayer，
     * 用户反馈「播放列表里点击播放页还是会进入播放界面再报错」。
     */
    fun ensurePlayable(item: VideoItem, onOk: () -> Unit) {
        scope.launch {
            val missing = missingReasonForNavigation(item)
            if (missing != null) {
                Alerts.error("${item.fileName}：$missing", Alerts.Title.PLAYBACK)
            } else {
                onOk()
            }
        }
    }

    /**
     * 跳转播放页之前的检查。
     *
     * 本地看文件是否可读，网络位置先在后台探一次「这个文件现在能不能打开」：
     * 账号密码错、没有读权限、文件已被删，都在**列表页顶部**说清楚，不进入播放页 ——
     * 否则用户会先看到一整块黑屏加「重试」，再退回来，像是应用坏了。
     *
     * 探测有 2.5 秒上限：服务器没响应 / Wi-Fi 正在漫游时按「判断不了」放行，
     * 真正的打不开仍由播放页的错误态接管，不让正常视频卡在点击上。
     */
    private suspend fun missingReasonForNavigation(
        item: VideoItem,
        /** 外部应用「用本软件打开」的这一次：**必须在协程启动前捕获**。
         *  openFromExternal 是个一次性标记，AppNav 的 LaunchedEffect 一收到 openPlayerSignal
         *  就 consumeOpenPlayer() 把它复位 —— 而这里的预检是 scope.launch 里异步跑的，
         *  等执行到时标记早已变 false，豁免形同不存在（用户报的"仍提示已删除"）。 */
        fromExternal: Boolean = false,
    ): String? {
        // **外部应用「用本软件打开」的条目跳过存活检查**。
        //
        // 这个文件是别的应用临时通过 content:// 授权给的，本来就不在我们的媒体库里 ——
        // `localRepo.isAlive()` 在 `_videos` 里找不到它，虽然有个 `?: item` 兜底，但临时
        // URI 权限在跨进程/冷启动时 `openFileDescriptor` 会被拒，于是明明能播的片被判成
        // 「已删除」。用户报的正是这个。
        //
        // 这类文件的可读性由系统授予的 URI 权限保证；真的失效了，Media3 会在起播时
        // 报出来（那是播放过程中发生的错误，可以留在播放页）。标记在 consumeOpenPlayer()
        // 里复位，不会影响下一次普通播放。
        //
        // 2026-12-21 修正：豁免不能只给 LOCAL。外部应用还会直接把 smb:// / http(s)://
        // 链接交给本应用（network 文件管理器、磁力/在线播放器等），这些条目 source 是
        // SMB / STREAM，原条件 `fromExternal && LOCAL` 不成立，于是照样走下面的网络存活
        // 探测：服务器没在已保存列表里、凭据未存、或探测超时，就报「〈文件名〉已删除」。
        // 用户 12-09 修的是本地 content:// 场景，这次复现是外部链接场景，两者同源。
        // 外部链接同样不该用"应用内数据库/连接缓存"判活——它压根不在这些表里。
        // 一律跳过预检，真打不开由播放页的错误态接管（与 LOCAL 口径一致）。
        if (fromExternal) return null
        // **预检也要校验格式白名单**（2026-13）。
        //
        // 真机现象：历史记录里那条被移除支持的 .m2ts，
        // 「在文件夹中显示」→ 提示「已删除」（因为目录页用 Formats.isVideo 过滤，
        // 抛掉了这一条，找不到就当不存在）；而「点播放」→ 正常进播放页 → 进去才报错。
        // 同一个文件，两条路径给出两个结论，用户当然会觉得功能坏了。
        //
        // 根因：白名单只作用于「列表产物」（扫描、列目录），而历史记录/播放列表是
        // 数据库里的快照，绕过了过滤。预检是播放前唯一能统一口径的地方 ——
        // 在这里判一次，两条路径的说法就一致了。
        //
        // 外部「用本软件打开」豁免（上面那条）：那类文件由系统 URI 授权，
        // 且用户是明确指定要播这一个文件，不该因为后缀不在白名单里被拒。
        // 文案必须与历史页 /「在文件夹中显示」逐字一致 —— 同一个事实不该有两句话。
        // 所以直接调 FileLocation 的那一个函数，而不是在这里再拼一遍字符串。
        if (!fromExternal && !Formats.isVideo(item.fileName)) {
            return FileLocation.unsupportedFormatReason(item)
        }
        return when (item.source) {
        // 文案与「在文件夹中显示」「加入列表」逐字一致：同一个事实不该有两句话。
        // 以前这里是「文件已不存在」、历史页是「原文件已不存在」，用户会怀疑
        // 两者说的不是同一件事。
        MediaSource.LOCAL -> withContext(Dispatchers.IO) {
            if (localItemExists(item)) null else "${item.fileName} 已删除"
        }

        MediaSource.SMB -> withContext(Dispatchers.IO) {
            val server = serverFor(item) ?: return@withContext "${item.fileName} 所属网络位置已移除"
            // 已知凭据失效时不要进播放页再失败；与历史「加入列表 / 在文件夹中显示」
            // 共用同一条记录，重新保存账号密码后立即恢复可播。
            if (SmbClient.knownAuthFailure(server.id) != null) {
                return@withContext "${item.fileName} 的网络凭据未通过验证"
            }
            // 预检不再套软件自设的 2.5 秒硬超时：那会在连接/认证正常但稍慢时
            // 把「判断不了」误报成「连接超时」。现在复用播放连接做一次真实
            // CREATE+CLOSE，耗时由 SMB 协议自身的超时决定，只有服务端/网络
            // 真的没响应才会失败。
            val probe = runCatching { SmbClient.probe(server, item.uri) }.getOrElse { t ->
                // 探测本身抛异常（网络/连接类）：与真实起播同一口径报原因
                Result.failure(t)
            }
            probe.exceptionOrNull()?.let { t ->
                if (SmbErrors.isNotFound(t)) {
                    // 列表缓存里还留着这条幽灵记录：作废父目录，退回列表时会重列
                    SmbClient.forgetParentDir(server, item.uri)
                    "${item.fileName} 已删除"
                } else if (SmbErrors.isAuthFailure(t)) {
                    "${item.fileName}：${SmbErrors.describe(server, t)}"
                } else {
                    // 半开连接重建一次，避免下次点击继续复用死连接
                    SmbClient.dropConnections(server.id)
                    "${item.fileName}：${SmbErrors.describe(server, t)}"
                }
            }
        }

        // 串流没有文件可查，但**配置本身可以查**：条目被删或地址被改之后，
        // 历史与「正在播放」里的旧快照仍指着一个已经不存在的串流。
        // 以前这里是 null（无条件放行），表现就是用户说的「删了串流还能进播放页，
        // 进去才失败」—— 与本地的「已删除」不是同一套待遇。
        //
        // 文案对齐本地：同一个事实（这条记录没了）只说一句话。
        MediaSource.STREAM -> {
            val alive = streamRepo?.isAlive(item.id, item.uri) ?: true
            if (alive) null else "${item.fileName} 已删除"
        }
    }
    }

    private fun localItemExists(item: VideoItem): Boolean =
        // 与「在文件夹中显示」「加入列表」共用同一个判定：能打开才算在。
        // 以前这里自己写了一套（localEntryFor + canRead / content uri），
        // 和历史页的 File.exists() 对不上，同一条记录两种结论。
        localRepo?.isAlive(item) ?: false

    /** 读取观看历史里的续播点；看到结尾（剩不到 5 秒）就当已看完，下次从头播。 */
    private fun resumePositionOf(item: VideoItem): Long {
        // 设置里关掉「记忆播放进度」时，历史照记（历史页要显示看过），但下次必须从头播
        if (!settings.resumePlayback) return 0L
        // 保险箱里的视频有自己的进度表：历史记录里根本没有它，去那边查必然是 0
        if (item.id.startsWith(PlaybackProgressRepo.VAULT_PREFIX)) {
            val repo = progressRepo ?: return 0L
            val position = repo.positionOf(item.id)
            if (position <= 0L) return 0L
            val total = item.durationMs.takeIf { it > 0L } ?: repo.durationOf(item.id)
            return if (total > 0L && position >= total - 5_000L) 0L else position
        }
        val repo = historyRepo ?: return 0L
        val position = repo.resumePosition(item.id, item.source)
        if (position <= 0L) return 0L
        val total = item.durationMs.takeIf { it > 0L }
            ?: repo.historyDuration(item.id, item.source)
        return if (total > 0L && position >= total - 5_000L) 0L else position
    }

    fun setQueue(items: List<VideoItem>) {
        // 播放调节按「位置」分组：同目录视频共享一套顺序/倍速/解码/字幕/比例/音量，
        // 跨目录隔离、不写全局设置。目录键取**当前要播的那条**所在目录，而不是队列第一条
        // —— 播放列表可以跨目录混装，按第一条取会把调节错误地套到别的目录。
        // play()/playChecked() 在进入这里之前已经把目标写进 _pendingItem。
        val key = _pendingItem.value?.folderKey
            ?.takeIf { it.isNotBlank() }
            ?: items.firstOrNull()?.folderKey.orEmpty()
        currentFolderKey = key
        folderPref = if (key.isEmpty())
            com.yaoahos.mypureplayer.data.FolderPlaybackPrefs()
        else playbackPrefs.folder(key)
        // 该目录调过顺序就用它，没调过则跟随全局默认；不再是「换组一律清空」。
        sessionPlayMode = folderPrefs().playMode
        sessionRate = folderPrefs().rate ?: 1f
        // 画面比例同目录复用；没调过回到默认 0。
        val scale = folderPrefs().scaleMode ?: 0
        _state.update {
            it.copy(
                playMode = effectivePlayMode(),
                scaleMode = scale,
                hardwareDecode = effectiveHardwareDecode(),
            )
        }
        refreshEffectiveCaption()
        // 去重兜底：队列 id 直接当播放列表 Lazy 的 key，重复值会抛
        // "Key ... was already used" 把播放页带走，而且队列会落盘、重启后照样崩。
        // 正常入口（addToQueue）已经保证唯一，这里防的是外部数据（备份恢复、旧 json）。
        _queue.value = if (items.size <= 1) items else items.distinctBy { it.id }
        if (!ephemeralQueue) syncDisplayQueue()
        // 随机轮次由 startAt 里的 ensureShuffleRound 以真实起播下标开轮，
        // 这里若提前开轮会用到旧的 queueIndex，把错误的下标移出洗牌袋
        persistQueue()
    }

    /**
     * 进播放页之前判断「这一条还需要重新起播吗」。
     *
     * 退出播放页会把播放器 stop 到 IDLE（为了收起系统播放栏，见 [stopAfterExit]），
     * 但状态里还留着「刚才播的是哪条、播到哪儿」。从「正在播放」卡片、媒体通知、
     * 或者冷启动后恢复的播放页回去时，没有任何人再调 [startAt] —— 用户看到的是
     * 黑底 + 一个点了没反应的播放键（真机复现：进度停在 00:05，点播放毫无变化）。
     */
    fun needsRestartFor(item: VideoItem): Boolean {
        val s = _state.value
        // 这一条刚刚已经报过错（文件不存在 / 打不开）：别再自动重试一次，
        // 否则错误页会被"起播失败 → 重试 → 再失败"刷两遍。
        if (s.item?.id == item.id && s.error != null) return false
        // 正在起播 / 正在缓冲：别打断，否则起播会被自己的兜底重启吞掉
        if (s.preparing || s.buffering) return false
        val p = player ?: return true
        if (p.mediaItemCount == 0) return true
        // stop() 之后媒体还在但状态是 IDLE、playWhenReady 已被置 false —— 没有画面
        if (p.playbackState == Player.STATE_IDLE && !p.playWhenReady) return true
        // 页面要播的和播放器里放的不是同一条（冷启动后 state 为空就走这里）
        return s.item?.id != item.id
    }

    /**
     * 按「进播放页要播的这一条」补一次起播。
     *
     * 先在本轮队列里找它（保留上一集/下一集），找不到（冷启动时队列还没从磁盘恢复完）
     * 就用单条队列起播 —— 总比停在黑屏上强，队列会在下一次打开目录时重建。
     */
    fun playFromEntry(item: VideoItem) {
        // 从「正在播放」页点开的是队列里的视频（临时播放的 hero 已回退到队列）。
        // 此时若还在临时模式，activeItems 指向 ephemeralItems（单条），
        // 目标不在其中会走兜底把 _queue 换成一条，且继续播临时视频 ——
        // 必须先退出临时状态，才能按真正的「正在播放」队列起播。
        if (ephemeralQueue && item !in ephemeralItems) {
            ephemeralQueue = false
            ephemeralItems = emptyList()
            syncDisplayQueue()
        }
        val queue = activeItems
        val index = queue.indexOfFirst { it.id == item.id }
        Log.i(TAG, "进入播放页补起播：${item.fileName} 队列=${queue.size} index=$index")
        if (index >= 0) {
            val resume = if (_state.value.item?.id == item.id) _state.value.positionMs else 0L
            startAt(index, resume, keepSubtitle = true)
        } else {
            // 队列还没从磁盘恢复完（冷启动的头几百毫秒）：先按单条起播。
            // 这里不走 setQueue —— 它会 persistQueue，把用户的播放队列覆盖成一条。
            _queue.value = listOf(item)
            startAt(0, 0L)
        }
    }

    /**
     * 播放页挂载后的兜底：播放器被 stop 过就按上次位置重新起播。
     *
     * 与 [needsRestartFor] 的分工：[needsRestartFor] 处理「要播的是哪一条」（导航时判断），
     * 这里处理「已经在播的这一条被停掉了」，覆盖通知栏、画中画展开这类不经过导航入口的路径。
     */
    fun ensurePlayableOnEnter() {
        // 投屏中/连接中回到播放页只显示投屏状态视图，绝不能把本机解码器重新拉起来造成双播
        if (isCastingOrConnecting()) return
        val s = _state.value
        val item = s.item ?: return
        if (!needsRestartFor(item)) return
        playFromEntry(item)
    }

    fun addToQueue(items: List<VideoItem>) {
        if (items.isEmpty()) return
        val existing = _queue.value.map { it.id }.toHashSet()
        val merged = _queue.value + items.filterNot { it.id in existing }
        _queue.value = merged
        _state.update { it.copy(queueSize = merged.size) }
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        persistQueue()
    }

    fun removeAt(index: Int) {
        val current = _queue.value
        if (index !in current.indices) return
        val next = current.toMutableList().apply { removeAt(index) }
        val playingIndex = _state.value.queueIndex
        if (next.isEmpty()) {
            stopInternal()
            _queue.value = emptyList()
            if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
            persistQueue()
            return
        }
        _queue.value = next
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        persistQueue()
        when {
            index < playingIndex -> _state.update { it.copy(queueIndex = playingIndex - 1, queueSize = next.size) }
            // 删除的正是正在播的那一集，下一集补上来：同样接着它自己的进度，不从片头重播。
            index == playingIndex -> {
                val target = index.coerceAtMost(next.lastIndex)
                requestStart(target, next.getOrNull(target)?.let(::resumePositionOf) ?: 0L)
            }
            else -> _state.update { it.copy(queueSize = next.size) }
        }
    }

    fun clearQueue() {
        stopInternal()
        _queue.value = emptyList()
        sessionPlayMode = null
        _state.value = PlayerUiState(playMode = effectivePlayMode())
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        persistQueue()
    }

    /** 文件被删除 / 移入回收站后，把对应条目从队列里摘掉，避免播到坏地址 */
    fun dropDeletedFromQueue(path: String) {
        val index = _queue.value.indexOfFirst { it.localPath == path }
        if (index >= 0) removeAt(index)
    }

    /**
     * 一批视频离开本地库（移入回收站 / 加密进保险箱 / 被别的应用删掉）后的批量摘除。
     *
     * 按 id 与真实路径双条件匹配：`id` 是 content:// URI，删除后这一条最可靠；
     * `localPath` 兜住从历史/播放列表里拼出来的旧条目（那些条目的 id 可能来自旧版本）。
     * 逐条 [removeAt] 不行 —— 每删一条都会重排一次索引并重新起播，删 20 个会跳 20 次。
     */
    fun dropDeletedFromQueue(items: Collection<VideoItem>) {
        if (items.isEmpty()) return
        val ids = items.mapTo(HashSet()) { it.id }
        val paths = items.mapNotNullTo(HashSet()) { it.localPath }
        dropQueueWhere { it.id in ids || (it.localPath != null && it.localPath in paths) }
    }

    /**
     * 串流被删除或改了地址后，把队列里指向它的条目摘掉。
     *
     * 队列存的是加入那一刻的快照，删除串流不会回头改它。不摘的话「正在播放」
     * 里会一直留着这条已删的串流：点进去要么进播放页再失败，要么连到改掉的旧地址。
     *
     * 匹配用**旧地址**而不是 id：串流有两种 id 写法（`stream:<id>` 与 `stream:<url>`），
     * 而 url 在两种写法里都保存着；改了地址的条目更是只能靠旧 url 认出来。
     */
    fun dropStreamFromQueue(urls: Collection<String>) {
        if (urls.isEmpty()) return
        val target = urls.toSet()
        dropQueueWhere { it.source == MediaSource.STREAM && it.uri in target }
    }

    private fun dropQueueWhere(predicate: (VideoItem) -> Boolean) {
        val current = _queue.value
        if (current.isEmpty() || current.none(predicate)) return
        val playingIndex = _state.value.queueIndex
        val playing = current.getOrNull(playingIndex)
        // 当前项之前被删掉几个，决定播放位置要往前挪多少
        val removedBefore = if (playingIndex > 0) current.take(playingIndex).count(predicate) else 0
        val kept = current.filterNot(predicate)
        if (kept.isEmpty()) {
            // 先清队列再停：stopInternal 里的 recordHistory 会检查"当前项还在不在队列里"，
            // 顺序反了的话，停下这一刻会把刚删掉的那条进度又写回历史。
            _queue.value = emptyList()
            stopInternal()
            // 当前项也一起摘掉：它指向的文件已经没了，留着会让媒体通知/播放页
            // 显示一条播不了的条目
            _state.update { it.copy(item = null, queueIndex = -1, queueSize = 0) }
            if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
            persistQueue()
            return
        }
        _queue.value = kept
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        persistQueue()
        when {
            playingIndex < 0 -> _state.update { it.copy(queueSize = kept.size) }
            // 正在播的这一集被删了：只有**此刻真的在播**（含后台音频）才让下一集补上来，
            // 手感与"删掉正在看的那一集"一致。
            //
            // 这里以前是无条件 requestStart：从文件页把一个**以前看过**的视频移入回收站/保险箱时，
            // 队列里恰好还记着它当"当前项"（退出播放页不会清 item），于是队列里的下一集
            // 会在后台凭空开始播放，而且播完还写进历史 —— 用户看到的现象是
            // "我删了个视频，历史里多出一条不相干的新记录，扬声器还自己响了"。
            playing != null && predicate(playing) ->
                if (_state.value.playing) {
                    // 同上：下一集补上来时接着它自己的进度，别把看过的进度冲成片头
                    val target = (playingIndex - removedBefore).coerceIn(0, kept.lastIndex)
                    requestStart(target, kept.getOrNull(target)?.let(::resumePositionOf) ?: 0L)
                } else {
                    stopInternal()
                    // 当前项的文件已经没了，界面不该再挂着一个播不了的条目
                    _state.update { it.copy(item = null, queueIndex = -1, queueSize = kept.size) }
                }

            else -> _state.update {
                it.copy(queueIndex = playingIndex - removedBefore, queueSize = kept.size)
            }
        }
    }

    /**
     * 从播放列表 / 队列点选某一集。
     *
     * 与 [next]/[previous] 的语义不同：那是顺序换集（从头播），而用户主动点某一集，
     * 期望和从文件页点开一样接着上次的进度看。所以这里也走历史续播。
     * 错误页「重试」不经过这里（它走 onPlayerError 里带当前 position 的 startAt）。
     */
    fun playAt(index: Int) {
        // 保险箱 / 回收站临时播放时显示的是 ephemeralItems，点播放列表必须按当前
        // 生效队列定位；读 _queue 会因下标越界直接返回，表现为「点了没反应、面板关掉」。
        val items = activeItems
        if (index !in items.indices) return
        requestStart(index, resumePositionOf(items[index]))
    }

    /**
     * 按给定顺序重排队列（播放列表页的「排列方式」）。
     * 当前正在播的条目跟着它的新位置走，播放本身不中断。
     */
    fun reorderQueue(items: List<VideoItem>) {
        if (items.isEmpty()) return
        val currentId = _state.value.item?.id
        _queue.value = items
        val index = if (currentId != null) items.indexOfFirst { it.id == currentId } else -1
        _state.update {
            it.copy(queueIndex = if (index >= 0) index else it.queueIndex, queueSize = items.size)
        }
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        persistQueue()
    }

    fun next() {
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) {
            val picked = shuffleDeck.next()
            syncShuffleState()
            // 一轮已经播完 / 队列只剩当前这一集：停在最后一帧，而不是释放媒体退回黑屏
            if (picked != null) {
                // 随机模式下切到的这一集同样尊重它自己的进度：用户在手动换集，
                // 不是自动播完往下走，没理由把看过的那一集倒回片头。
                val item = activeItems.getOrNull(picked)
                if (item != null) requestStart(picked, resumePositionOf(item)) else finishQueue()
            } else {
                finishQueue()
            }
            return
        }
        val index = _state.value.queueIndex
        val target = activeItems.getOrNull(index + 1)
        if (index >= 0 && target != null) {
            // 与 [previous] 同一条规则：**手动换集一律接着上次看的位置**。
            //
            // 这里以前传的是默认起点 0（"顺序换集=从头播"）。可用户点「下一个」
            // 多数是在两集之间来回翻（核对剧情、补看漏掉的片段），从片头重来
            // 既不合预期，还会把那一集的历史覆盖成「刚看了 0 秒」，下次点开还是片头。
            // 真正需要从头的两种情况另有入口：显式传 0L（如单集循环、不记忆进度）
            // 与播完自动连播（onPlaybackEnded 里有独立的顺序逻辑）。
            requestStart(index + 1, resumePositionOf(target))
        } else {
            finishQueue()
        }
    }

    fun previous() {
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) {
            // 沿本轮确定的随机顺序回退，游标 -1；不重洗、不重复
            val prev = shuffleDeck.previous()
            syncShuffleState()
            if (prev == null) {
                seekTo(0)
                return
            }
            val target = activeItems.getOrNull(prev) ?: return
            requestStart(prev, resumePositionOf(target))
            return
        }
        val index = _state.value.queueIndex
        if (index <= 0) {
            // 已经是第一集：没有"上一集"可切，回到这一集的开头（原行为）。
            seekTo(0)
            return
        }
        // 回到上一集要**接着上次看的位置**，不是从头。
        //
        // 原来这里与 next() 一样走 requestStart(index - 1)，用的是默认起点 0：
        // 用户按「上一个」回去核对一句台词，结果那一集从片头重新开始了 ——
        // 而且它还会把这条历史覆盖成「刚看了 0 秒」，下次再点开也是从片头。
        // 只有「顺播下一集」才该从头（那是接着往下看新的内容），往回翻是复看，必须续播。
        val items = activeItems
        val target = items.getOrNull(index - 1) ?: return
        requestStart(index - 1, resumePositionOf(target))
    }

    private fun persistQueue() {
        if (ephemeralQueue) return
        val repo = queueRepo ?: return
        val items = _queue.value
        // 写盘失败不能完全静默：内存队列已经变了、磁盘没变，杀进程回来就是旧内容。
        // 不弹提示（队列变动很频繁，浮层会盖住画面），但必须留日志，
        // 否则「加了 20 个视频，第二天变回旧的」根本无从查起。
        scope.launch {
            runCatching { repo.save(items) }.onFailure {
                Log.w(TAG, "播放队列保存失败（${items.size} 项）", it)
            }
        }
    }

    // ---------------------------------------------------------------- 播放内核

    /** 当前起播队列：临时播放（回收站/保险箱）用独立列表，绝不动「正在播放」展示队列 */
    private val activeItems: List<VideoItem>
        get() = if (ephemeralQueue && ephemeralItems.isNotEmpty()) ephemeralItems else _queue.value

    /** 请求播放队列中的第 [index] 个视频。换片第一时间清掉上一集的字幕状态。 */
    private fun requestStart(index: Int, startPositionMs: Long = 0L) {
        val items = activeItems
        if (index !in items.indices) return
        // **换片之前先把上一条的进度落盘**。
        //
        // startAt 里也有一句 recordHistory，但它跑在「已经决定要换片」之后：
        // 只要中途有任何一次状态改写（例如上一集被 seek 到 0、播放器被 clear），
        // 那句记录拿到的可能就是 0。用户点「上一个」时看到「当前视频进度也归零」
        // 就是这么来的 —— 记录动作没变，只是记录时读到的位置已经被换片流程动过。
        // 这里在入口处同步记一次，位置还是播放器里真实的那一集，不受后续步骤影响。
        if (_state.value.item?.id != items[index].id) {
            recordHistory(force = true)
        }
        // 真正换片：上一轮"静默重开"的窗口不能带进来，否则新视频起播时该转圈也不转
        endSilentRestart()
        val target = items[index]
        _pendingItem.value = target
        // 再次起播即恢复记录：清进度不是「永久不再记」，只是把这一轮残留写回挡住。
        clearedProgressIds.remove(target.id)
        if (_state.value.item?.id != target.id) {
            // 投屏时电视还在播上一集；换片若不先断开，就会「电视播旧的、手机播新的」。
            // 这里先退回本机播放，新的一集要再投需要用户主动选设备。
            if (activeDlnaDevice != null) stopCasting()
            forcedSubtitle = null
            forcedSubtitleName = null
            // 新片子回到"默认开"；同一部片换音轨/换字幕时保留用户手动关的选择
            subtitleUserDisabled = false
            _subtitleFiles.value = emptyList()
            _subtitleTracks.value = emptyList()
            _audioTracks.value = emptyList()
            lastAudioTracks = emptyList()
        }
        startAt(index, startPositionMs, resetOrientation = true)
    }

    private fun startAt(
        index: Int,
        startMs: Long = 0L,
        keepSubtitle: Boolean = false,
        soft: Boolean = false,
        /**
         * 起播后是否自动播放。
         *
         * 换字幕、开镜像这类"重开一次同一个视频"的调用要传**重开前是否在播**：
         * 原来这里硬写 `playWhenReady = true`，暂停状态下调一下字幕延迟，片子自己
         * 开始播了 —— 用户明确要求"原来是暂停就保持暂停"。
         */
        autoPlay: Boolean = true,
        /** 用户主动起播：手动朝向必须回自动，不能带上一条残留的横屏/竖屏锁 */
        resetOrientation: Boolean = false,
        /** 失败重试时传 false：否则这里一清计数，onPlayerError 的「只重试一次」永远生效不了 */
        resetRetry: Boolean = true,
    ) {
        // 临时播放（回收站/保险箱）：用独立列表起播，绝不动 _queue，
        // 这样「正在播放」页展示的仍是用户原本的队列，不会被替换/清空。
        val items = activeItems
        // I 级：MIUI 上正式包的 D 级日志会被系统丢掉，起播基线必须看得见
        Log.i(TAG, "startAt index=$index/${items.size} start=${startMs}ms soft=$soft")
        if (index !in items.indices) {
            Log.w(TAG, "startAt 放弃：index 不在队列内")
            return
        }
        val item = items[index]
        // **「本条强制软解」只跟着它自己那一条走**：换集、换目录时必须清掉，
        // 否则一条 DoVi 片子把标记留在内存里，后面所有片子都被迫软解（4K 会明显变卡）。
        if (forcedSoftwareItemId != item.id) {
            forcingSoftwareForCurrent = false
            forcingHardwareForCurrent = false
            autoSoftwareFallbackDone = false
            autoHardwareFallbackDone = false
            codecRecheckCount = 0
            // 换条目：上一条未完成的切换结果不再有意义，避免把 A 的结果报到 B
            pendingDecodeSwitch = null
        }
        // 跨目录队列（播放列表可混装）换集时，若这一集换了位置，把目录级调节切过去：
        // 字幕/画面比例/音量/解码按新目录的偏好生效，绝不把上一个目录的值带过去。
        val itemFolderKey = item.folderKey.takeIf { it.isNotBlank() }.orEmpty()
        if (itemFolderKey != currentFolderKey) {
            currentFolderKey = itemFolderKey
            folderPref = if (itemFolderKey.isEmpty())
                com.yaoahos.mypureplayer.data.FolderPlaybackPrefs()
            else playbackPrefs.folder(itemFolderKey)
            // 本轮会话里的手动字幕覆盖属于上一个目录，换位置必须丢掉，
            // 否则 captionStyle() 会拿它盖住新目录的偏好。
            _captionOverride.value = null
            refreshEffectiveCaption()
            applyVolumeBoost()
        }
        val p = ensurePlayer() ?: run {
            Log.w(TAG, "startAt 放弃：播放器没建起来")
            return
        }

        val sameItem = _state.value.item?.id == item.id
        // 每次真正换上一次媒体，实时字幕的时间表都可能作废（它绑的是具体一份字幕文件），
        // 所以先收掉。但**要不要恢复**得看是不是同一份字幕：重开同一个视频
        // （换音轨 / 换字幕 / 切解码 / 开镜像 / 失败重试）时如果就这么扔了，
        // 文字轨是关着的、叠加层也停了 —— 字幕会整段消失，直到用户再点一次延迟。
        val wasLive = liveSubtitleActive
        exitLiveSubtitle(restoreTrack = false)
        if (!keepSubtitle && !sameItem) {
            forcedSubtitle = null
            forcedSubtitleName = null
            resetSubtitleShift()
        }
        // 换片：上一次的 A-B 区间与双指缩放都属于"这一集",不该带到下一集
        if (!sameItem) {
            _abRepeat.value = null
            resetUserTransform()
            // 换到别的视频时结束已有投屏：否则电视继续放上一集、手机却准备播新一集
            if (isCastingOrConnecting()) stopCasting()
            // 正在建连的投屏属于上一集：作废，免得把上一集的地址投出去
            castSeq++
            // 上一集排队中的「重挂延迟字幕」也要作废：它绑定的是上一集的字幕文件，
            // 醒来之后会拿旧文件重开新的这一集，画面会莫名其妙闪一下
            subtitleShiftJob?.cancel()
            subtitleShiftJob = null
            // 上一集的字幕 cue 形态结论也属于"那一集"：ASS 那集判过位图之后，
            // 不解掉会把下一集的内嵌 SRT 也一起置灰（用户看到「一会灰一会正常」）。
            resetCueKind()
            // 字幕几何缓存也随换片作废：上一集的字号/行高/位图位置不能拿来夹新一集
            resetCaptionGeometry()
        }

        recordHistory(force = true)
        recordLastPlayed(item)

        // 播放网络视频时先让封面抽帧停手：两者共用一条 SMB 通道，
        // 边播边抽会让首帧、快进都排在几十张封面后面（就是「打开慢、快进要等」）。
        //
        // 注意这只是「起播这一刻」的判断，之后由 [syncThumbAccess] 跟着真实播放状态
        // 反复校正：只在真的吃带宽时暂停，一旦暂停/播完/停止就恢复。
        // 进播放页（含本地片）期间暂停缩略图任务：列表封面在播放页不可见，而
        // 某些片源的 FFmpeg 软解兜底会长时间占满 CPU，暂停后出现整机卡顿。
        // 退出播放页由 releaseMedia() 统一恢复。
        Thumbnails.pauseRemoteThumbs()
        // 低延迟 Wi-Fi：SMB 的打开/查询都是往返，读吞吐也受往返延迟约束，
        // 2.4G 省电带来的 20ms 往返会把码率打到 1MB/s 上下（就是「快进要等」的原因）。
        holdWifi(item.source == MediaSource.SMB)

        // SMB：只认「当前配置里仍然覆盖这个位置」的服务器（host + 共享名都对得上）。
        // 历史 / 播放列表存的是加入时的快照，共享被移除、默认目录被改、或 IP 分给了
        // 另一台机器之后，照旧地址去连只会打开到别处，必须按文件不存在处理。
        val server = serverFor(item)
        val mediaItem = buildMediaItem(item, server)
        if (mediaItem == null) {
            Log.w(TAG, "startAt：媒体构造失败 ${item.fileName} server=${server?.id}")
            // 走到这里说明预检放行了、构造却失败（例如探测之后文件才被删掉）。
            // 提示只说要紧的一句：播放页上就是一块黑底，字数越多越难读。
            //
            // 先把播放器按停：构造失败时播放器里还是**上一条**的 MediaItem，
            // 它会在后台继续播上一集的声音（画面被新的黑底盖住了，声音没盖住）。
            runCatching {
                player?.pause()
                player?.clearMediaItems()
            }.onFailure { Log.w(TAG, "startAt：失败后清理播放器出错 ${it.javaClass.simpleName}") }
            _state.update {
                it.copy(
                    item = item,
                    queueIndex = index,
                    queueSize = items.size,
                    playing = false,
                    buffering = false,
                    preparing = false,
                    error = when {
                        item.source == MediaSource.SMB && server == null -> "网络位置已移除"
                        item.source == MediaSource.SMB -> "无法打开网络文件"
                        item.source == MediaSource.LOCAL -> "视频文件不存在"
                        else -> "无法打开该链接"
                    },
                )
            }
            // 媒体构造失败就换不了片：播放器里仍是上一条，窗口不能留着
            // （留着的话之后所有历史都不写了）。这里它还没被置位，写一次是幂等的。
            switchingItem = false
            return
        }

        // soft = 只为换字幕重开：不显示缓冲圈、不清空播放状态，避免画面“刷新”一下。
        val prev = _state.value
        // 投屏中/连接中绝不能让本机播放器起播：否则电视在放、手机也出声（双播）
        val castNow = isCastingOrConnecting()
        val localAutoPlay = autoPlay && !castNow
        // 换片窗口从这里开始：下一句把 `_state.item` 换成新条目，而播放器里还是上一条的媒体。
        // 这段时间里 `player.currentPosition` 属于上一条，被 recordHistory 读到就会记错条目。
        // 到 setMediaItem 之后立刻撤销（见下方那句）。
        switchingItem = !sameItem
        // 新一轮起播：上一次解码器的实际名称不再代表本次（下面会由回调重新填）
        runtimeVideoDecoderLabel = null
        runtimeAudioDecoderLabel = null
        lastAudioFormat = null
        _state.value = PlayerUiState(
            item = item,
            queueIndex = index,
            queueSize = items.size,
            playMode = effectivePlayMode(),
            durationMs = prev.durationMs.takeIf { soft && sameItem } ?: seededDuration(item),
            buffering = !soft,
            // 起播准备中：覆盖「置起状态 → setMediaItem 的 IDLE 空档 → prepare → 首帧」整个等待期，
            // 不被 STATE_IDLE 清掉，保证任何等待都有加载提示。
            preparing = !soft,
            scaleMode = prev.scaleMode,
            shuffleHasPrevious = prev.shuffleHasPrevious,
            shuffleHasNext = prev.shuffleHasNext,
            // 换片（不是重开同一视频）就回到自动朝向：手动横屏/竖屏属于"这一条"，
            // 不能带到下一集。这一句是「竖屏视频被强制横屏」的结构性修复 ——
            // 以前朝向记在播放页的局部状态里，换集时它不会重置。
            orientationLock = if (!resetOrientation && sameItem) prev.orientationLock else 0,
            // 换集保留本列表倍速，换列表（setQueue）才会把它清回 1×
            playbackRate = if (sameItem) prev.playbackRate else sessionRate,
            hardwareDecode = effectiveHardwareDecode(),
            backgroundAudio = if (sameItem) prev.backgroundAudio else false,
            // 起播前就用**已知的显示尺寸**播种，而不是一律归零。
            //
            // 归零的后果在真机上很具体（VID_20260924_083110.mp4 实测）：
            // 播放页拿不到尺寸就退回「跟随窗口朝向」，于是先在竖屏窗口里把 Surface
            // 按 1920x1080 建出来；解码器随后报 1080x1920，页面才发现该竖着放，
            // 重排一次并把 Surface 重建到 1080x1920。日志就是
            //   Surface 就位 view=1920x1080 → 视频尺寸 1080x1920 → Surface 就位 view=1080x1920
            // 用户看到的是「一会横一会竖、竖向播放」。
            //
            // 条目自带尺寸来自 MediaStore（已按旋转角换回显示宽高），起播前就准确；
            // 解码器首帧到达后由 onVideoSizeChanged 覆盖成真实值，有偏差也能纠回来。
            // 换集时优先用「之前抽帧/播放记下的真实显示尺寸」播种（网络条目自身
            // 没有宽高，取 0 会让播放页先维持上一条朝向、等首帧再转 —— 用户看到
            // 「换集后先竖后横 / 先横后竖，还带一次旋转动画」）。本地条目在扫描时
            // 已按旋转角校正，优先用它，缓存只作补位。
            videoWidth = if (sameItem) prev.videoWidth else (
                item.width.takeIf { it > 0 }
                    ?: Thumbnails.cachedSize(app, item)?.first ?: 0
                ),
            videoHeight = if (sameItem) prev.videoHeight else (
                item.height.takeIf { it > 0 }
                    ?: Thumbnails.cachedSize(app, item)?.second ?: 0
                ),
            rendererName = prev.rendererName,
            castConnecting = if (soft && sameItem) prev.castConnecting else "",
            // 起播就是「要播」：网络片源要连服务器、读片头，这段等待里如果把 playing
            // 置成 false，控制条会先画成「待播放」，等首帧到了才切成暂停图标 ——
            // 用户看到的是「网络视频先在暂停状态卡一会」（第 9 条）。
            // 这里给 true：等待期显示的就是"正在播（只是还在等数据）"，与本地片源一致。
            // 例外是"重开同一个视频"（换字幕/开镜像）：那时要沿用重开前的状态。
            playing = if (castNow) prev.playing else if (soft && sameItem) prev.playing else autoPlay,
            positionMs = if (soft && sameItem) prev.positionMs else 0L,
            autoSubtitleName = when {
                // **soft 重开同一集也要认「刚挂上的外挂字幕」**（2026-12-28 用户反馈：
                // 手动选了外挂字幕后它进入列表却不被选中、还要再点一遍）。
                // restartWithSubtitle 先写下 forcedSubtitleName = name，紧接着 startAt
                // 重建整个 state —— 旧写法沿用 prev.autoSubtitleName（上一份），
                // 新名字被当场覆盖，面板里那条外挂行 selected 判据 autoLoaded == file.name
                // 永远不成立，表现为「选完没选中，得再点一次」。
                soft && sameItem -> forcedSubtitleName ?: prev.autoSubtitleName
                // 起播时就随 MediaItem 挂上的外挂字幕（网络视频、字幕已缓存）：
                // 它已经在播放器里了，状态里也要写上，否则面板认为「没挂字幕」，
                // 位置/延迟整块不出现，用户还得手动去选一次。
                //
                // forcedSubtitleName 是必须的兜底：用户在面板里选过字幕、或调过延迟
                // （延迟会用 shift_ 副本走 forcedSubtitle 重挂），退出播放页再进来时
                // 这条分支不会再碰自动挂载（forcedSubtitle 非空），preAttached 是空的，
                // 于是 autoSubtitleName 为 null —— 表现就是「调过延迟后重开，延迟按钮全灰」。
                else -> preAttachedSubtitleName ?: forcedSubtitleName
            },
            activeSubtitleId = if (soft && sameItem) prev.activeSubtitleId else -1,
            hasSubtitles = if (soft && sameItem) prev.hasSubtitles else false,
            subtitlesEnabled = if (soft && sameItem) prev.subtitlesEnabled else false,
            // 镜像是一次显示方式，换片也保持；关闭走用户主动操作
            mirrored = prev.mirrored,
            // 静音是全局偏好，重建状态必须带上，否则起播一次图标就退回"有声"
            muted = settings.muted,
        )
        // 进度条与画面必须同时进入「新的一集」。
        //
        // 以前这里是 `setPosition(startMs)`：换片那一刻数字先跳到续播点，而 Surface 上
        // 还是上一条的最后一帧，要等解码出首帧才换 —— 用户看到的就是「进度条已经切了、
        // 加载画面还停在当前视频」。改为换片先从 0 起，等 READY 里的 seekTo（见
        // [pendingSeekMs]）落到续播点；跳跃发生在画面到位之后，不再一半新一半旧。
        //
        // 重开同一视频（换字幕、调延迟）不适用：那时画面就是这一帧，进度条也不该跳，
        // 直接落在给定起点。下面那句 `videoFrameLive = false` 已负责藏起字幕层。
        setPosition(if (!soft && !sameItem) 0L else startMs)
        // 已经交给这一轮 state 了：下一次重建 MediaItem 要重新判断，不能沿用上一集的字幕名
        preAttachedSubtitleName = null
        _subtitleTracks.value = emptyList()
        if (!soft) {
            _subtitleFiles.value = emptyList()
            _audioTracks.value = emptyList()
            lastAudioTracks = emptyList()
        }
        ensureShuffleRound(index)


        if (resetRetry) {
            retriedNetwork = false
            localStrategy = 0
            subtitleDowngraded = false
        }
        thumbCaptured = false
        // 换集 = 换一个画面层比例，重建配额重置（否则第 4 集之后就没法自愈了）
        surfaceResyncCount = 0
        lastMismatchAt = 0L
        quietRecheckPending = false
        pendingSeekMs = startMs
        // 续播提示只在「用户主动点开一条之前看过的视频」时给：
        // soft 是换字幕重开，sameItem 是同集失败重试，两者都不该再提示一次；
        // 自动下一集与显式传 0 的从头播放天然落在门槛之下。
        // 两个条件满足其一：绝对时长门槛（长视频）或片长比例（短视频）。
        // 比例路径要求片长至少 10 秒，避免几秒的短片也弹续播提示。
        val hintDuration = _state.value.durationMs
        val hintByAbsolute = startMs >= RESUME_HINT_MIN_MS
        val hintByRatio = hintDuration >= RESUME_HINT_MIN_DURATION_MS &&
            startMs >= hintDuration * RESUME_HINT_RATIO
        pendingResumeHintMs =
            if (!soft && !sameItem && (hintByAbsolute || hintByRatio)) startMs else 0L
        // 新一轮起播：首帧尚未渲染，递增代号让上一集的迟到回调失效
        startSeq++
        firstFrameShown = false
        // 上一集的画面已经不在屏幕上了：字幕层立刻跟着藏起来，
        // 否则下一集的第一句字幕会贴在这一集的黑底/上一帧上（见 syncSubtitleLayer）
        videoFrameLive = false
        syncSubtitleLayer()
        firstFrameAt = 0L
        captureRetryCount = 0
        playAdvanceStreak = 0
        lastPolledPos = -1L
        firstFrameGeomChecked = false
        pendingSeekGeomFix = false
        firstProgressLogged = false
        // 要播的才等"真的开始播"；暂停态起播（调字幕、开镜像后保持暂停）首帧到了就该撤圈
        awaitingPlayStart = localAutoPlay
        startBaselinePos = startMs
        // 起播计时：首帧回调里打一条耗时，用来分辨「第一次打开慢」到底是建连、
        // 读 moov 还是抽帧抢带宽（logcat 过滤 tag=Playback，关键字 首帧）
        startElapsedRealtime = SystemClock.elapsedRealtime()

        // **换片先把上一集的画面藏起来**。
        //
        // **切集时不要动 Surface 的可见性**（上一轮曾在这里设 INVISIBLE，已撤回）。
        //
        // 撤回原因（用户实测反馈「切换上一个下一个没有画面」「加载动画不如以前流畅」）：
        // SurfaceView 被复用时不一定会再走 `onRenderedFirstFrame`（本文件 255 行那段
        // 注释就记着这个事实：退出播放页再进来、复用已有 Surface 时这次回调可能不再来）。
        // 一旦回调没来，这里设的 INVISIBLE 就没人撤销 —— 结果是**有声无画**。
        // 而且每次切换都多一次可见性变更，等于凭空给转场加了一次重绘。
        //
        // 「圈转在上一集画面上」应当用状态解，不该动硬件图层：见 PlayerScreen 里
        // 那个按 `state.item` 判定的遮罩（Surface 上盖不住，但可以只在换片窗口内
        // 把它整个藏起来 —— 那和这里的区别是：遮罩由 Compose 状态驱动，随 item 变化
        // 即时生效，不依赖首帧回调）。

        // 设置媒体并定位到起点
        //
        // setMediaItem 之后播放器里的位置已经属于新条目，立刻撤销换片窗口。
        // 窗口从上面那次 PlayerUiState 重建时就已经置位（见那里的说明）。
        // 用 finally 撤销：setMediaItem 抛异常时若把窗口留在 true，之后的历史就再也不写了。
        try {
            if (startMs > 0L) p.setMediaItem(mediaItem, startMs) else p.setMediaItem(mediaItem)
        } finally {
            switchingItem = false
        }
        p.playWhenReady = localAutoPlay
        p.playbackParameters = androidx.media3.common.PlaybackParameters(
            _state.value.playbackRate.coerceIn(0.25f, 4f)
        )
        // 镜像作用在画面层上，起播前落一次（换集后 Surface 会重建，View 还是同一个）
        applyMirror()
        p.prepare()
        // **起播即排一次画面健康检测**（2026-13）。
        //
        // 不挂在「首帧已出」回调上：DoVi 硬解在这台机器上画面已经绿屏送显，
        // 但首帧回调可能永不到来 —— 那条路径排的检测就永远不执行，
        // 用户对着绿屏一直等（实测 50 秒仍无任何日志）。
        // 这里无条件排一次，时间到了就自己看画面。
        checkFrameHealth()
        applyScale()
        playerView?.setPlayer(p)
        // 重建播放器（切解码方式）后 trackSelectionParameters 回到默认值，
        // 这里把「本集用户已经关过字幕」重新落实到新实例上，别让它自己又选一条轨
        if (subtitleUserDisabled) {
            runCatching {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
        }

        // 重开媒体前是实时偏移状态：prepare 之后要把它接回去。
        // 偏移已经清零（换了一份字幕 / 换了片）就把文字轨还给播放器 ——
        // 否则它仍是"被实时偏移关掉"的状态，新字幕挂上了也不显示。
        if (wasLive) {
            if (_subtitleShiftMs.value == 0L) reenableTextTrack()
            else restoreLiveSubtitle(item.id)
        }

        // 进度轮询重新起表。
        //
        // 空闲时它按 1 秒一跳（没媒体时没必要 5Hz 唤醒），但冷启动恰好落在"空闲"里：
        // 播放器是空着建的，随后才开始播。轮询要等睡满 1 秒才醒，于是"进度首次前进"
        // 的观测比真实开播晚了近一秒 —— 表现出来就是「起播提示迟迟不撤」，
        // 排查时也容易误判成播放器慢。重新起表后第一跳在 +200ms。
        startPositionPoller()

        scope.launch { loadSubtitleCandidates(item, server) }
    }

    private var pendingSeekMs: Long = 0L

    /**
     * 构造 Media3 MediaItem。
     * - 本地：优先 file:// 真实路径，其次 content://，最后回环 HTTP。
     * - SMB：走 LocalStreamServer 的本地 HTTP Range 中转（Media3 无 SMB 数据源）。
     * - 串流：原 URL（http/hls/dash/rtsp 均由对应模块支持）。
     * 外挂字幕以 SubtitleConfiguration 随媒体一起交给 libass 渲染。
     */
    /**
     * 把一条「可能是旧快照」的本地条目，换成当前本地库里真实存在的那一条。
     *
     * 自身路径能读就不用换（绝大多数情况，零开销）；读不到才去库里按
     * 路径 / id / 文件名重新匹配。匹配不到就原样返回，由上层给出明确错误。
     */
    private fun localEntryFor(item: VideoItem): VideoItem {
        val selfReadable = item.localPath?.let { File(it).canRead() } == true
        if (selfReadable) return item
        return localRepo?.relocate(item) ?: item
    }

    /**
     * 这条条目现在还能用哪台服务器。
     *
     * 先按 host/share 找到服务器，再确认条目所在目录仍在服务器当前配置的根路径内。
     * 历史 / 播放列表存的是加入时的快照：把网络位置限制到某个子目录（如 Link）后，
     * 旧条目还指向目录之外，只按 host/share 匹配会照旧地址连到配置外——必须按
     * 「网络位置已移除」处理，和「在文件夹中显示」的校验保持一致。
     */
    private fun serverFor(item: VideoItem): SmbServer? =
        if (item.source == MediaSource.SMB)
            serverRepo?.forSmbItemWithin(item.serverId, item.uri, item.folderKey)
        else null

    /** 与 [buildMediaItem] / SmbExoDataSource.open 一致的句柄池 key，用于驱逐坏句柄 */
    private fun playbackKeyOf(item: VideoItem): String? {
        val server = serverFor(item) ?: return null
        val fullUrl = SmbClient.playableUrl(server, item)
        return SmbClient.nativeUrl(SmbClient.playableUrlWithoutCredentials(fullUrl))
    }

    private fun buildMediaItem(item: VideoItem, server: SmbServer?): MediaItem? {
        return try {
            val contentUri: Uri
            val isNetwork: Boolean
            when (item.source) {
                MediaSource.SMB -> {
                    val srv = server ?: return null
                    // 直连：smb:// 交给 SmbRoutingDataSource，复用 SMB 句柄、seek 不重新握手。
                    // 不再绕 http://127.0.0.1 中转 —— 那里每层 Range 都新建 SMB 会话，
                    // 正是「打开慢、快进卡、偶发卡住」的根因。
                    val fullUrl = SmbClient.playableUrl(srv, item)
                    // MediaItem / MediaSession / 错误日志里都不该出现明文口令；
                    // 凭据留在进程内的注册表，DataSource 按无凭据 URL 取回即可。
                    val url = SmbClient.playableUrlWithoutCredentials(fullUrl)
                    SmbPlaybackRegistry.register(fullUrl, srv)
                    SmbPlaybackRegistry.register(url, srv)
                    contentUri = Uri.parse(url)
                    isNetwork = true
                }
                MediaSource.LOCAL -> {
                    // 保险箱**密文**：localPath 指向 `.bin`，绝对不能当普通文件交给解码器。
                    // 用 vault:// 交给 VaultDataSource 按块解密，播放器就能边读边解、
                    // 拖动秒响应，也不必先解密一整份到缓存。
                    // 注意：隐藏保存是明文（`.vault`），走普通文件路径，不能进解密器。
                    // 这条分支必须在投屏判断之前：投屏是把 URL 推给电视，
                    // 电视那头没有密钥，推出去的只会是密文。
                    val vaultPath = item.localPath
                    if (item.vaultEncrypted && vaultPath != null) {
                        contentUri = Uri.Builder().scheme("vault").path(vaultPath).build()
                        isNetwork = false
                        return buildMediaItemWithSubtitles(contentUri, item, false)
                    }
                    // 投屏时本机播放器只做暂停占位，绝不能也拉流起播：
                    // 以前这里把投屏中的 LOCAL 改走局域网 HTTP，一旦 startAt 被触发
                    // 本机就会和电视同时播放（手机只出声或双音轨）。投屏/连接中的
                    // 本机起播由 startAt 用 localAutoPlay 统一压住，这里只按正常路径构造。
                    // 播放列表 / 历史里的记录是加入时的快照：content:// 行号在重新扫描、
                    // 文件移动、或从其它设备恢复备份后会失效（表现就是「地址没变却打不开」）。
                    // 这里先换成当前本地库里真实存在的条目，再决定用哪种地址去播。
                    val live = localEntryFor(item)
                    val livePath = live.localPath
                    contentUri = when {
                        livePath != null && File(livePath).canRead() -> Uri.fromFile(File(livePath))
                        live.uri.startsWith("file://") || live.uri.startsWith("content://") ->
                            Uri.parse(live.uri)
                        localStrategy == 0 -> Uri.parse(LocalStreamServer.urlFor(app, live))
                        else -> Uri.parse(live.uri)
                    }
                    isNetwork = contentUri.scheme == "http" || contentUri.scheme == "https"
                }
                MediaSource.STREAM -> {
                    contentUri = Uri.parse(item.uri)
                    isNetwork = true
                }
            }
            buildMediaItemWithSubtitles(contentUri, item, isNetwork)
        } catch (t: Throwable) {
            Log.w(TAG, "buildMediaItem failed: ${item.uri}", t)
            null
        }
    }

    private fun buildMediaItemWithSubtitles(uri: Uri, item: VideoItem, isNetwork: Boolean): MediaItem {
        val builder = MediaItem.Builder().setUri(uri).setMediaMetadata(mediaMetadataFor(item))
        // （原来这里对 TS 系扩展名显式设 `MIME_VIDEO_MP2T`，2026-13 已移除：
        //  TS 系不再出现在界面上，不需要这个特判。见 Formats.VIDEO_EXTS 注释。）
        val subs = mutableListOf<MediaItem.SubtitleConfiguration>()

        // 用户在本集里主动关过字幕：这一集的所有「自动挂」都要停下来。
        //
        // 旧实现只在开关那一刻改播放器的 trackSelectionParameters，重建媒体
        // （换字幕后重开、切硬件解码、失败重试）时重新 setMediaItem + prepare，
        // 内嵌字幕与同名外挂字幕会照常挂上 —— 用户看到的是「明明关了，切个解码又回来了」。
        // 重新打开字幕会经 selectSubtitleTrack / 选文件，那条路会把标记清掉。
        val autoSubsAllowed = !subtitleUserDisabled

        // 1) 本次会话强制外挂的字幕（用户在面板里选过）
        if (autoSubsAllowed) forcedSubtitle?.let { target ->
            subs += subtitleConfiguration(target, forcedSubtitleName, EXTERNAL_SUBTITLE_ID_BASE)
        }
        // 2) 自动加载的同名本地字幕
        if (autoSubsAllowed && forcedSubtitle == null && item.source == MediaSource.LOCAL && settings.autoLoadSubtitle) {
            subtitleChoiceFor(item)?.let { choice ->
                subs += subtitleConfiguration(choice.target, choice.name, EXTERNAL_SUBTITLE_ID_BASE)
                // 自动挂载不进 restartWithSubtitle，平移基准得在这里补记：
                // 否则「自动识别到的同目录字幕」——也就是绝大多数情况——点延迟永远提示不支持
                if (subtitleBasePath == null) {
                    subtitleBasePath = choice.target
                    subtitleBaseName = choice.name
                }
                // 同样要回写界面状态：`autoSubtitleName` 是面板判断「这一集有没有字幕、
                // 能不能整体平移」的唯一依据。少了这一行，退出播放页再进来（startAt 会把
                // autoSubtitleName 按 preAttachedSubtitleName 重算）就变成空值 ——
                // 面板虽然还能靠 activeSubtitleId 撑出来，但延迟的两个加减号会全灰。
                preAttachedSubtitleName = choice.name
            }
        }
        // 3) 网络视频的同名字幕：目录列表还在缓存里（本来就是从那个目录点进来的）、
        // 且字幕文件已经缓存到本地时，直接跟 MediaItem 一起挂上。
        //
        // 不这样做的话，网络起播是「先不带字幕 prepare 一次 → 列目录发现字幕 →
        // restartWithSubtitle 再 prepare 一次」，两次解码器初始化叠在首帧之前。
        // 实测同一部片子一次 prepare 871ms、两次 1454~1745ms —— 用户说的
        // 「网速很快，打开网络视频还是要转一会」主要就是这多出来的一轮。
        // 字幕没缓存过时不能在这里挂（要读网络），仍交给 loadSubtitleCandidates。
        if (autoSubsAllowed && forcedSubtitle == null && item.source == MediaSource.SMB && settings.autoLoadSubtitle) {
            cachedSmbSubtitleFor(item)?.let { (path, name) ->
                subs += subtitleConfiguration(path, name, EXTERNAL_SUBTITLE_ID_BASE)
                if (subtitleBasePath == null) {
                    subtitleBasePath = path
                    subtitleBaseName = name
                }
                preAttachedSubtitleName = name
            }
        }
        if (subs.isNotEmpty()) builder.setSubtitleConfigurations(subs)
        return builder.build()
    }

    /**
     * 通知栏 / 锁屏 / 系统媒体卡片用的元数据。
     *
     * Media3 的会话从 MediaItem 的 metadata 取标题与封面：缺了就只有一行文件名，
     * 看起来像没有内容在播。封面只读缩略图缓存 —— 通知要得急，不能为了封面
     * 去读一遍正在播放的网络视频（会和播放流抢带宽）。
     */
    private fun mediaMetadataFor(item: VideoItem): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .setTitle(item.title.ifBlank { item.fileName })
            .setArtist(
                item.folderName.ifBlank {
                    if (item.source == MediaSource.SMB) "网络共享" else "本地视频"
                },
            )
            .setAlbumTitle("MyPurePlayer")
            .setIsPlayable(true)
            .setIsBrowsable(false)
        // 外部条目在 MainActivity 里播种过时长；没播种的用本轮 state 里已解析的值，
        // 让通知栏/系统媒体卡片也能显示总时长，不只是应用内控制条。
        val duration = item.durationMs.takeIf { it > 0L } ?: _state.value.durationMs
        if (duration > 0L) builder.setDurationMs(duration)
        // 封面走预压好的字节缓存（Thumbnails 在 IO 线程顺手压好），主线程零磁盘零解码；
        // 拿不到就退回应用图标，绝不为封面去读盘或读网络
        Thumbnails.cachedArtwork(item)?.let { bytes ->
            runCatching { builder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        }
        return builder.build()
    }

    /**
     * 中文字幕大量是 GBK / GB18030 编码，Media3 的 SubRip / ASS 解析器默认按 UTF-8 读，
     * 结果是整屏乱码。这里把本地字幕（含从 SMB 缓存下来的）转成 UTF-8 副本再交给播放器。
     * UTF-8 原文件直接复用，不额外拷贝；BOM 交给解析器自己处理。
     */
    private fun utf8SubtitlePath(path: String): String {
        val file = File(path)
        if (!file.isFile) return path
        val ext = Formats.extensionOf(file.name)
        if (ext !in setOf("srt", "ass", "ssa", "vtt")) return path
        // 先按「路径 + 修改时间 + 大小」算出缓存名，命中就直接返回 ——
        // 原来不管命中与否都先把整个字幕读进内存再算摘要，重看同一部片子
        // 每次起播都要白读几百 KB（SMB 缓存下来的字幕更慢）。
        val key = "$path|${file.lastModified()}|${file.length()}"
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        val cached = File(app.cacheDir, "subs/utf8_$digest.$ext")
        if (cached.exists() && cached.length() > 0L) return cached.absolutePath

        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return path
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) return path
        val text = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE)
            else -> runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrElse {
                // 严格 UTF-8 解不开才按 GB18030 试；它覆盖 GBK / GB2312
                runCatching { String(bytes, Charset.forName("GB18030")) }
                    .getOrElse { return path }
            }
        }
        return runCatching {
            cached.parentFile?.mkdirs()
            cached.writeBytes(text.toByteArray(Charsets.UTF_8))
            cached.absolutePath
        }.getOrDefault(path)
    }

    private fun subtitleConfiguration(path: String, name: String?, id: Int): MediaItem.SubtitleConfiguration {
        val remote = path.contains("://")
        val uri = if (remote) Uri.parse(path) else Uri.fromFile(File(utf8SubtitlePath(path)))
        val mime = when (Formats.extensionOf(name ?: path).lowercase()) {
            "ass" -> MimeTypes.TEXT_SSA
            "ssa" -> MimeTypes.TEXT_SSA
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "vtt" -> MimeTypes.TEXT_VTT
            else -> MimeTypes.TEXT_SSA
        }
        return MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLanguage("zh")
            .setLabel(name ?: File(path).name)
            .setId(id.toString())
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
    }

    private data class SubtitleChoice(val target: String, val name: String)

    /**
     * 目录内字幕文件的缓存（目录路径 → 扫描时刻与文件名列表）。
     *
     * [subtitleChoiceFor] 每次起播都要对整个目录 `listFiles()` 再逐个 `canRead()`，
     * 全是系统调用；片库目录动辄几千个文件，点下视频到起播之间就有一段说不清的空档。
     * 同一目录连播（下一集、重看）完全没必要重扫，缓存 60 秒即可 ——
     * 代价是新丢进目录的字幕最多晚一分钟被认出来。命中判断只做字符串匹配，仍然是即时的。
     */
    private val subtitleFileCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<String>>>()

    private fun subtitleFilesIn(dir: File): List<String> {
        val key = dir.absolutePath
        val now = System.currentTimeMillis()
        subtitleFileCache[key]?.let { (at, names) ->
            if (now - at < 60_000L) return names
        }
        val names = dir.listFiles().orEmpty()
            .filter { it.isFile && Formats.isSubtitle(it.name) && it.canRead() }
            .map { it.name }
        // 浏览过的目录不设上限会一直长；64 个目录足够覆盖「同一文件夹连播」的场景
        if (subtitleFileCache.size > 64) subtitleFileCache.clear()
        subtitleFileCache[key] = now to names
        return names
    }

    private fun subtitleChoiceFor(item: VideoItem): SubtitleChoice? {
        val path = item.localPath ?: return null
        val dir = File(path).parentFile ?: return null
        val match = subtitleFilesIn(dir)
            .filter { Formats.matchesVideoStrict(item.fileName, it) }
            .minWithOrNull(
                compareBy<String> { Formats.subtitlePriority(item.fileName, it) }
                    .thenBy { it.lowercase() },
            ) ?: return null
        return SubtitleChoice(File(dir, match).absolutePath, match)
    }

    /**
     * 停掉播放器并放开抽帧。
     *
     * [ensureCover] 只在「用户真的退出这一集」时为 true（返回键、通知栏退出）：
     * 播放期间抽帧给播放器让路、播放截帧又不再接管未生成的封面，退出时补一次，
     * 这一集才不会一直空着。队列清空 / 文件被删这类内部停止不补 —— 那些条目
     * 要么已经不在列表里，要么文件本身已经没了，读一次只是白费带宽。
     */
    private fun releaseMedia(ensureCover: Boolean = false) {
        // 先停「要不要播」，再 stop()。
        //
        // Media3 的 stop() 只把播放状态推到 IDLE，**不动 playWhenReady**（1.11 实测）。
        // 只调 stop 的话，播放器会停在「IDLE + playWhenReady=true」这个组合上：
        // 再进播放页时 prepare() 会自动开播，而界面读到的还是「没在播」——
        // 于是新一次起播被当成重复而丢掉，表现就是黑屏 + 播放键点了没反应。
        runCatching { player?.playWhenReady = false }
        runCatching { player?.stop() }
        // 停播后把进度轮询收起。
        //
        // stop() 只把状态推到 IDLE，媒体条目还挂在播放器里（mediaItemCount 仍是 1），
        // 轮询的「空闲降频」条件永远不成立 —— 停播、退出播放页之后它仍以 5Hz 空转，
        // 每次都往 `_positionMs` 写一个恒为 0 的位置，白白唤醒主线程。
        // 重新起播走 startAt，那里会重开这条轮询。
        positionPoller?.cancel()
        positionPoller = null
        // 播放结束后放开抽帧：返回列表页时还能按需补图
        Thumbnails.resumeRemoteThumbs()
        if (ensureCover) {
            _state.value.item?.let { item ->
                Thumbnails.ensureCoverAfterPlayback(app, item, serverFor(item))
            }
        }
        holdWifi(false)
    }

    /**
     * 收掉媒体会话（通知 + 系统控制中心的卡片）。
     *
     * 停播只会让通知消失，会话本身还挂在系统里，控制中心那张卡片不会撤 —— 必须
     * 把服务停掉，让 `MediaSession.release()` 跑到。只在「真的退出播放」时调用；
     * 后台音频、画中画都算还在播，不在此列。
     */
    private fun releaseSession() {
        if (_state.value.backgroundAudio || pictureInPicture) return
        // 从会话自己的回调（通知栏「退出播放」）里同步 stopService 会当场 release 掉
        // 正在派发这次调用的会话，投递到主线程下一拍更安全
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { PlaybackSessionService.stop(app) }
        }
    }

    /**
     * 封面抽帧让路：只在「网络视频真的在吃带宽」时暂停，其余时刻一律恢复。
     *
     * 为什么需要单独校正：标记原本只在起播时置位，而复位点只有 [stopInternal] /
     * [stopAndDismiss] / SMB 浏览页。用户看片中途暂停、按返回、切到历史记录 /
     * 播放列表 / 回收站，都不会走那三条路径，标记就一直是 true —— 只要播过一次
     * 网络视频，之后整个应用里的网络封面再也不会生成（真机实测：暂停态下历史记录
     * 5 条里 4 条网络视频全停在占位图标，日志是「播放中，暂缓网络抽帧」）。
     *
     * 「占带宽」= 缓冲中，或 READY 且正在播。暂停 / 播完 / 空闲都不占，此时抽帧
     * 不和播放器抢通道，没有理由继续让路。
     */
    private fun syncThumbAccess() {
        val p = player
        val item = _state.value.item
        val preparing = _state.value.preparing
        // 播放器已释放、没有条目、或本轮已播完/处于空闲：退出播放页后恢复抽帧。
        val finished = p == null || item == null ||
            (!preparing && (p.playbackState == Player.STATE_IDLE ||
                p.playbackState == Player.STATE_ENDED))
        if (finished) {
            Thumbnails.resumeRemoteThumbs()
            return
        }
        // 只要播放页还挂着这一条（包括用户暂停在 READY 上），就继续压住缩略图任务。
        //
        // 旧逻辑在暂停时立刻 resumeRemoteThumbs()，理由列表封面「暂停后可以补」；
        // 但用户停在播放页根本看不到那些封面，而抽帧的 FFmpeg 兜底一次要跑数秒、
        // 多任务并发时连系统其它应用都会卡顿（2026-12-15 用户反馈）。
        // 真正的恢复点统一放到 releaseMedia()（退出播放页），那时列表才可见。
        // 起播准备期也算占用：setMediaItem 后必经 STATE_IDLE，若只按 playbackState
        // 判断会把刚暂停的抽帧又放出来，和首帧抢带宽/CPU。
        Thumbnails.pauseRemoteThumbs()
    }

    /**
     * 低延迟 Wi-Fi 的持有状态。用显式标记而不是每次 acquire/release，
     * 是因为换字幕（soft 重开）会重复走 startAt，引用计数会一路涨上去。
     */
    private var wifiHeld = false

    private fun holdWifi(hold: Boolean) {
        if (hold == wifiHeld) return
        wifiHeld = hold
        runCatching {
            if (hold) com.yaoahos.mypureplayer.data.WifiPerf.acquire(app)
            else com.yaoahos.mypureplayer.data.WifiPerf.release()
        }
    }

    private fun stopInternal() {
        recordHistory(force = true)
        releaseMedia()
        setPosition(0L)
        _state.update { it.copy(playing = false, buffering = false, preparing = false) }
    }

    /**
     * 播完后按播放键要从头再来。
     *
     * Media3 在 STATE_ENDED 时只是把 playWhenReady 设回 true，播放位置仍停在结尾，
     * 表面上"按了没反应"。所有播放入口（页面按钮、通知栏、媒体键）都先过这里。
     */
    private fun restartIfEnded(p: Player): Boolean {
        if (p.playbackState != Player.STATE_ENDED && !_state.value.ended) return false
        // 不能在结束态上 seekTo(0)+play()：结束回调会和新一轮起播抢状态，
        // 结果是位置回到 0 但立刻又被置回 ended，表现为"按了没反应"。
        // 直接走完整的起播链路（重新 setMediaItem + prepare），和点开视频一致。
        val index = _state.value.queueIndex
        // 随机一轮播完后再按播放，是重新开一轮；否则袋已空，这一集会立刻又结束
        if (effectivePlayMode() == com.yaoahos.mypureplayer.data.PlayModes.SHUFFLE) resetShuffleRound()
        if (index >= 0) requestStart(index, 0L)
        else {
            p.seekTo(0L)
            p.play()
        }
        return true
    }

    fun togglePlay() {
        // 投屏中播放/暂停必须转发到电视，否则本机 Media3 起来会造成「手机电视双播」
        val castDevice = activeDlnaDevice
        if (castDevice != null) {
            if (_state.value.playing) pauseCasting(castDevice) else resumeCasting(castDevice)
            return
        }
        // 已点选接收端、正在建连：界面已是投屏页，此时绝不能启动本机播放器
        if (_state.value.castConnecting.isNotBlank()) return
        val p = player ?: return
        PlaybackSessionService.start(app)
        if (p.isPlaying) {
            p.pause()
        } else if (!restartIfEnded(p)) {
            p.play()
        }
    }

    /** 明确的「继续播放」：系统的播放按钮/耳机线控按下时用，避免和暂停混淆 */
    fun resume() {
        val castDevice = activeDlnaDevice
        if (castDevice != null) {
            resumeCasting(castDevice)
            return
        }
        if (_state.value.castConnecting.isNotBlank()) return
        val p = player ?: return
        PlaybackSessionService.start(app)
        // 投屏时 blankVideoSurface() 把 SurfaceView 置为 INVISIBLE 并释放了 Surface；
        // 断开投屏切回本机必须恢复可见，否则解码器有输入却 Render=0（真机实测黑屏）
        runCatching {
            playerView?.videoSurfaceView?.let { sv ->
                if (sv.visibility != android.view.View.VISIBLE) {
                    sv.visibility = android.view.View.VISIBLE
                }
            }
        }
        videoFrameLive = false
        if (!p.isPlaying && !restartIfEnded(p)) p.play()
    }

    fun pause() {
        val castDevice = activeDlnaDevice
        if (castDevice != null) {
            pauseCasting(castDevice)
            return
        }
        if (_state.value.castConnecting.isNotBlank()) return
        player?.let { if (it.isPlaying) it.pause() }
        recordHistory(force = true)
    }

    private fun pauseCasting(device: DlnaDevice) {
        _state.update { it.copy(playing = false, buffering = false) }
        scope.launch { DlnaRenderer.pause(device) }
    }

    private fun resumeCasting(device: DlnaDevice) {
        _state.update { it.copy(playing = true, ended = false) }
        scope.launch { DlnaRenderer.resume(device) }
    }

    /** 媒体栏「退出播放」：停止播放并释放媒体，通知由会话随播放状态自动收起。 */
    fun stopAndDismiss() {
        stopCasting()
        recordHistory(force = true)
        releaseMedia(ensureCover = true)
        // 通知栏「退出播放」不一定经过播放页的 onDispose（可能正在后台音频 / 画中画），
        // 这条路径也要把最后一帧擦掉，否则退回桌面时会看到定格的视频。
        blankVideoSurface()
        if (_state.value.backgroundAudio) {
            _state.update { it.copy(backgroundAudio = false) }
        }
        _state.update { it.copy(playing = false, buffering = false, preparing = false, ended = false) }
        setPosition(0L)
        releaseSession()
    }

    /**
     * 退出播放页之后：停播并**收起系统播放栏**（通知 / 媒体卡片 / 锁屏上的控制条）。
     *
     * 只 pause 是不够的：暂停属于"会话还活着"，Media3 会继续把通知挂在那里，
     * 用户退回列表后系统栏还亮着「已暂停」，点进去又是一次重新加载 —— 一个已经
     * 没人看的视频占着系统控制位。这里直接把播放器打到 IDLE（[releaseMedia]），
     * 会话随之失去前台资格，通知自动消失。
     *
     * 后台音频 / 画中画不算"退出"：那两种模式下画面虽然离开播放页，播放本身还在继续。
     */
    fun stopAfterExit() {
        if (_state.value.backgroundAudio || pictureInPicture) return
        recordHistory(force = true)
        // 退出播放页就是退出投屏控制页：结束投屏会话，避免出现「页面退了、电视还在放、
        // 重新进来本机又被拉起来只播声音」的割裂状态。投屏只在 App 退到后台（Home）时
        // 由前台服务保活，返回列表/退出页面一律收掉。
        if (isCastingOrConnecting()) {
            stopCasting()
            releaseMedia(ensureCover = true)
            _state.update { it.copy(playing = false, buffering = false, preparing = false) }
            releaseSession()
            return
        }
        runCatching {
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
        }
        releaseMedia(ensureCover = true)
        _state.update { it.copy(playing = false, buffering = false, preparing = false) }
        // 停播只收通知，控制中心的卡片要等会话被释放才撤
        releaseSession()
    }

    fun seekTo(ms: Long) {
        // 投屏中的进度条 / 手势 / 双击跳转都转发给电视，同时更新本机进度读数
        val castDevice = activeDlnaDevice
        if (castDevice != null) {
            val duration = _state.value.durationMs
            val target = ms.coerceAtLeast(0L).let { if (duration > 0) it.coerceAtMost(duration) else it }
            setPosition(target)
            enqueueCastSeek(target)
            return
        }
        if (_state.value.castConnecting.isNotBlank()) return
        val p = player ?: return
        val duration = if (p.duration == C.TIME_UNSET) _state.value.durationMs else p.duration
        val target = ms.coerceAtLeast(0L).let { if (duration > 0) it.coerceAtMost(duration) else it }
        p.seekTo(target)
        setPosition(target)
        // 起播后这几秒里窗口与比例框还在落位：此刻 seek 会让 SurfaceView 按半路尺寸
        // 重算 SurfaceControl，画面缩成 0.5625 倍贴在左上（真机实测 1084×610，而屏幕是
        // 2340×1080），而且不会自愈 —— 只能退出重进。判定式自检在这里也失效：
        // surfaceFrame 报的是"请求的"尺寸，永远和 view 一致。
        // 所以只在"还没落定"的窗口里做一次强制重建（丢两三帧，用户正在跳转，察觉不到），
        // 播放稳定之后 seek 只请求重排，正常快进不受影响。
        if (SystemClock.elapsedRealtime() - startElapsedRealtime < SURFACE_UNSETTLED_MS) {
            // 不能立刻重建：那一帧还在定位缓冲里，重建会把这次 seek 的解码链再拆一遍，
            // 快进要多等两三秒。留个标记，等 seek 后的首帧真的出来再重建 ——
            // 那时画面已经可见，重建只丢两三帧，看不出停顿。
            pendingSeekGeomFix = true
        } else {
            requestVideoRelayout()
        }
    }

    /** seek 后是否需要补一次强制重建（只在"画面几何还没落定"的起播窗口里置位） */
    private var pendingSeekGeomFix = false

    fun seekBy(deltaMs: Long) = seekTo(currentSeekBaseMs() + deltaMs)

    /** 快进/快退的基准位置：投屏时用外推值，避免连按都从同一个旧位置起算 */
    private fun currentSeekBaseMs(): Long {
        val base = positionMs.value
        val s = _state.value
        if (activeDlnaDevice != null && s.playing) {
            val elapsed = (SystemClock.elapsedRealtime() - positionStampAt).coerceIn(0L, 1_500L)
            return base + elapsed
        }
        return base
    }

    /**
     * 手动朝向：0 自动 / 1 横屏 / 2 竖屏。
     *
     * 只改状态，真正的 `requestedOrientation` 仍由播放页写入 —— 那里才持有 Activity
     * 与系统栏/小窗的判断。分成两段是为了让「换片自动复位」发生在数据层，界面层
     * 只负责跟随，不再自己维护一份会串味的副本。
     */
    fun setOrientationLock(mode: Int) {
        val v = mode.coerceIn(0, 2)
        if (_state.value.orientationLock != v) _state.update { it.copy(orientationLock = v) }
    }

    fun cycleScale() {
        val next = (_state.value.scaleMode + 1) % scaleModes.size
        saveFolderPref { it.copy(scaleMode = next) }
        _state.update { it.copy(scaleMode = next) }
        applyScale()
    }

    /**
     * 镜像画面：只翻视频画面，字幕/图形层不动。
     *
     * 只能走 Media3 的视频后处理（GL 矩阵），改 View 变换没用：SurfaceView 的
     * `performSurfaceTransaction` 只把**位置与正缩放**写进 SurfaceControl
     * （`onSetSurfacePositionAndScale` 里 `setMatrix(postScaleX, 0, 0, postScaleY)`，
     * 旋转/斜切分量写死为 0，也不读 `getMatrix()`），所以 `scaleX = -1` 只会把
     * 挖洞矩形翻过去，画面本身纹丝不动。
     *
     * 之前的问题不是这条链选错了，而是**每次开关都重开媒体**：效果列表只在渲染器
     * 建 video sink 时被消费一次，所以老实现每次切换都要 stop() + startAt()，
     * 用户看到的就是「开关镜像都要等几秒」。
     *
     * 现在效果对象带一个可变矩阵（[mirrorEffect]），GL 线程逐帧读它：
     * 链路建好之后，切换只是改一个字段，**当帧生效**，播放器完全不动。
     * 只有「本场会话第一次开启镜像」需要重开一次（那时 sink 还没建在链上）。
     */
    fun setMirrored(value: Boolean) {
        if (_state.value.mirrored == value) return
        _state.update { it.copy(mirrored = value) }
        // 链已就绪：改字段即可，逐帧生效
        mirrorEffect.mirrored = value
        if (mirrorPipelineReady) {
            Log.i(TAG, "镜像=$value（链路就绪，即时切换）")
            return
        }
        // 关着的时候本来就没链，什么都不用做
        if (!value) return
        // 第一次开：现在把链建起来。sink 只在 prepare 时建，所以这一下必须重开媒体，
        // 但整场会话只付这一次代价，之后来回切都是瞬时的。
        mirrorPipelineReady = true
        applyMirror()
        val index = _state.value.queueIndex
        if (index !in activeItems.indices) return
        // 位置从播放器读、不能读自己那份 positionMs：进度是轮询写的，
        // 自然播到片尾后它可能已经被清零，重开就会跳回片头（真机复现过）。
        val at = player?.currentPosition ?: positionMs.value
        // 停在片尾时重开会立刻再触发一次「播完」，连着弹两条一样的提示。
        // 这种重开本来就不是用户点了播放，压掉这一次。
        val duration = _state.value.durationMs
        if (duration > 0L && at >= duration - 800L) {
            finishNoticeQuietUntil = SystemClock.elapsedRealtime() + 1500L
        }
        // 同上：开镜像不该把暂停中的片子顶起来播，也不该转圈
        val wasPlaying = player?.playWhenReady ?: _state.value.playing
        beginSilentRestart()
        player?.stop()
        startAt(index, at, keepSubtitle = true, autoPlay = wasPlaying)
    }

    /**
     * 本会话是否已经为镜像建过 GL 通道。
     *
     * 视频 sink 一旦建在 GL 链路上，这一集后续就一直走 GL；但只要用户没开过镜像，
     * 我们就不想把所有视频都塞进 GL —— 那会丢掉解码器直出 SurfaceView 的零拷贝，
     * HDR 直通也要多绕一层。所以只有开过一次镜像之后才挂效果（关着时挂恒等矩阵）。
     */
    private var mirrorPipelineReady = false

    /** 全应用一个实例：矩阵可改，所以链路建好之后开关镜像不用重开媒体 */
    private val mirrorEffect = MirrorEffect()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun applyMirror() {
        mirrorEffect.mirrored = _state.value.mirrored
        val p = player ?: return
        if (!mirrorPipelineReady) return
        // 关着也**照样挂这一条**（矩阵是恒等）：列表一旦换成空，视频 sink 就得重建，
        // 而重建只发生在 prepare —— 等于关镜像又变回"要重开"。挂恒等矩阵零代价。
        val ok = runCatching {
            p.setVideoEffects(listOf(mirrorEffect))
        }.onFailure { Log.w(TAG, "镜像效果设置失败", it) }.isSuccess
        Log.i(TAG, "镜像=${mirrorEffect.mirrored} 挂载=$ok 状态=${p.playbackState}")
    }

    /**
     * 播放器「更多」里的解码方式开关：只作用于当前视频与同一目录的视频，
     * 不写全局设置页（设置页的「硬件解码」是全局默认值，供未单独调过的目录使用）。
     */
    /**
     * 切换解码方式（播放页右上角 / 设置页开关）。
     *
     * **切到硬解前先查能力**（2026-12-13 用户要求：「在用户手动切换时提示不支持
     * 对应解码」）。原来这里无条件切过去：用户看到开关变成「硬件解码」，
     * 画面却还是绿屏/黑屏 —— 开关在骗他。现在按当前视频轨的编码查实际 codec：
     *   · 没有硬解器 → 提示「本机没有 X 的硬件解码器」，**开关不动**（保持软解）；
     *   · 有但已知会花屏（DoVi） → 提示「X 在本机硬解会花屏」，同样不动；
     *   · 支持 → 正常切过去。
     *
     * 注意「不动」而不是「切过去再失败退回」：后者会让用户看到一次黑屏/绿屏闪烁，
     * 而且硬解失败往往不报错（只是画面不对），退回的时机根本抓不到。
     */
    fun toggleHardwareDecode() {
        // **基准取 UI 实际显示的解码方式（含自动回退），不是目录偏好**（2026-12-14 修复）。
        // 原来取目录偏好：自动回退把实际切到软解后，开关显示软解、偏好仍是硬解；
        // 用户点「硬件解码」→ cur=偏好(true) → next=false → 反而切到软解，操作反了。
        // 现在以 effectiveHardwareDecode()（与开关显示、播放器实际一致）为基准翻转。
        val cur = effectiveHardwareDecode()
        val next = !cur
        // 静态可解性校验：不支持就直接判失败（统一文案），开关不动。
        if (next) {
            val mime = _state.value.videoMimeType
            val verdict = DecoderCapability.verdictFor(mime)
            if (verdict != DecoderCapability.Verdict.HARDWARE_OK) {
                Log.i(TAG, "拒绝切到硬解：${DecoderCapability.explain(mime, verdict)}")
                // 用户感知统一：无论「静态拦截」还是「实切失败回退」，
                // 失败只有一种文案「X 解码切换失败」，不暴露内部细节。
                noteDecodeSwitch(targetHardware = true, success = false)
                return
            }
            // 用户明确要求硬解，撤销本条之前的所有临时强制（他说了算）。
            // 两个方向的 forcing 与自动回退标记都要清，否则会覆盖目录偏好、
            // 或让新方式的失败被误判成「另一种已试过」而直接报错。
            forcingSoftwareForCurrent = false
            forcingHardwareForCurrent = false
            autoSoftwareFallbackDone = false
            autoHardwareFallbackDone = false
            // 不设为 ""：下面 startAt 会用 forcedSoftwareItemId != item.id 判断换条目，
            // 设空会被当成换条目、误清刚设置的 pendingDecodeSwitch。改为在下方置当前 id。
        } else {
            // **切到软解也要先查能力**（2026-12-14 用户报「切软解报无法打开」）。
            //
            // 原注释断言「切到软解永远可行」是错的：SoftwareOnlySelector 在
            // 没有 softwareOnly 解码器时会回退到硬解候选，FFmpeg 视频解码器
            // 又是音频专用 AAR 挂不上 —— 于是切过去等于没切，还可能在重建后
            // 直接报「无法打开」。与切硬解对称：不支持则提示、开关不动。
            val mime = _state.value.videoMimeType
            val codecs = _state.value.videoCodecs
            val verdict = DecoderCapability.softwareVerdictFor(mime, codecs)
            if (verdict == DecoderCapability.SoftwareVerdict.SOFTWARE_MISSING) {
                Log.i(TAG, "拒绝切到软解：${DecoderCapability.explainSoftware(mime, verdict)} codecs=$codecs")
                // 统一失败文案，与「实切失败回退」口径一致
                noteDecodeSwitch(targetHardware = false, success = false)
                return
            }
            // 静态判定放行：用户明确要求软解，清掉所有临时强制与回退标记。
            forcingSoftwareForCurrent = false
            forcingHardwareForCurrent = false
            autoSoftwareFallbackDone = false
            autoHardwareFallbackDone = false
        }
        val index = _state.value.queueIndex
        val position = player?.currentPosition ?: positionMs.value
        val wasPlaying = player?.playWhenReady ?: _state.value.playing
        saveFolderPref { it.copy(hardwareDecode = next) }
        _state.update { it.copy(hardwareDecode = next) }
        // **记录用户在等这次切换的结果**，但不立即弹「已切换成功」——
        // 软解到底行不行要等解码器真正出帧才知道（见 onRenderedFirstFrame 与
        // onPlayerError 的自动回退）。两处都通过 noteDecodeSwitch 弹统一文案。
        pendingDecodeSwitch = next
        // 归属标成当前条目：紧接的 startAt 会用 forcedSoftwareItemId != item.id
        // 判断「换条目」，若不设会被当成换条目而误清上面的 pending。
        forcedSoftwareItemId = _state.value.item?.id.orEmpty()
        // 清掉上一轮的残留提示：这次切换的结果待定，不该继续显示上一次的文案
        _state.update { it.copy(decodeFallbackNote = "") }
        // 渲染器只在播放器构造那一刻挑一次 codec，改参数不会换解码器：
        // 所以这里必须把播放器整个重建，而不是 restartCurrentMedia() 重开媒体。
        beginSilentRestart()
        releasePlayer()
        if (index in activeItems.indices) {
            startAt(index, position, keepSubtitle = true, autoPlay = wasPlaying)
        }
        Log.i(TAG, "解码方式切换请求 ${if (next) "硬解" else "软解"}（待首帧确认，仅当前目录）")
    }

    /**
     * 释放播放器实例（不是停止播放）。
     *
     * 只有换渲染器时才用得上：解码方式、音频直通能力都在构造时固定。
     * 重建后由 [ensurePlayer] 重新建、并把媒体会话指到新实例。
     */
    /**
     * 清掉「已改用软件解码」这条一次性提示（界面弹过之后调用）。
     *
     * 不清的话它会一直挂在 state 里：用户退出播放页再进来，会重复看到同一条提示。
     */
    fun clearDecodeFallbackNote() {
        if (_state.value.decodeFallbackNote.isEmpty()) return
        _state.update { it.copy(decodeFallbackNote = "") }
    }

    private fun releasePlayer() {
        runCatching { player?.stop() }
        playerView?.setPlayer(null)
        runCatching { player?.release() }
        player = null
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        loudnessSessionId = 0
        runtimeVideoDecoderLabel = null
        runtimeAudioDecoderLabel = null
        lastAudioFormat = null
    }

    private fun restartCurrentMedia() {
        val index = _state.value.queueIndex
        // 同上：以播放器真实位置为准，自己那份 positionMs 是轮询写的、会滞后
        val position = player?.currentPosition ?: positionMs.value
        // 切硬件/软件解码同样是"重开同一个视频"：暂停着切，重开后要还暂停
        val wasPlaying = player?.playWhenReady ?: _state.value.playing
        beginSilentRestart()
        if (index in activeItems.indices) {
            startAt(index, position, keepSubtitle = true, autoPlay = wasPlaying)
        }
    }

    // ---------------------------------------------------------------- 投屏

    private fun acquireMulticastLock() {
        // DLNA SSDP 发现需要组播锁（默认丢弃局域网组播包，不拿锁几乎必然扫不到设备）
        if (multicastLock != null) return
        val manager = runCatching {
            app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull() ?: return
        val lock = runCatching { manager.createMulticastLock("mypureplayer_dlna") }.getOrNull() ?: return
        runCatching {
            lock.setReferenceCounted(false)
            lock.acquire()
        }
        multicastLock = lock
    }

    private fun releaseMulticastLock() {
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    fun startDlnaDiscovery() {
        if (dlnaDiscoveryJob?.isActive == true) return
        acquireMulticastLock()
        val job = scope.launch(Dispatchers.IO) {
            val devices = DlnaRenderer.discover()
            // 投屏中若接收端不再响应 M-SEARCH，仍要在列表里保留当前设备以便断开
            val active = activeDlnaDevice
            val merged = if (active != null && devices.none { it.controlUrl == active.controlUrl }) {
                listOf(active) + devices
            } else devices
            if (!isActive) return@launch
            withContext(Dispatchers.Main.immediate) {
                _dlnaDevices.value = merged
                // 发现窗口结束就释放组播锁：只在扫描期间需要，持续持有会一直唤醒 Wi-Fi，
                // 而且进入播放页无条件预热一次后本来要等退出播放页才释放。
                releaseMulticastLock()
            }
            Log.i(TAG, "DLNA 发现设备: ${merged.map { it.name }}")
        }
        dlnaDiscoveryJob = job
    }

    fun stopDlnaDiscovery() {
        dlnaDiscoveryJob?.cancel()
        dlnaDiscoveryJob = null
        releaseMulticastLock()
    }

    /** 投屏页手动刷新：重新搜一轮，不必等打开面板时的那一次发现 */
    fun refreshDlnaDevices() {
        stopDlnaDiscovery()
        startDlnaDiscovery()
    }

    /**
     * 把当前视频推送到 DLNA 电视并从当前进度续播；本机暂停，画面仍留在播放页。
     *
     * 地址、标题、MIME、起播位置都在进入协程前取定：建连要 1~3 秒，这段时间里
     * 用户可能已经换了下一集，绝不能把上一集的地址配下一集的标题投出去。
     */
    fun selectDlna(device: DlnaDevice) {
        // 换设备/重复点选：先结束旧会话（stopCasting 会清掉旧局域网 token，必须赶在
        // castUrl 生成新地址之前，否则新地址 token 会被一并清掉）
        if (isCastingOrConnecting()) stopCasting(notifyDevice = activeDlnaDevice != null)
        // 重新向同一设备发起投屏：开始的这一刻清掉上次失败的记录，避免错误卡残留
        lastFailedDlnaDevice = null
        // 投屏面板收起/点选设备后不再需要 SSDP 扫描：停止发现避免与投屏供流争抢组播/省电
        stopDlnaDiscovery()
        val s = _state.value
        val durationMs = s.durationMs.takeIf { it > 0L }
            ?: s.item?.durationMs ?: 0L
        val seq = ++castSeq
        val item = s.item
        val title = item?.fileName ?: "视频"
        // MIME 必须和真实封装一致：电视按 protocolInfo 决定能不能拉，
        // mkv 谎报成 video/mp4 时部分机型直接拒绝播放（放不出来）
        val mime = item?.fileName?.let { com.yaoahos.mypureplayer.core.Formats.videoMimeOf(it) }
            ?: "video/mp4"
        val startPositionMs = currentSeekBaseMs()
        val sizeBytes = item?.sizeBytes ?: -1L
        // 记下连接前本机是否在播：仅供用户主动「取消投屏回本机」时恢复，
        // 连接失败时**不**自动恢复（见失败分支）
        castLocalWasPlaying = s.playing
        // 立刻进入投屏控制页的「正在连接」态，不等字幕准备与 SOAP 握手；
        // playing 明确写 false：投屏期间本机只允许暂停占位，不能显示/驱动本机播放
        _state.update { it.copy(castConnecting = device.name, playing = false, error = null) }
        // 本机立刻停声并收起播放通知/系统媒体卡片：投屏期间不允许播放通知并存，
        // 它的按键只会驱动本机 ExoPlayer（点了就会手机与电视双出声）
        runCatching {
            player?.let {
                it.playWhenReady = false
                if (it.isPlaying) it.pause()
            }
        }
        PlaybackSessionService.stop(app)
        scope.launch {
            // 流地址构造（枚举网卡选源 IP、登记 token）与字幕准备一起放 IO：
            // 这些都会做网络接口枚举/磁盘读取，留在主线程会在点投屏瞬间卡一下。
            val url = withContext(Dispatchers.IO) {
                if (seq != castSeq) return@withContext null
                castUrl(device, durationMs)
            }
            if (seq != castSeq) return@launch
            if (url == null) {
                lastFailedDlnaDevice = device
                _state.update {
                    it.copy(
                        castConnecting = if (it.castConnecting == device.name) "" else it.castConnecting,
                        error = "投屏失败：无法获取视频地址",
                    )
                }
                return@launch
            }
            // 外挂字幕：标准 DLNA 无字幕轨切换动作，只能按三星 CaptionInfoEx 扩展
            // 附带一份字幕地址（支持的接收端才会自行拉取）；文件解析/偏移副本生成放 IO，
            // 且与手机上当前的字幕延迟保持一致。
            val subtitleUrl = withContext(Dispatchers.IO) {
                runCatching {
                    castSubtitleFile()?.let { LocalStreamServer.subtitleUrlFor(app, it, device.host) }
                }.getOrNull()
            }
            // 字幕准备期间用户可能已经取消/换设备：作废本次投屏，别白占资源也别发 SOAP
            if (seq != castSeq) return@launch
            // 供流资源在开播前就位：SetAVTransportURI/Play 一发出电视就会开始拉流
            acquireCastResources()
            val ok = DlnaRenderer.play(
                device, url, title, mime, sizeBytes, durationMs, startPositionMs,
                subtitleUrl = subtitleUrl,
            )
            // 建连期间用户换片/断开投屏：这次结果作废，把刚连上的那台关掉
            if (seq != castSeq) {
                runCatching { DlnaRenderer.stop(device) }
                return@launch
            }
            if (!ok) {
                val detail = DlnaRenderer.lastError
                releaseCastResources()
                // 立即失效局域网 token：接收端若解析不了封装会持续重连重读开头，
                // 不清 token 会一直打到本地服务（实测小米电视遇 MKV 失败后仍每秒几十次）
                runCatching { LocalStreamServer.stopLan() }
                // 失败后保持本机暂停在原位置、不自动续播：用户点投屏就是要切到电视，
                // 电视没接起来就自动让手机继续出声，既违背意图又会掩盖失败原因。
                // 用户想继续本机播放，点播放键或「回本机」即可。
                castLocalWasPlaying = false
                lastFailedDlnaDevice = device
                _state.update {
                    it.copy(
                        castConnecting = if (it.castConnecting == device.name) "" else it.castConnecting,
                        playing = false,
                        // 文案只保留失败事实，不再附加操作建议：切换设备由顶栏投屏按钮
                        // 负责，错误卡「重试」按钮负责重试投屏。
                        error = if (detail.isNullOrBlank()) {
                            "投屏失败：接收端无响应"
                        } else {
                            "投屏失败：$detail"
                        },
                    )
                }
                return@launch
            }
            lastFailedDlnaDevice = null
            activeDlnaDevice = device
            lastCastSpec = CastSpec(
                device = device, url = url, title = title, mime = mime,
                sizeBytes = sizeBytes, durationMs = durationMs, subtitleUrl = subtitleUrl,
            )
            castLocalWasPlaying = false
            _state.update {
                it.copy(
                    rendererName = device.name,
                    castConnecting = "",
                    playing = true,
                    ended = false,
                )
            }
            // 投屏成功后媒体会话已停（上面连接开始时已 stop），只保留投屏前台服务通知
            PlaybackSessionService.stop(app)
            // 进度先锚在起播位置：后续同步回读若设备忽略 seek 才会如实跳回实际位置
            setPosition(startPositionMs)
            synchronized(castSeekLock) { pendingCastSeekMs = null }
            castSeekInFlight = false
            castSeekGraceUntil = android.os.SystemClock.elapsedRealtime() + 2_500L
            // WifiPerf / 唤醒锁 / 缩略图暂停已在 acquireCastResources() 里按幂等方式持有
            blankVideoSurface()
            CastHostService.start(app, device.name)
            startCastHealthCheck(device)
            Log.i(TAG, "已投屏到 DLNA 设备 ${device.name}，起播位置=${startPositionMs}ms")
        }
    }

    /** 投屏重推(retry)所需的全部参数：连接成功后保存，供健康检查发现卡住时重发 */
    private data class CastSpec(
        val device: DlnaDevice,
        val url: String,
        val title: String,
        val mime: String,
        val sizeBytes: Long,
        val durationMs: Long,
        val subtitleUrl: String?,
    )

    @Volatile
    private var lastCastSpec: CastSpec? = null

    /** 最近一次失败的投屏设备：错误卡「重试」用于重新向同一设备投屏，不是切回本机播放 */
    @Volatile
    private var lastFailedDlnaDevice: DlnaDevice? = null

    /**
     * 错误卡里的「重试」：投屏失败时重试投屏（同一设备、当前进度），
     * 其它播放错误才走本地重新起播。成功投屏或主动断开后失败设备信息作废。
     */
    fun retryCastOrPlay() {
        val s = _state.value
        val failed = lastFailedDlnaDevice
        if (s.error?.startsWith("投屏失败：") == true && failed != null) {
            selectDlna(failed)
        } else {
            playAt(s.queueIndex)
        }
    }

    /** 本次点选投屏前本机是否在播：连接失败时据此恢复本机 */
    @Volatile
    private var castLocalWasPlaying = false

    /** 幂等持有投屏期资源：低延迟 Wi-Fi、CPU 唤醒锁、压住网络缩略图 */
    private fun acquireCastResources() {
        if (!castWifiHeld) {
            com.yaoahos.mypureplayer.data.WifiPerf.acquire(app)
            castWifiHeld = true
        }
        if (castWakeLock == null) {
            runCatching {
                val pm = app.getSystemService(android.content.Context.POWER_SERVICE)
                    as? android.os.PowerManager
                castWakeLock = pm?.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "mypureplayer:cast",
                )?.apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
            }
        }
        // 投屏期间压住网络缩略图抽帧：真机实测大文件投屏后抽帧会重启并重建
        // SMB 会话，与供流抢同一条 2.4G 链路，电视端一直停在「接受中」
        Thumbnails.holdForCast(true)
        Thumbnails.pauseRemoteThumbs()
    }

    /** 释放投屏期资源（不碰电视端） */
    private fun releaseCastResources() {
        if (castWifiHeld) {
            com.yaoahos.mypureplayer.data.WifiPerf.release()
            castWifiHeld = false
        }
        runCatching { castWakeLock?.takeIf { it.isHeld }?.release() }
        castWakeLock = null
        // 只解除「投屏期间压住缩略图」的持锁，**不在这里广播唤醒**：
        // 投屏失败/断开后仍在播放页，列表缩略图此刻不可见；立刻 resumeRemoteThumbs
        // 会让后台整屏卡片同时重取/重抽，直接造成「投屏后卡顿」。等用户退出播放页
        // 走 releaseMedia() 时再恢复，语义与普通播完一致。
        Thumbnails.holdForCast(false)
    }

    /**
     * 投屏代次：每次「投到某台设备」或「断开投屏」都自增。
     * 建连是挂起操作，回来时若代次已经变了，这次投屏结果作废（见 selectDlna）。
     */
    private var castSeq = 0L
    private var castHealthJob: Job? = null
    private var castSeekJob: Job? = null
    private val castSeekLock = Any()
    private var pendingCastSeekMs: Long? = null
    @Volatile
    private var castSeekGraceUntil = 0L
    @Volatile
    private var castSeekInFlight = false

    /** 当前是否正在向 DLNA 设备投屏 */
    fun isCasting(): Boolean = activeDlnaDevice != null

    /** 投屏已建立，或正在连接接收端（尚未拿到 PLAYING，但界面已进入投屏控制页） */
    fun isCastingOrConnecting(): Boolean =
        activeDlnaDevice != null ||
            _state.value.rendererName.isNotBlank() ||
            _state.value.castConnecting.isNotBlank()

    /**
     * 投屏会话状态与进度同步（参考 UPnPCast / BubbleUPnP 的轮询方式）。
     *
     * 与旧实现的关键差别：
     *  · 每 ~0.8s 一轮（旧版先 delay(3s) 再串行查两次，电视遥控器操作要 ~7s 才反映）；
     *  · 并行查询 GetTransportInfo + GetPositionInfo，同时同步电视端的播放/暂停态；
     *  · 用户刚在手机上拖动时给短暂宽限期，避免旧位置把乐观更新冲回去；
     *  · 手机离网（给家人投屏后外出）不轮询、不发 Stop、不清状态，回同网段自动恢复；
     *  · 仅设备明确 STOPPED/NO_MEDIA_PRESENT 或持续 ~30s 不可达才清本机状态。
     */
    private fun startCastHealthCheck(device: DlnaDevice) {
        castHealthJob?.cancel()
        castHealthJob = scope.launch(Dispatchers.IO) {
            var stoppedRounds = 0
            var unreachableRounds = 0
            var transitioningRounds = 0
            var lastHistory = SystemClock.elapsedRealtime()
            var pendingBackwardPos: Long? = null
            var lastRecoveryAt = 0L
            var recoveryAttempts = 0
            while (isActive && activeDlnaDevice?.controlUrl == device.controlUrl) {
                if (!NetworkState.hasLan() || NetworkState.lanMismatch(device.host)) {
                    Log.i(TAG, "手机已离开投屏设备所在网络，电视继续播放，暂停状态轮询")
                    stoppedRounds = 0
                    unreachableRounds = 0
                    transitioningRounds = 0
                    delay(1_200)
                    continue
                }
                val status = runCatching { DlnaRenderer.status(device) }.getOrNull()
                if (status == null ||
                    (status.transportState == null && status.positionMs == null)
                ) {
                    unreachableRounds++
                    if (unreachableRounds >= 10) {
                        Log.i(TAG, "投屏设备 ${device.name} 持续不可达，仅清除本机投屏状态")
                        withContext(Dispatchers.Main.immediate) {
                            stopCasting(notifyDevice = false)
                        }
                        break
                    }
                } else {
                    unreachableRounds = 0
                    val transport = status.transportState
                    if (transport == "STOPPED" || transport == "NO_MEDIA_PRESENT") {
                        transitioningRounds = 0
                        stoppedRounds++
                        if (stoppedRounds >= 3) {
                            Log.i(TAG, "投屏设备 ${device.name} 已停止播放，清除投屏态")
                            withContext(Dispatchers.Main.immediate) { stopCasting() }
                            break
                        }
                    } else if (transport == "TRANSITIONING") {
                        stoppedRounds = 0
                        transitioningRounds++
                        // 小米等接收端可能长时间停在 TRANSITIONING（界面「一直接收中」）：
                        // 先补发一次 Play，再无改善就冷却后重推完整地址，而不是干等或误判已停
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (transitioningRounds >= 6 && !castSeekInFlight &&
                            nowElapsed - lastRecoveryAt > 12_000L && recoveryAttempts < 2
                        ) {
                            lastRecoveryAt = nowElapsed
                            recoveryAttempts++
                            val spec = lastCastSpec
                            Log.w(TAG, "投屏设备 ${device.name} 持续 TRANSITIONING，第${recoveryAttempts}次恢复")
                            if (recoveryAttempts == 1) {
                                runCatching { DlnaRenderer.resume(device) }
                            } else if (spec != null && isActive) {
                                val resumeAt = withContext(Dispatchers.Main.immediate) { _positionMs.value }
                                val ok = runCatching {
                                    DlnaRenderer.play(
                                        spec.device, spec.url, spec.title, spec.mime,
                                        spec.sizeBytes, spec.durationMs, resumeAt, spec.subtitleUrl,
                                    )
                                }.getOrDefault(false)
                                Log.w(TAG, "重推投屏地址 ok=$ok target=${resumeAt}ms")
                            }
                            castSeekGraceUntil = SystemClock.elapsedRealtime() + 3_000L
                            transitioningRounds = 0
                        }
                    } else {
                        stoppedRounds = 0
                        transitioningRounds = 0
                        if (transport == "PLAYING") recoveryAttempts = 0
                        withContext(Dispatchers.Main.immediate) {
                            if (activeDlnaDevice?.controlUrl != device.controlUrl) {
                                return@withContext
                            }
                            val cur = _state.value
                            var nextPlaying = cur.playing
                            if (transport == "PLAYING") nextPlaying = true
                            else if (transport == "PAUSED_PLAYBACK") nextPlaying = false
                            var nextDuration = cur.durationMs
                            val remoteDuration = status.durationMs
                            if (remoteDuration != null && remoteDuration > 0L &&
                                (cur.durationMs <= 0L ||
                                    kotlin.math.abs(cur.durationMs - remoteDuration) > 1_500L)
                            ) {
                                nextDuration = remoteDuration
                            }
                            if (nextPlaying != cur.playing || nextDuration != cur.durationMs) {
                                _state.update {
                                    it.copy(playing = nextPlaying, durationMs = nextDuration)
                                }
                            }
                            val remote = status.positionMs
                            val nowElapsed = SystemClock.elapsedRealtime()
                            if (remote != null && !castSeekInFlight &&
                                nowElapsed >= castSeekGraceUntil
                            ) {
                                // 用外推后的本机位置和电视回读比较：电视 RelTime 是整秒精度
                                // 且回读有延迟，直接和 positionMs 比会每轮都差几百毫秒，阈值
                                // 350ms 就会反复往回写 —— 进度条与画面来回跳的根因之一
                                val localBase = _positionMs.value
                                val localNow = if (nextPlaying) {
                                    localBase + (nowElapsed - positionStampAt).coerceIn(0L, 1_500L)
                                } else localBase
                                val diff = remote - localNow
                                val tolerance = if (nextPlaying) 1_100L else 500L
                                if (kotlin.math.abs(diff) > tolerance) {
                                    if (diff < 0L) {
                                        // 明显落后：连续两轮都落在同一处才认（避免单次旧读数把
                                        // 进度拉回；若电视遥控器真的回退，两轮后照样会跟上）
                                        val prev = pendingBackwardPos
                                        if (prev != null && kotlin.math.abs(remote - prev) < 1_500L) {
                                            setPosition(remote)
                                            pendingBackwardPos = null
                                        } else {
                                            pendingBackwardPos = remote
                                        }
                                    } else {
                                        setPosition(remote)
                                        pendingBackwardPos = null
                                    }
                                } else {
                                    pendingBackwardPos = null
                                }
                            }
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastHistory > HISTORY_TICK_MS) {
                            lastHistory = now
                            recordHistory(force = false)
                        }
                    }
                }
                // 1s 一次（每轮并行 2 条 SOAP）：进度由 CastingView 每 100ms 本地外推，
                // 无需 700ms 高频轮询；降低 SOAP 占用与电视端控制通道压力，
                // 也减少旧 SOAP 未返回时与下一轮重叠的可能。
                delay(1_000)
            }
        }
    }

    /**
     * 投屏拖动定位：串行 worker + 合并连点，只对最新目标发 SOAP。
     *
     * 每次 key/拖动都会发一次 Seek；若不合并，连续按快进会并发多条 SOAP 互相覆盖，
     * 加上每条 ABS→REL→BYTE 的降级等待，电视端就表现为越按越卡、最终停在不确定的位置。
     */
    private fun enqueueCastSeek(target: Long) {
        castSeekGraceUntil = SystemClock.elapsedRealtime() + 3_000L
        synchronized(castSeekLock) {
            pendingCastSeekMs = target
            if (castSeekJob?.isActive == true) return
            castSeekJob = scope.launch(Dispatchers.IO) {
                while (isActive && activeDlnaDevice != null) {
                    val first = synchronized(castSeekLock) {
                        val pending = pendingCastSeekMs
                        if (pending == null) {
                            castSeekJob = null
                            return@launch
                        }
                        pendingCastSeekMs = null
                        pending
                    }
                    // 80ms 合并窗口：方向键连按 / 拖动松手后的连续定位只保留最后目标
                    delay(80)
                    val targetMs = synchronized(castSeekLock) {
                        val latest = pendingCastSeekMs
                        pendingCastSeekMs = null
                        latest ?: first
                    }
                    val device = activeDlnaDevice ?: break
                    val s = _state.value
                    castSeekInFlight = true
                    var seekOk = false
                    try {
                        seekOk = DlnaRenderer.seekWithFallback(
                            device, targetMs, s.item?.sizeBytes ?: -1L, s.durationMs,
                            verify = true,
                        )
                        Log.i(TAG, "投屏定位 target=${targetMs}ms ok=$seekOk")
                    } finally {
                        castSeekInFlight = false
                        // 定位成功后电视解码/缓冲要一点时间才能把位置回读到目标附近：
                        // 宽限期太短会让旧位置回写把进度条拉回去，再被下一次轮询拉回来
                        castSeekGraceUntil = SystemClock.elapsedRealtime() +
                            if (seekOk) 1_400L else 400L
                    }
                }
                synchronized(castSeekLock) { castSeekJob = null }
            }
        }
    }

    /** 断开投屏；[notifyDevice] 为 false 时仅清本机状态，不给可能失联的设备发 Stop */
    fun stopCasting(notifyDevice: Boolean = true) {
        lastFailedDlnaDevice = null
        castSeq++
        stopDlnaDiscovery()
        recordHistory(force = true)
        castHealthJob?.cancel()
        castHealthJob = null
        castSeekJob?.cancel()
        castSeekJob = null
        synchronized(castSeekLock) { pendingCastSeekMs = null }
        castSeekInFlight = false
        castSeekGraceUntil = 0L
        val device = activeDlnaDevice
        activeDlnaDevice = null
        lastCastSpec = null
        castLocalWasPlaying = false
        if (device != null && notifyDevice) scope.launch { DlnaRenderer.stop(device) }
        releaseCastResources()
        CastHostService.stop(app)
        // 投屏结束失效局域网 token：不再对局域网开放，且端口不重绑以免打断本机播放
        runCatching { LocalStreamServer.stopLan() }
        // 投屏时 blankVideoSurface() 把 SurfaceView 置为 INVISIBLE 并销毁 Surface；
        // 断开时必须在这里恢复可见，不能只依赖后续 resume()（player 可能已释放）
        runCatching {
            playerView?.videoSurfaceView?.let { sv ->
                if (sv.visibility != android.view.View.VISIBLE) {
                    sv.visibility = android.view.View.VISIBLE
                }
            }
        }
        videoFrameLive = false
        _state.update {
            it.copy(rendererName = "", castConnecting = "", playing = false)
        }
    }

    /**
     * 断开投屏并回到本机播放：本机从电视当前进度续播。
     *
     * 投屏期间本机播放器一直停在投屏前的位置，直接 resume() 会跳回旧进度；
     * 这里先用同步得到的电视位置 seek 本机再恢复播放。
     */
    fun switchToLocalPlayback() {
        if (activeDlnaDevice == null) {
            // 用户点「本机播放/取消投屏」：投屏失败的错误卡要一并清掉，否则回到本机
            // 仍被「投屏失败」提示压在中央；连接中则作废这次请求并按连接前状态恢复
            lastFailedDlnaDevice = null
            if (_state.value.error?.startsWith("投屏失败：") == true) {
                _state.update { it.copy(error = null) }
            }
            if (_state.value.castConnecting.isNotBlank()) {
                val wasPlaying = castLocalWasPlaying
                stopCasting()
                if (wasPlaying) resume()
            }
            return
        }
        val resumeAt = currentSeekBaseMs()
        val duration = _state.value.durationMs
        stopCasting()
        val p = player ?: return
        val target = if (duration > 0L) {
            resumeAt.coerceIn(0L, duration)
        } else {
            resumeAt.coerceAtLeast(0L)
        }
        runCatching { p.seekTo(target) }
        setPosition(target)
        resume()
    }

    /** 当前选中的外挂字幕若已落在本地文件（同目录自动加载 / 缓存），转成可投屏的本地文件 */
    /**
     * 把 `file://` 地址还原成真实文件路径（2026-12-28，见 [Formats.fileUriToPath]）。
     * 不用 `Uri.parse(uri).path`：Android 的 Uri 会把 `#` 当 fragment 起点、
     * `?` 当 query 起点，而两个字符合法出现在字幕/视频文件名里。
     */
    private fun fileUriToPath(uri: String): String? = Formats.fileUriToPath(uri)

    private fun castSubtitleFile(): File? {
        val state = _state.value
        if (state.activeSubtitleId < 0 && state.autoSubtitleName == null && !state.subtitlesEnabled) {
            return null
        }
        val target = forcedSubtitle ?: subtitleBasePath ?: return null
        val path = fileUriToPath(target) ?: return null
        val baseFile = File(path).takeIf { it.isFile && it.length() > 0L } ?: return null
        // 字幕延迟当前由渲染器/偏移副本实现：投屏文件必须带上同样的时间偏移，
        // 否则手机上对过口型、电视上却按原时间轴出字（两者差着用户调过的秒数）。
        val shift = _subtitleShiftMs.value
        val basePath = subtitleBasePath
        val baseName = subtitleBaseName
        if (shift != 0L && basePath != null && baseName != null &&
            path == basePath && !isShiftedCopy(path) && SubtitleShift.supports(baseName)
        ) {
            runCatching { buildShiftedSubtitle(basePath, baseName, shift) }
                .getOrNull()
                ?.takeIf { it.isFile && it.length() > 0L }
                ?.let { return castReadySubtitle(it) }
        }
        return castReadySubtitle(baseFile)
    }

    /**
     * 投屏字幕统一给 UTF-8 副本：手机端解析器/播放器会按编码猜，但电视的
     * CaptionInfoEx 侧载字幕多数只认 UTF-8，GBK 中文字幕直接拉过去会乱码或整份不显示。
     * 转换失败则退回原文件，不影响投屏本身。
     */
    private fun castReadySubtitle(file: File): File =
        runCatching { File(utf8SubtitlePath(file.absolutePath)) }
            .getOrNull()
            ?.takeIf { it.isFile && it.length() > 0L }
            ?: file

    /** 投屏地址：本机和 SMB 视频都转成局域网 HTTP，DLNA 电视能直接拉流 */
    fun castUrl(device: DlnaDevice? = null, durationMs: Long = 0L): String? {
        val s = _state.value
        val item = s.item ?: return null
        // 电视 IP 用来挑同网段的本机地址，避免多网卡时给它一个不可达的源 IP
        val peer = device?.host
        val dur = durationMs.takeIf { it > 0L } ?: s.durationMs
        return when (item.source) {
            MediaSource.LOCAL -> LocalStreamServer.lanUrlFor(app, item, peer, dur)
            MediaSource.SMB -> {
                // 与播放走同一套匹配：共享已经不在当前配置里就不投，别把电视引到一个空地址
                val server = serverFor(item)
                if (server != null) {
                    LocalStreamServer.lanUrlForSmb(app, item, server, peer, dur)
                } else null
            }
            MediaSource.STREAM -> item.uri
        }
    }

    // ---------------------------------------------------------------- 后台音频

    /** 卸载视频画面只保留声音，再点一次恢复画面 */
    fun setBackgroundAudio(enabled: Boolean) {
        if (enabled) {
            if (_state.value.backgroundAudio) return
            backgroundContainer = attachedContainer
            // 只把 PlayerView 从 UI 容器摘下，播放器继续解码音频。
            // 绝不能 clearMediaItems()——那会把当前媒体连同播放一起清空，
            // 表现为「一开后台音频就停播 / 没声音」，恢复画面时也无片可播。
            // 走统一卸载路径：纯 removeView 会在切后台音频时留下最后一帧残影。
            unmountPlayerView()
            _state.update { it.copy(backgroundAudio = true) }
            // 会话服务在播放中已经是前台服务，进程不会被回收；这里只做幂等启动兜底
            PlaybackSessionService.start(app)
        } else {
            if (!_state.value.backgroundAudio) return
            _state.update { it.copy(backgroundAudio = false) }
            val container = backgroundContainer
            backgroundContainer = null
            if (container != null) attach(container)
            // 播放没停，会话与通知都保持；恢复画面只是把视图挂回去
        }
    }

    private var backgroundContainer: android.view.ViewGroup? = null

    // ---------------------------------------------------------------- 倍速与音轨

    private val _audioTracks = MutableStateFlow<List<SubtitleTrack>>(emptyList())
    val audioTracks: StateFlow<List<SubtitleTrack>> = _audioTracks.asStateFlow()

    /**
     * 本列表内的倍速。
     *
     * 换集（自动下一集、手点队列）不带字幕、不带缩放，但倍速要带 ——
     * 用户把一部剧调到 1.5×，不是为了「只看这一集 1.5×」，而是为了把这一部看完。
     * 只有换一批视频（[setQueue]，即用户重新选了一组）才回到 1×。
     */
    private var sessionRate: Float = 1f

    /** 设置播放倍速（长按临时 2 倍速、菜单里选固定倍速都走这里） */
    fun setRate(value: Float) {
        val v = value.coerceIn(0.25f, 4f)
        sessionRate = v
        saveFolderPref { it.copy(rate = v) }
        runCatching {
            player?.playbackParameters = androidx.media3.common.PlaybackParameters(v)
        }
        _state.update { it.copy(playbackRate = v) }
    }

    private val TRACK_NAME_PATTERN =
        Regex("""^(?:Track|音轨)\s*(\d+)\s*(?:[-–—]\s*)?(?:\[(.+?)]|\((.+?)\))?$""")

    private fun prettyLanguage(raw: String): String {
        val tag = raw.trim().trim('[', ']', '(', ')').trim()
        if (tag.isBlank()) return ""
        val key = tag.lowercase(java.util.Locale.ROOT)
        LANGUAGE_NAMES[key]?.let { return it }
        return if (Regex("""^[A-Za-z][A-Za-z\-]{1,9}$""").matches(tag)) tag else ""
    }

    private val LANGUAGE_NAMES = mapOf(
        "english" to "英语", "eng" to "英语", "en" to "英语", "en-us" to "英语", "en-gb" to "英语",
        "chinese" to "中文", "chi" to "中文", "zho" to "中文", "zh" to "中文", "cmn" to "中文",
        "zh-cn" to "中文", "zh-hans" to "中文", "zh-sg" to "中文",
        "zh-tw" to "繁体中文", "zh-hant" to "繁体中文", "zh-hk" to "繁体中文",
        "cantonese" to "粤语", "yue" to "粤语",
        "japanese" to "日语", "jpn" to "日语", "ja" to "日语",
        "korean" to "韩语", "kor" to "韩语", "ko" to "韩语",
        "french" to "法语", "fra" to "法语", "fre" to "法语", "fr" to "法语",
        "german" to "德语", "deu" to "德语", "ger" to "德语", "de" to "德语",
        "spanish" to "西班牙语", "spa" to "西班牙语", "es" to "西班牙语",
        "russian" to "俄语", "rus" to "俄语", "ru" to "俄语",
        "italian" to "意大利语", "ita" to "意大利语", "it" to "意大利语",
        "portuguese" to "葡萄牙语", "por" to "葡萄牙语", "pt" to "葡萄牙语",
        "thai" to "泰语", "tha" to "泰语", "th" to "泰语",
        "vietnamese" to "越南语", "vie" to "越南语", "vi" to "越南语",
        "arabic" to "阿拉伯语", "ara" to "阿拉伯语", "ar" to "阿拉伯语",
        "hindi" to "印地语", "hin" to "印地语", "hi" to "印地语",
        "und" to "未标注", "undetermined" to "未标注",
    )

    private var lastAudioTracks: List<SubtitleTrack> = emptyList()

    /**
     * 轨道名的语言取自 Media3 提取器解析出的 [Format.language]。
     *
     * 这里刻意不用系统 MediaExtractor 预扫容器：那是 media.extractor 进程里的另一套
     * 实现，对 mkv 里的 AC3 / TrueHD / DTS 轨道一律判「not supported」并丢弃（实测同一个
     * 文件 AC3 与 TrueHD 都被丢掉），扫出来是空列表 —— 语言全丢；万一它只跳过其中一条，
     * 按下标套用的语言还会整体错位。播放本身走的是 Media3 提取器，两者同源才不会打架。
     */
    private fun audioTrackLabel(index: Int, format: Format): String {
        val codec = audioCodecLabel(format)
        val name = trackDisplayName(format)
        val parts = mutableListOf("音轨 ${index + 1}")
        if (name.isNotBlank()) parts += name
        // 名称里已经写着编码或声道（「英语 AC3 5.1」）就不要重复
        if (codec.isNotBlank() && !(name.isNotBlank() && AUDIO_CODEC_HINT.containsMatchIn(name))) parts += codec
        return parts.joinToString(" · ")
    }

    /**
     * 字幕轨只标语言，不标编码。
     *
     * Media3 的 TextRenderer 会把所有文本轨的 mime 统一改写成
     * [MimeTypes.APPLICATION_MEDIA3_CUES]（实测真机三条 SRT/ASS/SRT 轨道拿到的都是
     * 这个值），SRT / ASS / PGS 的区别在 Tracks 这一层已经不可见。猜出来的编码标错
     * 比不标更糟，所以这里只给语言。
     */
    private fun subtitleTrackLabel(index: Int, format: Format): String {
        val name = trackDisplayName(format)
        return if (name.isBlank()) "字幕 ${index + 1}" else "字幕 ${index + 1} · $name"
    }

    /** 轨道显示名：容器里的名称优先，没有就用翻译后的语言。 */
    private fun trackDisplayName(format: Format): String =
        labelText(format.label).ifBlank {
            prettyLanguage(format.language.orEmpty()).takeUnless { it == "未标注" }.orEmpty()
        }

    /**
     * 容器里的轨道名：可能是一句人话（「评论音轨」），也可能只是个语言 tag（chi / eng），
     * 还可能被写成 VLC 风格的「Track 2 [chi]」。能翻译的就翻译，别把原始 tag 直接摆给用户。
     */
    private fun labelText(raw: String?): String {
        val name = raw?.trim().orEmpty()
        if (name.isBlank()) return ""
        TRACK_NAME_PATTERN.matchEntire(name)?.let { m ->
            return prettyLanguage(m.groupValues[2].ifBlank { m.groupValues[3] })
        }
        return prettyLanguage(name).ifBlank { name }
    }

    private val AUDIO_CODEC_HINT = Regex(
        """(?i)\b(?:ac-?3|e-?ac-?3|dts(?:-?hd)?|true-?hd|flac|aac|mp[23]|l?pcm|opus|vorbis|alac|ac-?4)\b|\b\d\.\d\b""",
    )

    /**
     * 音轨编码与声道的短标签，例如「TrueHD 5.1」「DTS-HD 7.1」「AC3 2.0」。
     *
     * 家庭影院片源里同一条语言常同时有 AC3 与 TrueHD 两版，只按语言区分不出来；
     * 编码名直接来自 Media3 提取器写进 [Format] 的 mime，认不出来的容器返回空串。
     */
    private fun audioCodecLabel(format: Format): String {
        val name = when (format.sampleMimeType) {
            MimeTypes.AUDIO_TRUEHD -> "TrueHD"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC3"
            MimeTypes.AUDIO_AC3 -> "AC3"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_OPUS -> "Opus"
            MimeTypes.AUDIO_VORBIS -> "Vorbis"
            MimeTypes.AUDIO_MPEG -> "MP3"
            MimeTypes.AUDIO_MPEG_L2 -> "MP2"
            MimeTypes.AUDIO_ALAC -> "ALAC"
            // 蓝光原盘里的 LPCM 走系统直出，不需要解码器，但列表里要能看出是无损 PCM
            MimeTypes.AUDIO_RAW -> "PCM"
            MimeTypes.AUDIO_AC4 -> "AC-4"
            else -> return ""
        }
        val layout = when (format.channelCount) {
            1 -> "单声道"
            2 -> "2.0"
            3 -> "3.0"
            6 -> "5.1"
            7 -> "6.1"
            8 -> "7.1"
            in 1..Int.MAX_VALUE -> "${format.channelCount} 声道"
            else -> ""
        }
        return if (layout.isBlank()) name else "$name $layout"
    }

    private var audioTrackIdMap = mutableMapOf<Int, Pair<TrackGroup, Int>>()

    fun refreshAudioTracks() {
        val p = player ?: return
        val tracks = p.currentTracks
        val (list, map) = collectTracks(tracks, C.TRACK_TYPE_AUDIO)
        audioTrackIdMap = map
        val live = list
        if (live.isNotEmpty()) lastAudioTracks = live
        val source = if (live.isNotEmpty()) live else lastAudioTracks
        val selectedId = list.firstOrNull { it.selected }?.id ?: -1
        _audioTracks.value = source.map {
            it.copy(selected = live.isNotEmpty() && it.id == selectedId)
        }
        if (live.isNotEmpty()) {
            Log.d(TAG, "音轨列表: " + live.joinToString(" | ") { it.name + if (it.supported) "" else "(不支持)" })
        }
    }

    fun selectAudioTrack(id: Int) {
        applyTrackOverride(C.TRACK_TYPE_AUDIO, id, audioTrackIdMap)
        refreshAudioTracks()
    }

    /** 关闭音轨 */
    fun disableAudio() {
        val p = player ?: return
        val params = p.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        p.trackSelectionParameters = params
        _audioTracks.value = _audioTracks.value.map { it.copy(selected = false) }
    }

    // ---------------------------------------------------------------- 字幕

    /** 当前会话强制使用的外挂字幕：文件路径或可直接打开的 URL */
    private var forcedSubtitle: String? = null
    private var forcedSubtitleName: String? = null

    /** 本轮已做过「外挂字幕导致播放错误 → 卸字幕重开」的降级（只做一次，防抖） */
    private var subtitleDowngraded = false

    /** 只列举候选字幕，不在这里挂载 */
    private fun loadSubtitleCandidates(item: VideoItem, server: SmbServer?) {
        scope.launch {
            // 列目录/列 SMB 共享是网络或磁盘操作，不能留在主线程调度器上跑
            val files = withContext(Dispatchers.IO) {
                try {
                    when {
                        item.source == MediaSource.SMB && server != null ->
                            SmbClient.subtitlesIn(server, item.folderKey)
                                .map { SubtitleFile(it.name, it.url, it.sizeBytes) }
                        item.source == MediaSource.LOCAL -> localSiblingSubtitles(item)
                        else -> emptyList()
                    }
                } catch (t: Throwable) {
                    // 静默吞掉会让「目录里没字幕」和「连接断/权限拒」无法区分，留条日志
                    Log.w(TAG, "列举字幕候选失败 ${item.title}: ${t.javaClass.simpleName}: ${t.message}")
                    emptyList()
                }
            }

            if (!isCurrent(item.id)) return@launch
            val matched = files.filter { Formats.matchesVideo(item.fileName, it.name) }
            _subtitleFiles.value = matched
            if (matched.isEmpty()) return@launch

            val autoMatched = matched.filter { Formats.matchesVideoStrict(item.fileName, it.name) }
            val exact = autoMatched.minWithOrNull(
                compareBy<SubtitleFile> { Formats.subtitlePriority(item.fileName, it.name) }
                    .thenBy { it.name.lowercase() },
            )
            if (item.source == MediaSource.LOCAL) {
                if (exact != null && settings.autoLoadSubtitle && isCurrent(item.id)) {
                    _state.update { it.copy(autoSubtitleName = forcedSubtitleName ?: exact.name) }
                }
                return@launch
            }
            if (settings.autoLoadSubtitle && exact != null && forcedSubtitle == null && server != null) {
                // 起播时已经把同一份字幕随 MediaItem 挂上了（见 cachedSmbSubtitleFor）：
                // 再 restart 一次等于白重开一轮媒体，画面会黑一下、首帧还要再等。
                if (_state.value.autoSubtitleName.equals(exact.name, ignoreCase = true)) return@launch
                val target = cacheRemoteSubtitle(server, exact.uri, exact.name)
                    ?: smbSubtitleUrl(server, exact.uri)
                if (!isCurrent(item.id)) return@launch
                restartWithSubtitle(target, exact.name, expectedItemId = item.id)
            }
        }
    }

    private fun isCurrent(itemId: String): Boolean = _state.value.item?.id == itemId

    private suspend fun cacheRemoteSubtitle(server: SmbServer, url: String, name: String): String? {
        val file = remoteSubtitleFile(url, name)
        if (file.exists() && file.length() > 0L) return file.absolutePath
        return if (SmbClient.cacheSubtitle(server, url, file).isSuccess) file.absolutePath else null
    }

    /**
     * 字幕缓存失败时的兜底直链：同样去掉 userinfo，凭据只留在进程内注册表。
     * 之前外挂字幕 URL 带明文口令，和视频主 URL 的处理不一致。
     */
    private fun smbSubtitleUrl(server: SmbServer, rawUrl: String): String {
        val full = SmbClient.playableUrl(server, rawUrl)
        val plain = SmbClient.playableUrlWithoutCredentials(full)
        SmbPlaybackRegistry.register(full, server)
        SmbPlaybackRegistry.register(plain, server)
        return plain
    }

    private fun remoteSubtitleFile(url: String, name: String): File {
        val ext = name.substringAfterLast('.', "srt")
            .filter { it.isLetterOrDigit() }.take(8).ifBlank { "srt" }
        val key = MessageDigest.getInstance("SHA-1")
            .digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(app.cacheDir, "subs/remote_$key.$ext")
    }

    /**
     * 网络视频能「起播即挂」的同名字幕：只用内存里的目录缓存 + 本地已缓存的字幕文件。
     *
     * 全程不碰网络：目录缓存没命中、或字幕还没下载过，就返回 null，交回异步的
     * [loadSubtitleCandidates] 处理。这样起播不会为了找字幕多等一次列目录。
     */
    private fun cachedSmbSubtitleFor(item: VideoItem): Pair<String, String>? {
        val server = serverFor(item) ?: return null
        val entries = SmbClient.cachedList(server, item.folderKey) ?: return null
        val best = entries.asSequence()
            .filter {
                !it.isDirectory && Formats.isSubtitle(it.name) &&
                    Formats.matchesVideoStrict(item.fileName, it.name)
            }
            .minWithOrNull(
                compareBy<com.yaoahos.mypureplayer.data.SmbEntry>(
                    { Formats.subtitlePriority(item.fileName, it.name) },
                    { it.name.lowercase() },
                ),
            ) ?: return null
        val file = remoteSubtitleFile(best.url, best.name)
        if (!file.exists() || file.length() <= 0L) return null
        return file.absolutePath to best.name
    }

    /**
     * 起播那一刻就随 MediaItem 挂上的外挂字幕名（网络视频）。
     *
     * [buildMediaItemWithSubtitles] 里没有地方回写 [PlayerUiState.autoSubtitleName]，
     * 而它紧接着就会被 [startAt] 新建的 state 覆盖，所以先在这里过渡一次。
     * 界面靠它显示「当前字幕」并从状态栏判断能不能做时间轴平移。
     */
    private var preAttachedSubtitleName: String? = null

    private fun localSiblingSubtitles(item: VideoItem): List<SubtitleFile> {
        val path = item.localPath ?: return emptyList()
        val dir = File(path).parentFile ?: return emptyList()
        return (dir.listFiles() ?: return emptyList())
            .filter { it.isFile && Formats.isSubtitle(it.name) && it.canRead() }
            .map { SubtitleFile(it.name, Uri.fromFile(it).toString(), it.length()) }
    }

    /**
     * 用户挑字幕的代次。
     *
     * 选一份字幕往往要先下载/缓存（网络字幕尤其慢）。用户连点两份时，先选的那份
     * 可能在后选的那份已经挂上之后才下载完，把刚生效的字幕又顶掉 —— 看上去就是
     * 「点了第二次没反应，过一会儿又变回第一份」。只认最后一次选择。
     */
    private var subtitlePickSeq = 0L

    /** 带指定外挂字幕重新打开当前媒体，并回到原播放位置 */
    private fun restartWithSubtitle(
        target: String,
        name: String,
        expectedItemId: String? = null,
        soft: Boolean = true,
        /** 由 [shiftSubtitle] 发起时传 false：它本来就是从基准文件重挂载，不能把偏移清零 */
        resetShift: Boolean = true,
        /** 由某次「用户选字幕」发起时传入，代次已过期就放弃（见 [subtitlePickSeq]） */
        expectedSeq: Long? = null,
    ) {
        val s = _state.value
        if (expectedItemId != null && s.item?.id != expectedItemId) {
            Log.d(TAG, "字幕目标已切换，放弃挂载：$name")
            return
        }
        if (expectedSeq != null && expectedSeq != subtitlePickSeq) {
            Log.d(TAG, "用户已改选其它字幕，放弃挂载：$name")
            return
        }
        val index = s.queueIndex
        if (index !in activeItems.indices) return
        // 换了一条新字幕，偏移从 0 重新开始：用户换片源字幕时，上一份字幕的
        // 偏移量套到新字幕上只会更难对，不如回到原始时间轴。
        if (resetShift && !isShiftedCopy(target)) {
            _subtitleShiftMs.value = 0L
            subtitleBasePath = target
            subtitleBaseName = name
        }
        forcedSubtitle = target
        forcedSubtitleName = name
        // **用户手动选了字幕 = 明确要开字幕**（2026-12-28 深度自检）：此前若用户先点了
        // 「关闭字幕」，subtitleUserDisabled 还是 true，buildMediaItemWithSubtitles 的
        // `autoSubsAllowed = !subtitleUserDisabled` 会把刚选的 forcedSubtitle 跳过 ——
        // 表现是「选完字幕没反应、画面上不出字」。这里清掉关闭标记，并给这一次重新
        // 挂载一次出错降级保护（用户新选的字幕若仍导致播放错误，可以再卸一次）。
        subtitleUserDisabled = false
        subtitleDowngraded = false
        _state.update { it.copy(autoSubtitleName = name, error = null) }
        Log.i(TAG, "挂载外挂字幕：$name")
        // 换字幕在用户眼里只是"调了个参数"：保持播放状态、不出加载圈。
        // 位置从播放器现读：positionMs 是 200ms 轮询写的，连点几档延迟时会落后。
        val wasPlaying = player?.playWhenReady ?: _state.value.playing
        val at = player?.currentPosition ?: positionMs.value
        beginSilentRestart()
        startAt(index, at, keepSubtitle = true, soft = soft, autoPlay = wasPlaying)
    }

    /** 从网络目录手动挑中任意字幕文件（URL 可来自别的目录） */
    fun selectSubtitleUrl(url: String, name: String) {
        val current = _state.value.item ?: return
        val seq = ++subtitlePickSeq
        val server = serverFor(current)
        if (server == null || !url.startsWith("smb://")) {
            restartWithSubtitle(url, name, expectedItemId = current.id, expectedSeq = seq)
            return
        }
        scope.launch {
            // 下载前先看一眼代次：连点时没必要把已经作废的那份还去下
            if (seq != subtitlePickSeq) return@launch
            // 不在播放界面弹「正在准备字幕…」：用户明确要求加载外挂字幕与切软字幕一样
            // 安静生效，只靠字幕面板里对应行选中表达
            val target = cacheRemoteSubtitle(server, url, name) ?: smbSubtitleUrl(server, url)
            withContext(Dispatchers.Main.immediate) {
                restartWithSubtitle(target, name, expectedItemId = current.id, expectedSeq = seq)
            }
        }
    }

    /** 手动选择同目录下的其它字幕 */
    fun selectSubtitleFile(sub: SubtitleFile) {
        val current = _state.value.item ?: return
        val seq = ++subtitlePickSeq
        if (forcedSubtitleName?.equals(sub.name, ignoreCase = true) == true) {
            _state.update { it.copy(autoSubtitleName = forcedSubtitleName) }
            refreshSubtitleTracks()
            return
        }
        val normalized = sub.name.substringBeforeLast('.').trim().lowercase()
        val existing = _subtitleTracks.value.firstOrNull {
            it.name.substringBeforeLast('.').trim().lowercase() == normalized
        }
        if (existing != null) {
            selectSubtitleTrack(existing.id)
            _state.update { it.copy(autoSubtitleName = sub.name) }
            return
        }
        val server = serverFor(current)
        when {
            // selectSubtitleUrl 会自己再进一次代次，这里跟着它走
            sub.uri.startsWith("smb://") && server != null -> selectSubtitleUrl(sub.uri, sub.name)
            // **file:// 也要手工还原路径，不能用 Uri.parse().path**（2026-12-28）：
            // 字幕文件名带 `#`（例如 `[字幕组] 剧名 #01.srt`）时，Uri.parse 把 `#`
            // 之后当 fragment 截掉，得到的是截断路径 → File 找不到 → 判「加载失败」
            // 或播放时抛 Source error。这里只解 %xx、不解释 `#`/`?`。
            sub.uri.startsWith("file://") -> restartWithSubtitle(
                fileUriToPath(sub.uri) ?: sub.uri, sub.name,
                expectedItemId = current.id, expectedSeq = seq,
            )
            else -> restartWithSubtitle(
                sub.uri, sub.name, expectedItemId = current.id, expectedSeq = seq,
            )
        }
    }


    private var subtitleTrackIdMap = mutableMapOf<Int, Pair<TrackGroup, Int>>()
    /** 用户在本次播放里主动关过字幕；关过就不再帮他选回来 */
    private var subtitleUserDisabled = false

    /**
     * 内嵌字幕默认开：容器里的文字轨通常没有 DEFAULT 标志，Media3 一条都不选，
     * 用户看到的就是"有的片子字幕默认关着"。这里只在本轮还没被人手动关过、且
     * 确实没有任何文字轨被选中时，挑一条支持的轨（优先中文）。
     */
    /**
     * 把选中项钉到「本次会话强制挂载的外挂字幕」上（2026-12-28）。
     *
     * 只在外挂轨确实在轨道表里时生效（[forcedSubtitle] 非空且能按 label 找到）。
     * 找到并选上后返回 true；否则返回 false，让调用方继续走默认的自动字幕选择。
     */
    private fun forceSelectForcedSubtitle(tracks: Tracks): Boolean {
        val p = player ?: return false
        val target = forcedSubtitleName ?: return false
        if (forcedSubtitle == null) return false
        if (liveSubtitleActive) return true
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        for (g in groups) {
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val label = f.label.orEmpty()
                val id = f.id.orEmpty()
                // 外挂轨的 Format.label 就是 subtitleConfiguration 里 setLabel 的名字；
                // id 是 EXTERNAL_SUBTITLE_ID_BASE("128")，两个条件任意命中即可。
                if (label == target || id == EXTERNAL_SUBTITLE_ID_BASE.toString()) {
                    if (!g.isTrackSupported(i)) return false
                    if (g.isTrackSelected(i)) {
                        // 已经选中就只把状态对齐，不必再设 override（避免无谓刷新）
                        if (_state.value.autoSubtitleName != target) {
                            _state.update { it.copy(autoSubtitleName = target) }
                        }
                        return true
                    }
                    val params = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                        .build()
                    p.trackSelectionParameters = params
                    subtitleUserDisabled = false
                    _state.update { it.copy(autoSubtitleName = target) }
                    Log.w(TAG, "强制选中外挂字幕：$target（label=$label id=$id）")
                    return true
                }
            }
        }
        return false
    }

    private fun autoSelectSubtitleIfNeeded() {
        val p = player ?: return
        if (liveSubtitleActive || subtitleUserDisabled) return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (groups.isEmpty()) return
        if (groups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }) return

        var chosen: Pair<androidx.media3.common.Tracks.Group, Int>? = null
        for (g in groups) {
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val lang = g.getTrackFormat(i).language.orEmpty()
                if (lang.startsWith("zh", ignoreCase = true)) {
                    chosen = g to i
                    break
                }
                if (chosen == null) chosen = g to i
            }
            if (chosen != null && langIsChinese(chosen)) break
        }
        val (group, index) = chosen ?: return
        val params = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
        p.trackSelectionParameters = params
        Log.i(TAG, "内嵌字幕默认开启：${subtitleTrackLabel(index, group.getTrackFormat(index))}")
    }

    private fun langIsChinese(pair: Pair<androidx.media3.common.Tracks.Group, Int>): Boolean =
        pair.first.getTrackFormat(pair.second).language.orEmpty().startsWith("zh", ignoreCase = true)

    fun selectSubtitleTrack(id: Int) {
        // 手动挑轨道 = 用户要的就是这条轨道本身。实时偏移只作用于外挂文本字幕，
        // 留着它会有两个后果：文字轨仍被它关着（选上了也不显示）、面板还显示着
        // 一个其实没生效的偏移量。这里收掉它并把读数归零，基准文件留着 ——
        // 用户再按一次延迟就能照旧在原来那份外挂字幕上偏移。
        if (liveSubtitleActive) {
            exitLiveSubtitle(restoreTrack = false)
            _subtitleShiftMs.value = 0L
        }
        subtitleUserDisabled = id < 0
        // 换轨 = 换一条字幕渲染路径，上一条轨的 cue 形态结论必须作废
        resetCueKind()
        applyTrackOverride(C.TRACK_TYPE_TEXT, id, subtitleTrackIdMap)
        _state.update { it.copy(activeSubtitleId = id, subtitlesEnabled = id >= 0) }
        refreshSubtitleTracks()
    }

    fun disableSubtitles() {
        val p = player ?: return
        // 实时偏移的叠加层也要一起撤掉，否则关了字幕画面上还挂着最后一句
        exitLiveSubtitle(restoreTrack = false)
        val params = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        p.trackSelectionParameters = params
        forcedSubtitle = null
        forcedSubtitleName = null
        subtitleUserDisabled = true
        resetCueKind()
        resetSubtitleShift()
        _state.update {
            it.copy(activeSubtitleId = -1, subtitlesEnabled = false, autoSubtitleName = null)
        }
        refreshSubtitleTracks()
    }

    fun refreshSubtitleTracks() {
        val p = player ?: return
        val tracks = p.currentTracks
        val (list, map) = collectTracks(tracks, C.TRACK_TYPE_TEXT)
        subtitleTrackIdMap = map
        _subtitleTracks.value = list
        // 实时偏移期间文字轨是被主动关掉的（它按原时间轴出句，会和叠加层重复），
        // 这时 tracks 里"选中"的轨道是空的。若照实写回状态，面板会变成
        // 「没有字幕 / 延迟按钮全灰」—— 用户刚调过延迟就会以为字幕被弄丢了。
        if (liveSubtitleActive) {
            _state.update {
                it.copy(
                    hasSubtitles = true,
                    subtitlesEnabled = true,
                    subtitleAdjustable = true,
                    subtitleEdgeAdjustable = true,
                )
            }
            return
        }
        val activeId = list.firstOrNull { it.selected }?.id ?: -1
        // 当前字幕是否可调样式：没有选中轨时按可调处理（面板本身会收起），
        // 选中图形字幕时置灰字号/颜色/描边并在面板内说明原因（位置仍可调）。
        val activeTrack = list.firstOrNull { it.selected }
        val adjustable = activeTrack?.adjustable ?: true
        // 描边比其它三项更严：ASS/SSA 的字号颜色能调，描边由 cue 自带样式决定。
        val edgeAdjustable = activeTrack?.edgesAdjustable ?: true
        trackAdjustable = adjustable
        trackEdgesAdjustable = edgeAdjustable
        // cue 形态的结论如果来自另一条轨（或来自"轨道还没选出来"的占位），就作废。
        // 这一句是「描述」与「实际」对齐的关键：轨道列表每次刷新都会走到这里，
        // 换轨后立刻按新轨的 MIME 重判，不必等第一句字幕出现才更新置灰状态。
        if (bitmapCueSeen && activeId >= 0 && cueKindTrackId != activeId) {
            bitmapCueSeen = false
            cueKindTrackId = activeId
        }
        _state.update {
            it.copy(
                activeSubtitleId = activeId,
                // 只有「本机能用」的字幕才算有字幕，否则按钮亮着却没有可选项
                hasSubtitles = list.any { it.supported },
                subtitlesEnabled = activeId >= 0,
                subtitleAdjustable = adjustable && !bitmapCueSeen,
                subtitleEdgeAdjustable = edgeAdjustable && !bitmapCueSeen,
            )
        }
        if (list.isNotEmpty()) {
            Log.w(TAG, "字幕列表: " + list.joinToString(" | ") {
                // 括号别省：不加括号时 Kotlin 会把 "+ if (...) ..." 解析成
                // 「前者 + (整个 if 链)」，supported 为 true 时后半段直接被跳过，
                // 「(图形)」永远不会打印。
                it.name +
                    (if (it.supported) "" else "(不支持)") +
                    (if (it.adjustable) "" else "(图形)")
            })
        }
    }

    /** 从 ExoPlayer 的 Tracks 中收集指定类型的轨道，并建立 UI id -> (TrackGroup, index) 映射 */
    private fun collectTracks(
        tracks: Tracks,
        type: Int,
    ): Pair<List<SubtitleTrack>, MutableMap<Int, Pair<TrackGroup, Int>>> {
        val result = mutableListOf<SubtitleTrack>()
        val map = mutableMapOf<Int, Pair<TrackGroup, Int>>()
        var id = 0
        tracks.groups.forEach { group ->
            if (group.type != type) return@forEach
            for (i in 0 until group.length) {
                val format: Format = group.getTrackFormat(i)
                val supported = group.isTrackSupported(i)
                val name = when (type) {
                    C.TRACK_TYPE_AUDIO -> audioTrackLabel(id, format)
                    C.TRACK_TYPE_TEXT -> subtitleTrackLabel(id, format)
                    else -> "${format.label ?: format.language ?: "轨道"} ${id + 1}"
                }
                val selected = group.isTrackSelected(i)
                // 只有真正的图形字幕（PGS / VobSub / DVB / 位图 cue）不可调。
                // 内嵌 SubRip / SSA 的文本 cue 走的是 SubtitleView，字号和颜色都生效，
                // 不能因为「由片源携带」就整组置灰 —— 那样会把本来能调的也锁死。
                val adjustable = type != C.TRACK_TYPE_TEXT || !isGraphicSubtitle(format)
                // 描边单独判：ASS/SSA 即使字号、颜色能调，描边也来自 cue 自带的
                // SsaStyle，切「无 / 描边 / 阴影」画面不变。上一版把它跟着
                // adjustable 一起放开，用户点了几次发现没效果 —— 比置灰更糟。
                // 描边**初始一律放开**，靠真实观测收紧。
                //
                // 之前这里用 `!looksLikeAss(format)` 按 MIME 猜：只要 codecs 里带 ssa/ass
                // 就先置灰。问题是这条判据只能看"片源标什么"，看不出"我们实际走哪条
                // 渲染路径" —— 同一个 ASS 文件，有的走 libass 位图（描边无效）、
                // 有的仍由 SubtitleView 排版（描边有效），猜错就会出现
                // 「明明能调却被灰掉」或「能点但没反应」两个方向的错。
                 //
                // 现在改成：初始放开 → 观测到位图 cue 就收紧（见 syncSubtitleAdjustable
                 // 的 assFamily 分支）→ 换轨/换片时重新放开再观测。
                 // 观感上"打开面板那一刻可能还没收到 cue"，但只需等第一句字幕，
                 // 而猜错是永久错的。
                val edgesAdjustable = type != C.TRACK_TYPE_TEXT || adjustable
                if (type == C.TRACK_TYPE_TEXT) {
                    // 排查「调了没反应」用：mime / codecs 就是判定的全部输入，
                    // 打出来才能区分「片源是 ASS（libass 接管）」还是「SRT（文本 cue）」
                    Log.i(
                        TAG,
                        "文字轨[$id] mime=${format.sampleMimeType} codecs=${format.codecs}" +
                            " 可调=$adjustable 描边可调=$edgesAdjustable",
                    )
                }
                result += SubtitleTrack(
                    id = id,
                    name = name,
                    selected = selected,
                    supported = supported,
                    adjustable = adjustable,
                    edgesAdjustable = edgesAdjustable,
                )
                map[id] = group.mediaTrackGroup to i
                id++
            }
        }
        return result to map
    }

    /**
     * 这条字幕是否由片源渲染成图像（因此样式不可调）。
     *
     * 两类：
     *  - 图形字幕（PGS / VobSub / DVB）：本来就是一张张图片；
     *  - ASS / SSA：走 libass 渲染，整行按片源样式画成位图（Cue.setBitmap），
     *    字号、颜色、描边、位置都烘焙进像素，SubtitleView 的样式设置对它无效。
     *
     * 只有真正的文本字幕（SRT / WebVTT / TTML）由播放器排版，字号/颜色/描边才可调。
     * 未知格式一律按可调处理：误把可调字幕置灰，比留几个无效按钮更让人困惑。
     */
    /**
     * 这是不是「同目录外挂字幕」。
     *
     * 外挂轨在 [subtitleConfiguration] 里被显式写了 `setId("128")` 起的编号，
     * 内嵌轨由容器提取器生成、没有这个 id。判断它能区分两条完全不同的渲染路径：
     * 外挂文本字幕由我们自己排版（样式可调），内嵌字幕则统一交给 libass
     * （见 [isGraphicSubtitle] 的说明），SubtitleView 的字号/颜色/描边根本不参与。
     */

    /**
     * 是不是**真·图形字幕**（逐帧图片，没有文字层）。
     *
     * 只有 PGS / VobSub / DVB 这三种：它们的 cue 本身就是位图，字号、颜色、描边、
     * 外观全部烘焙在像素里，任何播放器都改不了 —— 字号/颜色/描边一起置灰是对的，
     * 但整条字幕的位置由 SubtitleView 平移，仍然可调。
     *
     * **ASS / SSA 不算**。这是之前最要命的一处误判：
     * 旧实现把 `TEXT_SSA` 和 `"ssa"/"ass"` 子串都算进图形字幕，于是"模范出租车"
     * 这类多轨片源里，只要当前选的是 ASS 轨，字号 / 颜色 / 描边 / 位置**四项全灰**；
     * 用户切到同一文件里的 SRT 轨（轨[1]，`application/x-subrip`）四项又能调 ——
     * 观感就是「有的视频能调、有的不能，像被一棒子打死」。
     *
     * 实际上 ASS 走 libass 的 CUES 模式时，字幕是**我们**用 SubtitleView 排版的
     * （见 [applyCaptionStyle]，`setApplyEmbeddedStyles(false)` 已显式关掉内嵌样式），
     * 字号和颜色确实生效；只有描边被 cue 自带的 SsaStyle 接管。
     * 所以 ASS 要「字号/颜色/位置可调、仅描边置灰」，这一档由 [looksLikeAss] 表达。
     */
    private fun isGraphicSubtitle(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        val codec = format.codecs.orEmpty()
        // 字幕被 parser 解析之后，Format.sampleMimeType 会统一变成
        // application/x-media3-cues，原始格式挪到 codecs 里（例如 application/pgs）。
        // 只看 sampleMimeType 会把图形字幕误判成可调。
        val raw = if (mime == MimeTypes.APPLICATION_MEDIA3_CUES) codec else mime
        if (raw == MimeTypes.APPLICATION_PGS ||
            raw == MimeTypes.APPLICATION_VOBSUB ||
            raw == MimeTypes.APPLICATION_DVBSUBS
        ) {
            return true
        }
        val lowered = codec.lowercase()
        // 只认图形字幕家族的标识；SSA/ASS 交给 [looksLikeAss] 单独处理
        return "pgs" in lowered || "vobsub" in lowered || "dvbsub" in lowered
    }

    /**
     * 是不是 ASS / SSA 字幕（不管它现在被标成什么 MIME）。
     *
     * 走 libass 的 CUES 模式后，`Format.sampleMimeType` 会变成
     * `application/x-media3-cues`，原始格式缩进 `codecs`，个别片源连 codecs 都是
     * "cues"。所以 mime 与 codecs 两处一起看，任一带 ssa / substation / x-ass
     * 就认作 ASS 家族。
     *
     * 只用来决定「描边」这一行开不开：字号与颜色在这类字幕上是真能调的
     * （CUES 模式下文字由我们排版），只有描边被 cue 的 SsaStyle 接管。
     */
    private fun looksLikeAss(format: Format): Boolean {
        // 只认明确的 ASS / SSA 标识。
        //
        // 旧实现里有一条 `/ass` 子串匹配，看起来"更宽容"，实际会误伤：
        // Media3 的 cue MIME 是 `application/x-media3-cues`，codecs 字段可能被写成
        // `application/x-subrip`、`text/vtt`，甚至某些片源给 `ttml` —— 这些串里都可能
        // 出现连续字符，一旦被当成 ASS，「描边」这一行就会被无理由置灰，
        // 而画面上的描边其实是可调的（用户看到的正是"明明能调，偏说不能"）。
        // 现在只接受语义明确的三种写法：规范 MIME、x-ass、以及 ssa/substation。
        val values = listOfNotNull(format.sampleMimeType, format.codecs).map { it.lowercase() }
        if (values.any { v ->
                v == "ass" || v == "ssa" ||
                    v == "text/x-ssa" || v == "text/x-ass" ||
                    v == "application/x-ass" || v == "application/x-ssa" ||
                    "substation" in v
            }
        ) {
            return true
        }
        // 再一层：ASS/SSA 提取器会把「[Script Info]」「[V4+ Styles]」这类头部
        // 放进 initializationData。有些片源的 MIME 已经被改写成 cues、codecs 也丢了，
        // 只剩这里还能认出是 ASS。
        return format.initializationData.any { bytes ->
            val head = runCatching {
                String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8)
            }.getOrDefault("")
            "Script Info" in head || "[V4+ Styles]" in head || "[V4 Styles]" in head
        }
    }

    private fun applyTrackOverride(type: Int, id: Int, map: Map<Int, Pair<TrackGroup, Int>>) {
        if (type == C.TRACK_TYPE_AUDIO) {
            // 换音轨后旧解码器名称不再有效，等新解码器初始化回调再填
            runtimeAudioDecoderLabel = null
            lastAudioFormat = null
        }
        val p = player ?: return
        if (id < 0) {
            val params = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(type, true).build()
            p.trackSelectionParameters = params
            return
        }
        val (group, index) = map[id] ?: return
        val override = TrackSelectionOverride(group, index)
        val params = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(override)
            .build()
        p.trackSelectionParameters = params
    }

    // ---------------------------------------------------------------- 事件

    private var thumbCaptured = false
    /** PixelCopy 失败后的重试次数（SurfaceView 刚重建时易失败），换片时清零 */
    private var captureRetryCount = 0

    /**
     * 播放出第一帧后截一帧备着。
     *
     * 只在「列表抽帧已确认取不到封面」时才会真正落盘（判定在
     * [Thumbnails.saveCaptured] 里）：网络视频抽帧要下载片头若干 MB，而这台服务器
     * 实测只有 ~1MB/s，加上字幕组 MKV 把字体附件堆在文件头（片头 6MB 内一个视频块
     * 都没有），一张图能挖掉十几 MB、十几秒。截帧是零流量、零等待的最后兜底。
     * 封面还在生成时不接管 —— 播放位置那一帧（续播时可能是第 40 分钟）会和其它集
     * 不是同一类画面，正常封面统一由 [Thumbnails.ensureCoverAfterPlayback] 在
     * 离开播放页后按列表策略生成。
     */
    /**
     * **画面健康检测：首帧上屏后查一次，绿屏/纯色就自动切软解。**
     *
     * ## 为什么必须做这件事（2026-12-13 真机实测）
     *
     * 阿丽塔（2160p x265 DoVi）在这台机器上，硬解**根本不报错**：
     * logcat 里是 `MediaCodec ... state STARTED, Qin:42 Render:36 Drop:6`，
     * `playbackState=PLAYING(3) position=28739` —— 播放器认为一切正常、位置在涨、
     * 帧在渲染。但实际画面是**整片荧光绿**（YUV 被按错误矩阵映射）。
     *
     * 所以上一轮加的「按错误码自动回退」对它完全无效：`onPlayerError` 不会触发。
     * 用户看到的是「打不开」——黑/绿屏转圈，没有任何提示，也没有任何日志。
     *
     * 只能靠**实际看一帧像素**来判断。判据取「绿通道压倒性主导」：
     * DoVi 的 P8/P5 在错误的色彩矩阵下，R/B 几乎归零、G 接近满幅，
     * 这在正常片源里不可能出现（正常画面三通道都有分布）。
     *
     * 只在「硬解 + 还没回退过」时检测，软解状态下不测 —— 软解若也绿，
     * 说明是片源本身的问题，再怎么切都没用，反复重建只会让用户更烦。
     */
    private fun checkFrameHealth() {
        if (autoSoftwareFallbackDone) return
        if (forcingSoftwareForCurrent) return
        if (!(folderPrefs().hardwareDecode ?: settings.hardwareDecode)) return
        val item = _state.value.item ?: return
        // 注意：**不能挂在「首帧已出」回调上**（2026-13 实测发现）。
        // DoVi 硬解在这台机器上常常连首帧渲染回调都不发（画面已经绿屏送显，
        // 但 Media3 认为渲染还没成功），那条回调永远不来 —— 检测就永远不跑。
        // 所以由 startAt/起播路径按时间无条件排一次。
        val itemId = item.id
        // **用主线程 Handler 排延时，不挂在 View 上**（2026-13 实测）。
        // SurfaceView 未 attach / 刚重建时，它自己的 postDelayed 可能不进消息队列，
        // 于是检测永远不跑（真机日志里只有「入口」一行，后面全无）。
        // 换成 Looper.main 的 Handler，与 View 生命周期无关。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (_state.value.item?.id != itemId) return@postDelayed
            // 只要求「画面已经在送显」：不再卡 isPlaying。
            // 硬解绿屏时播放器状态可能就是 PLAYING（位置在涨），也可能卡在
            // BUFFERING —— 两种情况 Surface 上都已经是错色画面，都该采样。
            if (player == null) return@postDelayed
            if (player?.playerError != null) return@postDelayed
            runCatching {
                when (val v = playerView?.videoSurfaceView) {
                    is android.view.TextureView -> v.bitmap?.let { inspectFrameColor(item, it) }
                    is SurfaceView -> {
                        val w = v.width
                        val h = v.height
                        if (w <= 0 || h <= 0) return@runCatching
                        val target = Bitmap.createBitmap(
                            (w / 8).coerceAtLeast(1),
                            (h / 8).coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888,
                        )
                        PixelCopy.request(
                            v, target,
                            { res ->
                                if (res == PixelCopy.SUCCESS && _state.value.item?.id == itemId) {
                                    inspectFrameColor(item, target)
                                }
                                runCatching { target.recycle() }
                            },
                            Handler(Looper.getMainLooper()),
                        )
                    }
                }
            }.onFailure { Log.d(TAG, "画面检测取样失败 ${it.javaClass.simpleName}") }
        }, FRAME_HEALTH_DELAY_MS)
        // 顺带启动「编码兼容性」的重查链：判据要等轨道解析出来才有，
        // 而 m2ts 的轨道可能十几秒才出来。只靠 onTracksChanged 触发的话，
        // 起播后那段「还没轨道」的窗口里没人查，绿屏就一直绿着。
        maybeFallbackForUnreliableCodec()
    }

    /**
     * 判一帧画面是否是「硬解色彩错误」，命中就切软解重播。
     *
     * 判据：**绿通道占绝对主导**（G 均值显著高，且 R、B 均值都极低）。
     * 这不判黑场、不判暗场 —— 那些是正常画面，只在绿屏这一种故障上下判断。
     */
    /**
     * 软解模式 + 片源根本解不了（本机无匹配的纯软解器）→ 自动切硬解。
     *
     * 2026-12-14 用户报：设置关闭默认硬解（全局软解），纪录片（只有硬解器）
     * 播放时会静默回退到硬解 —— `SoftwareOnlySelector` 找不到软解器就退回
     * 系统候选（含硬解），画面正常播，但没有错误、没有 onPlayerError，
     * 于是 state 仍按偏好显示「软件解码」，开关在骗用户。
     *
     * 与其事后打补丁校正 UI，不如**在轨道解析后按 codec 能力主动判定**：
     * 软解不支持就走正规的自动回退路径（置 forcingHardwareForCurrent），
     * 由 [effectiveHardwareDecode] 统一算出硬解 —— state、开关、播放器
     * 三者一致，切换也不会因基准错乱而反向。
     *
     * 判据复用 [DecoderCapability.softwareVerdictFor]（profile 级），
     * 保守：codecs 解析不出时返回 OK，不误伤。
     */
    private fun maybeFallbackForUnsolvableCodec() {
        if (autoHardwareFallbackDone) return
        if (forcingHardwareForCurrent) return
        // 只在「当前确实走软解」时检查；硬解模式不关我事
        if (effectiveHardwareDecode()) return
        val item = _state.value.item ?: return
        val mime = _state.value.videoMimeType
        if (mime.isBlank()) {
            // 轨道还没解析，交给 maybeFallbackForUnreliableCodec 那套延时重查；
            // 这里不重复排队，避免两个定时器。
            return
        }
        val codecs = _state.value.videoCodecs
        val verdict = DecoderCapability.softwareVerdictFor(mime, codecs)
        if (verdict != DecoderCapability.SoftwareVerdict.SOFTWARE_MISSING) return
        autoHardwareFallbackDone = true
        forcingHardwareForCurrent = true
        forcingSoftwareForCurrent = false
        forcedSoftwareItemId = item.id
        Log.w(TAG, "软解不可用（无匹配纯软解器），自动切硬解 mime=$mime codecs=$codecs")
        val idx = _state.value.queueIndex
        val pos = player?.currentPosition ?: 0L
        beginSilentRestart()
        releasePlayer()
        if (idx in activeItems.indices) {
            startAt(idx, pos, keepSubtitle = true, autoPlay = true, resetRetry = false)
        }
    }

    /**
     * 编码本身在本机硬解不可靠（当前只有 DoVi）→ 自动切软解。
     *
     * 与 [checkFrameHealth] 的区别：那是**看画面**判定，实测抓不到 DoVi 绿屏；
     * 这个是在轨道解析后按 codec 能力判定，**必定能命中**。
     * 两者都只做一次（[autoSoftwareFallbackDone]）。
     */
    private fun maybeFallbackForUnreliableCodec() {
        if (autoSoftwareFallbackDone) return
        if (forcingSoftwareForCurrent) return
        if (!(folderPrefs().hardwareDecode ?: settings.hardwareDecode)) return
        val item = _state.value.item ?: return
        val mime = _state.value.videoMimeType
        if (mime.isBlank()) {
            // **轨道还没解析出来就稍后再查一次**（2026-13 实测）。
            //
            // m2ts 起播要先读到 PAT/PMT 与第一个视频包，实测十几秒才出轨道；
            // 只查一次的话 DoVi 判定永远落空 —— 而用户那时已经在看绿屏了。
            // 用独立的延时再查，最多 3 次（覆盖约 6 秒），仍拿不到就放弃。
            if (codecRecheckCount < 3) {
                codecRecheckCount++
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (_state.value.item?.id == item.id) maybeFallbackForUnreliableCodec()
                }, 2_000L)
            }
            return
        }
        val verdict = DecoderCapability.verdictFor(mime)
        if (verdict == DecoderCapability.Verdict.HARDWARE_OK) return
        autoSoftwareFallbackDone = true
        forcingSoftwareForCurrent = true
        forcingHardwareForCurrent = false
        forcedSoftwareItemId = item.id
        val why = DecoderCapability.explain(mime, verdict)
        Log.w(TAG, "编码不兼容，自动切软解：$why")
        _state.update { it.copy(decodeFallbackNote = why) }
        val idx = _state.value.queueIndex
        val pos = player?.currentPosition ?: 0L
        beginSilentRestart()
        releasePlayer()
        if (idx in activeItems.indices) {
            startAt(idx, pos, keepSubtitle = true, autoPlay = true, resetRetry = false)
        }
    }

    private fun inspectFrameColor(item: VideoItem, bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) {
            runCatching { bmp.recycle() }
            return
        }
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var n = 0
        val pixels = IntArray(w * h)
        runCatching { bmp.getPixels(pixels, 0, w, 0, 0, w, h) }
        for (p in pixels) {
            sumR += (p shr 16) and 0xFF
            sumG += (p shr 8) and 0xFF
            sumB += p and 0xFF
            n++
        }
        runCatching { bmp.recycle() }
        if (n <= 0) return
        val mr = sumR.toDouble() / n
        val mg = sumG.toDouble() / n
        val mb = sumB.toDouble() / n
        // 绿屏：G 明显高，且 R、B 都低到「不可能是正常画面」
        val greenScreen = mg > 60.0 && mg > (mr + mb) * 2.2 && mr < 55.0 && mb < 55.0
        if (!greenScreen) return
        if (autoSoftwareFallbackDone) return
        autoSoftwareFallbackDone = true
        forcingSoftwareForCurrent = true
        forcingHardwareForCurrent = false
        forcedSoftwareItemId = item.id
        val mime = _state.value.videoMimeType
        val why = "画面色彩异常（${DecoderCapability.codecNameOf(mime)} 硬解不兼容），已改用软件解码"
        Log.w(TAG, "画面绿屏 均色R=$mr G=$mg B=$mb → 自动切软解 $why")
        _state.update { it.copy(decodeFallbackNote = why) }
        val idx = _state.value.queueIndex
        val pos = player?.currentPosition ?: positionMs.value
        beginSilentRestart()
        releasePlayer()
        if (idx in activeItems.indices) {
            startAt(idx, pos, keepSubtitle = true, autoPlay = true, resetRetry = false)
        }
    }

    private fun captureThumbnail(retry: Boolean = false) {
        val item = _state.value.item ?: return
        val itemId = item.id
        if (item.source == MediaSource.LOCAL) return // 本地有系统缩略图，不需要截
        if (thumbCaptured && !retry) return
        // 画面宿主既可能是 TextureView（默认，转场不留残影）也可能是 SurfaceView，
        // 两条截帧路径不同：TextureView 直接 getBitmap，SurfaceView 必须走 PixelCopy。
        val host = playerView?.videoSurfaceView ?: return
        thumbCaptured = true
        // 稍等一下再截：刚上屏往往还是片头黑场/台标/字幕条
        host.postDelayed({
            // 延迟期间用户可能已经切到下一集：Surface 上那时是新画面，
            // 旧 item 拿着它落盘会把 A 的缩略图挂到 B 上，这里直接丢弃这一帧。
            if (_state.value.item?.id != itemId) return@postDelayed
            runCatching {
                val w = host.width
                val h = host.height
                if (w <= 0 || h <= 0) return@postDelayed
                val bmp = when (val v = playerView?.videoSurfaceView) {
                    is android.view.TextureView -> v.bitmap
                    is SurfaceView -> {
                        val target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        PixelCopy.request(
                            v,
                            target,
                            { result ->
                                // PixelCopy 是异步的：回来时可能又换了一集，再核对一次
                                if (result == PixelCopy.SUCCESS &&
                                    _state.value.item?.id == itemId
                                ) {
                                    onFrameCaptured(item, target, retry)
                                } else {
                                    runCatching { target.recycle() }
                                    // SurfaceView 刚重建（转屏 / 起播）或正在被转场隐藏时，
                                    // PixelCopy 常返回 ERROR。原来这里只 recycle，而
                                    // thumbCaptured 已经是 true —— 本集再也不会抓，
                                    // 于是「明明播放过了，缩略图还是缺一张」。
                                    // 复位标记并排一次延迟重试，最多两次，避免死循环。
                                    if (_state.value.item?.id == itemId && captureRetryCount < 2) {
                                        captureRetryCount++
                                        host.postDelayed({ captureThumbnail(retry = true) }, 700L)
                                    }
                                }
                            },
                            Handler(Looper.getMainLooper()),
                        )
                        null
                    }
                    else -> null
                }
                if (bmp != null) onFrameCaptured(item, bmp, retry)
            }.onFailure { Log.d(TAG, "截帧失败 ${it.javaClass.simpleName}") }
        }, if (retry) THUMB_RETRY_DELAY_MS else THUMB_CAPTURE_DELAY_MS)
    }

    /** 把截到的一帧交给缩略图缓存；过黑（夜景/黑场）时安排重截一次。 */
    private fun onFrameCaptured(item: VideoItem, bmp: Bitmap, retry: Boolean) {
        // 缩放 + JPEG 压缩 + 写盘是纯 CPU/磁盘工作（几十 ms 量级），留在主线程会跟
        // 控制条动画、手势抢帧；截帧的 bitmap 尚未上屏，跨线程使用安全。
        scope.launch(Dispatchers.IO) {
            val result = runCatching { Thumbnails.saveCaptured(app, item, bmp) }
                .onFailure { Log.d(TAG, "截帧落盘失败 ${it.javaClass.simpleName}") }
                .getOrNull()
            withContext(Dispatchers.Main.immediate) {
                // 只有真的存下去了、且过黑，才换一个时间点重截。
                // EXISTS / PENDING 都说明封面归抽帧管，这一帧本来就没用上。
                if (result?.outcome == Thumbnails.CaptureOutcome.SAVED &&
                    result.luma < 40 && !retry && _state.value.item?.id == item.id
                ) {
                    captureThumbnail(retry = true)
                }
            }
        }
    }

    /**
     * 把内核后来解析出的时长同步给界面。
     *
     * 外部 content:// 视频尤其常见：READY 时 Timeline 还没给出长度（provider 不报 SIZE、
     * 容器头在后面），过了几百毫秒才补上。以前只有 READY 那一瞬间抄一次，晚到的时长
     * 永远进不了 state，控制条就一直停在 --:--、进度条分母为 0 不动。
     */
    private fun syncDurationFromPlayer(p: Player) {
        val duration = p.duration
        if (duration <= 0L || duration == C.TIME_UNSET) return
        if (_state.value.durationMs == duration) return
        Log.i(TAG, "时长就绪 ${duration}ms · ${_state.value.item?.fileName.orEmpty()}")
        _state.update { it.copy(durationMs = duration) }
    }

    private val playerListener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            player?.let(::syncDurationFromPlayer)
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                // 延迟 400ms 再显示：seek 造成的瞬时重缓冲不应该每次都在屏幕上闪一个圈
                Player.STATE_BUFFERING -> scheduleBufferingHint()
                Player.STATE_READY -> {
                    clearBufferingHint()
                    val p = player ?: return
                    Log.i(
                        TAG,
                        "READY +${SystemClock.elapsedRealtime() - startElapsedRealtime}ms " +
                            "firstFrame=$firstFrameShown playing=${p.isPlaying}",
                    )
                    // 投屏中/建连中本机只是暂停占位：它的异步 READY 回调绝不能把
                    // playing 改回 true 或把投屏失败提示清掉（真机表现为「投屏还在转，
                    // 本机却像在播」「失败提示一闪就没了」）。
                    if (isCastingOrConnecting()) return
                    _state.update {
                        it.copy(
                            // 用 playWhenReady 兜底：seek 期间 isPlaying 会短暂为 false，
                            // 只看 isPlaying 会让暂停/播放图标在快进时来回跳。
                            playing = p.isPlaying || p.playWhenReady,
                            // 关键：READY 只说明「缓冲够了」，不等于画面已渲染。首帧先到就撤圈；
                            // 首帧还没到就继续转，等 onRenderedFirstFrame 撤，避免出现
                            // 「转圈消失但画面还没出来」的空窗（网络视频慢时尤其明显）。
                            // 只有「本轮确实在转圈、且首帧未出」才保持；soft 重开本就没转圈
                            buffering = it.buffering && !firstFrameShown,
                            ended = false,
                            error = null,
                            durationMs = if (p.duration != C.TIME_UNSET) p.duration else it.durationMs,
                        )
                    }
                    // 兜底：READY 后若首帧迟迟不来（纯音频、解码异常、投屏等），
                    // 到点强制撤圈，绝不能永久转下去。
                    //
                    // 但**有视频轨**的片源要区别对待：READY 只代表缓冲够，解码出第一帧
                    // 还要时间（网络片源尤其明显）。这里早先一律 1.2s 撤圈，结果就是
                    // 「转圈闪一下 → 黑屏 → 几秒后画面才出来」，用户以为卡住了。
                    // 有视频轨时改成等首帧，最长到 FIRST_FRAME_MAX_WAIT_MS 才放弃。
                    //
                    // 这里**不再重建画面层**。以前"首帧迟到 2.5 秒就拆一次 SurfaceView"，
                    // 理由是"播放器拿不到可用的 output surface"；但真机上这一拆会把
                    // 正在创建的 Surface 一起拆掉，首帧反而更晚，而且拆挂本身要丢掉
                    // 两三帧 —— 用户看到的就是「圈转完了又黑一下」。几何对不对由
                    // [resyncVideoSurfaceIfStale] 按证据判定，不靠"等久了"来猜。
                    if (!firstFrameShown) {
                        val seq = startSeq
                        val hasVideoTrack = runCatching {
                            p.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
                        }.getOrDefault(false)
                        // 纯音频没有首帧回调：把"有画面"当成已满足，由"位置前进"收尾，
                        // 否则只能等 12 秒硬上限
                        if (!hasVideoTrack) {
                            firstFrameShown = true
                            firstFrameAt = SystemClock.elapsedRealtime()
                        } else {
                            // 要播的片子靠"位置连续前进"兜底（回调丢了也能撤）；
                            // 暂停态没有位置可看，只在短窗口内等回调。
                            val waitMs =
                                if (awaitingPlayStart) FIRST_FRAME_MAX_WAIT_MS
                                else FIRST_FRAME_PAUSED_WAIT_MS
                            scope.launch {
                                delay(waitMs)
                                if (seq == startSeq && !firstFrameShown) {
                                    Log.w(TAG, "首帧等待超时（${waitMs}ms），先撤加载圈")
                                    firstFrameShown = true
                                    finishStartupWaiting("首帧等待超时")
                                }
                            }
                        }
                    }
                    refreshSubtitleTracks()
                    refreshAudioTracks()
                    refreshVideoSize()
                    if (pendingSeekMs > 0L) {
                        val target = pendingSeekMs
                        pendingSeekMs = 0L
                        if (kotlin.math.abs(p.currentPosition - target) > START_TIME_TOLERANCE_MS) {
                            p.seekTo(target)
                            setPosition(target)
                        }
                    }
                    _state.value.item?.let { playingItem ->
                        val server = serverFor(playingItem)
                        Thumbnails.markPlayed(app, playingItem, server)
                    }
                }
                Player.STATE_ENDED -> {
                    clearBufferingHint()
                    onPlaybackEnded()
                }
                // IDLE 只表示「当前没有媒体在准备」。setMediaItem() 后必经一次 IDLE，
                // 如果这里把 buffering 清掉，起播的加载提示会闪一下消失、然后黑屏等首帧。
                // 真正停止（stopInternal/stopAndDismiss）各自会清 preparing/buffering。
                Player.STATE_IDLE -> {
                    clearBufferingHint()
                    _state.update { it.copy(playing = false) }
                }
            }
            // 每次状态变化都校正一次「抽帧是否让路」：缓冲/播放中让路，暂停/结束恢复
            syncThumbAccess()
        }

        /**
         * 媒体会话（通知栏 / 锁屏 / 耳机线控）直接改 playWhenReady，不经过 [togglePlay]。
         * 播完后它同样只把 playWhenReady 置 true，所以在这里补一次归零。
         */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val p = player ?: return
            if (playWhenReady && p.playbackState == Player.STATE_ENDED) restartIfEnded(p)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 只同步 playing。isPlaying=true 只表示「playWhenReady 且已开始播放」，
            // 不代表首帧已渲染，不能据此撤转圈。转圈统一由首帧/READY-兜底/错误来收。
            //
            // seek 期间 isPlaying 会短暂 false（目标位置的数据还没回来），直接照抄会让
            // 暂停/播放图标在快进时来回跳。用 playWhenReady 兜底：只要用户没有主动暂停、
            // 也没播完，就保持「正在播放」这一态。
            val p = player
            val held = p != null && p.playWhenReady && p.playbackState != Player.STATE_ENDED
            if (isPlaying) {
                Log.i(
                    TAG,
                    "isPlaying=true +${SystemClock.elapsedRealtime() - startElapsedRealtime}ms " +
                        "firstFrame=$firstFrameShown state=${p?.playbackState}",
                )
                // 开播回调只作记录：真正的"能看了"由位置前进判定（isPlaying 在
                // READY 时为 true，但音频轨起振、时钟走动可能还在后面）。
                if (awaitingPlayStart) {
                    Log.i(
                        TAG,
                        "isPlaying 开始：pos=${p?.currentPosition}ms firstFrame=$firstFrameShown",
                    )
                }
            }
            // 投屏/建连期间本机播放器的任何 isPlaying 回调都不代表电视状态
            if (isCastingOrConnecting()) return
            _state.update { it.copy(playing = isPlaying || held) }
            // 等开播的途中用户自己按了暂停：要立刻撤圈，否则会停在"暂停 + 转圈"
            if (!isPlaying && awaitingPlayStart && p?.playWhenReady == false) {
                finishStartupWaiting("用户暂停")
            }
            // 暂停 / 恢复都要重算让路条件：暂停时继续抽帧，续播时重新让路
            syncThumbAccess()
        }

        override fun onRenderedFirstFrame() {
            // 首帧只代表"第一张画面到了"。声音起振、A/V 同步可能还要几秒，
            // 所以这里**不无条件撤圈**：还在等真正开播就继续转，由
            // onIsPlayingChanged / 位置前进 / 3 秒兜底来收（见 [awaitingPlayStart]）。
            if (!firstFrameShown) {
                val cost = SystemClock.elapsedRealtime() - startElapsedRealtime
                val item = _state.value.item
                Log.i(TAG, "首帧 ${cost}ms source=${item?.source} ${item?.fileName.orEmpty()}")
            }
            firstFrameShown = true
            videoFrameLive = true
            syncSubtitleLayer()
            firstFrameAt = SystemClock.elapsedRealtime()
            // **用户主动切换的解码方式，首帧真的出来了才算成功**（2026-12-14）。
            // 之前在点击瞬间就弹「已切换成功」，软解实际失败回退后就成了假提示。
            // 现在统一在这里确认：首帧到了 = 切换成功，弹「已切换为 X 解码」。
            // （若软解失败，会走 onPlayerError 自动回退，那里判失败并统一提示。）
            pendingDecodeSwitch?.let { noteDecodeSwitch(it, success = true) }
            // 画面到位这一刻，进度条才落到真实位置。
            //
            // 换片时 [startAt] 把进度条先置成 0，避免「数字已经跳了、画面还是上一集」；
            // 播放器自己其实已经在续播点上（setMediaItem(mediaItem, startMs)），位置靠
            // 200ms 轮询回灌 —— 最快也要一帧之后，用户会看到「0:00 停一下再跳到 12:34」。
            // 在这里补一次，跳变与画面同帧发生，读起来就是「新的一集从上次的位置开始」。
            runCatching { player?.currentPosition }.getOrNull()
                ?.takeIf { it > 0L && it != _positionMs.value }
                ?.let { setPosition(it) }
            // 首帧出来后再自检一次几何：冷启动时 Surface 可能是在宿主还没拿到最终尺寸
            // 的那一帧建出来的，画面会渲染成「左上角一小块」。此时比对 surfaceFrame
            // 就能发现，对得上则什么都不做，不会平白闪一下。
            //
            // **每轮起播只做一次**：重建会重新触发首帧回调，若这里再调度重建，
            // 就变成「重建 → 首帧 → 重建」的无限循环（真机实测 300ms 一次连打 8 次）。
            if (!firstFrameGeomChecked) {
                firstFrameGeomChecked = true
                // Surface 建好之后窗口又变过（竖屏列表点开横屏视频）：SurfaceControl 的
                // 矩形停在旧尺寸上，画面会缩在左上角或只占半边。surfaceFrame 查不出来，
                // 只能拿「首帧时的 View 尺寸」和「Surface 创建时的尺寸」比，不等就强制重建。
                val sv = playerView?.videoSurfaceView as? SurfaceView
                val bornStale = sv != null && surfaceBornW > 0 &&
                    (sv.width != surfaceBornW || sv.height != surfaceBornH)
                if (bornStale) {
                    Log.i(
                        TAG,
                        "Surface 建于 ${surfaceBornW}x${surfaceBornH}，" +
                            "首帧时已是 ${sv?.width}x${sv?.height}：强制重建画面层",
                    )
                }
                playerView?.postDelayed({
                    // 这里**必须在回调时刻重新取一次尺寸**：首帧回调往往比窗口转完早几十毫秒
                    // （真机日志：11:23:04.556 首帧，.563 容器才从 1080x607 变成 1920x1080），
                    // 上面那一次判定量到的还是旧尺寸，被当成"正常"。等 160ms 后宿主已经转完，
                    // 此时再比一次才是真相 —— 不一致就强制重建。
                    val late = playerView?.videoSurfaceView as? SurfaceView
                    val stillStale = late != null && surfaceBornW > 0 &&
                        (late.width != surfaceBornW || late.height != surfaceBornH)
                    if (stillStale && !bornStale) {
                        Log.i(
                            TAG,
                            "Surface 建于 ${surfaceBornW}x${surfaceBornH}，" +
                                "此时已是 ${late?.width}x${late?.height}：补一次强制重建",
                        )
                    }
                    resyncVideoSurfaceIfStale(force = bornStale || stillStale)
                }, 160L)
            }
            // 起播窗口内的 seek（见 seekTo）：画面已经出来了，这时候才重建。
            // 放在首帧之后而不是 seek 那一刻，快进不用多等一轮解码重建。
            if (pendingSeekGeomFix) {
                pendingSeekGeomFix = false
                playerView?.postDelayed({ resyncVideoSurfaceIfStale(force = true) }, 120L)
            }
            // 换字幕 / 开镜像触发的那次重开：**不在这里结束静默窗口**。
            // 首帧只说明画面回来了，定位缓冲与音频重建还在后面；窗口留到
            // 「位置真的开始前进」为止（见位置轮询），那才是用户眼里的"恢复了"。
            val p = player
            // 播放中 seek 也会让渲染器重新吐一次 RenderedFirstFrame。那时缓冲提示
            // 归 BUFFERING / READY 管，这里若照旧收尾，会把「数据还没到、画面还没出来」
            // 的加载圈提前撤掉 —— 用户看到的就是「快进后一片黑，圈也没了」。
            val startupPhase = awaitingPlayStart || _state.value.preparing
            if (!startupPhase) {
                // seek 后的首帧：只做几何自检与截帧，不碰加载状态
                Log.d(TAG, "首帧（seek 后），缓冲状态交给 BUFFERING/READY")
            } else {
                // 首帧已渲染 = 画面真的在屏幕上。此前这里还要等「位置前进」才撤圈，
                // 理由是怕「圈撤了画面还没出」；但那个问题发生在首帧之前（READY 就撤）。
                // 真机连续抓帧看到的是反过来的现象：画面已经出（恐龙在动），圈还压在中央，
                // 实测首帧 1762ms、位置前进 2066ms —— 多转了三百毫秒到几秒。
                // 现在首帧就到了就撤：用户看见画面，圈立刻消失，不用再对着圈看画面。
                // 「位置前进」仍留作兜底：首帧回调丢失时（Surface 复用）由它来收。
                Log.i(
                    TAG,
                    "起播撤圈：首帧已出 playing=${p?.isPlaying} " +
                        "pos=${p?.currentPosition}ms +${SystemClock.elapsedRealtime() - startElapsedRealtime}ms",
                )
                finishStartupWaiting("首帧已出")
            }
            // 续播提示统一由 finishStartupWaiting 发出（见那里），首帧回调丢失时也不会漏
            captureThumbnail()
        }

        /**
         * 音频会话变了（切音轨、重建内核）：LoudnessEnhancer 绑的是旧的 sessionId，
         * 不重建的话音量增强会静默失效 —— 用户只会觉得"开着增强却没效果"。
         */
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            onAudioSessionChanged()
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            // 换字幕重开（soft）时 Media3 会先回调一次 UNKNOWN(0,0) 再报真实尺寸。
            // 若照单全收，播放页的「按视频宽高决定横竖屏」会瞬间变成"尺寸未知 → 跟随设备朝向"，
            // 横屏视频就当场转一次竖屏再转回来 —— 用户看到的是「调个字幕屏幕闪一下方向」。
            // 尺寸未知的回调直接忽略，保留上一次的已知尺寸。
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            // 解码器报的是**编码尺寸**，旋转角单独放在 unappliedRotationDegrees 里。
            // SurfaceView 输出不会替我们转画面，所以竖屏视频（1920×1080 + 旋转 90°）
            // 会一直以「宽 > 高」的形式回调 —— 播放页据此判方向，就成了
            // 「竖屏视频先横屏、再靠别的信号转回竖屏」。
            // 起播前虽然在数据层读过旋转角，但首帧一到这里的原始尺寸又把状态盖掉，
            // 这就是前两轮修了数据层、真机仍然先横的原因。
            val swap = videoSize.unappliedRotationDegrees % 180 != 0
            var displayWidth = if (swap) videoSize.height else videoSize.width
            var displayHeight = if (swap) videoSize.width else videoSize.height
            // 还有一种解码器把旋转做进了 Surface transform：unapplied 是 0，宽高却仍
            // 按编码尺寸报。此时只要「条目在起播前从文件读到的显示尺寸」与回调方向
            // 相反，就以后者为准 —— 那是 MediaMetadataRetriever 根据 ROTATION 算的，
            // 比「解码器报的原始尺寸」更接近屏幕上看到的方向。
            // **只信本地条目的快照；网络条目一律以解码器为准**（2026-12-07 修）。
            //
            // 原实现不区分来源，只要条目快照与回调方向相反就覆盖。但网络条目的
            // width/height 是缩略图抽帧时 rememberSize 写进去的，而抽帧经常读到
            // **旋转前的编码尺寸**（1920x1080）—— 对横屏内容 + 旋转已做进 Surface 的
            // 片源，回调的 displayWidth/Height 本来是对的，却被这个快照盖成反向。
            // 后果：方向判定跟着错，用户点旋转按钮也纠正不回来。
            //
            // 本地条目的快照在扫描时按 MediaStore.ORIENTATION 交换过，可靠，保留纠正。
            // **本地条目一律用扫描时按旋转角校正过的显示尺寸，不被编码尺寸回调盖掉。**
            //
            // 竖屏视频编码 1920x1080 + rotation 90，若解码器把旋转做进 Surface
            // （unappliedRotationDegrees=0），回调就是 1920x1080 —— 一旦拿它覆盖，
            // 正确的 1080x1920 就被改成横屏，触发转屏；下一次回调/看门狗又改回竖屏。
            // 真机实测时序：orient 1080x1920 →（137ms）→ 1920x1080 → 转横 → 0.5s 后转回。
            // 这就是「旋转来回转」和「底栏图标错乱」的根因。
            val item = _state.value.item
            if (item != null && item.source == MediaSource.LOCAL &&
                item.width > 0 && item.height > 0
            ) {
                displayWidth = item.width
                displayHeight = item.height
            }
            Log.i(
                TAG,
                "视频尺寸：回调 ${videoSize.width}x${videoSize.height}" +
                    " rotation=${videoSize.unappliedRotationDegrees} → 显示 ${displayWidth}x$displayHeight",
            )
            val sizeChanged = _state.value.videoWidth != displayWidth ||
                _state.value.videoHeight != displayHeight
            _state.update {
                it.copy(
                    videoWidth = displayWidth,
                    videoHeight = displayHeight,
                )
            }
            // 把真实分辨率记进缩略图缓存：网络视频列目录拿不到宽高，
            // 信息页/详情弹窗此前一直显示「未知」。这份缓存落盘，杀进程后仍有效。
            _state.value.item?.let { item ->
                Thumbnails.rememberSize(app, item, displayWidth, displayHeight)
            }
            // 宽高比更新会改变比例框的测量结果，跟容器尺寸变化同样需要重测一次
            requestVideoRelayout()
            // 真实尺寸落地 = 比例框要换一个比例。**起播这一轮不重建画面层**：
            // 这条 320ms 的强制重建正好落在首帧刚出来的时候（实测起播 980ms，
            // 重建在 1.3s），画面刚亮就换一次 SurfaceControl，看起来就是「圈转完了
            // 又卡好几秒」。起播时比例框与 Surface 是同一轮布局建出来的，不会留在旧比例。
            // 只有「已经在播、尺寸又变了」（切集首帧后换轨、片源动态改分辨率）才补一次，
            // 而且只做**判定式**自检：几何对就不动，别为了"保险"平白黑一帧。
            if (sizeChanged && firstFrameShown) scheduleSurfaceResync(500L, force = false)
            // 黑边高度变了，字幕的底部留白要跟着重算，否则从横屏切竖屏后字幕会掉回黑边里
            applyCaptionStyle()
        }

        override fun onPlayerError(error: PlaybackException) {
            clearBufferingHint()
            // 把 cause 一路挖到底（2026-12-13 排查 m2ts 播放失败用）。
            // 只有 `code=3003 Source error` 时根本看不出是「文件打不开」「seek 越界」
            // 还是「extractor 不认这个容器」—— R8 会把 ExoPlayer 内部的类名混淆掉，
            // logcat 里只剩一串 r8-map-id。这里把 cause 链的类型与 message 全打出来。
            val chain = buildString {
                var c: Throwable? = error.cause
                var depth = 0
                while (c != null && depth < 6) {
                    append(" <- ").append(c.javaClass.name).append(':').append(c.message)
                    c = c.cause
                    depth++
                }
            }
            Log.w(TAG, "onPlayerError: code=${error.errorCode} ${error.message}$chain")
            val item = _state.value.item

            // **挂外挂字幕时出错 → 先把外挂字幕卸掉再重开一次**（2026-12-28 用户反馈
            // 「加载字幕后发现一次无法播放，只出现过一次无法复现、无崩溃日志」）。
            //
            // 外挂字幕是作为 MediaItem.SubtitleConfiguration 塞进同一个媒体的：字幕文件
            // 读坏（编码异常、路径含特殊字符、缓存文件半截）或解析器抛异常时，Media3 会把它
            // 当作整条媒体的致命错误抛上来 —— 视频本身完全没问题却显示「无法播放」。
            // 这种失败是偶发的（跟字幕文件/缓存状态有关，重开一次往往就好），且用户视角
            // 「显字幕把自己弄挂了」最不该是终态：把外挂字幕收掉、保留视频原地重开，
            // 至少保证片子能继续看。只用一次（forcedSubtitleDowngraded），避免来回抖。
            // 只在 **非解码类** 错误上走这条降级：4001~4005 是解码器/渲染层的错，
            // 换字幕根本治不了，先卸字幕重开一次等于把解码失败的白试一遍——
            // 交给下面的「解码类错误 → 自动切换软/硬解」路径处理（那才是正解）。
            if (item != null && forcedSubtitle != null && !subtitleDowngraded &&
                error.errorCode !in DECODE_ERROR_CODES
            ) {
                subtitleDowngraded = true
                Log.w(TAG, "外挂字幕导致播放错误（${error.errorCode}），卸载字幕重开一次")
                forcedSubtitle = null
                forcedSubtitleName = null
                // **连「同目录自动挂载」也一并屏住**（2026-12-28 深度自检）：
                // 只清 forcedSubtitle 时，buildMediaItemWithSubtitles 还会自动挂上
                // 同目录同名外挂字幕（settings.autoLoadSubtitle 默认开）。若出错的
                // 正是这条自动字幕，重开后会再次报同一个错、卡在无法播放。
                // 卸到底（本轮不再挂任何字幕）确保片子能播；用户之后手动选字幕会把
                // subtitleUserDisabled 清回 false（restartWithSubtitle / selectSubtitleTrack）。
                subtitleUserDisabled = true
                _state.update { it.copy(error = null, autoSubtitleName = null) }
                val idx = _state.value.queueIndex
                val pos = positionMs.value
                beginSilentRestart()
                startAt(
                    idx, pos,
                    keepSubtitle = false, soft = true,
                    autoPlay = _state.value.playing,
                    // 传 false：这次重开只为卸字幕，别把 subtitleDowngraded 清掉，
                    // 否则卸了字幕再错又会再卸一次，来回抖动。
                    resetRetry = false,
                )
                return
            }

            // **解码类错误 → 自动改用软件解码重试**（2026-12-13 用户要求：
            // 「m2ts 硬解播放异常，应该自动切换解码方式……不仅仅是这个格式，
            // 这应该是一个通用处理」）。
            //
            // 放在「换数据源策略」「重连网络」之前，因为顺序错了会白跑：
            // 换句柄、换数据源都改变不了「这台设备的硬解器解不出这条视频」，
            // 一次重试要等几十秒，用户看到的只是「重试了一下，还是失败」。
            //
            // 判据用错误码而不是文案：这些是 Media3 里明确表示「解码/渲染这一层」
            // 出问题的码，与网络、文件、容器都无关。
            //   · 4001 DECODING_ERROR        解码器报错
            //   · 4002 DECODER_INIT_FAILED   解码器建不起来（最常见：没这个编码的硬解器）
            //   · 4003 DECODER_QUERY_FAILED  查解码器失败
            //   · 4004 DRM_ERROR             受保护内容解不了
            //   · 4005 VIDEO_OUTPUT_ERROR    画面输出失败（Surface/色彩格式）
            val decodeFailure = error.errorCode in DECODE_ERROR_CODES
            // **当前这条实际用的解码方式**（2026-12-14 重写）。
            // 统一走 effectiveHardwareDecode，与播放器/UI 开关用同一份判定，
            // 避免三处各算各的导致「自动切了但开关没变」「判定不了就空切」。
            val currentlySoftware = !effectiveHardwareDecode()
            if (item != null && decodeFailure) {
                // 规则（用户 2026-12-14 定调）：
                //  · 当前解码方式失败 → 若另一种还没试过，**提示 + 自动切过去**；
                //  · 两种都试过且都失败 → 落到下面报错（「两种都不支持」）。
                // 这样「硬解不支持→软解」和「软解不支持→硬解」对称，
                // 用户手动切到一种解不了的方式时也会自动切回，不再停在「无法打开」。
                val otherTried = if (currentlySoftware) autoHardwareFallbackDone
                                 else autoSoftwareFallbackDone
                if (!otherTried) {
                    val mime = _state.value.videoMimeType
                    if (currentlySoftware) {
                        autoHardwareFallbackDone = true
                        forcingHardwareForCurrent = true
                        forcingSoftwareForCurrent = false
                    } else {
                        autoSoftwareFallbackDone = true
                        forcingSoftwareForCurrent = true
                        forcingHardwareForCurrent = false
                    }
                    forcedSoftwareItemId = item.id
                    // **用户感知统一**（2026-12-14）：
                    //  · 如果这次失败发生在「用户主动点切换」之后（pending 非空），
                    //    用户只需要知道「X 切换失败」——自动回退是后台补救，不必让他知道。
                    //  · 如果是起播/播放中自己失败（pending 为空），那属于「播放异常自动
                    //    切换」，用户要求过要让他知道换了方式，保留原提示。
                    val userRequested = pendingDecodeSwitch
                    if (userRequested != null) {
                        noteDecodeSwitch(targetHardware = userRequested, success = false)
                        Log.i(TAG, "用户请求的解码切换失败（${error.errorCode}），已后台回退，统一提示失败")
                    } else {
                        val note = if (currentlySoftware) {
                            "软件解码失败，已自动切换为硬件解码"
                        } else {
                            DecoderCapability.explain(
                                mime,
                                DecoderCapability.verdictFor(mime).takeIf {
                                    it != DecoderCapability.Verdict.HARDWARE_OK
                                } ?: DecoderCapability.Verdict.HARDWARE_MISSING,
                            ).ifBlank { "硬件解码失败，已自动切换为软件解码" }
                        }
                        Log.i(TAG, "解码失败（${error.errorCode}），自动切换：$note")
                        _state.update { it.copy(decodeFallbackNote = note) }
                    }
                    val idx = _state.value.queueIndex
                    val pos = positionMs.value
                    beginSilentRestart()
                    releasePlayer()
                    if (idx in activeItems.indices) {
                        startAt(idx, pos, keepSubtitle = true, autoPlay = true, resetRetry = false)
                    }
                    return
                }
                // 两种解码都失败：清掉 forcing 标记（别让下一条受影响），落到下面报错。
                Log.w(TAG, "硬解与软解均失败（${error.errorCode}），报错 ${item.fileName}")
                forcingSoftwareForCurrent = false
                forcingHardwareForCurrent = false
                autoSoftwareFallbackDone = false
                autoHardwareFallbackDone = false
            }

            // 本地文件：换下一种数据源策略再试
            if (item != null && item.source == MediaSource.LOCAL && localStrategy < 2) {
                localStrategy++
                startAt(
                    _state.value.queueIndex,
                    positionMs.value,
                    keepSubtitle = true,
                    resetRetry = false,
                )
                return
            }
            // 网络视频（SMB / http 串流）：重建媒体并回到原位置再试一次。
            // HTTP 短链跳转、Wi-Fi 瞬断经常只失败一次；直接弹错误页会让人以为链接失效。
            // 文件确实不在共享里时不重试：再连一次也只会拿到同一个 STATUS_OBJECT_NAME_NOT_FOUND。
            val cause = error.cause ?: error
            val notFound = item?.source == MediaSource.SMB && SmbErrors.isNotFound(cause)
            if (item != null &&
                (item.source == MediaSource.SMB || item.source == MediaSource.STREAM) &&
                !retriedNetwork &&
                !notFound
            ) {
                retriedNetwork = true
                // 重试必须换一条新句柄/连接。坏句柄还留在池里时，直接重开 MediaItem 会
                // 再次 acquire 到同一条死连接，又等满读写超时（几十秒）才报错 ——
                // 这正是「之前播过、退出后再点还是转圈很久」的成因。
                if (item.source == MediaSource.SMB) {
                    playbackKeyOf(item)?.let { SmbHandlePool.invalidate(it) }
                }
                startAt(
                    _state.value.queueIndex,
                    positionMs.value,
                    keepSubtitle = true,
                    resetRetry = false,
                )
                return
            }
            val message = if (item?.source == MediaSource.SMB) {
                if (notFound) "视频文件不存在" else SmbErrors.brief(cause)
            } else {
                playbackErrorMessage(error)
            }
            // **两种解码都失败的文案**（2026-12-14 规则3）。
            // 到这一步说明：解码类错误，且硬解/软解都已经自动试过一遍仍失败。
            // 明确告诉用户「两种都不支持」，而不是含糊的「无法打开」——
            // 用户已无从再切换，这是真正的终态错误。
            val finalMessage = if (decodeFailure) {
                "硬件解码与软件解码均不支持该视频"
            } else {
                message
            }
            // **报错不再从「正在播放」删除该条**（2026-12-14 用户明确纠正）。
            //
            // 原实现：只要是「起播就失败、没出过画面」就从队列摘掉，理由是
            // 「退回列表后正在播放详情仍显示这条打不开的片，和历史对不上」。
            // 但用户实际体验是：切软解报错、网络抖动、格式临时解析失败，
            // 都会把这条从「正在播放」里抹掉 —— 一次偶发错误就丢了用户的队列记录，
            // 且无法恢复（下次只能重新加入）。这比「显示一条打不开的片」糟得多。
            //
            // 现在只有**文件确实不存在/无权限**这类「点之前就知道打不开」的错误
            // 才摘队列（与 PREFLIGHT_ERROR_CODES / Graph.forgetGone 的语义一致）；
            // 解码、格式、网络抖动等错误一律保留记录，让用户能重试或换解码方式。
            val preflight = error.errorCode in PREFLIGHT_ERROR_CODES
            if (item != null && !firstFrameShown && preflight) {
                dropQueueWhere { it.id == item.id }
            }
            // 分类：这几类在**起播前就能确定**（文件没了 / 没权限），按用户要求
            // 必须由列表页弹窗告知，不能让用户先进播放页再看一行黑底白字。
            // 其余（解码器、格式、断流、超时）是加载/播放过程中才暴露的，留在播放页。
            _state.update {
                it.copy(
                    playing = false,
                    buffering = false,
                    preparing = false,
                    error = finalMessage,
                    errorPreflight = preflight,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            refreshSubtitleTracks()
            // **有强制外挂字幕时，把选中项钉在那条轨上**（2026-12-28 用户反馈：
            // 手动选外挂字幕后它进了字幕列表，但选中的还是内嵌 ASS 轨、还得再点一遍）。
            //
            // 原因：`subtitleConfiguration` 给外挂轨也写了 SELECTION_FLAG_DEFAULT，
            // 内嵌 ASS 轨在容器里通常也是 default —— Media3 按轨道顺序选第一条
            // DEFAULT，结果内嵌轨拿走选中态；外挂轨虽然挂着却一条 cue 都不出。
            // 修法：用户本次会话已强制外挂字幕（forcedSubtitle != null）时，
            // 在轨道就绪后直接 override 到那条外挂轨（label = forcedSubtitleName）。
            // 找不到也不报错：说明这次挂载失败，保持原样交给用户手动选。
            if (!forceSelectForcedSubtitle(tracks)) {
                // Media3 只会自动选带 SELECTION_FLAG_DEFAULT 的轨，内嵌字幕多数没有这个
                // 标志，于是"片子里明明有字幕却默认不显示"。在轨道就绪后主动选一条。
                autoSelectSubtitleIfNeeded()
            }
            refreshAudioTracks()
            refreshVideoSize()
            refreshMediaProfile(tracks)
            // **轨道一解析出来就查一次编码兼容性**（2026-13）。
            //
            // 这是对 DoVi「绿屏」唯一可靠的判据：像素采样抓不到它
            // （PixelCopy 从 Surface 拿到的 RGB 是中性灰 R=95 G=95 B=103 —— 
            //  Surface 里的数据其实是对的，是显示管线输出时才错色）。
            // 所以只能按「编码 + 本机 codec 能力」静态判定，一解析到 DoVi 就动手。
            maybeFallbackForUnreliableCodec()
            // 对称：软解模式 + 本机无匹配纯软解器（纪录片常见）→ 主动切硬解。
            // 这样 state/开关按 effectiveHardwareDecode 算出硬解，与实际一致，
            // 不再靠 SoftwareOnlySelector 静默回退 + 事后校正 UI 那套易错机制。
            maybeFallbackForUnsolvableCodec()
        }
    }

    /**
     * 播放页的错误文案：只说要紧的一句。
     *
     * 播放页是黑底中央的一行字，写给"现在要不要换一条"看的，不是给排查问题看的；
     * 详细原因仍会写进 logcat，网络页的测试与诊断也照旧给出完整说明。
     */
    private fun playbackErrorMessage(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            "不支持的格式"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
            "文件已损坏"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
            "没有可用的解码器"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            "视频文件不存在"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
            "没有读取权限"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "网络连接失败"
        else -> "无法播放"
    }

    private fun onPlaybackEnded() {
        recordHistory(force = true)
        val index = _state.value.queueIndex
        // 保险箱 / 回收站等临时播放走 ephemeralItems，不能用 _queue 的长度判断播完
        val size = activeItems.size
        val hasNext = index >= 0 && index < size - 1
        // 播放顺序：0 不连播 / 1 顺序 / 2 列表循环 / 3 单集循环 / 4 随机。
        // 旧版本只有「自动播放下一个」开关，已在 Prefs 里迁移到 0/1，老用户行为不变。
        //
        // 自动连播到下一集时**接着那一集原有的进度**，与手动 next()/playAt() 同一规则。
        // 过去这里用 requestStart 的默认起点 0：下一集从片头重播，更糟的是起播后的
        // 进度轮询会把 0 写回历史，等于把下一集原本记下的进度清掉 —— 用户看到的正是
        // 「自动播下一个，进度没了、还从头开始」。单集循环例外：它就是重播当前这一集。
        fun startNext(nextIndex: Int) {
            val target = activeItems.getOrNull(nextIndex)
            requestStart(nextIndex, target?.let(::resumePositionOf) ?: 0L)
        }
        when (effectivePlayMode()) {
            3 -> requestStart(index, 0L) // 单集循环：从头重播当前这一集
            2 -> if (size > 0) startNext(if (hasNext) index + 1 else 0) else finishQueue()
            4 -> {
                val picked = shuffleDeck.next()
                syncShuffleState()
                // 一轮里的每集都播过一次了：停在最后一帧，不重新开始下一轮
                if (picked != null) startNext(picked) else finishQueue()
            }
            1 -> if (hasNext) startNext(index + 1) else finishQueue()
            else -> finishQueue()
        }
    }

    /**
     * 播完停在结尾：只关掉 playWhenReady，不 stop/release 播放器，画面留在最后一帧。
     * 退出播放页、清队列这些显式操作才走 stopInternal；播完本身绝不主动退出。
     * 媒体键的「播放」会走重启路径，而不是重试已经结束的时间线。
     */
    private fun finishQueue() {
        runCatching { player?.playWhenReady = false }
        // 停在最后一帧也要让用户知道「播完了」，否则和手动暂停看起来一样。
        // [finishNoticeQuietUntil] 窗口内不弹：那是切换镜像 / 重开媒体导致的瞬间播完，
        // 不是用户等到的一轮结束，弹出来只会和镜像提示叠成两条。
        if (SystemClock.elapsedRealtime() > finishNoticeQuietUntil) Notice.info("已播放完毕")
        // 用户开了开关才退出：退出由导航层 popBackStack 完成，这里只发一次性信号。
        // 关着的时候什么都不做，播放器保持原样，画面停在最后一帧。
        //
        // 画中画 / 后台播放时不弹：那时用户正看着小窗（或根本没在看界面），
        // 把播放页 pop 掉会直接关掉小窗，与「播完自动返回上一页」的语义也不是一回事。
        if (settings.exitPlayerWhenDone &&
            !pictureInPicture &&
            !_state.value.backgroundAudio
        ) {
            requestExitPlayer()
        }
        _state.update {
            it.copy(
                playing = false,
                ended = true,
                buffering = false,
                preparing = false,
                shuffleHasNext = false,
            )
        }
    }

    /**
     * 起播前就能确定的 IO 类错误：文件不存在、没有读取权限。
     *
     * 这几种不需要解码就会失败，属于「点之前就知道打不开」，按用户要求走列表页弹窗；
     * 放在播放页反而像闪退（黑屏 → 一行字 → 自己退回）。
     */
    /**
     * 本次播放已经做过一次「解码失败 → 自动软解」。
     *
     * 必须是一次性的：软解也失败时会再次进 onPlayerError，
     * 没有这个标记就会无限「软解↔重建」，看起来像播放页在闪。
     */
    private var autoSoftwareFallbackDone = false

    /**
     * 当前这条片子强制用软解（不动用户的目录偏好）。
     *
     * 由「解码失败自动回退」置位，`startAt` 重建播放器时读它来决定 softwareDecode。
     * 换条目/换目录时清掉，避免影响下一条本来能硬解的片子。
     */
    private var forcingSoftwareForCurrent = false

    /**
     * 当前这条片子强制用硬解（不动用户的目录偏好）。
     *
     * 与 [forcingSoftwareForCurrent] 对称：软解失败时自动切回硬解。
     * 两个 forcing 标记互斥（置一个必清另一个）。
     */
    private var forcingHardwareForCurrent = false

    /** 本次播放是否已经「软解失败 → 自动硬解」走过一次（防止两边来回闪） */
    private var autoHardwareFallbackDone = false

    /** [forcingSoftwareForCurrent] / [forcingHardwareForCurrent] 属于哪一条；换条目时据此清标记 */
    private var forcedSoftwareItemId: String = ""

    /**
     * 用户主动发起的解码切换请求：true=要硬解，false=要软解，null=没有在等切换结果。
     *
     * 2026-12-14「用户感知统一」：切换**成功还是失败只能等实际结果**（首帧到了才算成功，
     * 解码报错才算失败），不能在点击瞬间就弹「已切换成功」。这个 pending 记录
     * 「用户在等哪次切换的结果」，让成功/失败两条路径都从 decodeFallbackNote
     * 弹**同一套文案**（成功「已切换为 X」/ 失败「X 切换失败」），
     * 后台自动回退不单独提示 —— 用户不必知道内部绕了一圈。
     */
    private var pendingDecodeSwitch: Boolean? = null

    /** 把「切换结果」写进统一的顶部卡通道；文案只有成功/失败两种口径 */
    private fun noteDecodeSwitch(targetHardware: Boolean, success: Boolean) {
        val name = if (targetHardware) "硬件解码" else "软件解码"
        val text = if (success) "已切换为$name" else "$name 切换失败"
        Log.i(TAG, "解码切换结果：目标=${if (targetHardware) "硬解" else "软解"} 成功=$success → $text")
        _state.update { it.copy(decodeFallbackNote = text) }
        pendingDecodeSwitch = null
    }

    /** 轨道迟迟没解析出来时，编码兼容性检查的重试计数（最多 3 次） */
    private var codecRecheckCount = 0

    private val PREFLIGHT_ERROR_CODES = setOf(
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    )

    /**
     * 「解码/渲染这一层出问题」的错误码。
     *
     * 命中这些码说明：数据已经读到了、容器也解析对了，卡在把码流转成画面。
     * 换数据源、重连、重试都改变不了结果 —— 唯一有意义的动作是**换解码方式**。
     *
     * 特别注意 4005（VIDEO_OUTPUT_ERROR）：DoVi 在部分机型上不报 4001，
     * 而是「解码器正常、输出画面色彩错」，个别 ROM 会以 4005 冒上来。
     */
    /**
     * 首帧上屏后多久开始做画面健康检测。
     *
     * 太早：Surface 上可能还是上一部的残留帧、或者片头黑场（黑不会被误判，但绿屏检测
     * 需要真的有一帧解码输出）。1.2 秒足够走完「首帧 → 第二帧」，也不会让用户
     * 对着绿屏看太久。
     */
    private val FRAME_HEALTH_DELAY_MS = 1_200L

    private val DECODE_ERROR_CODES = setOf(
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        // 格式超出这台设备的解码能力：4K 10bit / DoVi 在某些机型上就是这个码，
        // 与「没装解码器」是同一件事的两种报法，都必须走软解。
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    )

    /** Media3 解码出真实画面尺寸后上报给界面，用于按视频比例自动决定横竖屏 */
    private fun refreshVideoSize() {
        // 实际尺寸由 onVideoSizeChanged 写入，这里预留给后续重建场景的兜底
    }

    /**
     * 记录当前视频的动态范围与音轨输出方式，展示在「视频详情」里。
     *
     * 两者都取 Media3 提取器解析出的 [Format]，不从文件名或列表项猜：
     *  - 动态范围看 `colorInfo.colorTransfer`：ST2084 是 PQ（HDR10 用的就是它），
     *    HLG 是混合对数伽马。杜比视界单看 mime 就能认出，profile 写在 codecs
     *    （`dvhe.05.06` → 05；05 没有 HDR10 兼容基座，接不支持 DV 的屏幕会偏色）。
     *  - 音频输出方式取决于设备有没有对应的直通能力：能直通就是位流原样交给功放，
     *    否则解成 PCM 再输出。Atmos 的对象音频只有在直通链路上才完整保留。
     */
    private fun refreshMediaProfile(tracks: Tracks) {
        var range = ""
        var audio = ""
        var aFormat: Format? = null
        var vMime = ""
        var vCodecs = ""
        var vDecode = ""
        for (group in tracks.groups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val format = group.getTrackFormat(i)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        range = dynamicRangeOf(format)
                        // 记录视频 MIME + codecs：解码能力判定要用（见 PlayerState.videoMimeType）
                        vMime = format.sampleMimeType ?: ""
                        // codecs 带 profile（hvc1.2.4 / dvhe.08.06），软解判定要按
                        // profile 查解码器，不能只按 mime（否则 8bit 软解器会被误判能解 10bit）
                        vCodecs = format.codecs ?: ""
                        // 与音频输出同一口径的视频解码路径（按当前生效的硬/软偏好推算，
                        // 之后解码器真正初始化时由回调按实际 codec 名校正）。
                        vDecode = runtimeVideoDecoderLabel
                            ?: videoDecoderModeOf(format, _state.value.hardwareDecode)
                        // 一行诊断：DoVi 在 TS 容器里被解成 video/hevc 时，
                        // Media3 侧不会留下任何 DoVi 标记（实测 codecs='hvc1.2.4.H153.90'），
                        // 出问题时这行是唯一能确认「容器丢了 DoVi」的证据。
                        Log.w(
                            TAG,
                            "视频轨 ${format.sampleMimeType} codecs=${format.codecs} " +
                                "colorTx=${format.colorInfo?.colorTransfer}",
                        )
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        aFormat = format
                        audio = audioOutputOf(format)
                    }
                }
            }
        }
        lastAudioFormat = aFormat
        val current = _state.value
        if (current.dynamicRange == range && current.audioOutput == audio &&
            current.videoMimeType == vMime && current.videoCodecs == vCodecs &&
            current.videoDecode == vDecode
        ) {
            return
        }
        _state.update {
            it.copy(
                dynamicRange = range, audioOutput = audio,
                videoMimeType = vMime, videoCodecs = vCodecs,
                videoDecode = vDecode,
            )
        }
        if (range.isNotBlank() || audio.isNotBlank() || vDecode.isNotBlank()) {
            Log.d(TAG, "媒体档案: 画面=$range 视频解码=$vDecode 声音=$audio")
        }
    }

    private fun dynamicRangeOf(format: Format): String {
        if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) {
            // codecs 形如 `dvhe.08.06`：第二段是 profile，去掉前导零显示成 P8。
            // 直接写 "08" 用户看不懂；P8 是「HDR10 兼容基座 + 动态元数据」那一档，
            // 不支持 DV 的屏幕也能退化成 HDR10 正常显示。
            val profile = format.codecs
                ?.split('.')
                ?.getOrNull(1)
                ?.trimStart('0')
                ?.ifBlank { "8" }
            return if (profile.isNullOrBlank()) "杜比视界" else "杜比视界 P$profile"
        }
        return when (format.colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            null -> ""
            else -> "SDR"
        }
    }

    /**
     * 视频解码路径（2026-12-15 收敛为两态）：只区分「硬件解码 / 软件解码」。
     *
     * 用户选的「硬件解码 / 软件解码」是偏好，不等于实际结果：硬件偏好下设备没有
     * 对应硬解器时会落到系统软解器；软解模式下 `AppRenderersFactory` 会把 FFmpeg
     * 视频渲染器排到系统渲染器之前（前提是 native 支持 HEVC 且认得该 mime）。
     * 两者都归为「软件解码」，不再细分系统软解与 FFmpeg。
     */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun videoDecoderModeOf(format: Format, hardware: Boolean): String {
        val mime = format.sampleMimeType ?: return ""
        val cacheKey = (if (hardware) "hw|" else "sw|") + mime
        videoDecoderModes[cacheKey]?.let { return it }
        val mode = runCatching {
            // 软解模式下 FFmpeg 排在系统渲染器之前，命中即由它解（统一记为软件解码）
            if (!hardware && ffmpegVideoHandles(format)) return@runCatching "软件解码"
            val all = androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                .getDecoderInfos(mime, false, false)
            // AppRenderersFactory.SoftwareOnlySelector：只留 softwareOnly，全无则回退默认候选
            val candidates = if (!hardware) all.filter { it.softwareOnly }.ifEmpty { all } else all
            val chosen = candidates.firstOrNull()
            when {
                chosen == null -> if (ffmpegVideoHandles(format)) "软件解码" else ""
                chosen.softwareOnly -> "软件解码"
                else -> "硬件解码"
            }
        }.getOrDefault("")
        if (mode.isNotBlank()) videoDecoderModes[cacheKey] = mode
        return mode
    }

    /** FFmpeg 视频渲染器是否真的能接这条视频：与 AppRenderersFactory 的挂载条件保持一致。 */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ffmpegVideoHandles(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        return runCatching {
            androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable() &&
                androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_H265) &&
                androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(mime)
        }.getOrDefault(false)
    }

    /**
     * 按解码器初始化回调里的实际 codec 名归类为「硬件解码 / 软件解码」。
     *
     * 优先在系统解码器表里按名字找 `softwareOnly`；查不到（例如 FFmpeg 渲染器或
     * 名字不在默认候选里）时按 FFmpeg 关键字与系统软件解码器命名规则兜底。
     */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun videoDecoderLabelOf(decoderName: String, mime: String): String {
        if (decoderName.contains("ffmpeg", ignoreCase = true)) return "软件解码"
        if (mime.isNotBlank()) {
            val hit = runCatching {
                androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mime, false, false)
            }.getOrNull().orEmpty().firstOrNull { it.name == decoderName }
            if (hit != null) return if (hit.softwareOnly) "软件解码" else "硬件解码"
        }
        val lower = decoderName.lowercase()
        val looksSoftware = lower.startsWith("c2.android.") ||
            lower.startsWith("c2.google.") ||
            lower.startsWith("omx.google.") ||
            lower.contains(".sw.")
        return if (looksSoftware) "软件解码" else "硬件解码"
    }

    /** 视频解码路径推算缓存：`hardware|mime` → 两态文案（轨道多次回调不重复查解码器表）。 */
    private val videoDecoderModes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 解码器初始化回调给出的实际结果（按真实 codec 名归类）。
     *
     * 轨道解析可能晚于解码器初始化、也可能在播放中再次回调；有实际结果时优先于
     * [videoDecoderModeOf] 的推算，避免详情面板被推算值覆盖。换片/重建播放器时清空。
     */
    @Volatile
    private var runtimeVideoDecoderLabel: String? = null

    /** 解码器初始化回调：以实际 codec 名覆盖推算值，保证面板显示与真实解码器一致。 */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private val decoderInitListener = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onAudioDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            val mime = lastAudioFormat?.sampleMimeType.orEmpty()
            val label = audioDecoderLabelOf(decoderName, mime)
            runtimeAudioDecoderLabel = label
            Log.i(TAG, "音频解码器 name=$decoderName mime=$mime → $label")
            lastAudioFormat?.let { format ->
                val output = audioOutputOf(format)
                _state.update {
                    if (it.audioOutput == output) it else it.copy(audioOutput = output)
                }
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            val label = videoDecoderLabelOf(decoderName, _state.value.videoMimeType)
            runtimeVideoDecoderLabel = label
            Log.i(TAG, "视频解码器 name=$decoderName → $label")
            _state.update { if (it.videoDecode == label) it else it.copy(videoDecode = label) }
        }
    }

    /**
     * 音频解码路径推算缓存：`mime|codecs` → 三态文案。
     * 带上 codecs 是因为同一 MIME 的不同 profile（如 AAC LC / HE-AAC）可能落到不同解码器。
     * 真正显示时优先用解码器初始化回调给出的实际名称（见 [runtimeAudioDecoderLabel]）。
     */
    private val audioDecoderModes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 当前选中的音频 Format，供解码器初始化回调重算「声音」一行。 */
    @Volatile
    private var lastAudioFormat: Format? = null

    /**
     * 音频解码器初始化回调给出的实际结果。
     *
     * 旧实现只按 MIME 查系统解码器表：AAC 在 Android 上几乎都返回
     * `c2.android.aac.decoder`（softwareOnly=true），于是显示「系统软件解码」——
     * 这与真机实际一致，但无法覆盖 HE-AAC 落到 FFmpeg、或厂商硬解 AAC 的情况。
     * 现在同视频一样改用实际 codec 名归类，推算只作回调前的兜底。
     */
    @Volatile
    private var runtimeAudioDecoderLabel: String? = null

    /**
     * 音轨实际走的是硬件解码器还是软件解码器。
     *
     * 旧实现把「没有直通能力」一律写成「软件解码」（2026-12-15 用户指出「音频解码
     * 一律显示为软解」）：手机外放没有位流直通能力，于是 AAC / MP3 这些由厂商硬解器
     * 承担的音轨也被标成软解。实际选择顺序与 ExoPlayer 渲染器顺序一致（见
     * `DefaultRenderersFactory` + `AppRenderersFactory`）：
     *   1. 系统 `MediaCodecAudioRenderer` 用 `MediaCodecSelector.DEFAULT` 取首个解码器，
     *      `softwareOnly == false` 的是硬解（厂商编解码器）；
     *   2. 系统没有该编码的解码器时，才落到 `EXTENSION_RENDERER_MODE_ON` 末尾的 FFmpeg 音频渲染器。
     */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun audioDecoderModeOf(mime: String, codecs: String): String =
        audioDecoderModes.getOrPut("$mime|$codecs") {
        val system = runCatching {
            androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                .getDecoderInfos(mime, false, false)
        }.getOrNull().orEmpty()
        val first = system.firstOrNull()
        // 三态文案把「解码器归谁」写清楚（2026-12-15 用户定稿）：
        //  · 系统硬解器（厂商 MediaCodec，softwareOnly=false）→「系统硬件解码」；
        //  · 系统软解器（AAC/MP3 在 Android 上基本都是 c2.android.aac.decoder 这类
        //    softwareOnly=true 的系统解码器，厂商不提供硬件 AAC 解码器）→「系统软件解码」；
        //  · 系统没有该编码的解码器，EXTENSION_RENDERER_MODE_ON 落到 FFmpeg 音频渲染器
        //    →「FFmpeg软件解码」。
        // 只写「软件解码」会让人分不清是系统自带的解码器还是应用内置 FFmpeg。
        val mode = when {
            first != null && !first.softwareOnly -> "系统硬件解码"
            first != null -> "系统软件解码"
            else -> "FFmpeg软件解码"
        }
        Log.i(
            TAG,
            "音频解码器推算 mime=$mime codecs=$codecs → ${first?.name ?: "FFmpeg"} " +
                "softwareOnly=${first?.softwareOnly} label=$mode",
        )
        mode
    }

    /** 按实际音频解码器名称归类（与视频同一套三态口径）。 */
    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun audioDecoderLabelOf(decoderName: String, mime: String): String {
        if (decoderName.contains("ffmpeg", ignoreCase = true)) return "FFmpeg软件解码"
        if (mime.isNotBlank()) {
            val hit = runCatching {
                androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mime, false, false)
            }.getOrNull().orEmpty().firstOrNull { it.name == decoderName }
            if (hit != null) return if (hit.softwareOnly) "系统软件解码" else "系统硬件解码"
        }
        val lower = decoderName.lowercase()
        val looksSoftware = lower.startsWith("c2.android.") ||
            lower.startsWith("c2.google.") ||
            lower.startsWith("omx.google.") ||
            lower.contains(".sw.")
        return if (looksSoftware) "系统软件解码" else "系统硬件解码"
    }

    private fun audioOutputOf(format: Format): String {
        val label = audioCodecLabel(format)
        if (label.isBlank()) return ""
        // PCM 轨不需要解码器：输出端拿到的是原始采样，不该被标成「软件解码」。
        // 写「PCM直出」而不是「直接输出」，与下方「位流直通」区分：两者都跳过解码，
        // 但前者是未压缩 PCM 直接给音频输出端，后者是压缩位流原样交给 HDMI 功放。
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW) return "$label · PCM直出"
        val encoding = when (format.sampleMimeType) {
            MimeTypes.AUDIO_AC3 -> C.ENCODING_AC3
            MimeTypes.AUDIO_E_AC3 -> C.ENCODING_E_AC3
            MimeTypes.AUDIO_E_AC3_JOC -> C.ENCODING_E_AC3_JOC
            MimeTypes.AUDIO_DTS -> C.ENCODING_DTS
            MimeTypes.AUDIO_DTS_HD -> C.ENCODING_DTS_HD
            MimeTypes.AUDIO_TRUEHD -> C.ENCODING_DOLBY_TRUEHD
            MimeTypes.AUDIO_AC4 -> C.ENCODING_AC4
            else -> -1
        }
        // 「位流直通」= 压缩位流原样交给 HDMI/功放，不做解码；否则按实际选中的解码器
        // 显示系统硬解 / 系统软解 / FFmpeg 软解。
        val mode = if (encoding >= 0 && audioCapabilities?.supportsEncoding(encoding) == true) {
            "位流直通"
        } else {
            runtimeAudioDecoderLabel
                ?: audioDecoderModeOf(
                    format.sampleMimeType.orEmpty(),
                    format.codecs.orEmpty(),
                )
        }
        return "$label · $mode"
    }

    /**
     * 起播前就先确定一个时长，避免控制条左右两端一段时间内都是 00:00 / --:--。
     *
     * 依次取：列表项自带（本地由 MediaStore 扫描带出）→ 抽帧时落盘的 `.dur` 缓存 →
     * 历史记录里的总时长。三者都是本地读取，不做网络探测，不会和首帧抢带宽。
     * 播放内核真正解析出长度后会覆盖它。
     */
    private fun seededDuration(item: VideoItem): Long {
        if (item.durationMs > 0L) return item.durationMs
        if (::app.isInitialized) {
            val cached = runCatching { Thumbnails.cachedDuration(app, item) }.getOrDefault(0L)
            if (cached > 0L) return cached
        }
        if (item.id.startsWith(PlaybackProgressRepo.VAULT_PREFIX)) {
            return progressRepo?.durationOf(item.id) ?: 0L
        }
        return historyRepo?.historyDuration(item.id, item.source) ?: 0L
    }

    /**
     * 记住「最近播放的是哪一条」，供列表页给这条视频和它所在的各层级目录上色。
     *
     * 与观看历史是两件事：历史是明细，这里只是一个指针。写入前比对一次，
     * 同一集反复起播（换字幕会重走 startAt）不会反复落盘。
     */
    private fun recordLastPlayed(item: VideoItem) {
        val path = item.localPath ?: item.uri
        // 本地与远程各存一份：看了网络视频不该把本地列表的高亮顶掉，反之亦然。
        val remote = item.source != MediaSource.LOCAL
        val same = if (remote) {
            settings.lastRemotePlayedId == item.id && settings.lastRemotePlayedPath == path
        } else {
            settings.lastLocalPlayedId == item.id && settings.lastLocalPlayedPath == path
        }
        if (same) return
        settings = if (remote) {
            settings.copy(lastRemotePlayedId = item.id, lastRemotePlayedPath = path)
        } else {
            settings.copy(lastLocalPlayedId = item.id, lastLocalPlayedPath = path)
        }
        scope.launch { runCatching { settingsRepo?.setLastPlayed(item.id, path, remote) } }
    }

    private fun recordHistory(force: Boolean) {
        val s = _state.value
        val item = s.item ?: return
        // **换片窗口内不记录**：`_state.item` 换成新条目之后、播放器真正 setMediaItem
        // 之前有几十毫秒，此刻 `player.currentPosition` 还是**上一条**的位置。
        // 这段时间若有轮询（30 秒一次，撞上概率不低）走进来，就会把上一条的位置
        // 写到新条目的名下 —— 用户看到的是「点上一个之后，回上一集却又从半路开始」
        // （因为那一集被写进了上一集的进度）。宁可漏记一次，也不能错记。
        if (switchingItem) return
        // 无痕播放：只停止新增记录，已有历史一条都不动。
        // 闸门放在最前面，暂停 / 切后台 / 退出播放页 / 换片所有入口都从这里过，不会漏。
        if (settings.incognito) return
        // **临时播放不写历史**（回收站、保险箱、外部应用「用本软件打开」都是这一档）。
        //
        // 这里以前只挡了队列落盘（persistQueue 里的 ephemeralQueue 早退），
        // 历史这条路根本没检查 ephemeralQueue —— 于是外部播放虽然不占「正在播放」，
        // 播过的片却照样进了历史纪录。用户说的「外部播放不要留历史记录」就是它。
        if (ephemeralQueue) return
        // 用户刚清掉这一条的进度：队列里的残留轮询不能再把它写回来。
        if (item.id in clearedProgressIds) return
        // 已经被从队列里摘掉的条目不要再回写历史。
        // 删除视频时顺序是「摘队列 → 清历史」：摘队列会触发 stopInternal，那里的
        // recordHistory(force) 是异步的 —— 少了这道闸，它会在清理之后把刚删掉的
        // 那一条重新写回去，表现就是「删了视频，历史里还在」。
        if (_queue.value.none { it.id == item.id }) return
        // 直接读播放器：进度 flow 每 200ms 才更新一次，短视频或刚起播就退出时
        // 它可能还停在 0，明明播了几秒却因为「position < 门槛」被丢掉。
        val livePosition = (runCatching { player?.currentPosition }.getOrNull() ?: 0L).coerceAtLeast(0L)
        val position = maxOf(positionMs.value, livePosition)
        // 原来要求播满 3 秒才写，几秒的短片永远进不了历史。只要真的出过画面
        // （≥300ms）就算看过；想避免误触的话，真正该挡的是「一点就退」而不是短片。
        if (position < 300L) return
        val duration = if (s.durationMs > 0L) s.durationMs else item.durationMs
        if (!force && position <= 0L) return

        // 保险箱：进度照记（否则每次都要从头看），但只写进独立的进度表。
        // 历史记录页读的是 history.json，这里根本不往那个文件写 ——
        // 「保险箱视频出现在历史里」在数据层就不可能发生，不靠界面记得过滤。
        if (item.id.startsWith(PlaybackProgressRepo.VAULT_PREFIX)) {
            val repo = progressRepo ?: return
            scope.launch {
                runCatching { repo.record(item.id, position, duration, force) }
                    .onFailure { Log.w(TAG, "保险箱播放进度保存失败", it) }
            }
            return
        }
        val repo = historyRepo ?: return
        scope.launch {
            // 本地文件已经不在原处（删进回收站、加密进保险箱、在系统相册里删掉）就不要再记。
            // 播放器在文件消失后仍持有这一条，30 秒一次的进度轮询会把它重新写回历史 ——
            // 表现就是"历史页刚清掉，过一会儿它又冒出来了"。
            val gone = withContext(Dispatchers.IO) {
                item.source == MediaSource.LOCAL &&
                    item.localPath?.let { !File(it).exists() } == true
            }
            if (gone) return@launch
            // 进度写不进去就记不上，用户看到的是「看完一集，回来还是从头开始」。
            // 播放中每 30 秒轮询一次，失败了会持续静默，所以至少留一条日志。
            runCatching { repo.record(item, position, duration, force) }
                .onFailure { Log.w(TAG, "历史记录保存失败：${item.title}", it) }
        }
    }

    /**
     * @param pause 是否立刻暂停。退出播放页做淡出动画时传 false：让最后一帧继续播放，
     *   避免"冻结画面淡出"和中央播放键突然闪现；页面真正 dispose 时再按默认值暂停。
     */
    fun onScreenLeave(pause: Boolean = true) {
        recordHistory(force = true)
        if (!pause) return
        // 后台音频 / 画中画模式下离开播放页 / 退到后台都不能暂停
        if (_state.value.backgroundAudio || pictureInPicture) return
        // 不判 isPlaying：缓冲、seek 之后、刚起播这几瞬间 isPlaying 都是 false，
        // 用 if (isPlaying) 会漏掉暂停 —— 日志里就是"退出播放页回到列表，声音还在播"。
        // 直接清掉 playWhenReady 再 pause，任何状态下都能停下来。
        runCatching {
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
        }
        // 投屏中按 Home 退后台：本机占位播放器静默暂停即可，绝不能把 state.playing 置 false ——
        // 投屏态的 playing 表示电视正在播，置 false 会让回前台后的控制页显示「已暂停」。
        if (isCastingOrConnecting()) return
        autoPausedAt = SystemClock.elapsedRealtime()
        _state.update { it.copy(playing = false) }
    }
}

/**
 * 随机播放一轮的确定性顺序。
 *
 * 一轮开始就把全部下标洗成一条固定顺序，当前集固定排在首位；
 * 「下一个 / 上一个」只移动游标，绝不重新洗牌，也绝不把已经走过的集数重新放回。
 * 这样「上一曲 / 下一曲」始终与本轮实际播放顺序一致，也不会出现
 * 「洗牌袋与历史栈不同步导致播完一个就完毕或一直循环」。
 */
internal class ShuffleDeck {
    private var order: List<Int> = emptyList()
    private var cursor: Int = -1
    private var size: Int = 0

    fun reset(queueSize: Int, currentIndex: Int) {
        size = queueSize
        if (queueSize <= 0 || currentIndex !in 0 until queueSize) {
            order = emptyList()
            cursor = -1
            return
        }
        val rest = (0 until queueSize).filter { it != currentIndex }.shuffled(kotlin.random.Random)
        order = listOf(currentIndex) + rest
        cursor = 0
    }

    /**
     * 起播对齐：
     *  - 正常由 next() / previous() 推进到当前游标指向的视频：保持本轮顺序与游标，不重洗；
     *  - 用户在列表里点播了本轮其它位置（或队列变了）：以点播的这一集为首重开新一轮，
     *    其余全部重新随机排在后面，保证这一轮能放完所有视频，不会因为点到的视频
     *    恰好排在旧顺序末尾而「放几个就结束」。
     */
    fun ensure(queueSize: Int, currentIndex: Int): Boolean {
        if (queueSize <= 0 || currentIndex !in 0 until queueSize ||
            size != queueSize || currentIndex != order.getOrNull(cursor)
        ) {
            reset(queueSize, currentIndex)
            return true
        }
        return false
    }

    val roundSize: Int get() = size
    val currentIndex: Int get() = order.getOrNull(cursor) ?: -1
    val hasPrevious: Boolean get() = cursor > 0
    val hasNext: Boolean get() = cursor >= 0 && cursor < order.lastIndex
    val remaining: Int get() = if (cursor < 0) 0 else (order.lastIndex - cursor).coerceAtLeast(0)

    fun next(): Int? {
        if (!hasNext) return null
        cursor++
        return order[cursor]
    }

    fun previous(): Int? {
        if (!hasPrevious) return null
        cursor--
        return order[cursor]
    }

    fun clear() {
        order = emptyList()
        cursor = -1
        size = 0
    }
}
