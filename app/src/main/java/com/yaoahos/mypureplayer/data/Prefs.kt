package com.yaoahos.mypureplayer.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** 主题色调节倍率范围：1f 为原样，0.5f 减半，1.5f 增半 */
const val ACCENT_ADJUST_MIN = 0.5f
const val ACCENT_ADJUST_MAX = 1.5f

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    // 配置文件损坏时必须能自愈。没有这个 handler，DataStore 会抛 CorruptionException
    // 给每一个 collect 点（根 Composable 的 collectAsStateWithLifecycle 就在其中），
    // 表现是「每次冷启动必崩」，而用户唯一的自救手段是清应用数据 —— 顺带丢掉
    // 历史、播放列表、回收站索引。这里用空配置顶替并让 DataStore 重建文件。
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * 「新」角标的三种整体状态，落在 [AppSettings.newBadgeSince] 这一个 Long 上。
 *
 * 正常值是时间戳：只有比它更新的文件才算新（「全部清除」就是把它推到此刻）。
 * 用户要的是「能选，不是只能清」，所以另给两个哨兵值，避免再加一个设置字段
 * ——已经有 [ConfigBackup.BackupSettings] 与旧备份文件要兼容，字段越少越稳。
 */
object NewBadge {
    /** 全部视为「新」：不看文件时间，所有未看过的视频都标记 */
    const val ALL_NEW = -1L

    /** 全部不视为「新」：时间戳正常值够不到的上界，等价于「此刻之后全都不新」 */
    const val NONE = Long.MAX_VALUE
}

/** 播放顺序：0 不连播 / 1 顺序 / 2 列表循环 / 3 单集循环 / 4 随机 */
object PlayModes {    const val NO_AUTO = 0
    const val SEQUENCE = 1
    const val LOOP_ALL = 2
    const val LOOP_ONE = 3
    const val SHUFFLE = 4

    fun label(mode: Int): String = when (mode) {
        NO_AUTO -> "播完暂停"
        LOOP_ALL -> "列表循环"
        LOOP_ONE -> "单集循环"
        SHUFFLE -> "随机播放"
        else -> "顺序播放"
    }

    fun description(mode: Int): String = when (mode) {
        NO_AUTO -> "每个视频播完就暂停"
        LOOP_ALL -> "播完最后一集回到第一集"
        LOOP_ONE -> "反复播放当前这一集"
        SHUFFLE -> "每集随机播放且不重复，全部播完暂停"
        else -> "依次播放，最后一集播完暂停"
    }
}

/**
 * 字幕外观的默认值：标准字号 / 白字 / 描边。
 *
 * 运行时缺省、DataStore 读取缺省、备份结构缺省必须同值，否则冷启动与恢复备份
 * 会得到两套「默认」。播放页里临时调的三项只作用于本轮播放，不改这里的默认值。
 */
object SubtitleDefaults {
    const val SIZE = 1 // 标准
    const val COLOR = 0 // 白
    const val EDGE = 1 // 描边
    /** 图形字幕默认亮度：50% 提亮（旧版 0 在暗场景下过暗，40% 仍偏保守） */
    const val BITMAP_BRIGHTNESS = 50
}

/**
 * 排列与排序的默认值。
 *
 * 开关「排列与排序应用到所有层级」重新开启时会先把全部页面的排列与排序重置为这里，
 * 再让之后的调整对各层级统一生效。各字段必须与 [AppSettings] 的缺省值、DataStore
 * 读取缺省、[ConfigBackup.BackupSettings] 缺省保持一致。
 */
object LayoutDefaults {
    const val NETWORK_GRID = true
    const val NETWORK_SORT = "NAME"
    const val NETWORK_ASCENDING = true
    const val SMB_GRID = true
    const val SMB_SORT = "NAME"
    const val SMB_ASCENDING = true
    const val LOCAL_GRID = true
    const val LOCAL_SORT = "DATE"
    const val LOCAL_ASCENDING = false
    const val LOCAL_BROWSE_MODE = 1
    const val TRASH_GRID = true
    const val TRASH_SORT = "DATE"
    const val TRASH_ASCENDING = false
    const val VAULT_GRID = true
    const val VAULT_SORT = "DATE"
    const val VAULT_ASCENDING = false
    const val HISTORY_GRID = false
    const val HISTORY_SORT = "DATE"
    const val HISTORY_ASCENDING = false
    const val PLAYLIST_GRID = false
    const val PLAYLIST_SORT = "DATE"
    const val PLAYLIST_ASCENDING = true
}

/** 设置项（只保留视频播放用得上的，音频/高级项一律不做） */
data class AppSettings(
    val darkMode: Int = 0, // 0 跟随系统 / 1 浅色 / 2 深色
    /**
     * 动态取色默认关闭：壁纸给的主色色相/饱和度不可控，玻璃面会随之漂移。
     * 默认使用固定配色 [themePalette]，需要跟壁纸时再在设置里打开。
     */
    val dynamicColor: Boolean = false,
    /** 固定主题色（见 ui.theme.ThemePalette），动态取色开启时被忽略 */
    val themePalette: String = "blue",
    /** 主题色调节：只改主题色，不改页面底色；关闭时倍率不生效 */
    val accentAdjustEnabled: Boolean = false,
    val accentSaturation: Float = 1f,
    val accentBrightness: Float = 1f,
    val autoLoadSubtitle: Boolean = true,
    val hardwareDecode: Boolean = true,
    /**
     * 缩略图总开关（2026-12-12 用户要求）。
     *
     * 关闭时：清空所有缩略图缓存、取消全部出图后台任务、后续浏览不再抽帧，
     * 本地视频一律退回系统缩略图（`loadThumbnail` 那条 path）。
     *
     * 为什么要这个开关：网络抽帧本身就是「用带宽换观感」——
     * 一屏 28 集要读上百 MB，2.4G 链路上还会挤到浏览和播放。
     * 有人只想要个能认片的图标，不该被强迫付这份带宽。
     */
    val thumbnails: Boolean = true,
    val autoPlayNext: Boolean = true,
    /**
     * 播放顺序：0 不连播 / 1 顺序播放 / 2 列表循环 / 3 单集循环 / 4 随机播放。
     *
     * 旧版本只有 autoPlayNext 一个开关，默认 true 对应「顺序播放」（最后一集停下），
     * false 对应「不连播」，首次读取时按旧键迁移，老用户行为不变。
     */
    val playMode: Int = 1,
    /**
     * 播完是否退出播放页。默认关闭：停在最后一帧的暂停界面，便于回看片尾/字幕。
     * 打开后，播完暂停、顺序播完、随机一轮播完都会自动返回进入播放页前的页面。
     */
    val exitPlayerWhenDone: Boolean = false,
    val resumePlayback: Boolean = true,
    /**
     * 无痕播放：开启后不再写新的观看历史与播放进度，已有记录保留不动。
     *
     * 只是「不记新的」，不做任何删除 —— 用户想清空历史有独立的删除入口，
     * 一个开关顺手抹掉记录会让人措手不及。
     */
    val incognito: Boolean = false,
    /** 启动时检查更新（默认开启：只在发现新版本时弹窗，平时静默） */
    val autoCheckUpdate: Boolean = true,
    /** 更新渠道：默认 Gitee（国内直连），可切换 GitCode / GitHub，失败自动回退 */
    val updateChannel: String = "gitee",
    /** 上次自动检查更新的时间，用于节流 */
    val lastUpdateCheck: Long = 0L,
    /** 播放中回到桌面 / 切任务时自动开启小窗 */
    val pipOnHome: Boolean = true,
    /** 网络位置页的排列与排序（持久化，冷启动后保持） */
    val networkGrid: Boolean = true,
    val networkSort: String = "NAME",
    val networkAscending: Boolean = true,
    /** SMB 浏览页的排列与排序（持久化，冷启动后保持） */
    val smbBrowserGrid: Boolean = true,
    val smbBrowserSort: String = "NAME",
    val smbBrowserAscending: Boolean = true,
    /** 本地视频页的排列与排序、浏览方式（持久化，退出重进 / 冷启动后保持） */
    val localGrid: Boolean = true,
    val localSort: String = "DATE",
    val localAscending: Boolean = false,
    val localBrowseMode: Int = 1,
    /** 回收站的排列与排序（持久化） */
    val trashGrid: Boolean = true,
    val trashSort: String = "DATE",
    val trashAscending: Boolean = false,
    /** 保险箱的排列与排序（持久化） */
    val vaultGrid: Boolean = true,
    val vaultSort: String = "DATE",
    val vaultAscending: Boolean = false,
    /** 历史记录的排列方式（持久化；排序方向固定"最近播放优先"，由 SortKey.DATE 表达） */
    val historyGrid: Boolean = false,
    val historySort: String = "DATE",
    val historyAscending: Boolean = false,
    /** 播放列表详情页的排列方式（持久化；列表顺序本身另存于播放列表数据） */
    val playlistGrid: Boolean = false,
    /** 播放列表详情页的排序键；与其它列表页同一套 [SortKey] 名字 */
    val playlistSort: String = "DATE",
    val playlistAscending: Boolean = true,
    /**
     * 回收站自动清理。
     *
     * 双条件同时成立才动手：单条超过 [trashRetentionDays] 天 **并且** 回收站总量
     * 超过阈值。只看天数会让小回收站也被莫名清空，只看体量会让几百 MB 的老视频
     * 永远占着地方。
     */
    val trashAutoClean: Boolean = true,
    /** 自动清理的保留天数：30 / 60 / 90 */
    val trashRetentionDays: Int = 30,
    /**
     * 字幕外观与位置，四档各自独立。
     *
     * 原来这些写死在 Playback.ensurePlayer 里（白字 + 细描边 + 默认底部留白），
     * 用户换了设备、片源字号不一致时无从调整。现在开放四项最小够用的设置，
     * 值域收在固定档位上：档位比连续滑杆更好点中，也便于备份文件保持稳定。
     */
    val subtitleSize: Int = SubtitleDefaults.SIZE, // 0 小 / 1 标准 / 2 大 / 3 特大
    val subtitleColor: Int = SubtitleDefaults.COLOR, // 0 白 / 1 黄 / 2 青 / 3 绿
    val subtitleEdge: Int = SubtitleDefaults.EDGE, // 0 无 / 1 描边 / 2 阴影
    /**
     * 字幕位置：把「默认位置 → 画面顶部」和「默认位置 → 画面底部」各自等分 100 档。
     *
     * 0 = 默认位置，+100 = 贴顶，-100 = 贴底，中间按比例插值。
     *
     * 刻意不用「相对默认位置的物理位移」：位移量固定时，画面有没有黑边、片子是
     * 16:9 还是 4:3，能挪多少完全不一样 —— 在一种片源上调到 0 就已经贴顶，
     * 换一种还能再往上走一半，用户看到的边界就"不够极限"。
     * 按剩余行程等分之后，±100 在任何片源、任何屏幕上都是真正的两端，
     * 也不存在"最后十几档按了没反应"的死区。
     */
    val subtitleLiftPct: Float = 0f,
    /**
     * 图形字幕（PGS / VobSub / DVB）亮度增强档位：0 = 原样，100 = 最大提亮。
     * 位图像素是 8-bit 固定颜色：纯白（255）已到上限，提亮作用于偏灰的字面与
     * 抗锯齿灰边；只做 ColorMatrix 增益/偏移，不加描边或柔光。默认给一档基础提亮。
     */
    val subtitleBitmapBrightness: Int = SubtitleDefaults.BITMAP_BRIGHTNESS,
    /**
     * 「新」角标的判定基线（毫秒时间戳）。
     *
     * 0 表示从未重置：角标按「7 天内修改过」判断。用户点过「重置新标识」后
     * 这里被写成当时的时间，于是此后只有比它更新的文件才算新 —— 这就是「清零」，
     * 不需要去改文件时间，也不会误伤真正的新片。
     *
     * 另有两个哨兵值见 [NewBadge]：ALL_NEW 让全部视频重新带上角标，NONE 让全部不显示。
     */
    val newBadgeSince: Long = 0L,
    /**
     * 最近一次点「全部恢复」的时刻（毫秒）。
     *
     * [newBadgeSince] 的 ALL_NEW 哨兵只说了「全都算新」，没有说「从哪一刻开始算」。
     * 少了这个时刻，点过一次「全部恢复」之后角标就永远是「新」—— 用户播过的视频
     * 返回列表还挂着标识，看起来像播放没生效。这里记下恢复时刻，之后播过的
     * （历史里的更新时间晚于它）才逐个摘掉，恢复那一刻之前看过的不受影响。
     */
    val newBadgeResetAt: Long = 0L,
    /**
     * 最近一次播放的条目，本地与远程（网络/串流）**各存一份**。
     *
     * 以前只有一个全局值：看了个网络视频，本地列表里的高亮就被顶掉了，
     * 反过来也一样 —— 两个标签页各自"上次看到哪儿"根本不能同时成立。
     * 现在按来源分开记，互不影响。
     *
     * 只存 id 与路径两个字符串：判断「是不是这一条」用 id，
     * 判断「某个目录是不是它的上级」用路径前缀。
     */
    val lastLocalPlayedId: String = "",
    val lastLocalPlayedPath: String = "",
    val lastRemotePlayedId: String = "",
    val lastRemotePlayedPath: String = "",
    /**
     * 横屏视频是否允许跟随设备翻转 180°。
     *
     * 开：锁横屏时用 sensorLandscape，手机倒过来画面也跟着倒，躺床上、插着
     * 充电线时都能正着看。关：只有 0° 一个方向，与旧版行为一致。
     */
    val landscapeFlip: Boolean = true,
    /**
     * 播放时是否跟随视频宽高比自动切换屏幕方向。
     *
     * 默认开（与旧版一致）；关掉后播放页不再写 requestedOrientation，
     * 系统/用户当前的方向保持不变，手动旋转按钮仍可单独锁横/竖屏。
     */
    val followVideoOrientation: Boolean = true,
    /** 是否显示含 .nomedia 标记的目录里被 MediaStore 忽略的视频 */
    val showNomediaVideos: Boolean = false,
    /** 是否显示以「.」开头的隐藏目录与隐藏视频文件 */
    val showDotHiddenVideos: Boolean = false,
    /** 只扫描指定本地文件夹；关闭时按原有全盘逻辑扫描 */
    val scanSelectedFolders: Boolean = false,
    /** 指定扫描的文件夹路径集合（递归包含其子目录），可为空 */
    val scanFolderPaths: Set<String> = emptySet(),
    /** 指定扫描的单条视频路径集合，可为空 */
    val scanVideoPaths: Set<String> = emptySet(),
    /**
     * 排列与排序是否对页面的所有层级生效。
     *
     * 默认开启（与旧版一致：本地首页/文件夹、SMB 各目录共用同一套设置）。
     * 关闭后每个层级各自独立，调整只写入当前层级（见 [LevelLayoutRepo]）。
     * 从关闭重新开启时会把全部页面的排列与排序重置为 [LayoutDefaults]，
     * 之后再按全局统一生效。网络页只有一层，不参与层级隔离。
     */
    val layoutAllLevels: Boolean = true,
    /**
     * 播放控制栏的自定义顺序（逗号分隔的 [PlayerAction.key]）。
     *
     * 空串表示「用默认布局并按宽度自动收起」；非空表示用户手动排过序，
     * 列表里没写到的按钮全部收进该栏的「更多」。上栏、下栏各自独立。
     */
    val playerTopActions: String = "",
    val playerBottomActions: String = "",
    /**
     * 「更多」面板里的排序。
     *
     * 「更多」= 既不在上栏也不在下栏的那些动作，顺序以前只能跟枚举走。
     * 现在用户在「更多」里拖过就按这里记的来；空串表示没拖过、按枚举顺序。
     */
    val playerHiddenActions: String = "",
    /**
     * 音量增强刻度：0 表示关闭，1 对应 +6 dB，2 对应 +12 dB（不是线性音量倍数）。
     *
     * 走 LoudnessEnhancer，只放大解码后的 PCM；位流直通（HDMI 功放）时系统不经过
     * 这条链路，增强无效，面板里会据此说明。
     */
    val volumeBoost: Float = 0f,
    /** 播放器静音开关（只作用于本应用的播放器，不改系统媒体音量） */
    val muted: Boolean = false,
)

class SettingsRepo(private val context: Context) {

    /**
     * 最近一次读到的真实设置，供**首帧**直接使用。
     *
     * 为什么需要它：DataStore 的第一次读盘是异步的（哪怕后续已命中内存缓存，
     * flow 的第一次 emit 也至少晚一帧）。页面若拿 `AppSettings()` 当兜底初值，
     * 首帧画的就是**默认值** —— 用户把硬件解码关成软件解码后进入设置页，
     * 会看到开关当着自己的面从"开"滑到"关"；深色模式、主题色选中环同理。
     *
     * 进程刚起、首读还没回来时是 null，调用方回落到默认值即可（这条路径只在
     * 冷启动后立刻进某个页面的极短窗口里出现）。
     */
    @Volatile
    private var latest: AppSettings? = null

    /** 首帧用：有真实值就用真实值，没有就返回 null 由调用方决定怎么兜底 */
    fun currentOrNull(): AppSettings? = latest

    private object Keys {
        val darkMode = intPreferencesKey("dark_mode")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val themePalette = stringPreferencesKey("theme_palette")
        val accentAdjust = booleanPreferencesKey("accent_adjust")
        val accentSaturation = floatPreferencesKey("accent_saturation")
        val accentBrightness = floatPreferencesKey("accent_brightness")
        val autoSubtitle = booleanPreferencesKey("auto_subtitle")
        val hwDecode = booleanPreferencesKey("hw_decode")
        val thumbnails = booleanPreferencesKey("thumbnails")
        val autoNext = booleanPreferencesKey("auto_next")
        val playMode = intPreferencesKey("play_mode")
        val exitPlayerWhenDone = booleanPreferencesKey("exit_player_when_done")
        val resume = booleanPreferencesKey("resume")
        val incognito = booleanPreferencesKey("incognito")
        val autoCheckUpdate = booleanPreferencesKey("auto_check_update")
        val updateChannel = stringPreferencesKey("update_channel")
        val lastUpdateCheck = longPreferencesKey("last_update_check")
        val pipOnHome = booleanPreferencesKey("pip_on_home")
        val networkGrid = booleanPreferencesKey("network_grid")
        val networkSort = stringPreferencesKey("network_sort")
        val networkAscending = booleanPreferencesKey("network_ascending")
        val smbBrowserGrid = booleanPreferencesKey("smb_browser_grid")
        val smbBrowserSort = stringPreferencesKey("smb_browser_sort")
        val smbBrowserAscending = booleanPreferencesKey("smb_browser_ascending")
        val localGrid = booleanPreferencesKey("local_grid")
        val localSort = stringPreferencesKey("local_sort")
        val localAscending = booleanPreferencesKey("local_ascending")
        val localBrowseMode = intPreferencesKey("local_browse_mode")
        val trashGrid = booleanPreferencesKey("trash_grid")
        val trashSort = stringPreferencesKey("trash_sort")
        val trashAscending = booleanPreferencesKey("trash_ascending")
        val vaultGrid = booleanPreferencesKey("vault_grid")
        val vaultSort = stringPreferencesKey("vault_sort")
        val vaultAscending = booleanPreferencesKey("vault_ascending")
        val historyGrid = booleanPreferencesKey("history_grid")
        val historySort = stringPreferencesKey("history_sort")
        val historyAscending = booleanPreferencesKey("history_ascending")
        val playlistGrid = booleanPreferencesKey("playlist_grid")
        val playlistSort = stringPreferencesKey("playlist_sort")
        val playlistAscending = booleanPreferencesKey("playlist_ascending")
        val trashAutoClean = booleanPreferencesKey("trash_auto_clean")
        val trashRetentionDays = intPreferencesKey("trash_retention_days")
        val subtitleSize = intPreferencesKey("subtitle_size")
        val subtitleColor = intPreferencesKey("subtitle_color")
        val subtitleEdge = intPreferencesKey("subtitle_edge")
        val subtitleLiftPct = floatPreferencesKey("subtitle_lift_pct")
        val subtitleBitmapBrightness = intPreferencesKey("subtitle_bitmap_brightness")
        /** 带默认值语义的新键：旧键存过 0（旧默认）的升级后按新默认走，手动设过的非 0 值保留 */
        val subtitleBitmapBrightnessV2 = intPreferencesKey("subtitle_bitmap_brightness_v2")
        /** 默认为 50% 的当前键：旧版默认 40% 没被用户改过时迁移到 50%，改过的保留 */
        val subtitleBitmapBrightnessV3 = intPreferencesKey("subtitle_bitmap_brightness_v3")
        // 旧版默认「小 / 白 / 无」只在没被用户改过时迁移一次；已改过的偏好原样保留
        val subtitleAppearanceMigrated = booleanPreferencesKey("subtitle_appearance_migrated")
        val newBadgeSince = longPreferencesKey("new_badge_since")
        val newBadgeResetAt = longPreferencesKey("new_badge_reset_at")
        val lastLocalPlayedId = stringPreferencesKey("last_local_played_id")
        val lastLocalPlayedPath = stringPreferencesKey("last_local_played_path")
        val lastRemotePlayedId = stringPreferencesKey("last_remote_played_id")
        val lastRemotePlayedPath = stringPreferencesKey("last_remote_played_path")
        val landscapeFlip = booleanPreferencesKey("landscape_flip")
        val followVideoOrientation = booleanPreferencesKey("follow_video_orientation")
        val scanHiddenVideos = booleanPreferencesKey("scan_hidden_videos")
        val showHiddenFolders = booleanPreferencesKey("show_hidden_folders")
        val showHiddenFiles = booleanPreferencesKey("show_hidden_files")
        val showNomediaVideos = booleanPreferencesKey("show_nomedia_videos")
        val showDotHiddenVideos = booleanPreferencesKey("show_dot_hidden_videos")
        val scanSelectedFolders = booleanPreferencesKey("scan_selected_folders")
        val scanFolderPaths = stringSetPreferencesKey("scan_folder_paths")
        val scanVideoPaths = stringSetPreferencesKey("scan_video_paths")
        val layoutAllLevels = booleanPreferencesKey("layout_all_levels")
        val playerTopActions = stringPreferencesKey("player_top_actions")
        val playerBottomActions = stringPreferencesKey("player_bottom_actions")
        val playerHiddenActions = stringPreferencesKey("player_hidden_actions")
        val volumeBoost = floatPreferencesKey("volume_boost")
        val muted = booleanPreferencesKey("player_muted")
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        // 读盘 IO 错误（损坏之外的场景，如权限、空间）同样退回默认值：
        // 设置页少一个开关不值得让应用起不来，下一次写操作会把文件覆盖成正常的。
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
        // 老安装里若三项仍是旧默认「小 / 白 / 无」，一次性迁到新默认；
        // 用户自己改过的配置带迁移标记，不会被覆盖。
        val legacyAppearance = prefs[Keys.subtitleAppearanceMigrated] != true &&
            (prefs[Keys.subtitleSize] ?: 0) == 0 &&
            (prefs[Keys.subtitleColor] ?: 0) == 0 &&
            (prefs[Keys.subtitleEdge] ?: 0) == 0
        if (legacyAppearance) {
            context.settingsDataStore.edit { p ->
                p[Keys.subtitleAppearanceMigrated] = true
                p[Keys.subtitleSize] = SubtitleDefaults.SIZE
                p[Keys.subtitleColor] = SubtitleDefaults.COLOR
                p[Keys.subtitleEdge] = SubtitleDefaults.EDGE
            }
        }
        AppSettings(
            darkMode = prefs[Keys.darkMode] ?: 0,
            dynamicColor = prefs[Keys.dynamicColor] ?: false,
            themePalette = prefs[Keys.themePalette] ?: "blue",
            accentAdjustEnabled = prefs[Keys.accentAdjust] ?: false,
            accentSaturation = (prefs[Keys.accentSaturation] ?: 1f).coerceIn(
                ACCENT_ADJUST_MIN,
                ACCENT_ADJUST_MAX,
            ),
            accentBrightness = (prefs[Keys.accentBrightness] ?: 1f).coerceIn(
                ACCENT_ADJUST_MIN,
                ACCENT_ADJUST_MAX,
            ),
            autoLoadSubtitle = prefs[Keys.autoSubtitle] ?: true,
            hardwareDecode = prefs[Keys.hwDecode] ?: true,
            thumbnails = prefs[Keys.thumbnails] ?: true,
            autoPlayNext = prefs[Keys.autoNext] ?: true,
            playMode = prefs[Keys.playMode] ?: if (prefs[Keys.autoNext] == false) 0 else 1,
            exitPlayerWhenDone = prefs[Keys.exitPlayerWhenDone] ?: false,
            resumePlayback = prefs[Keys.resume] ?: true,
            incognito = prefs[Keys.incognito] ?: false,
            autoCheckUpdate = prefs[Keys.autoCheckUpdate] ?: true,
            updateChannel = UpdateChannel.fromKey(prefs[Keys.updateChannel]).key,
            lastUpdateCheck = prefs[Keys.lastUpdateCheck] ?: 0L,
            pipOnHome = prefs[Keys.pipOnHome] ?: true,
            networkGrid = prefs[Keys.networkGrid] ?: true,
            networkSort = prefs[Keys.networkSort] ?: "NAME",
            networkAscending = prefs[Keys.networkAscending] ?: true,
            smbBrowserGrid = prefs[Keys.smbBrowserGrid] ?: true,
            smbBrowserSort = prefs[Keys.smbBrowserSort] ?: "NAME",
            smbBrowserAscending = prefs[Keys.smbBrowserAscending] ?: true,
            localGrid = prefs[Keys.localGrid] ?: true,
            localSort = prefs[Keys.localSort] ?: "DATE",
            localAscending = prefs[Keys.localAscending] ?: false,
            localBrowseMode = prefs[Keys.localBrowseMode] ?: 1,
            trashGrid = prefs[Keys.trashGrid] ?: true,
            trashSort = prefs[Keys.trashSort] ?: "DATE",
            trashAscending = prefs[Keys.trashAscending] ?: false,
            vaultGrid = prefs[Keys.vaultGrid] ?: true,
            vaultSort = prefs[Keys.vaultSort] ?: "DATE",
            vaultAscending = prefs[Keys.vaultAscending] ?: false,
            historyGrid = prefs[Keys.historyGrid] ?: false,
            historySort = prefs[Keys.historySort] ?: "DATE",
            historyAscending = prefs[Keys.historyAscending] ?: false,
            playlistGrid = prefs[Keys.playlistGrid] ?: false,
        playlistSort = prefs[Keys.playlistSort] ?: "DATE",
        playlistAscending = prefs[Keys.playlistAscending] ?: true,
            trashAutoClean = prefs[Keys.trashAutoClean] ?: true,
            trashRetentionDays = prefs[Keys.trashRetentionDays] ?: 30,
            subtitleSize = if (legacyAppearance) SubtitleDefaults.SIZE
                else prefs[Keys.subtitleSize] ?: SubtitleDefaults.SIZE,
            subtitleColor = if (legacyAppearance) SubtitleDefaults.COLOR
                else prefs[Keys.subtitleColor] ?: SubtitleDefaults.COLOR,
            subtitleEdge = if (legacyAppearance) SubtitleDefaults.EDGE
                else prefs[Keys.subtitleEdge] ?: SubtitleDefaults.EDGE,
            subtitleLiftPct = prefs[Keys.subtitleLiftPct] ?: 0f,
            subtitleBitmapBrightness = prefs[Keys.subtitleBitmapBrightnessV3]
                ?: prefs[Keys.subtitleBitmapBrightnessV2]?.takeIf { it != 40 }
                ?: prefs[Keys.subtitleBitmapBrightness]?.takeIf { it > 0 && it != 40 }
                ?: SubtitleDefaults.BITMAP_BRIGHTNESS,
            newBadgeSince = prefs[Keys.newBadgeSince] ?: 0L,
            newBadgeResetAt = prefs[Keys.newBadgeResetAt] ?: 0L,
            lastLocalPlayedId = prefs[Keys.lastLocalPlayedId] ?: "",
            lastLocalPlayedPath = prefs[Keys.lastLocalPlayedPath] ?: "",
            lastRemotePlayedId = prefs[Keys.lastRemotePlayedId] ?: "",
            lastRemotePlayedPath = prefs[Keys.lastRemotePlayedPath] ?: "",
            landscapeFlip = prefs[Keys.landscapeFlip] ?: true,
            followVideoOrientation = prefs[Keys.followVideoOrientation] ?: true,
            // 旧版单开关 / 上一版两开关平滑迁移到 .nomedia 与 . 开头两路
            showNomediaVideos = prefs[Keys.showNomediaVideos]
                ?: prefs[Keys.showHiddenFolders]
                ?: (prefs[Keys.scanHiddenVideos] ?: false),
            showDotHiddenVideos = prefs[Keys.showDotHiddenVideos]
                ?: prefs[Keys.showHiddenFiles]
                ?: (prefs[Keys.scanHiddenVideos] ?: false),
            scanSelectedFolders = prefs[Keys.scanSelectedFolders] ?: false,
            scanFolderPaths = prefs[Keys.scanFolderPaths] ?: emptySet(),
            scanVideoPaths = prefs[Keys.scanVideoPaths] ?: emptySet(),
            layoutAllLevels = prefs[Keys.layoutAllLevels] ?: true,
            playerTopActions = prefs[Keys.playerTopActions] ?: "",
            playerBottomActions = prefs[Keys.playerBottomActions] ?: "",
            playerHiddenActions = prefs[Keys.playerHiddenActions] ?: "",
            volumeBoost = prefs[Keys.volumeBoost] ?: 0f,
            muted = prefs[Keys.muted] ?: false,
        )
    }
        // 每个收集点都顺手刷新快照：设置页、播放页、根主题共用同一份 flow，
        // 谁先收到就谁写，后面所有页面的首帧都能拿到真值
        .onEach { latest = it }

    /**
     * 启动时读一次，把 [latest] 填上。
     *
     * 这样从「更多」点进设置页时（至少几百毫秒后），首帧已经是真实设置，
     * 开关不会先画默认值再滑过去。失败静默：读不到就继续用默认值。
     */
    suspend fun warmUp() {
        runCatching { settings.first() }
    }

    /**
     * 读当前已落盘的设置快照。
     *
     * 写开关后立刻扫描时不能用 [currentOrNull]：它是 flow 收集器异步刷新的缓存，
     * DataStore 写入刚返回时可能还没追上，扫描就会按旧开关值判断「显示 .nomedia / . 开头」
     * 与「指定扫描范围」，表现为开关切换后列表没按新范围刷新。
     */
    suspend fun freshSnapshot(): AppSettings = settings.first()

    /** 配置恢复：与导出一一对应，一次 edit 写完，避免每写一项目录就触发一次重组 */
    suspend fun restore(s: ConfigBackup.BackupSettings) {
        context.settingsDataStore.edit {
            it[Keys.darkMode] = s.darkMode
            it[Keys.dynamicColor] = s.dynamicColor
            it[Keys.themePalette] = s.themePalette
            it[Keys.accentAdjust] = s.accentAdjustEnabled
            it[Keys.accentSaturation] = s.accentSaturation.coerceIn(
                ACCENT_ADJUST_MIN,
                ACCENT_ADJUST_MAX,
            )
            it[Keys.accentBrightness] = s.accentBrightness.coerceIn(
                ACCENT_ADJUST_MIN,
                ACCENT_ADJUST_MAX,
            )
            it[Keys.autoSubtitle] = s.autoLoadSubtitle
            it[Keys.hwDecode] = s.hardwareDecode
            it[Keys.thumbnails] = s.thumbnails
            it[Keys.autoNext] = s.autoPlayNext
            it[Keys.playMode] = s.playMode
            it[Keys.exitPlayerWhenDone] = s.exitPlayerWhenDone
            it[Keys.resume] = s.resumePlayback
            it[Keys.autoCheckUpdate] = s.autoCheckUpdate
            it[Keys.updateChannel] = UpdateChannel.fromKey(s.updateChannel).key
            it[Keys.pipOnHome] = s.pipOnHome
            it[Keys.networkGrid] = s.networkGrid
            it[Keys.networkSort] = s.networkSort
            it[Keys.networkAscending] = s.networkAscending
            it[Keys.smbBrowserGrid] = s.smbBrowserGrid
            it[Keys.smbBrowserSort] = s.smbBrowserSort
            it[Keys.smbBrowserAscending] = s.smbBrowserAscending
            it[Keys.localGrid] = s.localGrid
            it[Keys.localSort] = s.localSort
            it[Keys.localAscending] = s.localAscending
            it[Keys.localBrowseMode] = s.localBrowseMode
            it[Keys.trashGrid] = s.trashGrid
            it[Keys.trashSort] = s.trashSort
            it[Keys.trashAscending] = s.trashAscending
            it[Keys.vaultGrid] = s.vaultGrid
            it[Keys.vaultSort] = s.vaultSort
            it[Keys.vaultAscending] = s.vaultAscending
            it[Keys.playlistGrid] = s.playlistGrid
            it[Keys.playlistSort] = s.playlistSort
            it[Keys.playlistAscending] = s.playlistAscending
            // 恢复备份时这几项以前被漏掉：换机之后「自动清理」回到默认、无痕模式被悄悄关掉。
            it[Keys.trashAutoClean] = s.trashAutoClean
            it[Keys.trashRetentionDays] = s.trashRetentionDays
            it[Keys.incognito] = s.incognito
            it[Keys.subtitleSize] = s.subtitleSize
            it[Keys.subtitleColor] = s.subtitleColor
            it[Keys.subtitleEdge] = s.subtitleEdge
            it[Keys.subtitleLiftPct] = s.subtitleLiftPct
            it[Keys.subtitleBitmapBrightness] = s.subtitleBitmapBrightness
            it[Keys.subtitleBitmapBrightnessV2] = s.subtitleBitmapBrightness
            it[Keys.subtitleBitmapBrightnessV3] = s.subtitleBitmapBrightness
            it[Keys.newBadgeSince] = s.newBadgeSince
            it[Keys.newBadgeResetAt] = s.newBadgeResetAt
            it[Keys.lastLocalPlayedId] = s.lastLocalPlayedId
            it[Keys.lastLocalPlayedPath] = s.lastLocalPlayedPath
            it[Keys.lastRemotePlayedId] = s.lastRemotePlayedId
            it[Keys.lastRemotePlayedPath] = s.lastRemotePlayedPath
            it[Keys.landscapeFlip] = s.landscapeFlip
            it[Keys.followVideoOrientation] = s.followVideoOrientation
            it[Keys.showNomediaVideos] = s.showNomediaVideos
            it[Keys.showDotHiddenVideos] = s.showDotHiddenVideos
            it[Keys.scanSelectedFolders] = s.scanSelectedFolders
            it[Keys.scanFolderPaths] = s.scanFolderPaths.toSet()
            it[Keys.scanVideoPaths] = s.scanVideoPaths.toSet()
            it[Keys.layoutAllLevels] = s.layoutAllLevels
            it[Keys.playerTopActions] = s.playerTopActions
            it[Keys.playerBottomActions] = s.playerBottomActions
            it[Keys.playerHiddenActions] = s.playerHiddenActions
            it[Keys.volumeBoost] = s.volumeBoost
            it[Keys.muted] = s.muted
        }
    }

    suspend fun setDarkMode(value: Int) {
        context.settingsDataStore.edit { it[Keys.darkMode] = value }
    }

    suspend fun setDynamicColor(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.dynamicColor] = value }
    }

    suspend fun setThemePalette(key: String) {
        context.settingsDataStore.edit { it[Keys.themePalette] = key }
    }

    suspend fun setAccentAdjustEnabled(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.accentAdjust] = value }
    }

    suspend fun setAccentSaturation(value: Float) {
        val v = value.coerceIn(ACCENT_ADJUST_MIN, ACCENT_ADJUST_MAX)
        context.settingsDataStore.edit { it[Keys.accentSaturation] = v }
    }

    suspend fun setAccentBrightness(value: Float) {
        val v = value.coerceIn(ACCENT_ADJUST_MIN, ACCENT_ADJUST_MAX)
        context.settingsDataStore.edit { it[Keys.accentBrightness] = v }
    }

    suspend fun setAutoLoadSubtitle(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.autoSubtitle] = value }
    }

    suspend fun setTrashAutoClean(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.trashAutoClean] = value }
    }

    suspend fun setTrashRetentionDays(value: Int) {
        // 只接受三档：给错值时回落到 30，避免界面上写着 60 实际用的是 7 这种不一致
        val days = if (value in intArrayOf(30, 60, 90)) value else 30
        context.settingsDataStore.edit { it[Keys.trashRetentionDays] = days }
    }

    suspend fun setHardwareDecode(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.hwDecode] = value }
    }

    /**
     * 缩略图总开关。
     *
     * 关闭时由调用方负责清缓存与取消后台任务（见 SettingsScreen 里的处理）：
     * 这里只落盘状态，不碰 [Thumbnails] —— 数据层不该反向依赖媒体层。
     */
    suspend fun setThumbnails(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.thumbnails] = value }
    }

    suspend fun setAutoPlayNext(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.autoNext] = value }
    }

    suspend fun setPlayMode(value: Int) {
        context.settingsDataStore.edit {
            it[Keys.playMode] = value
            // 旧键同步维护：备份/还原与第三方读取仍按「是否连播」理解
            it[Keys.autoNext] = value != 0
        }
    }

    suspend fun setExitPlayerWhenDone(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.exitPlayerWhenDone] = value }
    }

    suspend fun setResumePlayback(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.resume] = value }
    }

    suspend fun setIncognito(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.incognito] = value }
    }

    suspend fun setAutoCheckUpdate(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.autoCheckUpdate] = value }
    }

    suspend fun setUpdateChannel(raw: String) {
        val key = UpdateChannel.fromKey(raw).key
        context.settingsDataStore.edit { it[Keys.updateChannel] = key }
    }

    suspend fun setLastUpdateCheck(value: Long) {
        context.settingsDataStore.edit { it[Keys.lastUpdateCheck] = value }
    }

    suspend fun setPipOnHome(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.pipOnHome] = value }
    }

    /** 字幕字号档位：超出 0..3 一律回落到标准档，避免界面写的档位与内核不一致 */
    suspend fun setSubtitleSize(value: Int) {
        context.settingsDataStore.edit { it[Keys.subtitleSize] = value.coerceIn(0, 3) }
    }

    suspend fun setSubtitleColor(value: Int) {
        context.settingsDataStore.edit { it[Keys.subtitleColor] = value.coerceIn(0, 3) }
    }

    suspend fun setSubtitleEdge(value: Int) {
        context.settingsDataStore.edit { it[Keys.subtitleEdge] = value.coerceIn(0, 2) }
    }

    /** 字幕位置：-100 贴底、0 默认、+100 贴顶 */
    suspend fun setSubtitleLiftPct(value: Float) {
        context.settingsDataStore.edit { it[Keys.subtitleLiftPct] = value.coerceIn(-100f, 100f) }
    }

    /** 图形字幕亮度增强：0 原样、100 最大 */
    suspend fun setSubtitleBitmapBrightness(value: Int) {
        context.settingsDataStore.edit {
            val v = value.coerceIn(0, 100)
            it[Keys.subtitleBitmapBrightness] = v
            it[Keys.subtitleBitmapBrightnessV2] = v
            it[Keys.subtitleBitmapBrightnessV3] = v
        }
    }

    /** 重置「新」角标：把基线推到此刻，此后只有更新的文件才算新 */
    suspend fun setNewBadgeSince(value: Long) {
        context.settingsDataStore.edit {
            it[Keys.newBadgeSince] = value
            // 「全部恢复」记下这一刻：之后播过的视频才算「恢复后已读」，逐个摘掉角标。
            // 不记的话 ALL_NEW 是个没有时间维度的哨兵，点一次就永远是「新」。
            // 「全部清除」与普通时间戳不需要这个坐标。
            if (value == NewBadge.ALL_NEW) {
                it[Keys.newBadgeResetAt] = System.currentTimeMillis()
            }
        }
    }

    /**
     * 记录最近播放的条目。
     *
     * 只存 id 与路径两个字符串：列表里判断「是不是这一条」用 id，
     * 判断「某个目录是不是它的上级」用路径前缀。
     */
    suspend fun setLastPlayed(id: String, path: String, remote: Boolean) {
        context.settingsDataStore.edit {
            if (remote) {
                it[Keys.lastRemotePlayedId] = id
                it[Keys.lastRemotePlayedPath] = path
            } else {
                it[Keys.lastLocalPlayedId] = id
                it[Keys.lastLocalPlayedPath] = path
            }
        }
    }

    suspend fun setLandscapeFlip(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.landscapeFlip] = value }
    }

    suspend fun setFollowVideoOrientation(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.followVideoOrientation] = value }
    }

    suspend fun setShowNomediaVideos(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.showNomediaVideos] = value }
    }

    suspend fun setShowDotHiddenVideos(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.showDotHiddenVideos] = value }
    }

    suspend fun setScanSelectedFolders(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.scanSelectedFolders] = value }
    }

    suspend fun setScanFolderPaths(value: Set<String>) {
        context.settingsDataStore.edit { it[Keys.scanFolderPaths] = value }
    }

    suspend fun setScanVideoPaths(value: Set<String>) {
        context.settingsDataStore.edit { it[Keys.scanVideoPaths] = value }
    }

    /**
     * 切换「排列与排序应用到所有层级」。
     *
     * 开启时先把全部页面的排列与排序重置为 [LayoutDefaults]（用户明确要求：
     * 「开启时则和现在一样，先重置所有排列排序到默认状态，后续调整对页面所有层级生效」）；
     * 关闭时不重置，各层级从当前全局值起步、之后各自独立保存。
     * 层级覆盖值由调用方同步清理（[LevelLayoutRepo.clearAll]）。
     */
    suspend fun setLayoutAllLevels(value: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.layoutAllLevels] = value
            if (value) {
                it[Keys.networkGrid] = LayoutDefaults.NETWORK_GRID
                it[Keys.networkSort] = LayoutDefaults.NETWORK_SORT
                it[Keys.networkAscending] = LayoutDefaults.NETWORK_ASCENDING
                it[Keys.smbBrowserGrid] = LayoutDefaults.SMB_GRID
                it[Keys.smbBrowserSort] = LayoutDefaults.SMB_SORT
                it[Keys.smbBrowserAscending] = LayoutDefaults.SMB_ASCENDING
                it[Keys.localGrid] = LayoutDefaults.LOCAL_GRID
                it[Keys.localSort] = LayoutDefaults.LOCAL_SORT
                it[Keys.localAscending] = LayoutDefaults.LOCAL_ASCENDING
                it[Keys.localBrowseMode] = LayoutDefaults.LOCAL_BROWSE_MODE
                it[Keys.trashGrid] = LayoutDefaults.TRASH_GRID
                it[Keys.trashSort] = LayoutDefaults.TRASH_SORT
                it[Keys.trashAscending] = LayoutDefaults.TRASH_ASCENDING
                it[Keys.vaultGrid] = LayoutDefaults.VAULT_GRID
                it[Keys.vaultSort] = LayoutDefaults.VAULT_SORT
                it[Keys.vaultAscending] = LayoutDefaults.VAULT_ASCENDING
                it[Keys.historyGrid] = LayoutDefaults.HISTORY_GRID
                it[Keys.historySort] = LayoutDefaults.HISTORY_SORT
                it[Keys.historyAscending] = LayoutDefaults.HISTORY_ASCENDING
                it[Keys.playlistGrid] = LayoutDefaults.PLAYLIST_GRID
                it[Keys.playlistSort] = LayoutDefaults.PLAYLIST_SORT
                it[Keys.playlistAscending] = LayoutDefaults.PLAYLIST_ASCENDING
            }
        }
    }

    /** 本地页「媒体浏览方式」：只在首页有这一项，与其它层级无关 */
    suspend fun setLocalBrowseMode(value: Int) {
        context.settingsDataStore.edit { it[Keys.localBrowseMode] = value }
    }

    /** 控制栏自定义：传空串表示恢复自动布局 */
    suspend fun setPlayerTopActions(value: String) {
        context.settingsDataStore.edit { it[Keys.playerTopActions] = value }
    }

    suspend fun setPlayerBottomActions(value: String) {
        context.settingsDataStore.edit { it[Keys.playerBottomActions] = value }
    }

    suspend fun setPlayerHiddenActions(value: String) {
        context.settingsDataStore.edit { it[Keys.playerHiddenActions] = value }
    }

    suspend fun setVolumeBoost(value: Float) {
        context.settingsDataStore.edit { it[Keys.volumeBoost] = value.coerceIn(0f, 2f) }
    }

    suspend fun setMuted(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.muted] = value }
    }

    suspend fun setNetworkLayout(grid: Boolean, sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.networkGrid] = grid
            it[Keys.networkSort] = sort
            it[Keys.networkAscending] = ascending
        }
    }

    suspend fun setSmbBrowserLayout(grid: Boolean, sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.smbBrowserGrid] = grid
            it[Keys.smbBrowserSort] = sort
            it[Keys.smbBrowserAscending] = ascending
        }
    }

    suspend fun setLocalLayout(grid: Boolean, sort: String, ascending: Boolean, browseMode: Int) {
        context.settingsDataStore.edit {
            it[Keys.localGrid] = grid
            it[Keys.localSort] = sort
            it[Keys.localAscending] = ascending
            it[Keys.localBrowseMode] = browseMode
        }
    }

    suspend fun setTrashLayout(grid: Boolean, sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.trashGrid] = grid
            it[Keys.trashSort] = sort
            it[Keys.trashAscending] = ascending
        }
    }

    suspend fun setVaultLayout(grid: Boolean, sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.vaultGrid] = grid
            it[Keys.vaultSort] = sort
            it[Keys.vaultAscending] = ascending
        }
    }

    suspend fun setHistoryLayout(grid: Boolean, sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.historyGrid] = grid
            it[Keys.historySort] = sort
            it[Keys.historyAscending] = ascending
        }
    }

    suspend fun setPlaylistGrid(grid: Boolean) {
        context.settingsDataStore.edit { it[Keys.playlistGrid] = grid }
    }

    /**
     * 播放列表详情页的排序也落盘。
     *
     * 之前这一页（以及宫格方式）只在内存里改：全站其它五个列表页都把排序写进
     * DataStore，只有这里退出再进来又回到「日期 · 升序」，用户以为排序没生效。
     */
    suspend fun setPlaylistSort(sort: String, ascending: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.playlistSort] = sort
            it[Keys.playlistAscending] = ascending
        }
    }
}
