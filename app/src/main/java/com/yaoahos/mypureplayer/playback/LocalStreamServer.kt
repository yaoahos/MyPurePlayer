package com.yaoahos.mypureplayer.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbRandomReader
import com.yaoahos.mypureplayer.data.SmbServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地视频流服务（127.0.0.1）。
 *
 * 为什么需要它：Android 10+ 分区存储下应用拿不到视频的真实文件路径，而 libVLC 通过
 * `Media(FileDescriptor)` / `Media(AssetFileDescriptor)` 拿到的是「长度未知」的 fd，
 * 内核无法 seek，播几百毫秒就卡住或直接 EndReached（MediaStore 返回的 declaredLength = -1）。
 *
 * 这里在回环地址上开一个支持 HTTP Range 的小服务，把 content:// 以标准 HTTP 资源的形式
 * 交给 libVLC —— 长度、Content-Range、随机 seek 全部正常，且不需要把大文件复制到缓存。
 */
object LocalStreamServer {

    private const val TAG = "LocalStream"
    /** SMB 单次读缓冲：64KB 时一次 2MB 探测要 32 次 SMB READ 往返，放大到 256KB 降到 4~8 次 */
    private const val CHUNK = 256 * 1024

    /**
     * 「开头重读风暴」判定：局域网接收端在 [HEAD_FLOOD_WINDOW_MS] 内重读开头超过
     * [HEAD_FLOOD_HITS] 次，说明它解析不了当前封装。正常电视起播只请求 1~4 次开头；
     * 实测小米电视的 DLNA 接收端遇到 MKV 会在 12 秒里发起 900+ 次 `Range: bytes=0-`，
     * 传输态永远 TRANSITIONING。
     */
    private const val HEAD_FLOOD_WINDOW_MS = 4_000L
    private const val HEAD_FLOOD_HITS = 24

    /** 同时服务的连接数上限：部分电视会预开多路 Range 连接，过小会让后续 seek 排队 */
    private val servePermits = kotlinx.coroutines.sync.Semaphore(12)

    /**
     * 单次 HTTP 响应的最大字节数。
     *
     * 电视常发 `Range: bytes=0-`（直到文件尾）。若照单全收，几十 GB 的大文件会被
     * 一个连接从头灌到尾、长时间占住 SMB 读锁，电视想发新的 Range（读索引 / seek）
     * 就得排队，表现为「设备一直显示接受中、始终不开始播」。按 16MB 截断并正确返回
     * 206 Content-Range，客户端会自然按块继续请求（miniDLNA / Jellyfin 的通行做法）。
     */
    private const val MAX_STREAM_CHUNK = 16L * 1024 * 1024

    /**
     * DLNA.ORG_OP=01（支持字节 Range 定位）、DLNA.ORG_CI=0（不转码）、
     * Flags 标记 Streaming 传输模式；与 miniDLNA / Jellyfin DLNA 的直连流口径一致。
     */
    private const val DLNA_FEATURES =
        "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registry = ConcurrentHashMap<String, Entry>()

    private data class Entry(
        val uri: Uri,
        val mime: String,
        val sizeHint: Long,
        /** 这个 token 是给 127.0.0.1 还是给局域网设备用的，两者不共用 token */
        val host: String = "127.0.0.1",
        /** 非空的 SMB 条目由 SmbRandomAccessFile 供数，用于 DLNA 电视经 HTTP 拉流 */
        val smbServer: SmbServer? = null,
        val smbUrl: String? = null,
        /** 作为外挂字幕等普通本地文件供流时的绝对路径（不经 MediaStore） */
        val localFile: String? = null,
        /** 片长（毫秒），供 TimeSeekRange.dlna.org 按时间定位换算字节偏移 */
        @Volatile var durationMs: Long = 0L,
    ) {
        /** 局域网 token 首次访问后绑定客户端 IP；本机 token 只允许回环访问 */
        @Volatile
        var boundClient: String? = null

        /**
         * 最近一次被访问的时间（单调时钟），用于 token 滑动过期。
         *
         * token 本身不带时间信息，同网段任何人拿到一次 URL 就能一直读；
         * 这里让「超过 TTL 没有任何新请求」的条目失效 —— 既给了有效期，
         * 又不会把播了十几个小时的流踢掉（播放中每隔几秒就有 Range 请求）。
         * 用 elapsedRealtime 而不是 wall clock，改系统时间不会让 token 永久有效。
         */
        @Volatile
        var lastAccess: Long = SystemClock.elapsedRealtime()

        /**
         * SMB 播放句柄复用：播放过程中 Media3 会连续发几十上百个 Range 请求，
         * 每次都新建句柄意味着多 3 次 SMB 往返（Open/QueryInfo/Close），
         * 这是快进"一卡一卡"的主因。缓存同一个句柄，按偏移读。
         * 读取走 [SmbRandomReader.readAt]：定位与读在同一次加锁内完成，
         * serve() 每个请求一个协程也不会串位。
         */
        @Volatile
        var smbHandle: SmbRandomReader? = null
        val smbLock = Any()
        @Volatile
        var smbSize: Long = -1L

        /** 正在使用 [smbHandle] 的并发 Range 请求数；>0 时谁都不能关这个共享句柄 */
        var smbUsers: Int = 0

        /** 已请求关闭：等最后一个并发使用者归还后立刻关掉句柄 */
        @Volatile
        var closeRequested: Boolean = false

        fun acquireSmbHandle(server: SmbServer, url: String): SmbRandomReader? = synchronized(smbLock) {
            smbUsers++
            smbHandle ?: runCatching { SmbClient.randomAccessCast(server, url) }
                .getOrNull()?.also { smbHandle = it }
        }

        fun releaseSmbHandle(close: Boolean = false) {
            synchronized(smbLock) {
                if (smbUsers > 0) smbUsers--
                if ((close || closeRequested) && smbUsers == 0) {
                    closeRequested = false
                    closeLocked()
                }
            }
        }

        /** 有并发使用者时不关，交给最后一个 releaseSmbHandle 收尾（原语义保留） */
        fun closeSmbHandle(): Boolean = synchronized(smbLock) {
            if (smbUsers > 0) {
                closeRequested = true
                false
            } else {
                closeRequested = false
                closeLocked()
                true
            }
        }

        private fun closeLocked() {
            runCatching { smbHandle?.close() }
            smbHandle = null
            smbSize = -1L
        }

        /**
         * 开头重读统计（见 [HEAD_FLOOD_WINDOW_MS]）。只在真正判定为风暴后置位，
         * 投屏层轮询到标记就快速失败，不必等满三轮 SOAP 重试；新一轮投屏前由
         * [LocalStreamServer.resetHeadFlood] 清掉。
         */
        private val headFloodLock = Any()
        private var headFloodWindowStart = 0L
        private var headFloodHits = 0

        /** 本 token 是否已被局域网接收端实际请求过视频流（用于区分「电视根本没拉流」与「拉了流但卡住」） */
        @Volatile
        var lanStreamRequested: Boolean = false
            private set

        fun markLanStream() {
            lanStreamRequested = true
        }

        @Volatile
        var headFlooding: Boolean = false
            private set

        fun noteZeroStartRequest(now: Long) {
            synchronized(headFloodLock) {
                if (headFlooding) return
                if (now - headFloodWindowStart > HEAD_FLOOD_WINDOW_MS) {
                    headFloodWindowStart = now
                    headFloodHits = 0
                }
                headFloodHits++
                if (headFloodHits >= HEAD_FLOOD_HITS) headFlooding = true
            }
        }

        fun resetHeadFlood() {
            synchronized(headFloodLock) {
                headFloodWindowStart = 0L
                headFloodHits = 0
                headFlooding = false
                lanStreamRequested = false
            }
        }
    }

    /**
     * token 空闲多久后失效：30 分钟没有任何请求即回收。
     * 播放中每隔几秒就有 Range 请求，正常观看不会被踢；暂停很久后再点播放，
     * 播放器会重新拉流，此时 token 已失效则由上层重新生成投屏地址，不会卡死。
     */
    private const val TOKEN_TTL_MS = 30 * 60 * 1000L

    /**
     * 清掉过期条目，顺便避免 registry 随播放过的每个文件无限增长。
     *
     * SMB 句柄关闭可能是网络往返，不能在调用线程（可能是主线程）上直接做：这里只
     * 从 registry 摘掉过期项，真正 close 交给 IO 协程。
     */
    private fun pruneExpired() {
        val now = SystemClock.elapsedRealtime()
        val expired = registry.entries.filter { now - it.value.lastAccess > TOKEN_TTL_MS }
        if (expired.isEmpty()) return
        for ((key, entry) in expired) {
            if (registry.remove(key, entry)) {
                scope.launch { runCatching { entry.closeSmbHandle() } }
            }
        }
    }

    @Volatile
    private var port: Int = 0
    private var serverSocket: ServerSocket? = null
    @Synchronized
    private fun ensureStarted(context: Context): Int {
        val app = context.applicationContext
        appContext = app
        if (port > 0) return port
        // 始终单次绑定 0.0.0.0（同时覆盖 127.0.0.1），不再随投屏开始/结束关闭重绑同一端口：
        // 过去 stopCasting 后的 rebind 会留下端口短暂不可用的窗口，本机切回播放时
        // 正好发 Range 请求就报「连接失败 / 连接超时」。
        // 安全边界由 token 保证：本机 token 只接受 loopback，局域网 token 在停投时立即清除。
        // 端口由系统分配，偶发瞬时失败（旧进程残留/端口耗尽）重试几次，不让一次
        // BindException 在播放页主线程上把应用直接带走。
        var last: Throwable? = null
        val socket = run {
            var bound: ServerSocket? = null
            for (attempt in 0 until 3) {
                try {
                    bound = ServerSocket(0, 16, InetAddress.getByName("0.0.0.0"))
                    break
                } catch (t: Throwable) {
                    last = t
                    runCatching { Thread.sleep(40L) }
                }
            }
            bound ?: throw java.io.IOException("无法启动本地流服务", last)
        }
        serverSocket = socket
        port = socket.localPort
        Log.i(TAG, "stream server on 0.0.0.0:$port")
        scope.launch { acceptLoop(app, socket) }
        return port
    }

    /**
     * 停投后失效全部局域网 token：同网段设备不再能读取，端口保持不重绑以免打断本机播放。
     *
     * 不在调用线程直接关闭 SMB 句柄：投屏失败/断开都在主线程触发，而 smbj 的 close
     * 可能是一次网络往返，会直接把界面卡住。这里先同步摘掉 token（后续请求立刻 404），
     * 句柄关闭丢到 IO 协程，并允许正在进行的 Range 读完后再关。
     */
    @Synchronized
    fun stopLan() {
        val now = SystemClock.elapsedRealtime()
        val removed = ArrayList<Entry>()
        for ((key, entry) in registry.entries.toList()) {
            val expired = now - entry.lastAccess > TOKEN_TTL_MS
            if (expired || entry.host != "127.0.0.1") {
                if (registry.remove(key, entry)) removed += entry
            }
        }
        if (removed.isEmpty()) return
        scope.launch {
            removed.forEach { entry -> runCatching { entry.closeSmbHandle() } }
        }
    }

    private fun tokenOfUrl(url: String): String =
        url.substringBefore('?').substringAfterLast('/').substringBefore('.')

    /** 投屏地址是否已被局域网接收端请求过（Play 后 2.5s 还没有任何请求 = 接收端根本没拉流） */
    fun hasLanStreamRequest(url: String): Boolean =
        registry[tokenOfUrl(url)]?.lanStreamRequested == true

    /** 投屏地址是否正在被接收端反复重读开头（解析不了该封装，实测小米电视遇到 MKV 即如此） */
    fun isHeadFlooding(url: String): Boolean = registry[tokenOfUrl(url)]?.headFlooding == true

    /** 新一轮投屏开始前清掉同一 token 上一次留下的重读风暴标记 */
    fun resetHeadFlood(url: String) {
        registry[tokenOfUrl(url)]?.resetHeadFlood()
    }

    @Volatile
    private var appContext: Context? = null

    /** 把本地视频登记成一个 http 地址（本机播放器用回环地址） */
    fun urlFor(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        durationMs: Long = 0L,
    ): String = buildUrl(context, item, "127.0.0.1", durationMs)

    /** 投屏给局域网设备用的地址（同一个 token，换成设备在 LAN 上可达的 IP） */
    fun lanUrlFor(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        preferredPeer: String? = null,
        durationMs: Long = 0L,
    ): String? {
        val ip = localIpAddress(preferredPeer) ?: return null
        return buildUrl(context, item, ip, durationMs)
    }

    /** 外挂字幕的局域网地址：仅给支持 CaptionInfoEx / 侧载字幕的接收端探测拉取 */
    fun subtitleUrlFor(context: Context, file: File, preferredPeer: String? = null): String? {
        if (!file.isFile || file.length() <= 0L) return null
        val ip = localIpAddress(preferredPeer) ?: return null
        val port = ensureStarted(context)
        pruneExpired()
        val existing = registry.entries.firstOrNull {
            it.value.host == ip && it.value.localFile == file.absolutePath
        }?.key
        val token = existing ?: run {
            val generated = UUID.randomUUID().toString().replace("-", "")
            registry[generated] = Entry(
                uri = Uri.EMPTY,
                mime = subtitleMime(file.name),
                sizeHint = file.length(),
                host = ip,
                localFile = file.absolutePath,
            )
            generated
        }
        val ext = Formats.extensionOf(file.name).ifBlank { "srt" }
        return "http://$ip:$port/s/$token.$ext"
    }

    /**
     * SMB 视频的**本机回环**地址，给缩略图抽帧用。
     *
     * 为什么需要：`MediaMetadataRetriever` 挂在 `SmbMediaDataSource` 上时，
     * MP4 的 moov 常在文件尾部，解码器要「跳到尾部读索引、再跳回首个关键帧」，
     * 两次远距离随机读在 SMB 上极慢 —— 真机实测 18 秒仍取不到帧
     * （日志整批 `数据源抽帧超时 18000ms`）。
     * 而本服务把同一个文件转成支持 Range 的 HTTP 流，MMR 走的是标准 HTTP
     * 语义，命中本地回环，重试与预读都由系统负责，能显著改善。
     */
    fun urlForSmb(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        server: SmbServer,
        durationMs: Long = 0L,
    ): String = smbUrl(context, item, server, "127.0.0.1", durationMs)

    /**
     * SMB 视频投屏地址：电视无法识别 smb://，由本服务用 SMB 随机读转成
     * 支持 Range 的 HTTP 流，电视按需拉取而不必先把几个 GB 文件下载下来。
     */
    fun lanUrlForSmb(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        server: SmbServer,
        preferredPeer: String? = null,
        durationMs: Long = 0L,
    ): String? {
        val ip = localIpAddress(preferredPeer) ?: return null
        return smbUrl(context, item, server, ip, durationMs)
    }

    private fun smbUrl(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        server: SmbServer,
        host: String,
        durationMs: Long,
    ): String {
        val port = ensureStarted(context)
        pruneExpired()
        val existing = registry.entries.firstOrNull {
            it.value.host == host && it.value.smbUrl == item.uri &&
                it.value.smbServer?.id == server.id
        }?.key
        val token = existing ?: UUID.randomUUID().toString().replace("-", "").also {
            registry[it] = Entry(
                uri = Uri.EMPTY,
                mime = mimeOf(item.fileName),
                sizeHint = item.sizeBytes,
                host = host,
                smbServer = server,
                smbUrl = item.uri,
            )
        }
        if (durationMs > 0L) registry[token]?.durationMs = durationMs
        val ext = Formats.extensionOf(item.fileName).ifBlank { "mp4" }
        return "http://$host:$port/v/$token.$ext"
    }

    private fun buildUrl(
        context: Context,
        item: com.yaoahos.mypureplayer.data.VideoItem,
        host: String,
        durationMs: Long,
    ): String {
        val p = ensureStarted(context)
        pruneExpired()
        val existing = registry.entries.firstOrNull {
            it.value.host == host && it.value.uri.toString() == item.uri
        }?.key
        val token = existing ?: UUID.randomUUID().toString().replace("-", "").also {
            registry[it] = Entry(
                Uri.parse(item.uri),
                mimeOf(item.fileName),
                item.sizeBytes,
                host = host,
            )
        }
        if (durationMs > 0L) registry[token]?.durationMs = durationMs
        val ext = Formats.extensionOf(item.fileName).ifBlank { "mp4" }
        return "http://$host:$p/v/$token.$ext"
    }

    /**
     * 取当前 Wi-Fi / 以太网的 IPv4。
     *
     * 多网卡（Wi-Fi + 虚拟网卡 / 以太网）时，若告诉电视一个它不可达的源 IP，
     * 表现就是「能发现设备、点投屏却一直加载不出来」。因此传入电视 IP 时
     * 优先选与它同 /24 网段的本机地址。
     */
    private fun localIpAddress(preferredPeer: String? = null): String? = runCatching {
        val nics = NetworkInterface.getNetworkInterfaces().toList().filter { ni ->
            ni.isUp && !ni.isLoopback &&
                !ni.name.startsWith("tun", ignoreCase = true) &&
                !ni.name.startsWith("ppp", ignoreCase = true) &&
                !ni.name.startsWith("vpn", ignoreCase = true) &&
                !ni.name.startsWith("dummy", ignoreCase = true)
        }
        val candidates = nics
            .flatMap { ni -> ni.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
        val peerPrefix = preferredPeer?.substringBeforeLast('.')
        peerPrefix?.let { p -> candidates.firstOrNull { it.substringBeforeLast('.') == p } }
            ?: candidates.firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") }
            ?: candidates.firstOrNull()
    }.getOrNull()

    /** 同 /24 局域网子网判断，用于兼容电视多接口拉流 */
    private fun sameLocalSubnet(a: String, b: String): Boolean =
        a.substringBeforeLast('.') == b.substringBeforeLast('.')

    /** MIME 全项目统一映射（见 [Formats.videoMimeOf]），未知封装回 octet-stream */
    private fun mimeOf(fileName: String): String = Formats.videoMimeOf(fileName)

    private fun subtitleMime(fileName: String): String = when (Formats.extensionOf(fileName)) {
        "vtt" -> "text/vtt; charset=utf-8"
        "srt" -> "application/x-subrip; charset=utf-8"
        else -> "text/plain; charset=utf-8"
    }

    private suspend fun acceptLoop(context: Context, socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                // accept 遇到瞬时资源错误时不能停服，否则本机播放与投屏会一起失效；
                // 只有 socket 已关闭才退出循环。
                if (socket.isClosed) break
                delay(200)
                continue
            }
            scope.launch {
                // 并发上限：异常客户端（连接后不发数据）最多占满 8 个许可，
                // 不会把 IO 线程池耗尽影响正常播放
                servePermits.withPermit { runCatching { serve(context, client) } }
            }
        }
    }

    private fun serve(context: Context, socket: Socket) {
        socket.use { s ->
            s.soTimeout = 20_000
            // 顺带清理过期条目：投屏结束后若不再生成新 URL，SMB 句柄也能被回收
            pruneExpired()
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]

            var rangeHeader: String? = null
            var timeSeekHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                when {
                    line.startsWith("Range:", ignoreCase = true) ->
                        rangeHeader = line.substringAfter(':').trim()
                    line.startsWith("TimeSeekRange.dlna.org:", ignoreCase = true) ->
                        timeSeekHeader = line.substringAfter(':').trim()
                }
            }

            val name = path.substringBefore('?').substringAfterLast('/')
            val token = name.substringBefore('.')
            val entry = registry[token]
            Log.d(
                TAG,
                "HTTP $method token=${token.take(6)} from=${s.inetAddress.hostAddress} " +
                    "range=${rangeHeader ?: "-"} timeSeek=${timeSeekHeader ?: "-"} found=${entry != null}",
            )
            if (entry == null) {
                writeSimple(s, 404, "Not Found", "")
                return
            }
            // token 与访问来源绑定：本机地址只接受回环，局域网地址首次访问后锁定那台设备。
            // 之前同网段任意设备拿到一次 URL 就能在 6 小时内持续读取对应文件。
            val clientIp = s.inetAddress.hostAddress.orEmpty().substringBefore('%')
            if (entry.host == "127.0.0.1") {
                if (!s.inetAddress.isLoopbackAddress) {
                    Log.w(TAG, "拒绝局域网访问本机专用 token")
                    writeSimple(s, 403, "Forbidden", "")
                    return
                }
            } else {
                val bound = entry.boundClient
                if (bound == null) {
                    entry.boundClient = clientIp
                } else if (!sameLocalSubnet(bound, clientIp)) {
                    // 部分电视的控制连接与媒体连接走不同源 IP；放宽到同 /24 子网，
                    // 既兼容多接口拉流，又阻止其它网段或公网设备复用 token。
                    Log.w(TAG, "拒绝其它网段复用投屏 token: $bound vs $clientIp")
                    writeSimple(s, 403, "Forbidden", "")
                    return
                }
            }
            // 滑动过期：播放过程中每个 Range 请求都会刷新时间，只有彻底没人用的地址才失效
            if (SystemClock.elapsedRealtime() - entry.lastAccess > TOKEN_TTL_MS) {
                registry.remove(token)
                Log.w(TAG, "串流地址已过期，拒绝访问")
                writeSimple(s, 410, "Gone", "地址已过期")
                return
            }
            entry.lastAccess = SystemClock.elapsedRealtime()
            // 统计局域网接收端「开头重读」：正常起播只请求 1~4 次，解析不了的封装会刷屏
            if (entry.host != "127.0.0.1") {
                entry.markLanStream()
                if (rangeHeader == null || rangeHeader.trim().startsWith("bytes=0-")) {
                    entry.noteZeroStartRequest(entry.lastAccess)
                }
            }

            val localFile = entry.localFile
            if (localFile != null) {
                serveLocalFile(s, entry, File(localFile), method, rangeHeader)
                return
            }

            val smbServer = entry.smbServer
            val smbUrl = entry.smbUrl
            if (smbServer != null && smbUrl != null) {
                serveSmb(s, entry, smbServer, smbUrl, method, rangeHeader, timeSeekHeader)
                return
            }

            val pfd = runCatching { context.contentResolver.openFileDescriptor(entry.uri, "r") }
                .getOrNull() ?: run {
                writeSimple(s, 404, "Not Found", "")
                return
            }

            pfd.use { descriptor ->
                val total = descriptor.statSize.takeIf { it > 0 } ?: entry.sizeHint
                if (total <= 0) {
                    writeSimple(s, 500, "Internal Server Error", "")
                    return
                }
                val timeSeek = if (method == "HEAD") null
                else resolveTimeSeek(timeSeekHeader, total, entry.durationMs)
                val r = timeSeek?.let { Triple(it.first, it.second, true) }
                    ?: resolveRange(rangeHeader, total)
                if (r == null) {
                    writeSimple(s, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
                    return
                }
                val start = r.first
                // 与 SMB / miniDLNA / Jellyfin 一致：GET 单次最多发 16MB 并返回准确的 206
                // Content-Range，电视按块续拉；否则 `Range: bytes=0-` 会让单个连接霸占
                // 整个多 GB 文件，电视的 Seek/探测请求只能排队，表现为「一直接收中」。
                // HEAD 探测仍报完整文件大小，不截断。
                val end = if (method == "HEAD") {
                    total - 1
                } else {
                    minOf(r.second, start + MAX_STREAM_CHUNK - 1)
                }
                val partial = method != "HEAD" && r.third
                val header = mediaHeader(
                    mime = entry.mime,
                    start = start,
                    end = end,
                    total = total,
                    partial = partial,
                    timeSeek = timeSeek != null,
                    durationMs = entry.durationMs,
                )
                Log.d(
                    TAG,
                    "响应 $method token=${token.take(6)} ${if (partial) 206 else 200} " +
                        "bytes=$start-$end/$total timeSeek=${timeSeek != null}",
                )

                if (method == "HEAD") {
                    s.getOutputStream().write(header.toByteArray())
                    s.getOutputStream().flush()
                    return
                }

                FileInputStream(descriptor.fileDescriptor).use { fis ->
                    fis.channel.position(start)
                    val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                    out.write(header.toByteArray())
                    var remaining = end - start + 1
                    // 本地文件无 SMB 锁竞争，64KB 读缓冲足够；不必按 SMB 的 256KB 分块占内存
                    val buffer = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val want = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = fis.read(buffer, 0, want)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        remaining -= read
                    }
                    out.flush()
                }
            }
        }
    }

    /** 外挂字幕等普通本地文件：整文件或单段 Range 返回，不占 SMB 连接 */
    private fun serveLocalFile(
        socket: Socket,
        entry: Entry,
        file: File,
        method: String,
        rangeHeader: String?,
    ) {
        val total = file.length()
        if (total <= 0L) {
            writeSimple(socket, 404, "Not Found", "")
            return
        }
        val r = resolveRange(rangeHeader, total)
        if (r == null) {
            writeSimple(socket, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
            return
        }
        val start = r.first
        // 字幕文件通常只有几十 KB，不截断；仍按同一个 MAX_STREAM_CHUNK 上限兜底
        val end = if (method == "HEAD") {
            total - 1
        } else {
            minOf(r.second, start + MAX_STREAM_CHUNK - 1)
        }
        val partial = method != "HEAD" && r.third
        val header = buildString {
            append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${entry.mime}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${end - start + 1}\r\n")
            if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            val out = socket.getOutputStream()
            out.write(header.toByteArray())
            if (method != "HEAD") {
                FileInputStream(file).use { fis ->
                    fis.channel.position(start)
                    var remaining = end - start + 1
                    val buf = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            out.flush()
        }
    }

    /**
     * DLNA 媒体响应头。
     *
     * contentFeatures / transferMode 与 miniDLNA、Jellyfin DLNA 直连流一致：
     * 部分电视没看到 DLNA.ORG_OP / Streaming 头时会退化成「先整段下载」或拒绝续播。
     */
    private fun mediaHeader(
        mime: String,
        start: Long,
        end: Long,
        total: Long,
        partial: Boolean,
        timeSeek: Boolean,
        durationMs: Long,
    ): String = buildString {
        append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        append("Content-Type: $mime\r\n")
        append("Accept-Ranges: bytes\r\n")
        append("Content-Length: ${end - start + 1}\r\n")
        if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
        append("contentFeatures.dlna.org: $DLNA_FEATURES\r\n")
        append("transferMode.dlna.org: Streaming\r\n")
        if (timeSeek && durationMs > 0L && total > 0L) {
            val startMs = durationMs * start / total
            val endMs = durationMs * (end + 1) / total
            append(
                "TimeSeekRange.dlna.org: npt=${formatNpt(startMs)}-${formatNpt(endMs)}/" +
                    "${formatNpt(durationMs)}\r\n",
            )
        }
        append("Cache-Control: no-store\r\n")
        append("Connection: close\r\n\r\n")
    }

    /** 把 `TimeSeekRange.dlna.org: npt=HH:MM:SS.mmm-` 换算成字节区间，供只支持时间 seek 的接收端 */
    private fun resolveTimeSeek(
        header: String?,
        totalSize: Long,
        durationMs: Long,
    ): Pair<Long, Long>? {
        if (header.isNullOrBlank() || totalSize <= 0L || durationMs <= 0L) return null
        val spec = header.substringAfter("npt=", "").trim().substringBefore(' ')
        if (spec.isEmpty()) return null
        val startStr = spec.substringBefore('-').trim()
        val endStr = spec.substringAfter('-', "").trim()
        val startMs = parseNpt(startStr) ?: return null
        val endMs = if (endStr.isEmpty()) durationMs else (parseNpt(endStr) ?: durationMs)
        val s = startMs.coerceIn(0L, durationMs)
        val e = endMs.coerceIn(s, durationMs)
        val start = (totalSize * (s.toDouble() / durationMs)).toLong().coerceIn(0L, totalSize - 1)
        val end = if (e >= durationMs) totalSize - 1
        else ((totalSize * (e.toDouble() / durationMs)).toLong() - 1L).coerceIn(start, totalSize - 1)
        return start to end
    }

    private fun parseNpt(text: String): Long? {
        if (text.isBlank()) return null
        val parts = text.split(':')
        val sec = when (parts.size) {
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: return null
                val m = parts[1].toDoubleOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                h * 3600 + m * 60 + s
            }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                m * 60 + s
            }
            1 -> parts[0].toDoubleOrNull() ?: return null
            else -> return null
        }
        if (sec.isNaN() || sec < 0) return null
        return (sec * 1000).toLong()
    }

    private fun formatNpt(ms: Long): String {
        val total = ms.coerceAtLeast(0L)
        val h = total / 3_600_000
        val m = (total % 3_600_000) / 60_000
        val s = (total % 60_000) / 1000
        val milli = total % 1000
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", h, m, s, milli)
    }

    /**
     * 解析 Range 头，返回 (start, end, 是否 206)。
     * 无 Range 头按整段 200 处理，`bytes=N-` 一直给到文件结尾：
     * 两者都是流式发送（每次 256KB），不会按文件大小分配内存。
     */
    private fun resolveRange(
        rangeHeader: String?,
        total: Long,
    ): Triple<Long, Long, Boolean>? {
        if (total <= 0L) return null
        var start = 0L
        var end = total - 1
        var partial = false
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
            val fromStr = spec.substringBefore('-').trim()
            val toStr = spec.substringAfter('-').trim()
            partial = true
            if (fromStr.isNotEmpty()) {
                // 非法 Range 不能静默吞成 0~结尾：播放器会以为拿到了正确数据，
                // 实际却从头开始解析，表现为画面错位/一直缓冲。这里明确回 416。
                start = fromStr.toLongOrNull()?.coerceAtLeast(0L) ?: return null
                if (toStr.isNotEmpty()) {
                    end = toStr.toLongOrNull() ?: return null
                }
            } else if (toStr.isNotEmpty()) {
                // bytes=-N 表示末尾 N 字节
                val suffix = toStr.toLongOrNull()?.coerceAtLeast(0L) ?: return null
                start = (total - suffix).coerceAtLeast(0L)
            }
        }
        end = end.coerceAtMost(total - 1)
        if (start > end || start >= total) return null
        return Triple(start, end, partial)
    }

    /**
     * 用 SMB 随机读给 DLNA 电视提供一个支持 Range 的 HTTP 流。
     *
     * 关键点是「边读边发」而不是先读进内存再发：
     * 过去每个请求最多 2MB，电视要连续放一部高码率片子，就得每 0.1~0.3 秒重开一次
     * TCP 连接、重新发一次 Range——投屏表现就是画面一顿一顿、缓冲圈反复转甚至放不出来。
     * 现在一个请求按 Range 一直流到结尾（电视关连接即自然结束），
     * 每次只占一个 256KB 缓冲，内存可控，吞吐也不再被请求数卡住。
     */
    private fun serveSmb(
        socket: Socket,
        entry: Entry,
        server: SmbServer,
        url: String,
        method: String,
        rangeHeader: String?,
        timeSeekHeader: String?,
    ) {
        // 复用同一个 SMB 句柄：首次打开时创建一次，之后每个 Range 只做 seek+read，
        // 不再重复 Open/QueryInfo/Close 三次 SMB 往返（快进卡顿的主因）。
        val raf: SmbRandomReader? = entry.acquireSmbHandle(server, url)
        if (raf == null) {
            entry.releaseSmbHandle()
            writeSimple(socket, 404, "Not Found", "")
            return
        }
        var closeHandleOnRelease = false
        // 文件大小缓存：优先用登记时的 sizeHint，省掉每次 raf.length() 的 QUERY_INFO 往返。
        val total = synchronized(entry.smbLock) {
            if (entry.smbSize <= 0L) {
                entry.smbSize = runCatching { raf.length() }.getOrDefault(0L)
            }
            entry.smbSize
        }.let { if (it > 0L) it else entry.sizeHint }
        if (total <= 0L) {
            entry.releaseSmbHandle()
            writeSimple(socket, 500, "Internal Server Error", "")
            return
        }
        val timeSeek = if (method == "HEAD") null
        else resolveTimeSeek(timeSeekHeader, total, entry.durationMs)
        val r = timeSeek?.let { Triple(it.first, it.second, true) }
            ?: resolveRange(rangeHeader, total)
        if (r == null) {
            entry.releaseSmbHandle()
            writeSimple(socket, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
            return
        }
        val start = r.first
        // HEAD 探测要报完整文件大小，只有 GET 才按块截断；SMB 大文件必须分块，
        // 否则单个 Range 长连接会占住读通道（16MB 块在重连次数与吞吐之间折中）
        val rawEnd = r.second
        val needClamp = method != "HEAD" && rawEnd - start + 1 > MAX_STREAM_CHUNK &&
            (timeSeek != null || (rangeHeader != null &&
                rangeHeader.startsWith("bytes=", ignoreCase = true) &&
                rangeHeader.removePrefix("bytes=").substringBefore(',').substringAfter('-', "").trim().isEmpty()))
        val clamped = if (method == "HEAD") (total - 1) to false
            else if (needClamp) (start + MAX_STREAM_CHUNK - 1) to true
            else rawEnd to r.third
        val end = clamped.first
        val partial = clamped.second

        val header = mediaHeader(
            mime = entry.mime,
            start = start,
            end = end,
            total = total,
            partial = partial,
            timeSeek = timeSeek != null,
            durationMs = entry.durationMs,
        )
        Log.d(
            TAG,
            "SMB 响应 $method ${if (partial) 206 else 200} " +
                "bytes=$start-$end/$total timeSeek=${timeSeek != null}",
        )
        if (method == "HEAD") {
            runCatching {
                socket.getOutputStream().write(header.toByteArray())
                socket.getOutputStream().flush()
            }
            entry.releaseSmbHandle()
            return
        }

        // 电视端播放器普遍开了交互式小缓冲，TCP 发送窗口小了就会被判定为卡顿
        runCatching { socket.sendBufferSize = 512 * 1024 }
        runCatching { socket.tcpNoDelay = true }

        // 读块本身就是 256KB，输出层再配 256KB 缓冲纯属重复占内存（最多 12 路并发）；
        // 8KB 只用于把响应头与第一块合并写，减少一次系统调用。
        val out = BufferedOutputStream(socket.getOutputStream(), 8 * 1024)
        out.write(header.toByteArray())
        out.flush()

        var pos = start
        val buf = ByteArray(CHUNK)
        try {
            while (pos <= end) {
                val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                // 定位与读在同一次加锁内完成（readAt），并发 Range 请求不会让读位串掉
                val n = synchronized(entry.smbLock) {
                    runCatching { raf.readAt(pos, buf, 0, want) }.getOrDefault(-1)
                }
                if (n <= 0) {
                    // 只在所有并发 Range 请求都归还后关句柄：过去一个请求读失败就当场
                    // close，另一个请求手里还拿着同一个 raf，下一次 readAt 直接拿到 -1，
                    // 电视端表现为播着播着停住。
                    Log.w(TAG, "SMB 读取中断 offset=$pos")
                    closeHandleOnRelease = true
                    break
                }
                out.write(buf, 0, n)
                pos += n
            }
            out.flush()
        } catch (t: Throwable) {
            // 电视快进/换片会直接断开旧连接，这里属于正常收尾，不当错误上报
            Log.d(TAG, "投屏连接结束于 offset=$pos: ${t.javaClass.simpleName}")
        } finally {
            entry.releaseSmbHandle(close = closeHandleOnRelease)
        }
    }

    private fun writeSimple(socket: Socket, code: Int, reason: String, extraHeaders: String) {
        val body = ""
        val response = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Length: ${body.length}\r\n")
            append("Connection: close\r\n")
            append(extraHeaders)
            append("\r\n")
            append(body)
        }
        runCatching {
            socket.getOutputStream().write(response.toByteArray())
            socket.getOutputStream().flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) return sb.toString().trimEnd('\r')
            if (ch == '\r'.code) continue
            sb.append(ch.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }
}
