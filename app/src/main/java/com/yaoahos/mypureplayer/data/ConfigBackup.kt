package com.yaoahos.mypureplayer.data

import com.yaoahos.mypureplayer.BuildConfig
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 配置备份（本地文件 / WebDAV 共用同一份配置快照）。
 *
 * 快照本体是 JSON，但**写入任何目标之前都先用 [BackupCrypto] 整体加密**：
 * 备份里虽然没有密码，却有主机名、共享名、账号、串流地址——这些足够拼出一张内网地图，
 * 明文躺在网盘或聊天记录里并不合适。
 *
 * 范围：偏好与连接配置（外观与主题、播放选项、网络页与 SMB 浏览页的排序、SMB 共享、
 * 串流地址）+ 观看历史 + 正在播放队列 + 自建播放列表。按用户要求，后三者一并纳入备份：
 * 换设备/重装后能接着看。它们的 VideoItem 存的是元数据快照（uri/localPath 等），
 * 换设备后本地路径可能已失效，界面打开时按「文件还在不在」自行过滤。
 *
 * 仍不进备份：回收站、保险箱（加密内容绑本机、且体积大，走独立的本地存储）；
 * 本地视频页的排序与浏览方式（页内状态，未持久化）；WebDAV 连接本身（它是备份的去处，
 * 恢复前本来就要先能连上它）。
 *
 * 关于密码：**任何密码都不写进备份文件**。
 * SMB 密码由 [CredentialCipher] 绑本机 Keystore 加密，换台设备根本解不开，写进去也解不了。
 * 所以备份里只留地址、账号、共享名等非敏感字段。恢复时优先沿用本机已有的同账号密码，
 * 没有的留空并在提示里明确告诉用户去补填，而不是让他点开一个连不上的条目自己猜。
 */
object ConfigBackup {

    // 3：Payload 增加 levelLayouts（逐层排列与排序覆盖）
    const val SCHEMA = 3

    /**
     * 1.0.0 时代云端只有这一个固定文件（上传即覆盖）。1.0.1 起改为「一设备一份」，
     * 这个常量只用于两件事：识别旧备份以便迁移恢复、目录地址拼装时的兜底。
     */
    const val REMOTE_FILE = "MyPurePlayer-config.mpp"

    /**
     * 扩展名 = 应用名首字母缩写 MPP（MyPurePlayer），不带任何附加字母。
     * 文件身份由首行魔数决定（见 [BackupCrypto]），扩展名只用于人眼识别与文件管理器分类。
     */
    const val DEFAULT_FOLDER = "MyPurePlayer"
    const val EXTENSION = ".mpp"

    /**
     * 地址留空时用的默认服务：坚果云 WebDAV。
     *
     * 绝大多数用户手上只有坚果云这一个 WebDAV 服务，留空还要先查一遍地址才能用，
     * 等于把「填地址」当成必经步骤。留空就直接连它，想用别家再自己填。
     */
    const val DEFAULT_DAV_URL = "https://dav.jianguoyun.com/dav/"

    @Serializable
    data class Payload(
        val app: String = "MyPurePlayer",
        val schema: Int = SCHEMA,
        val appVersion: String = "",
        val exportedAt: Long = 0L,
        val settings: BackupSettings? = null,
        val smbServers: List<BackupSmbServer> = emptyList(),
        val streams: List<StreamItem> = emptyList(),
        /** 观看历史（最多 300 条） */
        val history: List<HistoryEntry> = emptyList(),
        /** 正在播放队列 */
        val queue: List<VideoItem> = emptyList(),
        /** 用户自建播放列表 */
        val playlists: List<Playlist> = emptyList(),
        /**
         * 逐层排列与排序覆盖（local:root / local:<bucketId> / smb:<serverId>:<path> / playlist:<id>）。
         * 旧备份没有这一项时为空表：恢复后清空本机残留，与备份快照一致。
         */
        val levelLayouts: Map<String, LevelLayout> = emptyMap(),
    )

    @Serializable
    data class BackupSettings(
        val darkMode: Int = 0,
        val dynamicColor: Boolean = false,
        val themePalette: String = "blue",
        val accentAdjustEnabled: Boolean = false,
        val accentSaturation: Float = 1f,
        val accentBrightness: Float = 1f,
        val autoLoadSubtitle: Boolean = true,
        val hardwareDecode: Boolean = true,
        val thumbnails: Boolean = true,
        val autoPlayNext: Boolean = true,
        val playMode: Int = 1,
        val exitPlayerWhenDone: Boolean = false,
        val resumePlayback: Boolean = true,
        val autoCheckUpdate: Boolean = true,
        val updateChannel: String = "gitee",
        val pipOnHome: Boolean = true,
        val networkGrid: Boolean = true,
        val networkSort: String = "NAME",
        val networkAscending: Boolean = true,
        val smbBrowserGrid: Boolean = true,
        val smbBrowserSort: String = "NAME",
        val smbBrowserAscending: Boolean = true,
        val localGrid: Boolean = true,
        val localSort: String = "DATE",
        val localAscending: Boolean = false,
        val localBrowseMode: Int = 1,
        val trashGrid: Boolean = true,
        val trashSort: String = "DATE",
        val trashAscending: Boolean = false,
        val vaultGrid: Boolean = true,
        val vaultSort: String = "DATE",
        val vaultAscending: Boolean = false,
        val historyGrid: Boolean = false,
        val historySort: String = "DATE",
        val historyAscending: Boolean = false,
        val playlistGrid: Boolean = false,
        val playlistSort: String = "DATE",
        val playlistAscending: Boolean = true,
        // 回收站自动清理与隐私开关也要跟着备份：缺了这几项，换机恢复后
        // 「自动清理」会回到默认、无痕模式被悄悄关掉，用户以为是设置丢了。
        val trashAutoClean: Boolean = true,
        val trashRetentionDays: Int = 30,
        val incognito: Boolean = false,
        // 旧备份文件里没有这五项：与运行时共用同一套默认值，避免恢复后样式跳变
        val subtitleSize: Int = SubtitleDefaults.SIZE,
        val subtitleColor: Int = SubtitleDefaults.COLOR,
        val subtitleEdge: Int = SubtitleDefaults.EDGE,
        /** 字幕位置：-100 贴底 / 0 默认 / +100 贴顶 */
        val subtitleLiftPct: Float = 0f,
        val subtitleBitmapBrightness: Int = SubtitleDefaults.BITMAP_BRIGHTNESS,
        val newBadgeSince: Long = 0L,
        /** 最近一次点「全部恢复」的时刻：恢复之后播过的视频才摘掉角标 */
        val newBadgeResetAt: Long = 0L,
        /** 最近播放：本地与远程各一份，互不覆盖 */
        val lastLocalPlayedId: String = "",
        val lastLocalPlayedPath: String = "",
        val lastRemotePlayedId: String = "",
        val lastRemotePlayedPath: String = "",
        val landscapeFlip: Boolean = true,
        val followVideoOrientation: Boolean = true,
        val showNomediaVideos: Boolean = false,
        val showDotHiddenVideos: Boolean = false,
        val scanSelectedFolders: Boolean = false,
        val scanFolderPaths: List<String> = emptyList(),
        val scanVideoPaths: List<String> = emptyList(),
        val layoutAllLevels: Boolean = true,
        val playerTopActions: String = "",
        val playerBottomActions: String = "",
        val playerHiddenActions: String = "",
        val volumeBoost: Float = 0f,
        val muted: Boolean = false,
    )

    /** 刻意没有 password 字段：序列化时连密文都不出现，避免"看着像加密"的误解 */
    @Serializable
    data class BackupSmbServer(
        val id: Long,
        val name: String,
        val host: String,
        val username: String = "",
        val domain: String = "",
        val share: String = "",
    )

    data class RestoreResult(
        val sectionCount: Int,
        /** 本机此前也没有密码的 SMB 条目数，需要用户补填 */
        val smbNeedPassword: Int,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** 本机备份文件名：精确到秒，避免同一分钟连备两次撞名。 */
    fun suggestedFileName(): String =
        "MyPurePlayer-config-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + EXTENSION

    /** 协议默认端口。WebDAV 没有专属端口，走的就是 HTTP/HTTPS 的 80/443。 */
    fun defaultPort(scheme: String): Int = if (scheme.equals("http", ignoreCase = true)) 80 else 443

    /**
     * 地址 + 端口 → 规范基地址。地址可省略协议（按 https 处理），可带路径；
     * 端口等于协议默认值时不写进 URL，避免拼出 `:443` 这种冗余写法。
     */
    fun baseUrl(rawUrl: String, rawPort: String): String {
        val raw = rawUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        val withScheme = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            raw
        } else {
            "https://$raw"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return withScheme
        val scheme = uri.scheme?.lowercase() ?: return withScheme
        val host = uri.host ?: return withScheme
        val port = rawPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: uri.port.takeIf { it > 0 }
            ?: defaultPort(scheme)
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val portPart = if (port == defaultPort(scheme)) "" else ":$port"
        return "$scheme://$host$portPart$path"
    }

    /**
     * 基地址 + 目录 → 远端文件地址。目录可多级，逐段做百分号编码：
     * 中文目录名直接塞进 URL 会抛异常，这是最容易在真机上出错的一处。
     */
    /**
     * 基地址 + 目录 → 远端目录地址。目录可多级，逐段做百分号编码：
     * 中文目录名直接塞进 URL 会抛异常，这是最容易在真机上出错的一处。
     * 列目录时用这个地址（末尾不带文件名）。
     */
    fun remoteDir(baseUrl: String, folder: String): String {
        val base = baseUrl.trim().trimEnd('/')
        val segments = folder.trim().trim('/').split('/')
            .filter { it.isNotBlank() }
            .map { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        return (listOf(base) + segments).joinToString("/")
    }

    /** 基地址 + 目录 + 文件名 → 远端文件地址。默认是旧版单文件名，按设备备份时传入设备文件名。 */
    fun remoteUrl(baseUrl: String, folder: String, fileName: String = REMOTE_FILE): String =
        remoteDir(baseUrl, folder) + "/" + fileName

    suspend fun export(): String {
        // 仓库可能还没被页面打开过（用户从设置页直接备份），先载入再取快照。
        // 历史/自建列表由 Graph.init 启动即载入；这里再 load 一次确保拿到最新落盘状态。
        Graph.servers.load()
        Graph.streams.load()
        Graph.history.load()
        Graph.playlists.load()
        val s = Graph.settings.settings.first()
        val payload = Payload(
            schema = SCHEMA,
            appVersion = BuildConfig.VERSION_NAME,
            exportedAt = System.currentTimeMillis(),
            settings = BackupSettings(
                darkMode = s.darkMode,
                dynamicColor = s.dynamicColor,
                themePalette = s.themePalette,
                accentAdjustEnabled = s.accentAdjustEnabled,
                accentSaturation = s.accentSaturation,
                accentBrightness = s.accentBrightness,
                autoLoadSubtitle = s.autoLoadSubtitle,
                hardwareDecode = s.hardwareDecode,
                thumbnails = s.thumbnails,
                autoPlayNext = s.autoPlayNext,
                playMode = s.playMode,
                exitPlayerWhenDone = s.exitPlayerWhenDone,
                resumePlayback = s.resumePlayback,
                autoCheckUpdate = s.autoCheckUpdate,
                updateChannel = s.updateChannel,
                pipOnHome = s.pipOnHome,
                networkGrid = s.networkGrid,
                networkSort = s.networkSort,
                networkAscending = s.networkAscending,
                smbBrowserGrid = s.smbBrowserGrid,
                smbBrowserSort = s.smbBrowserSort,
                smbBrowserAscending = s.smbBrowserAscending,
                localGrid = s.localGrid,
                localSort = s.localSort,
                localAscending = s.localAscending,
                localBrowseMode = s.localBrowseMode,
                trashGrid = s.trashGrid,
                trashSort = s.trashSort,
                trashAscending = s.trashAscending,
                vaultGrid = s.vaultGrid,
                vaultSort = s.vaultSort,
                vaultAscending = s.vaultAscending,
                historyGrid = s.historyGrid,
                historySort = s.historySort,
                historyAscending = s.historyAscending,
                playlistGrid = s.playlistGrid,
                playlistSort = s.playlistSort,
                playlistAscending = s.playlistAscending,
                trashAutoClean = s.trashAutoClean,
                trashRetentionDays = s.trashRetentionDays,
                incognito = s.incognito,
                subtitleSize = s.subtitleSize,
                subtitleColor = s.subtitleColor,
                subtitleEdge = s.subtitleEdge,
                subtitleLiftPct = s.subtitleLiftPct,
                subtitleBitmapBrightness = s.subtitleBitmapBrightness,
                newBadgeSince = s.newBadgeSince,
                newBadgeResetAt = s.newBadgeResetAt,
                lastLocalPlayedId = s.lastLocalPlayedId,
                lastLocalPlayedPath = s.lastLocalPlayedPath,
                lastRemotePlayedId = s.lastRemotePlayedId,
                lastRemotePlayedPath = s.lastRemotePlayedPath,
                landscapeFlip = s.landscapeFlip,
                followVideoOrientation = s.followVideoOrientation,
                showNomediaVideos = s.showNomediaVideos,
                showDotHiddenVideos = s.showDotHiddenVideos,
                scanSelectedFolders = s.scanSelectedFolders,
                scanFolderPaths = s.scanFolderPaths.toList(),
                scanVideoPaths = s.scanVideoPaths.toList(),
                layoutAllLevels = s.layoutAllLevels,
                playerTopActions = s.playerTopActions,
                playerBottomActions = s.playerBottomActions,
                playerHiddenActions = s.playerHiddenActions,
                volumeBoost = s.volumeBoost,
                muted = s.muted,
            ),
            smbServers = Graph.servers.servers.value.map {
                BackupSmbServer(it.id, it.name, it.host, it.username, it.domain, it.share)
            },
            streams = Graph.streams.streams.value,
            history = Graph.history.history.value,
            queue = Graph.queue.load(),
            playlists = Graph.playlists.playlists.value,
            levelLayouts = Graph.levelLayouts.layouts.value,
        )
        return json.encodeToString(Payload.serializer(), payload)
    }

    /**
     * 解析备份。加密文件先解密再解析；不带魔数的旧明文 JSON 仍然接受，
     * 免得之前已经导出的文件直接作废（新导出一律加密）。
     */
    fun parse(text: String, password: String): Payload {
        val body = if (BackupCrypto.isEncrypted(text)) BackupCrypto.decrypt(text, password) else text
        val payload = runCatching { json.decodeFromString<Payload>(body) }
            .getOrElse { throw IllegalArgumentException("备份文件已损坏或不是本应用的配置备份") }
        if (payload.app != "MyPurePlayer") throw IllegalArgumentException("这不是 MyPurePlayer 的配置备份")
        if (payload.schema > SCHEMA) throw IllegalArgumentException("备份文件版本较新，请升级应用后再恢复")
        return payload
    }

    suspend fun restore(payload: Payload): RestoreResult {
        var sections = 0
        var missingPwd = 0
        // 备份文件是外部数据（旧版本导出的、手工改过的、跨设备合并过的），
        // 不能假设条目 key 唯一。历史/队列/播放列表在界面里都用 id 当 Lazy 的 key，
        // 重复值会抛 "Key ... was already used" 把整页带走 —— 而队列是落盘的，
        // 重启后照样崩。入库前统一去重，比在每个列表页各兜一层更可靠。
        val queue = payload.queue.distinctBy { it.id }
        val history = payload.history.distinctBy { it.id }
        val playlists = payload.playlists
            .distinctBy { it.id }
            .map { pl -> pl.copy(videos = pl.videos.distinctBy { v -> v.id }) }
        payload.settings?.let {
            Graph.settings.restore(it)
            // 逐层覆盖随备份一起迁移：
            // · 全局统一模式：清掉本机与旧备份残留的逐层覆盖（否则之后关掉开关旧设置会冒出来）；
            // · 逐层模式：用备份里的覆盖表整体替换（空表也清空本机残留，保持与备份快照一致）。
            if (it.layoutAllLevels) Graph.levelLayouts.clearAll()
            else Graph.levelLayouts.replaceAll(payload.levelLayouts)
            sections++
        }
        if (payload.smbServers.isNotEmpty()) {
            // 先 load 再按 id / 地址+账号认回本机已有密码：
            // 新设备上没有对应记录，就留空并在结果里报数，UI 再明确提示重填。
            Graph.servers.load()
            val known = Graph.servers.servers.value
            val restored = payload.smbServers.map { b ->
                val local = known.firstOrNull { it.id == b.id }
                    ?: known.firstOrNull {
                        it.host.equals(b.host, ignoreCase = true) && it.username == b.username
                    }
                if (local?.password.isNullOrEmpty()) missingPwd++
                SmbServer(
                    id = b.id, name = b.name, host = b.host,
                    username = b.username,
                    password = local?.password.orEmpty(),
                    domain = b.domain, share = b.share,
                )
            }
            Graph.servers.replaceAll(restored)
            sections++
        }
        if (payload.streams.isNotEmpty()) {
            Graph.streams.replaceAll(payload.streams)
            sections++
        }
        // 内容状态：空列表也照样覆盖——用户可能在备份时就是空的，恢复后理应还原成空，
        // 否则旧设备的数据会残留在恢复后的机器上，与备份快照不一致。
        Graph.history.replaceAll(history)
        sections++
        Graph.queue.save(queue)
        // 只写磁盘不够：Playback 的内存队列才是界面与播放器实际读的那份，必须同步替换
        com.yaoahos.mypureplayer.playback.Playback.setQueue(queue)
        sections++
        Graph.playlists.replaceAll(playlists)
        sections++
        return RestoreResult(sections, missingPwd)
    }
}
