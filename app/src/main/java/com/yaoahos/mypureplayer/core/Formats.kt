package com.yaoahos.mypureplayer.core

import java.util.Locale

/**
 * 文件类型白名单与格式化工具。
 *
 * 设计原则：只认「视频」与「字幕」两类。网络共享目录里其它任何文件（图片、文档、压缩包、
 * 音频……）都不会被识别、不会出现在界面上，也无法被加入播放列表。
 */
object Formats {

    /**
     * 视频扩展名白名单。
     *
     * 沿用 libVLC 时代的全集（VLC 能播 wmv / rmvb / mxf 等），而现在的播放内核是 Media3，
     * 其中 wmv / rmvb / mxf / dv / amv 与裸流（h264 / hevc / vp9 / av1）没有对应提取器，
     * 会以「封装格式不受支持」失败。保留它们是为了让文件在界面上可见、可管理，
     * 并不表示一定能播。
     *
     * **TS 系（ts / m2ts / mts / m2t / tp / trp）已整体移除**（2026-13）。
     *
     * 原因不是「懒得修」，而是修不到能用：
     *   · 蓝光原盘的 .m2ts 里 DoVi 信息在 TS 私有段里，Media3 的 `TsExtractor`
     *     **不解析 dvcC box**，于是 DoVi 被当成普通 HEVC 解出来
     *     （实测 `codecs=hvc1.2.4.H153.90 colorTx=6 hdrStatic=false`）；
     *   · 那类片源多是 DoVi **P5**（基座用 ICtCp，没有 HDR10 兼容层），
     *     普通 HEVC 解码器按 BT.709 输出 → **整片荧光绿**；
     *   · 这个失败**不报任何错误**（`onPlayerError` 不触发、状态是 PLAYING、位置在涨），
     *     只能靠人眼看出画面不对；
     *   · 想靠软解兜住也不行：本项目的 FFmpeg AAR 是音频专用精简版
     *     （`llvm-nm` 里只有 `FfmpegAudioDecoder_*`，零视频解码符号）。
     *
     * 所以按用户要求「解决不了就不要显示这个格式」：从白名单里摘掉，
     * 扫描、SMB 浏览、播放列表都会一并过滤 —— 与 `iso` 的处理方式完全一致
     * （`iso` 从来就不在这个集合里，所以它在界面上不存在）。
     *
     * ## 顺带记一下 `iso` 为什么从来就不支持（问过一次的地方）
     *
     * `.iso` 不是「视频格式」，是**光盘镜像**：里面装的是 UDF / ISO9660 文件系统，
     * 真正的视频在 `BDMV/STREAM/` 下的 `.m2ts` 里。要播它必须先挂载（或解析）
     * 那层文件系统、再从中取出视频流。
     *   · Media3 没有 ISO 文件系统的 extractor —— 打开 `.iso` 连视频轨都找不到；
     *   · 就算解析出来，里面装的基本就是 m2ts（蓝光原盘），**m2ts 本身也已不支持**；
     *   · 真要做，得引入一套 UDF 解析器，为一个「容器套容器」的格式付出
     *     比整个播放内核还复杂的代价，收益是零（内容与 m2ts 相同）。
     *
     * 所以 ISO 属于「原理上能做、但不值得做」，而 m2ts 是「做不了」——
     * 两者在界面上的表现一致：不显示。
     */
    val VIDEO_EXTS: Set<String> = hashSetOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "wmv", "flv", "f4v",
        "mpg", "mpeg", "mpe", "m2v", "m1v",
        "vob", "ogv", "ogm", "3gp", "3g2", "asf", "rm", "rmvb", "divx",
        "xvid", "dat", "mxf", "dv", "amv", "mj2", "mjpeg",
        "h264", "h265", "hevc", "vp9", "av1", "f4p", "wtv", "dvr-ms",
    )

    /**
     * 字幕扩展名白名单（用于发现同目录字幕文件、SMB 目录里的字幕）。
     *
     * 只列播放内核真正能渲染的四种：SRT / ASS / SSA / VTT。
     * 此前把 sub / smi / idx / ttml / sbv / sup / pgs 也列进来，点击后会以 TEXT_SSA
     * 交给解析器，多数解析不出内容——用户看到的是「选了字幕但屏幕上一片空白」，
     * 却不知道是格式不支持。宁可不出现在列表里，也不要给一个注定失败的入口。
     */
    val SUBTITLE_EXTS: Set<String> = hashSetOf("srt", "ass", "ssa", "vtt")

    fun extensionOf(name: String): String {
        val idx = name.lastIndexOf('.')
        if (idx <= 0 || idx == name.length - 1) return ""
        return name.substring(idx + 1).lowercase(Locale.ROOT)
    }

    fun isVideo(name: String): Boolean = extensionOf(name) in VIDEO_EXTS

    fun isSubtitle(name: String): Boolean = extensionOf(name) in SUBTITLE_EXTS

    /** 去掉扩展名，作为展示标题 */
    fun stripExtension(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx > 0) name.substring(0, idx) else name
    }

    fun baseName(path: String): String {
        val clean = path.trimEnd('/', '\\')
        val idx = maxOf(clean.lastIndexOf('/'), clean.lastIndexOf('\\'))
        return if (idx >= 0) clean.substring(idx + 1) else clean
    }

    /**
     * 把 `file://` 地址还原成真实文件路径（2026-12-28）。
     *
     * 不用 `Uri.parse(uri).path`：Android 的 Uri 会把 `#` 当 fragment 起点、
     * `?` 当 query 起点，而两个字符合法出现在字幕/视频文件名里（如
     * `[字幕组] 剧名 #01.chs.srt`、`A?B.srt`）。用 Uri.parse 会截掉后缀，
     * 得到别的（或根本不存在的）路径，表现为「选了字幕却挂不上 / 找不到文件」。
     * 这里手工剥掉 `file://`（允许 `file:/` 简写），只解 %xx 百分号转义。
     * 传入非 file:// 的绝对路径时原样返回；其它 scheme 返回 null。
     *
     * 不依赖 `android.net.Uri`（纯 JVM 可测）：`%XX` 逐字节解码，无效转义保留原样。
     */
    fun fileUriToPath(uri: String): String? {
        if (uri.startsWith("/")) return uri
        val head = "file://"
        if (!uri.startsWith(head, ignoreCase = true)) return null
        var rest = uri.substring(head.length)
        // 允许 file://localhost/... 与 file:///... 两种写法
        if (rest.startsWith("localhost/", ignoreCase = true)) rest = rest.substring("localhost".length)
        if (rest.indexOf('%') < 0) return rest
        // 手写百分号解码：URLDecoder 会把 '+' 当空格（文件名里的 + 是字面量），
        // 这里只把合法 %XX 解成字节，其余原样保留。
        val bytes = java.io.ByteArrayOutputStream(rest.length)
        var i = 0
        while (i < rest.length) {
            val c = rest[i]
            if (c == '%' && i + 2 < rest.length) {
                val v = rest.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) {
                    bytes.write(v)
                    i += 3
                    continue
                }
            }
            // 非 %XX：按 UTF-8 原样写入（逐字符，代理对也能正确编码）
            val cp = rest.codePointAt(i)
            val chars = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            bytes.write(chars)
            i += Character.charCount(cp)
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /**
     * 是否是同一部影片的字幕。
     *
     * 判定放宽为「从第一个字符开始的前缀匹配」：视频 `abcd.mp4` 与字幕
     * `abcd123.srt` / `abcd.chs.srt` / `abcd_2.srt` 都算同名，而 `aabcd123.srt`
     * 因为首字符就对不上，不算。以前要求「片名 + 分隔符」才算，导致
     * `abcd123.srt` 这类「片名直接接序号」的字幕在列表里根本不出现。
     *
     * 2026-12-28 补：文件名里的 `[]`、`#`、`～`/`~` 等符号不影响匹配 —— 这里只做
     * 前缀比较、不做任何转义；另有「首部方括号组」与「字幕带方括号组」的宽松兜底
     * （`[字幕组] 剧名.mkv` ↔ `剧名.chs.srt`、`剧名.mkv` ↔ `[字幕组] 剧名.srt`）。
     */
    fun matchesVideo(videoName: String, subtitleName: String): Boolean {
        val v = stripExtension(videoName).lowercase(Locale.ROOT)
        val s = stripExtension(subtitleName).lowercase(Locale.ROOT)
        if (v.isEmpty()) return false
        if (s.startsWith(v)) return true
        // 宽松兜底：去掉「开头的方括号组」（字幕组/发布组标签）后再比前缀
        val vCore = stripLeadingBracketGroups(v).trim()
        val sCore = stripLeadingBracketGroups(s).trim()
        if (vCore.isNotEmpty() && sCore.startsWith(vCore)) return true
        return false
    }

    /** 去掉文件名开头连续的 `[...]` / `（...）` 组（含内部空格），如 `[字幕组] 剧名` → `剧名` */
    private fun stripLeadingBracketGroups(name: String): String {
        var t = name
        while (true) {
            if (t.startsWith("[")) {
                val end = t.indexOf(']')
                if (end <= 0) break
                t = t.substring(end + 1).trimStart(' ', '-', '_', '.')
                continue
            }
            if (t.startsWith("（")) {
                val end = t.indexOf('）')
                if (end <= 0) break
                t = t.substring(end + 1).trimStart(' ', '-', '_', '.')
                continue
            }
            break
        }
        return t
    }

    /**
     * 自动加载用的判定：与 [matchesVideo] 同一套前缀规则，避免出现
     * 「字幕列表里看得到、却不会自动挂上」的不一致。
     */
    fun matchesVideoStrict(videoName: String, subtitleName: String): Boolean =
        matchesVideo(videoName, subtitleName)

    /**
     * 候选字幕的优先级：完全同名 > 中文（chs / chi / zh） > 数字后缀（1 / 2 / 3） > 其它。
     * 数字越小越优先，用来在同目录多个「同名」字幕里挑一个自动挂上。
     */
    fun subtitlePriority(videoName: String, subtitleName: String): Int {
        val base = stripExtension(subtitleName).lowercase(Locale.ROOT)
        val video = stripExtension(videoName).lowercase(Locale.ROOT)
        if (base == video) return 0
        if (listOf("chs", "chi", "zh", "zhcn", "sc", "simplified").any { base.endsWith(".$it") }) return 1
        val tail = base.removePrefix(video).trim('.' , '_', '-')
        return if (tail.toIntOrNull() != null) 2 else 3
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "00:00"
        // 不足 1 秒的真实时长（例如 988ms）按秒取整会得到 00:00，看着像没时长。
        // 只把这一档提到 00:01；不做全局四舍五入，否则 59.6s 会显示成 01:00、
        // 播放进度也会出现「显示播完了其实没播完」的错位。
        if (ms < 1000L) return "00:01"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%02d:%02d", m, s)
    }

    fun formatSize(bytes: Long): String {
        // 0 与负数返回「0 B」而不是空串（2026-12-15 用户反馈详情里「总大小」整行空白）。
        // 空目录合计就是 0，返回空串会让这一栏看起来像没取到数据（还带一条空白行）。
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var i = 0
        while (value >= 1024 && i < units.lastIndex) {
            value /= 1024
            i++
        }
        return if (i == 0) "${bytes} B" else String.format(Locale.ROOT, "%.1f %s", value, units[i])
    }

    /** 相对时间，用于历史列表 */
    fun formatAgo(timestamp: Long, now: Long = System.currentTimeMillis()): String {
        val diff = (now - timestamp).coerceAtLeast(0L)
        val minute = 60_000L
        val hour = 60 * minute
        val day = 24 * hour
        return when {
            diff < minute -> "刚刚"
            diff < hour -> "${diff / minute} 分钟前"
            diff < day -> "${diff / hour} 小时前"
            diff < 30 * day -> "${diff / day} 天前"
            else -> formatDate(timestamp)
        }
    }

    /**
     * 全项目唯一的日期/时间格式化入口。
     *
     * 之前 `SimpleDateFormat("yyyy-MM-dd HH:mm")` 在 10 多个文件里各写各的，
     * 每处都在调用点 `new` 一个（列表里逐行调用就是逐行建对象、逐行解析时区），
     * 而且格式不统一（有的 `MM-dd`、有的带秒）。这里统一成三个用途明确的档位，
     * 内部复用同一个 ThreadLocal 实例。
     */
    private val dateTimeFormat = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    }
    private val dateFormat = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    }
    private val shortDateTimeFormat = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() = java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    /** `yyyy-MM-dd HH:mm`（详情、串流、备份时间这些要完整但不含秒的地方） */
    fun formatDateTime(ms: Long): String =
        dateTimeFormat.get()!!.format(java.util.Date(ms))

    /** `yyyy-MM-dd`（只关心哪一天） */
    fun formatDate(ms: Long): String =
        dateFormat.get()!!.format(java.util.Date(ms))

    /** `MM-dd HH:mm`（空间紧张的列表副标题） */
    fun formatShortDateTime(ms: Long): String =
        shortDateTimeFormat.get()!!.format(java.util.Date(ms))

    /**
     * 视频文件的 MIME 类型（全项目唯一映射表：本地分享与本地流服务器共用）。
     *
     * fallback：HTTP 服务给未知封装回 application/octet-stream（非法 Content-Type
     * 会让部分播放器拒绝）；系统分享面板回 video 通配（让接收方按视频处理）。
     */
    fun videoMimeOf(fileName: String, fallback: String = "application/octet-stream"): String =
        when (extensionOf(fileName)) {
            "mp4", "m4v", "mj2", "mjpeg", "h264", "h265", "hevc" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi", "divx", "xvid" -> "video/x-msvideo"
            "ts", "m2ts", "mts", "m2t", "tp", "trp" -> "video/mp2t"
            "flv", "f4v", "f4p" -> "video/x-flv"
            "3gp", "3g2" -> "video/3gpp"
            "wmv", "asf", "wtv", "dvr-ms" -> "video/x-ms-wmv"
            "rm", "rmvb" -> "video/x-pn-realvideo"
            "mpg", "mpeg", "mpe", "m2v", "m1v", "vob", "dat" -> "video/mpeg"
            "ogv", "ogm" -> "video/ogg"
            "mxf" -> "application/mxf"
            else -> fallback
        }
}
