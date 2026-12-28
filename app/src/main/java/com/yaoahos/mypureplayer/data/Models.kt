package com.yaoahos.mypureplayer.data

import kotlinx.serialization.Serializable

/** 媒体来源类型 */
@Serializable
enum class MediaSource { LOCAL, SMB, STREAM }

/**
 * 统一的视频条目：本地文件、SMB 共享文件、串流都归一到这一个结构。
 * [id] 在同一来源内稳定唯一，用于列表 key / 缩略图缓存 / 历史记录。
 */
@Serializable
data class VideoItem(
    val id: String,
    val title: String,
    val fileName: String,
    /** 播放地址：本地为 content:// 或 file://，SMB 为不含口令的 smb://，串流为原始 URL */
    val uri: String,
    val source: MediaSource = MediaSource.LOCAL,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    /** 文件修改时间（本地取 MediaStore.DATE_MODIFIED，SMB 取服务器 lastWriteTime） */
    val dateModified: Long = 0L,
    /**
     * 媒体库收录时间（MediaStore.DATE_ADDED）。
     *
     * 注意它**不是**「创建时间」：值等于文件第一次被媒体库扫到的时刻。从电脑拷进来的电影，
     * 这个时间是拷贝那一刻，而不是片子的拍摄/发行时间 —— 以前信息面板把它标成
     * 「创建时间」，用户拿它跟系统相册对照就会觉得对不上（相册显示的是 [dateTaken]）。
     *
     * 只有本地扫描会填；SMB 没有可对应的字段，保持 0。
     */
    val dateAdded: Long = 0L,
    /**
     * 内容本身的拍摄/创建时间（MediaStore.DATE_TAKEN，API 29+，**毫秒**）。
     *
     * 这就是系统相册显示的那个时间：媒体库从容器元数据（MediaMetadataRetriever
     * 的 METADATA_KEY_DATE）里索引出来的，跨设备、跨拷贝都保持不变。
     * 低于 API 29 或文件没有该元数据时为 0 —— 此时界面退回用 [dateModified] 展示，
     * 绝不拿「收录时间」冒充。
     */
    val dateTaken: Long = 0L,
    /** 展示用所在文件夹名 */
    val folderName: String = "",
    /** 分组键：本地为 bucketId，SMB 为目录地址 */
    val folderKey: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** SMB 来源时关联的服务器 id */
    val serverId: Long = 0L,
    /** 本地文件的真实路径（用于找同目录字幕）；content:// 场景下可能为 null */
    val localPath: String? = null,
    /**
     * 同目录是否已有与它同名的外挂字幕。
     *
     * 只有本地扫描会填：扫描时按目录一次性列出文件再匹配，成本是一次 list；
     * 网络视频要额外发一次目录请求，列一次几百毫秒，不值得为了一个角标去做。
     * 旧数据/历史快照里没有这个字段，反序列化时按 false 处理。
     */
    val hasSubtitle: Boolean = false,
    /**
     * 保险箱条目是否为密文（加密保存）。
     *
     * 只有保险箱拿出来播放时会置 true：加密保存要把 `vault://` 交给解密数据源，
     * 隐藏保存是明文，必须像普通文件一样直接播 —— 两者都叫 `vault:<id>`，
     * 只按 id 前缀判断会把明文也塞进解密器，表现就是「移入保险箱后播不了」。
     */
    val vaultEncrypted: Boolean = false,
) {}

/**
 * 用户自建播放列表：与「正在播放」队列相互独立，可长期保存、反复取用。
 * [videos] 只存条目的快照元数据，加入时即固定，不随媒体库变动自动增删。
 */
@Serializable
data class Playlist(
    val id: String,
    val name: String,
    val videos: List<VideoItem> = emptyList(),
    val createdAt: Long = 0L,
    /** 0 = 未置顶；>0 为置顶时间戳（越大越靠前）。「正在播放」始终固定在其上方。 */
    val pinnedAt: Long = 0L,
) {}

/** SMB 服务器配置 */
@Serializable
data class SmbServer(
    val id: Long,
    val name: String,
    val host: String,
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val share: String = "",
) {
    /** 进入这个共享位置时打开哪一层：填了默认共享目录就直接进它，否则先列服务器上的共享 */
    val rootPath: String
        get() {
            // host 里可能残留 smb:// 前缀、反斜杠或端口（老配置 / 手动输入），这里再兜一层
            val parsed = SmbInput.parse(host)
            val cleanShare = (share.ifBlank { parsed.share }).trim().trim('/')
            return if (cleanShare.isNotBlank()) {
                "smb://${parsed.host}/$cleanShare/"
            } else {
                "smb://${parsed.host}/"
            }
        }
    /**
     * 列表副标题用的地址。
     *
     * 带 `smb://`：与「视频详情」里的位置、播放页的串流地址保持同一种写法 ——
     * 全站要么都带协议、要么都不带，不能一处带一处不带。
     */
    val displayHost: String
        get() {
            val parsed = SmbInput.parse(host)
            val cleanShare = (share.ifBlank { parsed.share }).trim().trim('/')
            return if (cleanShare.isNotBlank()) {
                "smb://${parsed.host}/$cleanShare"
            } else {
                "smb://${parsed.host}"
            }
        }
}

/** 串流地址 */
@Serializable
data class StreamItem(
    val id: Long,
    val name: String,
    val url: String,
)

/** 观看历史 */
@Serializable
data class HistoryEntry(
    val id: Long,
    val videoId: String,
    val title: String,
    val uri: String,
    val source: MediaSource,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val folderKey: String = "",
    val serverId: Long = 0L,
    val fileName: String = "",
    // 详情弹窗要显示的信息：历史里必须自带，视频后来被删/改名时才不会显示成空白
    val sizeBytes: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val folderName: String = "",
    val dateModified: Long = 0L,
    /**
     * 内容本身的拍摄/创建时间（[VideoItem.dateTaken] 的快照）。
     *
     * 历史页的详情弹窗要显示「创建时间」，而从历史打开时未必还能从媒体库取到实时值
     * （文件被移走、或换了设备恢复备份）。和其余详情字段一样，这条记录自带一份。
     * 旧数据没有这个字段，反序列化按 0 处理，界面会退回显示修改时间。
     */
    val dateTaken: Long = 0L,
    /**
     * 本地文件的真实路径。
     *
     * [videoId] / [uri] 用的是 MediaStore 的 content:// 行号，重新扫描、移动文件或
     * 清理媒体库后行号可能变化 —— 历史里就会出现「点了打不开、缩略图也没了」。
     * 路径稳定得多：播放、抽帧、缩略图缓存都优先用它兜底。
     */
    val localPath: String? = null,
)

/** 播放器 UI 状态 */
data class PlayerUiState(
    val item: VideoItem? = null,
    /**
     * 用户在当前这条视频上手动指定的朝向：0 = 自动，1 = 强制横屏，2 = 强制竖屏。
     *
     * 必须放在**播放器状态**里，而不是播放页的局部 `remember`。原因：
     * 手动朝向天然属于「这一条视频」，换集就该回到自动；而换集走的是
     * `Playback.startAt`，它拿不到播放页的局部状态。之前把它放在界面层，
     * 换集后旧值仍生效 —— 用户看到的就是「竖屏视频被强制横屏，切换了也不恢复」。
     */
    val orientationLock: Int = 0,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    /**
     * 起播准备中：从「开始播放某个媒体」到「首帧渲染出来或出错」的整个等待期。
     *
     * 与 [buffering] 的区别：buffering 跟随播放器的 STATE_BUFFERING/IDLE 等状态回调，
     * 而 setMediaItem() 会立刻触发一次 STATE_IDLE，把刚置起的 buffering 又清掉，
     * 出现「转圈闪一下就没了、黑屏等半天」的空窗。preparing 不受这些中间状态影响，
     * 从 startAt 一直保持到首帧，保证任何等待都有加载提示。
     */
    val preparing: Boolean = false,
    /**
     * 播放位置。**只反映最近一次 setPosition() 的值**，播放中每 200ms 的进度轮询
     * 只更新 `Playback.positionMs` 这条独立 flow（避免整页按 200ms 重组），
     * 所以界面上显示实时进度请读 `Playback.positionMs`，不要读这个字段。
     */
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val ended: Boolean = false,
    val error: String? = null,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    /** 当前队列实际使用的播放顺序；播放页可临时改，不影响设置页的全局值 */
    val playMode: Int = com.yaoahos.mypureplayer.data.PlayModes.SEQUENCE,
    /** 随机播放本轮按实际顺序是否还有上一集，用于「上一个」按钮 */
    val shuffleHasPrevious: Boolean = false,
    /** 随机播放本轮按实际顺序是否还有下一集，用于「下一个」按钮 */
    val shuffleHasNext: Boolean = false,
    val scaleMode: Int = 0,
    /**
     * 画面是否左右镜像。
     *
     * 只作用于视频画面那一层，字幕层不跟着翻 —— 镜像本来是为了看清画面内容
     * （舞蹈/健身/教学片里「跟着做」），把字幕也反过来读就没法用了。
     */
    val mirrored: Boolean = false,
    val subtitlesEnabled: Boolean = true,
    val activeSubtitleId: Int = -1,
    val autoSubtitleName: String? = null,
    val hasSubtitles: Boolean = false,
    /**
     * 当前字幕是否允许调整字号 / 颜色 / 描边。
     *
     * 文本字幕（SRT / ASS / SSA / WebVTT）由播放器排版，这三项都能改；
     * 图形字幕（PGS / VobSub / DVB）本质是逐帧图片，样式已经烘焙在像素里，
     * 任何播放器都改不了字号与颜色 —— 界面要把这三项置灰并说明原因，
     * 而不是让用户对着按不动的按钮反复试。位置由 SubtitleView 整体平移，
     * 不受此标志限制。
     */
    val subtitleAdjustable: Boolean = true,
    /**
     * 描边能不能调。
     *
     * ASS/SSA 即使字号和颜色可调，描边也由字幕文件自带（cue 的 SsaStyle），
     * 播放器切「无 / 描边 / 阴影」不会改变画面 —— 这一行要单独置灰，
     * 不能跟着 [subtitleAdjustable] 一起亮。
     */
    val subtitleEdgeAdjustable: Boolean = true,
    /** 当前播放倍速（1.0 = 原速） */
    val playbackRate: Float = 1f,
    /** 解码出来的真实视频尺寸，用于按画面比例自动旋转 */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** 当前是否硬件解码（播放器右上角可一键切换，与设置页联动） */
    val hardwareDecode: Boolean = true,
    /** 后台音频播放模式：已卸载视频画面，只保留声音 */
    val backgroundAudio: Boolean = false,
    /** 播放器静音：只把播放音量设为 0，不动系统媒体音量、不 disabling 音轨 */
    val muted: Boolean = false,
    /** 当前投屏设备名，空串表示本机播放 */
    val rendererName: String = "",
    /**
     * 正在连接中的投屏设备名，空串表示没有进行中的连接请求。
     * 点选设备后立刻写入，界面马上切到投屏控制页显示「正在连接」，
     * 不必等 DlnaRenderer.play 的 SOAP 握手完成（建连可能要好几秒）。
     */
    val castConnecting: String = "",
    /**
     * 视频动态范围标签：SDR / HLG / HDR10 / HDR10+ / 杜比视界。
     *
     * 取自 Media3 提取器写进 `Format.colorInfo` 的传递函数，不是从文件名猜的。
     * 空串表示还没解析出来（起播前）。
     */
    val dynamicRange: String = "",
    /**
     * 当前音轨的实际输出方式：`TrueHD 5.1 · 位流直通` / `AAC 2.0 · 系统软件解码`。
     *
     * 「位流直通」= 压缩位流原样交给 HDMI 功放（接功放时才有），对象音频（Atmos）
     * 在直通下才能完整保留；其余按实际解码器显示「系统硬件解码 / 系统软件解码 /
     * FFmpeg软件解码」；PCM 轨显示「PCM直出」。
     */
    val audioOutput: String = "",
    /**
     * 当前视频轨的 MIME（`video/avc` / `video/hevc` / `video/dolby-vision` …）。
     *
     * 只服务一件事：**判断这台设备能不能硬解这条视频**。
     * 用户手动切硬解、或解码失败自动回退时，得先知道「是什么编码」才能查能力、
     * 才能给出「本机不支持 DoVi 硬解，已改用软件解码」这类准确提示 ——
     * 而不是丢一句「播放失败」。空串表示还没解析出来。
     */
    val videoMimeType: String = "",
    /**
     * 当前视频轨的 codecs 字符串（`hvc1.2.4.L153` / `dvhe.08.06` / `avc1.640028` …）。
     *
     * 2026-12-14 为「切软解是否真能解」而加：mime 只说「HEVC」，但软解器
     * 可能只支持 8bit Main、解不了 10bit Main10。profile 写在 codecs 里，
     * 必须拿到它才能把软解判定从 mime 级提到 profile 级，避免「切过去
     * 提示成功、其实失败回退」的假切换。空串表示没解析出来（保守放行）。
     */
    val videoCodecs: String = "",
    /**
     * 视频轨实际走的解码路径：`硬件解码` / `软件解码`（2026-12-15 定稿，不细分系统软解与 FFmpeg）。
     *
     * 用户选的是「硬件解码 / 软件解码」这一偏好，但同一偏好在不同片源上可能落到不同
     * 解码器 —— 设备没有对应硬解器时「硬件解码」也会实际落到软件解码器；软解模式下
     * 有 FFmpeg 视频渲染器可用时也归为「软件解码」。起播后由解码器初始化回调与轨道
     * 解析填充，未解析出来时为空串。
     */
    val videoDecode: String = "",
    /**
     * 「已自动改用软件解码」的一次性说明，显示在播放页。
     *
     * 与 [error] 是两件事：这不是失败，是**换了条路继续播**。
     * 用户要求「硬解异常自动切换解码方式」时，必须让人知道切换发生了 ——
     * 否则 4K 片子突然变卡，用户只会觉得「App 越做越烂」。
     * 空串表示没有发生切换。
     */
    val decodeFallbackNote: String = "",
    /**
     * 播放内核（libvlc 原生库）不可用。
     * 内核按需下载时，用户尚未安装内核就会进入这个状态；此时不能崩溃，
     * 只能把播放能力关掉并提示，列表/缩略图等不依赖 native 的功能照常可用。
     */
    val engineMissing: Boolean = false,
    /**
     * 当前 [error] 属于「起播前就能确定」的失败（文件不存在、没有权限、配置被删）——
     * 这类要在列表页弹窗，不该让用户先进播放页再看一行黑底白字。
     *
     * 与之相对的是加载/播放过程中才发现的问题（解码失败、断流、格式不支持），
     * 那些留在播放页的错误态 + 重试按钮上。
     * 用户原话：「视频文件不存在为什么也在播放界面报错……加载之前就知道问题了
     * 肯定是弹窗报错」。
     */
    val errorPreflight: Boolean = false,
)

/** 字幕轨道 */
data class SubtitleTrack(
    val id: Int,
    val name: String,
    val selected: Boolean,
    /** 当前设备与解码器能否播放这条轨；false 时列表里仍显示，但标注并禁用点击 */
    val supported: Boolean = true,
    /** 文本字幕可调字号/颜色/描边；图形字幕（PGS 等）置灰这三项，位置仍可调 */
    val adjustable: Boolean = true,
    /**
     * 描边这一项能不能调。
     *
     * 与 [adjustable] 分开：ASS/SSA 即使走 CUES 模式、字号和颜色确实能改，
     * 描边也仍由 cue 自带的 SsaStyle.borderStyle 决定，切「无 / 描边 / 阴影」
     * 在画面上没有变化。字号颜色可调、描边不可调，是这两类字幕的真实差别。
     */
    val edgesAdjustable: Boolean = true,
)

/** 同目录下的字幕候选文件 */
data class SubtitleFile(
    val name: String,
    val uri: String,
    val sizeBytes: Long = 0L,
)

/** SMB 目录项（仅目录与视频/字幕，其它类型在扫描阶段就被过滤掉） */
data class SmbEntry(
    val name: String,
    val url: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModified: Long = 0L,
)

/** 回收站条目：文件已被移动到应用私有的回收站目录，原路径用于恢复 */
@Serializable
data class TrashEntry(
    val id: Long,
    val fileName: String,
    val originalPath: String,
    val originalFolderName: String = "",
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val deletedAt: Long,
    /**
     * 删除前文件的修改时间（mtime）。
     *
     * 回收站/保险箱来回一趟后要把它写回去：Android 没有可靠的「创建时间」API，
     * 文件管理器/信息面板看到的「日期」其实就是 mtime。不保留的话，还原出来的
     * 视频会全部变成「今天」，用户会以为删除动作改动了原文件。
     * 旧数据没有这个字段，按 0 处理（不写回）。
     */
    val originalModified: Long = 0L,
    /**
     * 在回收站里的实际落盘位置。
     *
     * 1.0.5 起是**绝对路径**，形如 `/storage/emulated/0/Android/media/<包名>/trash/6bb1df166f93.trash`；
     * 旧版本只存文件名（相对应用私有目录），解析见 `TrashRepo.fileOf`。
     * 物理文件名是随机串，原文件名只存在 `.meta` 与 [fileName] 里。
     */
    val storedName: String,
    /** 删除的是一个文件夹（整目录搬走、整目录恢复） */
    val isFolder: Boolean = false,
    /** 文件夹里当时有几个视频，仅用于展示 */
    val fileCount: Int = 0,
)

/** 保险箱条目：文件已加密存放在应用私有目录 */
@Serializable
data class VaultEntry(
    val id: Long,
    val title: String,
    val fileName: String,
    val originalPath: String,
    val originalFolderName: String = "",
    /**
     * 旧版分组键：当年整夹隐藏时用它记原目录绝对路径。
     *
     * 保险箱现按视频平铺，新条目一律留空，旧条目即使带着这个值也不再用于分组；
     * 字段保留只为反序列化旧数据不丢字段，默认值让新条目自然落在根目录。
     */
    val groupKey: String = "",
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val addedAt: Long,
    /**
     * 加入保险箱前源文件的修改时间（mtime）。
     *
     * 加密是「读出明文、写一份新密文」，解密还原又是「写一份新明文」，
     * 这中间不记录的话 mtime 必然变成还原那一刻。旧数据按 0 处理。
     */
    val originalModified: Long = 0L,
    /**
     * 入箱前源文件的内容创建/拍摄时间（[VideoItem.dateTaken]）。
     *
     * 与 [originalModified] 分开两个字段：mtime 是「文件最后一次被写」的时间（拷贝、
     * 加密、还原都会改它），而这一个是片子本身的时间、就是系统相册显示的那一个。
     * 保险箱里的文件被改名加密后，媒体库已经查不到它了 —— 不在入箱时记下来，
     * 详情页就永远只剩「加入时间」。旧数据按 0 处理，界面不显示这一行。
     */
    val originalTaken: Long = 0L,
    /** 加密后的存储文件名 */
    val storedName: String,
)

/** 保险箱门禁配置 */
@Serializable
data class VaultConfig(
    /** PBKDF2 派生的 PIN 校验值（十六进制） */
    val pinHash: String = "",
    /** 随机盐（十六进制） */
    val salt: String = "",
    /** PIN 的明文摘要提示，仅用于判断是否已设置 */
    val enabled: Boolean = false,
    /** 是否允许指纹快捷解锁 */
    val biometric: Boolean = false,
    /** 数据密钥密文：v3 为 "V3:..."（PIN + Keystore 双因子），旧值为纯 Base64（仅 Keystore） */
    val wrappedKey: String = "",
    /** 指纹解锁用的数据密钥密文（"BIO:" 前缀，由生物识别 Keystore 密钥包裹） */
    val bioWrappedKey: String = "",
    /** 连续输错 PIN 的次数，用于指数退避 */
    val failedAttempts: Int = 0,
    /** 锁定截止时间（毫秒时间戳），在此之前拒绝校验 */
    val lockedUntil: Long = 0L,
    /**
     * 内容的保存方式："hidden" 只改名并移入应用私有目录（默认），
     * "encrypt" 逐块加密改写。只在保险箱为空时允许切换，
     * 已有条目按自己的 storedName 前缀判断格式，不跟着这个字段变。
     *
     * 默认值改成 hidden 的理由：加密逐块改写要把整段视频重写一遍，
     * 一部 40GB 的片子要等很久，很多人在中途就放弃了；
     * 隐藏只要同卷改名，几乎瞬间完成，而「不在相册/文件列表里出现」
     * 才是绝大多数人放保险箱的真实目的。需要真正加密的可以在设置里切，
     * 且只在保险箱为空时才允许切，不会出现一半加密一半隐藏的混合状态。
     */
    val mode: String = "hidden",
    /**
     * 保险箱内禁止截屏 / 录屏（FLAG_SECURE）。
     * 默认开启：保险箱内页、解锁面板与保险箱视频播放都受保护；
     * 关闭后允许在保险箱内截屏，由保险箱右上角「更多」里的开关控制。
     */
    val blockCapture: Boolean = true,
)

/** 排序字段 */
enum class SortKey { NAME, DATE, DURATION, SIZE }
