package com.yaoahos.mypureplayer.data

import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.yaoahos.mypureplayer.core.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 一次连接探测的结果。
 * [hint] 非空表示「连上了，但还有需要用户处理的点」，例如没填默认共享目录。
 */
data class SmbProbe(
    val shares: List<String>,
    val hint: String? = null,
)

/**
 * SMB2/SMB3 目录浏览与随机读取。
 *
 * 传输层是 smbj 0.15：一条 TCP 连接上可以同时挂多个请求（SMB2 多路复用），
 * 完整支持 SMB3 的签名与传输加密，仅支持 SMB2/3。
 *
 * 分工：浏览 / 过滤 / 字幕探测 / 抽帧 / 播放全部走这里，不再把 smb:// 交给外部播放器。
 */
object SmbClient {

    private data class Key(
        val id: Long,
        val host: String,
        val user: String,
        val pass: String,
        val domain: String,
    )

    /** 播放用连接（列表、字幕、播放数据源） */
    private val connections = ConcurrentHashMap<Key, SmbConnection>()

    /**
     * 建连时所在的网络代次（[NetworkState.generation]）。
     *
     * 切 Wi-Fi / 断网重连之后，旧 TCP 在本机仍是 `ESTABLISHED`，`isAlive` 照样 true，
     * 于是连接池把死连接交给调用方，一次读写要等满 60 秒才报错 —— 用户看到的是
     * 「换了网络之后 SMB 进不去，也没有任何提示」。代次一比不一致就丢掉重建，
     * 不需要等超时，也不需要在界面上解释什么。
     */
    private val connectionGeneration = ConcurrentHashMap<Key, Int>()

    /** 上一次取连接时看到的网络代次；与 [NetworkState.generation] 不等就整池作废 */
    @Volatile
    private var cachedGeneration: Int = NetworkState.generation

    /**
     * 预览专用连接（抽帧、读封面）。
     *
     * smbj 本身支持一条连接上并发多请求，理论上不必再拆。但抽帧是一屏十几个文件
     * 同时挖头部，会把 SequenceWindow 的并发槽占满，让随后的播放读排在后面。
     * 拆成两条连接后，抽帧再密也不会影响起播与快进，代价只是一条空闲 TCP。
     */
    private val previewConnections = ConcurrentHashMap<Key, SmbConnection>()

    /** 投屏供流专用连接：大文件经本机 HTTP 喂电视时，不与本机播放、缩略图抽帧抢同一条 SMB 会话 */
    private val castConnections = ConcurrentHashMap<Key, SmbConnection>()

    /** 空闲多久后不再直接复用连接（见 SmbConnection.isIdleUnused） */
    private const val IDLE_REUSE_MS = 45_000L

    /**
     * 关闭连接用的单线程。半死连接上的 close 可能要等共享锁很久，
     * 放到这里执行就不会把起播预检、列表刷新这些调用方一起拖住。
     */
    private val closer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "smb-close").apply { isDaemon = true }
    }

    private fun keyOf(server: SmbServer) =
        Key(server.id, server.host, server.username, server.password, server.domain)

    private fun hostOf(server: SmbServer): String = SmbInput.parse(server.host).host

    /**
     * 取连接并在失效时重建一次。
     *
     * 服务端 休眠、Wi-Fi 切换、路由器重启都会让已有 TCP 静默失效，smbj 抛
     * TransportException / SMBRuntimeException。这类失败重连一次通常就好了；
     * 而「路径不存在」「拒绝访问」这类业务错误重试没有意义，直接抛给上层翻译。
     */
    private fun <T> withConnection(
        server: SmbServer,
        preview: Boolean,
        cast: Boolean = false,
        block: (SmbConnection) -> T,
    ): T {
        // 两条「不用发请求就已经确定失败」的判断，必须在取连接之前：
        //  - 没有局域网承载：移动数据给不出通往 192.168.x.x 的路由；
        //  - 有 Wi-Fi 但网段里不含这台服务器（出门连了酒店 / 公司 Wi-Fi）：
        //    SYN 必然无人应答，只能等 3 秒建连超时。
        // 两者都是读本机 LinkProperties 就能回答的，耗时可忽略。放在这里而不是
        // 各个调用方，是为了让列表、探测、播放、缩略图所有入口口径一致 ——
        // 以前只有 list() 判了断网，probe/播放那条路照旧白等。
        if (!NetworkState.hasLan()) throw NoLanException()
        if (NetworkState.lanMismatch(hostOf(server))) {
            throw LanMismatchException(server.name)
        }
        val map = when {
            cast -> castConnections
            preview -> previewConnections
            else -> connections
        }
        val key = keyOf(server)
        // 网络换过一代（切 Wi-Fi、断网重连、VPN 上下线）就把旧连接全部作废：
        // 它在本机还是 ESTABLISHED，但包已经送不到对端，读写要等满 60 秒超时。
        // 只清这台服务器的没有必要 —— 换代是全网络的事件，顺手把两张表都扫一遍。
        val gen = NetworkState.generation
        if (cachedGeneration != gen) {
            cachedGeneration = gen
            dropAllConnections()
        }
        var conn = map[key]
        // 空闲复用保护（2026-12-28 真机「生图后进目录连接超时」）：服务端/系统会静默
        // 回收空闲的 SMB 会话，而本机 socket 仍显示 ESTABLISHED；直接复用它，一次
        // TREE_CONNECT 要等满 25 秒请求超时，上层 12 秒的列表等待早已报「刷新超时」。
        // 空闲超过阈值且没有打开的读句柄时，主动丢弃换新连接（重新握手约百毫秒）。
        if (conn != null && conn.isIdleUnused(System.currentTimeMillis(), IDLE_REUSE_MS)) {
            if (map.remove(key, conn)) {
                closeLater(conn)
                connectionGeneration.remove(key)
                conn = null
            }
        }
        // 建连（最长 20s 的 TCP 握手）放在 map 之外做，再用 putIfAbsent 原子登记：
        // computeIfAbsent 会把建连关进桶锁，同 key 并发请求会被一起阻塞到超时。
        if (conn != null && connectionGeneration[key] != gen) {
            // 兜底：池子里还有换代之前建的连接（dropAll 之前已被别的线程取出）
            map.remove(key)?.let { closeLater(it) }
            connectionGeneration.remove(key)
            conn = null
        }
        if (conn == null || !conn.isAlive) {
            // 缓存的连接可能已被服务端单方面断开（休眠唤醒、Wi-Fi 切换）。
            // 拿这种「死连接」去做读写，要等满读写超时（几十秒）才抛 TransportException，
            // 表现就是历史里点开视频转圈很久。取用时先探活，死的直接换一条。
            val stale = conn
            val fresh = openTracked(server)
            val raced = if (stale == null) {
                map.putIfAbsent(key, fresh)
            } else if (map.replace(key, stale, fresh)) {
                // 同样不能在调用线程上 close：死连接上的共享锁可能正被另一个
                // 阻塞在读写超时的线程持有，同步关会把取连接这一步一起拖住
                closeLater(stale)
                null
            } else {
                map[key]
            }
            if (raced != null) {
                closeLater(fresh)
                conn = raced
            } else {
                conn = fresh
                connectionGeneration[key] = gen
            }
        }
        return try {
            conn.markUsed()
            val result = try {
                block(conn)
            } catch (t: Throwable) {
                if (!isTransportFailure(t)) throw t
                Log.w("SmbClient", "连接失效，重建一次：${server.host}", t)
                // 这条连接已经坏了：挂在它上面的预览句柄全部作废，否则后续读仍是
                // 「DiskShare has already been closed」——出图后连接失效又触发的连锁失败。
                if (preview) evictPreviewHandlesOf(server.id, reason = "连接失效")
                // 原子替换：两个线程同时重建时只有 replace 成功的那条进 map，
                // 输家关掉自己新建的连接，改用赢家那条 —— 否则先建的那条会永久泄漏。
                val fresh = openTracked(server)
                fresh.markUsed()
                if (map.replace(key, conn, fresh)) {
                    // 异步关旧连接：同步 close 可能被旧连接上阻塞的请求/共享锁拖住，
                    // 把调用方（列表、起播预检）一起按到超时。
                    closeLater(conn)
                    block(fresh)
                } else {
                    closeLater(fresh)
                    val winner = map[key] ?: run {
                        // 极端情况：赢家刚建完又被第三个线程移走。兜底重建一条
                        val again = openTracked(server)
                        map[key] = again
                        again
                    }
                    winner.markUsed()
                    block(winner)
                }
            }
            // 只要有一次业务操作成功，就说明当前凭据可用，先前的失败结论作废。
            authFailures.remove(server.id)
            result
        } catch (t: Throwable) {
            // 共享枚举失败（IPC$ 被禁、无权限）不是「连不上服务器」：
            // 不能把它记成认证失败，否则之后即使填了共享目录也会被拦成「凭据未通过」。
            if (!isShareEnumFailure(t)) recordAuthFailure(server, t)
            throw t
        }
    }

    private fun isShareEnumFailure(t: Throwable): Boolean {
        var c: Throwable? = t
        var d = 0
        while (c != null && d < 6) {
            val m = c.message.orEmpty()
            if (c is SmbFailure && (m.contains("共享列表") || m.contains("共享") && m.contains("枚举"))) return true
            if (m.contains("IPC$", ignoreCase = true)) return true
            c = c.cause
            d++
        }
        return false
    }

    /** 建连失败也算认证结论：smbj 的 authenticate() 在 open() 内部就抛了。 */
    private fun openTracked(server: SmbServer): SmbConnection = try {
        SmbConnection.open(server)
    } catch (t: Throwable) {
        recordAuthFailure(server, t)
        throw t
    }

    private fun isTransportFailure(t: Throwable): Boolean {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 8) {
            if (current is TransportException) return true
            // smbj 在共享/连接已关闭时抛的是普通 SMBRuntimeException，
            // 消息里带 connection / closed / transport。这类错误不是业务错误：
            // 多见于另一线程刚重建连接、或服务端休眠后连接被回收，重建一次即可。
            val msg = current.message.orEmpty().lowercase()
            if (current is SMBRuntimeException &&
                (msg.contains("connection") || msg.contains("not connected") ||
                    msg.contains("transport") || msg.contains("closed"))
            ) {
                return true
            }
            if (current is IOException && msg.contains("socket")) return true
            current = current.cause
            depth++
        }
        return false
    }

    /** 目录列表缓存。
     *
     * 进出文件夹、从播放页返回、切回网络页都会重新列一次目录，
     * 缓存一份最近结果，界面可以先用它把列表画出来，再在后台刷新，
     * 这样「进文件夹要等一下」就变成「立刻有内容」。
     */
    private data class CachedDir(val entries: List<SmbEntry>, val at: Long)
    private val dirCache = ConcurrentHashMap<Pair<Long, String>, CachedDir>()
    // 网络共享是只读浏览，目录结构几乎不会变；30 秒太短，进出两层文件夹再回来就过期，
    // 每次都要重列一次（多个 SMB 往返，表现为「进文件夹转圈卡一下」）。放到 5 分钟，
    // 配合下拉刷新 force 强制重列，既秒开又不牺牲数据新鲜度。
    private const val DIR_CACHE_MS = 5 * 60_000L

    /** 同步读缓存：没有则返回 null（不阻塞 UI） */
    fun cachedList(server: SmbServer, path: String): List<SmbEntry>? =
        dirCache[server.id to normalizeDir(path)]?.entries

    /**
     * 最近一次认证失败的结论，按服务器 id 记。
     *
     * 历史/播放列表里的网络条目只存配置，不存「当时有没有连上」。账号密码被改掉后，
     * 点「加入列表」或「在文件夹中显示」会先跳到目录页、再在那里报错退回 —— 用户
     * 看到的是白跑一趟。这里把探测到的认证失败记下来，让这些入口在动手前就能拦下；
     * 一旦配置更新（[invalidate]）或任一次连接成功，记录立刻作废。
     */
    private val authFailures = ConcurrentHashMap<Long, String>()

    /** 这台服务器是否已知认证失败；null 表示没有明确结论。 */
    fun knownAuthFailure(serverId: Long): String? = authFailures[serverId]

    private fun recordAuthFailure(server: SmbServer, t: Throwable) {
        if (!SmbErrors.isAuthFailure(t)) return
        authFailures[server.id] = SmbErrors.headline(t)
    }

    /** 服务器信息变更后清掉连接与各类缓存 */
    fun invalidate(serverId: Long) {
        dropConnections(serverId)
        dirCache.keys.filter { it.first == serverId }.forEach { dirCache.remove(it) }
        previewHandles.keys.filter { it.startsWith("$serverId|") }.forEach { evictPreviewHandle(it) }
        authFailures.remove(serverId)
    }

    /**
     * 只丢连接，[invalidate] 的轻量版。
     *
     * 预检超时说明这条 TCP 很可能已经是半开的（Wi-Fi 切换、路由器重启、服务端 休眠后
     * 对端不再应答，但本机 socket 状态还是 ESTABLISHED，`isAlive` 照样返回 true）。
     * 不清掉的话，下一次点击仍然会复用这条死连接，再等满一次超时 ——
     * 用户看到的是「切了 Wi-Fi 之后怎么点都打不开」，只能杀掉应用才恢复。
     *
     * **关闭必须异步**：`SmbConnection.close()` 要拿共享锁，而半死连接上另一个线程
     * （预热、抽帧）可能正持着这把锁等 60 秒读写超时。同步 close 会让调用方
     * —— 也就是起播预检 —— 一起被按在这里，2.5 秒的超时变成一分钟。
     * 实测过一次：预检在 67 秒后才弹「连接超时」，就是这一句造成的。
     *
     * 不动目录缓存：缓存内容本身与连接健康无关，留着才能让返回列表时秒开。
     */
    /**
     * 网络换代后作废全部连接。
     *
     * 与 [dropConnections] 的区别：这是「网络本身变了」，所有服务器都不再可信。
     * 关闭一律走 [closeLater] —— 死连接上的共享锁可能正被别的线程持有。
     */
    private fun dropAllConnections() {
        connections.keys.forEach { key -> connections.remove(key)?.let { closeLater(it) } }
        previewConnections.keys.forEach { key ->
            previewConnections.remove(key)?.let { closeLater(it) }
        }
        castConnections.keys.forEach { key ->
            castConnections.remove(key)?.let { closeLater(it) }
        }
        connectionGeneration.clear()
        // 连接全部作废，挂在旧连接上的预览句柄也必须一起作废：否则下次 readRange
        // 从 previewHandles 取到的是已经随旧连接关闭的 DiskShare，读它只会一直抛
        // 「DiskShare has already been closed」→ 用户看到的是「生图后连接超时/失败」。
        evictPreviewHandlesOf(null, reason = "网络换代")
        // 目录缓存也一起清：换了网络之后，同一路径下的可读内容可能完全不同
        // （公司 Wi-Fi 与家里服务端撞了同一个 IP 时尤其明显）。
        dirCache.clear()
    }

    fun dropConnections(serverId: Long) {
        connections.keys.filter { it.id == serverId }
            .forEach { connections.remove(it)?.let { c -> closeLater(c) } }
        previewConnections.keys.filter { it.id == serverId }
            .forEach { previewConnections.remove(it)?.let { c -> closeLater(c) } }
        castConnections.keys.filter { it.id == serverId }
            .forEach { castConnections.remove(it)?.let { c -> closeLater(c) } }
        // 整台服务器的连接都丢了（起播预检超时后的清理、配置变更），预览句柄
        // 同样不能再留着 —— 它们全挂在刚被丢掉的连接上。
        evictPreviewHandlesOf(serverId, reason = "连接被重建")
    }

    /**
     * 作废某台服务器（null = 全部）的全部预览句柄。
     *
     * 句柄 key 是 `serverId|url`，前缀匹配即可。强制标死并 close（与看门狗同一口径），
     * 正在读的那一路会立刻抛 IOException 并由上层按「这一轮不走运」重试，
     * 之后新请求拿到的是一条挂在**新连接**上的新句柄，不会再撞已关闭的 DiskShare。
     */
    private fun evictPreviewHandlesOf(serverId: Long?, reason: String) {
        val prefix = serverId?.let { "$it|" }
        val keys = previewHandles.keys.filter { prefix == null || it.startsWith(prefix) }
        if (keys.isEmpty()) return
        for (k in keys) evictPreviewHandle(k, force = true)
        Log.w("SmbClient", "作废预览句柄 ${keys.size} 个（$reason）")
    }

    /**
     * 后台关闭一条连接。
     *
     * 单线程就够：关闭只是收尾，不该并发；用独立线程而不是协程，是因为调用方
     * 可能正处在阻塞的 IO 线程里，不能再往同一个调度器里塞任务。
     */
    private fun closeLater(connection: SmbConnection) {
        runCatching { closer.execute { runCatching { connection.close() } } }
    }

    fun normalizeDir(path: String): String {
        val p = if (path.startsWith("smb://")) path else "smb://$path"
        return if (p.endsWith("/")) p else "$p/"
    }

    suspend fun list(
        server: SmbServer,
        path: String,
        force: Boolean = false,
    ): List<SmbEntry> = withContext(Dispatchers.IO) {
        // 先判有没有局域网：断网时任何请求都只能等 SYN 超时（Android 上 20~130 秒），
        // 而结论在发起前就已经确定。放在缓存之前，是为了让「刷新」也立刻给出
        // 「未连接网络」而不是继续用一份已经不可能刷新的旧列表。
        if (!NetworkState.hasLan()) throw NoLanException()
        val cacheKey = server.id to normalizeDir(path)
        if (!force) {
            dirCache[cacheKey]?.let {
                if (System.currentTimeMillis() - it.at < DIR_CACHE_MS) return@withContext it.entries
            }
        }
        val loc = SmbPath.split(nativeUrl(normalizeDir(path)))
        val host = hostOf(server)
        // 空白共享目录：此时地址是 smb://host/，列出服务器上的可浏览共享当作文件夹
        if (loc.share.isEmpty()) {
            val shares = withConnection(server, preview = false) { it.listShares() }
            val out = shares.map { name ->
                SmbEntry(
                    name = name,
                    url = SmbPath.join(host, SmbPath.Loc(name, "")),
                    isDirectory = true,
                )
            }.sortedWith(compareBy(NaturalOrder) { it.name })
            dirCache[cacheKey] = CachedDir(out, System.currentTimeMillis())
            return@withContext out
        }
        val files = withConnection(server, preview = false) { it.list(loc) }
        val out = files.mapNotNull { fi ->
            runCatching {
                val name = fi.fileName?.trimEnd('/')?.trim() ?: return@mapNotNull null
                if (name.isEmpty() || name == "." || name == "..") return@mapNotNull null
                val isDir = fi.isDirectoryEntry()
                // 常见服务端的系统目录（#recycle、@eaDir、$RECYCLE.BIN 等）
                // 不是用户的媒体目录：混在列表里既排在前面误触，点进去又是空的或几十万条
                // 回收站条目，会被当成「反复进入同一个目录」。直接不进列表。
                if (isDir && isSystemDir(name)) return@mapNotNull null
                if (!isDir && !Formats.isVideo(name) && !Formats.isSubtitle(name)) return@mapNotNull null
                val childPath = if (loc.path.isEmpty()) name else "${loc.path}/$name"
                SmbEntry(
                    name = name,
                    url = SmbPath.join(host, SmbPath.Loc(loc.share, childPath)),
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else fi.endOfFile,
                    lastModified = runCatching { fi.lastWriteTime.toEpochMillis() }.getOrDefault(0L),
                )
            }.getOrNull()
        }
            .sortedWith(compareBy<SmbEntry>({ !it.isDirectory }).thenBy(NaturalOrder) { it.name })
        dirCache[cacheKey] = CachedDir(out, System.currentTimeMillis())
        out
    }

    /** 只保留目录与视频（字幕不展示在浏览列表里，仅在字幕选择器中可见） */
    fun videoOnly(entries: List<SmbEntry>): List<SmbEntry> =
        entries.filter { it.isDirectory || Formats.isVideo(it.name) }

    /**
     * 探测共享里的某个文件现在还能不能打开。
     *
     * 就是一次 CREATE + CLOSE：比「列一遍父目录再找文件名」少一次往返，而且能同时
     * 发现「文件被删/改名」与「账号没有读权限」。探测走预览连接，不占用播放那条，
     * 免得用户点一下就把正在播的流挤在后面。
     */
    suspend fun probe(server: SmbServer, url: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val loc = SmbPath.split(nativeUrl(url))
            if (loc.share.isEmpty() || loc.path.isEmpty()) {
                throw SmbFailure("这不是一个共享里的文件：$url")
            }
            // 本机网络前置判断：临时连接绕过了 withConnection，这两条判断要在这里补上，
            // 否则断网/不在同一网段时预检要白等一次 SYN 超时而不是立刻给结论。
            if (!NetworkState.hasLan()) throw NoLanException()
            if (NetworkState.lanMismatch(hostOf(server))) throw LanMismatchException(server.name)
            // **走播放连接（preview = false）而不是 preview 连接**：
            // 预览连接上抽帧请求密集（一屏十几路 4MB 读），预检挤进去会被排队拖成
            // 假超时。播放连接平时只有播放流与预热，smbj 在同一条会话上多路复用，
            // 一次 CREATE+CLOSE 只占几十毫秒；而且刚由 `warmUpSmbHandle` 建好的
            // 连接可以直接复用，不必每次点击都重开 TCP + 协商 + 认证。
            withConnection(server, preview = false) { it.openReader(loc).close() }
        }
    }

    /**
     * 起播前的存在性校验（阻塞版，跑在播放器加载线程上）。
     *
     * 只回答一个问题：这个文件现在还在共享里吗？
     *  - true  = 在，正常播；
     *  - false = 确定不在（被删、改名、移走），调用方应当拦下并提示；
     *  - null  = 判断不了（服务器没响应、断网、权限不足），照常播，
     *            真正的打不开由播放页的错误态说明。
     *
     * 为什么必须有这一步：SMB 允许删除一个还有打开句柄的文件，服务器只把它标成
     * delete-on-close，内容继续可读。应用会把播放句柄缓存在池子里，于是「列表没刷新
     * 时就还能把已删除的视频完整播完」——用户的观感就是「文件删了还能播」。
     *
     * 走**播放连接**而不是预览连接：命中已有连接时只要一次 QUERY_INFO，
     * 不会因为这里多建一条 TCP 让人等上十几秒。
     */
    fun existsNow(server: SmbServer, url: String): Boolean? = try {
        val loc = SmbPath.split(nativeUrl(url))
        withConnection(server, preview = false) { it.fileExists(loc) }
    } catch (t: Throwable) {
        // 名称找不到也是「确定不在」：某些服务器把请求转发给后端存储时会以异常形式返回
        if (SmbErrors.isNotFound(t)) false else null
    }

    /**
     * 带时限的 [existsNow]：超过 [timeoutMs] 一律当「判断不了」放行。
     *
     * 这一步站在起播的关键路径上。网络正常时它就是一次 QUERY_INFO（个位数毫秒），
     * 但连接半死不活时（服务端 休眠、Wi-Fi 漫游）一次读写可能等满 60 秒——
     * 那比「删掉的文件还能播」难受得多。所以宁可放过一个幽灵文件，
     * 也不能让正常视频卡在起播页。
     */
    fun existsNowBounded(server: SmbServer, url: String, timeoutMs: Long = 1_500L): Boolean? {
        var result: Boolean? = null
        val worker = kotlin.concurrent.thread(
            name = "smb-exists-check",
            isDaemon = true,
        ) { result = existsNow(server, url) }
        // join 返回即建立 happens-before，result 的写入对当前线程可见
        worker.join(timeoutMs)
        return if (worker.isAlive) null else result
    }

    /**
     * 某个文件已被确认不在服务器上：把它所在目录的列表缓存作废。
     *
     * 列表页拿着的是 `list()` 的缓存（默认 5 分钟），不清掉的话用户从「文件不存在」
     * 的播放页退回来，那条幽灵条目还在，再点一次还是同样的错误。作废之后回到列表
     * 会重新列一次，条目自然消失。
     */
    fun forgetParentDir(server: SmbServer, url: String) {
        runCatching {
            val loc = SmbPath.split(nativeUrl(url))
            val parent = loc.path.substringBeforeLast('/', "")
            val key = server.id to normalizeDir(
                SmbPath.join(hostOf(server), SmbPath.Loc(loc.share, parent)),
            )
            dirCache.remove(key)
        }
    }

    /**
     * 共享里的系统/回收站目录，逐个按 服务端 厂商与 Windows 的实际名字匹配。
     *
     * 名字统一小写比较；`#recycle` 在每个共享根目录都有一份，而且里面往往还能再看到
     * 上一层的影子条目，用户点开一次后返回列表它会再次排在最前面（以 # 开头按字典序最前），
     * 很容易再点进去——这就是「#recycle 反复进入」。隐藏比让用户自己避开更可靠。
     * 需要查看回收站请用应用自己的回收站（本地页），SMB 侧不支持删除，也没有恢复语义。
     */
    private fun isSystemDir(name: String): Boolean {
        val n = name.trim().lowercase()
        // 各家服务端的系统目录清一色用 # / @ / . 开头：
        // #recycle、#recycle.20240101、#snapshot、@eaDir、@Recently-Snapshot，
        // 以及 @Recycle、$RECYCLE.BIN、System Volume Information。
        // 按前缀直接排除，比逐个枚举更完整（新增版本目录也不用再改代码）。
        if (n.isEmpty() || n.startsWith("#") || n.startsWith("@") || n.startsWith(".")) return true
        if (n.startsWith("${'$'}")) return true
        return n in setOf(
            "system volume information", "lost+found", "recycler", "msdia80.vhd",
        )
    }

    /**
     * 列目录里的外挂字幕。
     *
     * 复用 [list] 的目录缓存：播放开始时再单独列一次目录会和首帧抢同一批请求。
     * 缓存命中时这里零网络请求。
     */
    suspend fun subtitlesIn(server: SmbServer, folder: String): List<SmbEntry> =
        list(server, folder)
            .filter { !it.isDirectory && Formats.isSubtitle(it.name) }

    /**
     * 把远程字幕复制到本地缓存。播放器对带账号密码的 smb:// 字幕地址支持不稳定，
     * 字幕文件又很小，落成本地文件后挂载最稳；同时避免播放时一直占用播放连接。
     */
    suspend fun cacheSubtitle(server: SmbServer, url: String, target: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                target.parentFile?.mkdirs()
                val loc = SmbPath.split(nativeUrl(url))
                val reader = withConnection(server, preview = true) { it.openReader(loc) }
                reader.use { r ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = r.read(buf, 0, buf.size)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                Unit
            }
        }

    /**
     * 探测连接是否可用。
     *
     * 填了「默认共享目录」就验那个共享，能列出来才算通。
     * 没填则先验证「连接 + 认证」，再通过 IPC$ → srvsvc 枚举共享列表；
     * 枚举被服务器拒绝时退回提示用户手工填写共享目录。
     */
    suspend fun test(server: SmbServer): Result<SmbProbe> = withContext(Dispatchers.IO) {
        runCatching {
            if (server.share.isNotBlank()) {
                val loc = SmbPath.split(nativeUrl(normalizeDir(server.rootPath)))
                val entries = withConnection(server, preview = false) { it.list(loc) }
                return@runCatching SmbProbe(entries.map { it.fileName }.take(8))
            }
            // 共享目录留空：连上并认证后枚举共享列表。认证失败（账号/密码错误）
            // 必须按认证错误上报；只有认证通过但 IPC$/srvsvc 枚举被拒时，才是
            // 「服务器不允许列出共享」——此前所有失败都被归成枚举受限，提示不准确。
            val shares = runCatching {
                withConnection(server, preview = false) { it.listShares() }
            }
            val list = shares.getOrDefault(emptyList())
            if (shares.isSuccess && list.isNotEmpty()) {
                SmbProbe(list)
            } else {
                val enumError = shares.exceptionOrNull()
                if (enumError != null && !isShareEnumFailure(enumError)) {
                    throw enumError
                }
                SmbProbe(
                    emptyList(),
                    hint = if (enumError != null) "服务器不允许列出共享，请填写共享文件夹" else "已连上服务器，请填写共享文件夹",
                )
            }
        }.recoverCatching { e ->
            // 失败时补一次分层探测，让提示能指出是解析、端口还是认证的问题
            throw SmbDiagnostics.explain(server, e)
        }
    }

    /** 把 SMB 目录条目映射成统一的视频条目 */
    fun toVideoItems(server: SmbServer, entries: List<SmbEntry>, folderPath: String): List<VideoItem> {
        val folderName = Formats.baseName(folderPath).ifBlank { server.name }
        return entries
            .filter { !it.isDirectory && Formats.isVideo(it.name) }
            .map { entry ->
                VideoItem(
                    id = entry.url,
                    title = Formats.stripExtension(entry.name),
                    fileName = entry.name,
                    uri = entry.url,
                    source = MediaSource.SMB,
                    sizeBytes = entry.sizeBytes,
                    dateModified = entry.lastModified,
                    folderName = folderName,
                    folderKey = normalizeDir(folderPath),
                    serverId = server.id,
                )
            }
            .sortedWith(compareBy(NaturalOrder) { it.fileName })
    }

    /**
     * 生成带口令的播放地址：外部播放器/投屏需要 user/pass，
     * 而界面与持久化里保存的是不含口令的地址，避免口令散落在历史记录/列表中。
     */
    fun playableUrl(server: SmbServer, item: VideoItem): String = playableUrl(server, item.uri)

    fun playableUrl(server: SmbServer, rawUrl: String): String {
        // 只取 smb:// 之后的第一个 '/' 后面那段，避免服务器地址与地址栏里写的不完全一致时
        // 把主机名重复拼进路径
        val withoutScheme = rawUrl.removePrefix("smb://")
        val slash = withoutScheme.indexOf('/')
        val path = if (slash >= 0) withoutScheme.substring(slash + 1) else ""
        val encodedPath = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { encodeSegment(it) }
        val auth = if (server.username.isBlank()) {
            ""
        } else {
            val user = encodeSegment(server.username)
            val pass = encodeSegment(server.password)
            val domainPrefix = if (server.domain.isBlank()) "" else "${encodeSegment(server.domain)};"
            "$domainPrefix$user:$pass@"
        }
        return "smb://$auth${server.host}/$encodedPath"
    }

    /**
     * [playableUrl] 的「不含凭据」版本：MediaItem / DataSpec / 媒体会话里只放这一份。
     * 路径仍保持百分号编码（与持久化 URL 一致），进程内凭据由 [SmbPlaybackRegistry] 关联。
     */
    fun playableUrlWithoutCredentials(rawUrl: String): String {
        val body = rawUrl.removePrefix("smb://")
        val slash = body.indexOf('/')
        val host = (if (slash >= 0) body.substring(0, slash) else body).substringAfterLast('@')
        if (host.isBlank()) return rawUrl
        val path = if (slash >= 0) body.substring(slash) else ""
        return "smb://$host$path"
    }

    private fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    /**
     * 把 [playableUrl] 产出的地址还原成真实字符。
     *
     * playableUrl() 为了持久化安全对每一段路径做了百分号编码，中文目录、带空格的
     * 片名都会变成 %E4%B8%AD / %20。这两处必须在进入传输层之前解码：
     * smbj 的 openFile() 收的是共享内真实路径，不做 URL 解码，
     * 否则服务器回 STATUS_OBJECT_NAME_NOT_FOUND，上层只看到一句
     * "The system cannot find the path specified"。
     *
     * Uri.getPath() 会解回真实字符；userinfo（账号口令）在这里直接丢掉，
     * 凭据由连接持有，不需要也不应该出现在路径里。
     */
    fun nativeUrl(rawUrl: String): String {
        if (!rawUrl.startsWith("smb://", ignoreCase = true)) return rawUrl
        // 不能用 Uri.parse().path：Android 的 Uri 会把 '#' 当 fragment、'?' 当 query，
        // 而 SMB 文件名里这两个字符完全合法。浏览页产生的地址是原样拼接的（见 SmbPath.join），
        // 一旦文件名带 # 或 ?，path 就在那里截断，SmbPath.split 拿到的共享内路径少一截，
        // 表现为「进不去这个文件夹 / 这个视频打不开」。
        // 这里手工切出 host，把 authority 之后整段都当路径，只解百分号、不解释分隔符。
        val body = rawUrl.substring(6)
        val slash = body.indexOf('/')
        if (slash < 0) return rawUrl
        val host = body.substring(0, slash).substringAfterLast('@')
        if (host.isBlank()) return rawUrl
        // playableUrl() 会做百分号编码，Uri.decode 只还原 %xx，不会把 '+' 误当空格
        val path = Uri.decode(body.substring(slash))
        return "smb://$host$path"
    }

    fun randomAccess(server: SmbServer, url: String): SmbRandomReader {
        val loc = SmbPath.split(nativeUrl(url))
        return withConnection(server, preview = false) { it.openReader(loc) }
    }

    /** 投屏供流专用随机读：大文件连续喂电视时，不与本机播放会话互相拖到超时 */
    fun randomAccessCast(server: SmbServer, url: String): SmbRandomReader {
        val loc = SmbPath.split(nativeUrl(url))
        return withConnection(server, preview = false, cast = true) { c -> c.openReader(loc) }
    }

    /** 预览专用随机读：走独立连接，抽帧不会拖住正在播放的数据流 */
    fun randomAccessPreview(server: SmbServer, url: String): SmbRandomReader {
        val loc = SmbPath.split(nativeUrl(url))
        return withConnection(server, preview = true) { it.openReader(loc) }
    }

    // ------------------------------------------------------------ 预览读（抽帧 / 侧车封面）

    /**
     * 预览句柄池。
     *
     * 每次 readHead 都新建句柄意味着一整套 CREATE + QUERY_INFO + CLOSE，
     * 而侧车封面探测一口要试好几个文件名 —— 一屏二十张卡片光是「找封面」
     * 就能打上百次请求。这里按 URL 复用句柄，只做偏移读。
     */
    /**
     * 一个预览句柄。
     *
     * [lock] 是**这条句柄自己的**读锁，不是全局锁：`SmbRandomReader` 是一次
     * seek + read 的流式游标，同一条句柄不能并发用，但不同文件之间完全互不相干。
     *
     * 旧实现用一把全局 `previewLock` 把「seek + 读 4MB」整段锁住，于是一屏二十张卡
     * 的时长探测（256KB）要排在两路 4MB 抽帧后面，逐个跑完才轮到自己 ——
     * 用户看到的就是「缩略图和时长都出来得极慢，但播放本身很流畅」（播放走的是
     * 独立的数据源，不经过这里）。改成按句柄加锁后，不同文件的读可以真正并行。
     */
    private class PreviewHandle(
        val reader: SmbRandomReader,
        var lastAccess: Long,
        /**
         * 这条句柄自己的读锁。
         *
         * 必须是 [java.util.concurrent.locks.ReentrantLock] 而不是 `Any()`：
         * `readRange` 要用**带超时的 tryLock**，才能保证「一个卡死的读不会把
         * 后续所有请求串成死结」。synchronized 做不到限时等待。
         */
        val lock: java.util.concurrent.locks.ReentrantLock = java.util.concurrent.locks.ReentrantLock(),
        @Volatile var busy: Boolean = false,
        /** 已被强制驱逐（看门狗判定读卡死）：读到它的请求应当尽快退出 */
        @Volatile var evicted: Boolean = false,
    )
    private val previewHandles = ConcurrentHashMap<String, PreviewHandle>()
    private val previewLock = Any()

    /**
     * 读超时看门狗。
     *
     * 单线程调度器足够：它的任务只是「到点就把一条句柄标死并 close」，
     * 本身不碰 IO。绝对不能放在 `Dispatchers.IO` —— 那里的线程正是被
     * 卡住的 read 占着，看门狗排在后面就永远不会准时执行。
     */
    private val READ_WATCHDOG: java.util.concurrent.ScheduledThreadPoolExecutor by lazy {
        java.util.concurrent.ScheduledThreadPoolExecutor(1, { r ->
            Thread(r, "smb-read-watchdog").apply { isDaemon = true }
        }).apply { removeOnCancelPolicy = true }
    }

    /**
     * 单次 `readRange` 的读超时（毫秒）。
     *
     * 必须**明显小于**抽帧那侧的超时（网络 30 秒），否则看门狗还没动手，
     * 上层协程已经取消、许可已经还回去了 —— 会出现「许可够用但句柄全卡死」，
     * 也就是用户看到的「生成几张后不再新增」。
     *
     * **12 → 20 秒**（2026-12-10 全链路复查）。
     * 12 秒是按「一次最多 8MB」定的（实测同网段 8.5MB 约 1 秒）。
     * 但片段的读取量后来变成了 4~80MB（为了让一个片段跨过 4K 长 GOP）：
     * 32MB 在 10~20MB/s 下要 2~3 秒，但 服务端 刚唤醒、机械盘寻道、
     * 或 Wi-Fi 抖一下就可能到 8~12 秒 —— 正好卡在原来那条线上，
     * 结果是「读了一半被看门狗驱逐」，上层只看到 IOException，
     * 表现跟「读不动」一样。放到 20 秒既给足余量，仍小于外层 30 秒。
     */
    private const val READ_WATCHDOG_MS = 20_000L

    /**
     * 缩略图预览读的全局带宽闸门（2026-12-17 用户实测诉求）。
     *
     * 真机对照：mx 每次网络请求 ≤5MB/s 出图依然顺畅；本应用多路并发最高冲到 ~50MB/s，
     * 反而把列目录 / 首帧 / 抽帧挤在一条 SMB 会话里互相排队、超时重试，出图更慢且进目录卡。
     * 根因不是带宽不够，而是瞬时洪峰让控制面请求（列目录）排在十几个大块读后面。
     *
     * 这里对**预览读**（[readRange]，仅缩略图抽帧/探测使用，播放走独立的 SmbDataSource，
     * 不受限）做令牌桶限速：
     *  - 稳态 7.5MB/s（2026-12-17 从 5MB/s 上调 50%，用户授权上限）：仍远低于此前打满
     *    链路的 50MB/s 洪峰，列目录 / 首帧的控制面请求不会被大块读淹没；单张 21MB
     *    片段约 2.8s（原 4.2s），提速约三分之一，且在看门狗预算内；
     *  - 允许 [PREVIEW_BURST_BYTES] 的突发，让首屏前几张的小探测（256KB）毫秒级通过，
     *    不被前面排队的额度卡住；突发保持 2MB 不变，避免首屏突发过大重新挤占控制面；
     *  - 按本次请求的读长度预扣令牌（不是实际读到的字节），命中内存/缓存不进
     *    [readRange]，自然不占额度。
     *
     * 等待放在 [readRange] 入口、拿句柄锁与起看门狗之前 —— ① delay 是挂起函数，持
     * ReentrantLock 期间挂起可能换线程恢复，非持有线程 unlock 会抛异常；② 让看门狗
     * 只计量真实 IO 阻塞，不被限速等待占用预算。令牌按本次读长度预扣，多路并发共享，
     * 7.5MB/s 下单个片段 21MB 约 2.8s，远小于 [READ_WATCHDOG_MS] 的 20s，安全。
     */
    // 2026-12-28：切片段读量降到 3~12MB（1080p）并恢复顺序单路后，7.5MB/s 的令牌桶
    // 对单张仍会凭空多等 1~2 秒；提到 12MB/s（突发 3MB）既保留「不出现几十 MB/s 洪峰」
    // 的保护，又不给本来就只有一路的顺序读加人工延迟。
    private const val PREVIEW_RATE_BYTES_PER_SEC = 12L * 1024 * 1024
    private const val PREVIEW_BURST_BYTES = 3L * 1024 * 1024

    /** 令牌桶状态：单调消耗、按墙钟补充，全局共享一条 SMB 会话的预览带宽 */
    private val previewRateLock = Any()
    private var previewTokens = PREVIEW_BURST_BYTES.toDouble()
    private var previewLastRefillNs = System.nanoTime()

    /**
     * 按本次请求的读长度预扣令牌，返回需要额外等待的毫秒数（0 表示无需等待）。
     *
     * 调用方在 [readRange] 入口、拿句柄锁之前 `delay(waitMs)`，等待期间协程挂起、不占线程；
     * 令牌按所有预览读的总吞吐补充，天然把多路并发的总带宽压在 [PREVIEW_RATE_BYTES_PER_SEC]。
     */
    internal fun chargePreviewBandwidth(bytes: Int): Long {
        if (bytes <= 0) return 0L
        return synchronized(previewRateLock) {
            val now = System.nanoTime()
            val elapsedSec = (now - previewLastRefillNs) / 1_000_000_000.0
            previewLastRefillNs = now
            previewTokens = minOf(
                PREVIEW_BURST_BYTES.toDouble(),
                previewTokens + elapsedSec * PREVIEW_RATE_BYTES_PER_SEC,
            )
            if (previewTokens >= bytes) {
                previewTokens -= bytes
                0L
            } else {
                // 令牌不够：把欠款折算成等待时间，令牌扣到 0。
                // 用负余额记账，后续补充会先还债，避免多路并发各自以为「可以立即读」。
                val deficit = bytes - previewTokens
                previewTokens = 0.0
                maxOf(1L, (deficit * 1000.0 / PREVIEW_RATE_BYTES_PER_SEC).toLong())
            }
        }
    }

    /**
     * 等同一句柄读锁的最长时间（毫秒）。
     *
     * 同一条句柄被一个卡住的读占着时，后来的请求最多等这么久就放弃 ——
     * 这个值要**明显小于** `READ_WATCHDOG_MS`，否则看门狗还没判定前一个读卡死，
     * 后面的就先陪它一起等满了。3 秒足以覆盖正常的「同一文件被两条路径同时读」
     * （实际串行只需几百毫秒），超出就是真的卡了，直接放弃、交给上层重试。
     */
    private const val READ_LOCK_WAIT_MS = 3_000L

    // 句柄闲置多久就关掉：抽帧是一屏十几个文件挨个读，留太久会同时挂着十几个文件句柄
    private const val PREVIEW_IDLE_MS = 20_000L

    // 同时最多保留几个预览句柄。smbj 没有 jcifs 那种很小的连接池，但句柄本身
    // 在服务器侧也要占资源，仍然收着点。
    private const val PREVIEW_MAX_HANDLES = 8

    private fun previewHandleKey(server: SmbServer, url: String) = "${server.id}|$url"

    /**
     * 取一条句柄并标记为「占用中」。
     *
     * 淘汰只挑没人用的句柄：旧实现用全局锁保证「不会关掉正在读的那条」，
     * 锁拆细之后就得显式看 [PreviewHandle.busy]，否则并发读 A 的时候
     * 另一路为了给 B 腾位置会把 A 的句柄关掉，A 当场抛异常。
     */
    private fun acquirePreviewHandle(server: SmbServer, url: String): PreviewHandle {
        val key = previewHandleKey(server, url)
        // 要在锁外关闭的句柄。**绝不能持锁 close**（2026-12-10）：
        // smbj 的 `close()` 要发 SMB 请求、最长能等满 soTimeout，一旦在
        // `synchronized(previewLock)` 里执行，**整个句柄池就被一条慢关堵死**，
        // 所有目录的缩略图一起停 —— 正是「进不去共享、退出刷新才恢复」的形态。
        val toClose = mutableListOf<SmbRandomReader>()
        var reusable: PreviewHandle? = null
        var claimed = false
        // 第一段（持锁）：淘汰死句柄、复用活句柄；都没有就**占位**后出锁建连。
        synchronized(previewLock) {
            val now = System.currentTimeMillis()
            val itr = previewHandles.entries.iterator()
            while (itr.hasNext()) {
                val e = itr.next()
                // 被看门狗判死的句柄一律清掉：它可能已经半死，复用只会再卡一次。
                if (e.value.evicted || (!e.value.busy && now - e.value.lastAccess > PREVIEW_IDLE_MS)) {
                    toClose += e.value.reader
                    itr.remove()
                }
            }
            // **只复用活着的句柄**：原来不看 `evicted`，一条被强制 close 过的句柄
            // 会被下一个请求继续拿去用（reader 已 closed，read 直接返回 -1，
            // 表现就是这个文件的缩略图再也出不来）。
            val hit = previewHandles[key]?.takeIf { !it.evicted }
            if (hit != null) {
                hit.lastAccess = now
                hit.busy = true
                reusable = hit
            } else {
                // 超上限：先挑最久没碰过、且当前没人用的，出锁后再关。
                while (previewHandles.size >= PREVIEW_MAX_HANDLES) {
                    val oldest = previewHandles.entries
                        .filter { !it.value.busy }
                        .minByOrNull { it.value.lastAccess } ?: break
                    toClose += oldest.value.reader
                    previewHandles.remove(oldest.key)
                }
                // 同一个 key 已经在建连就**不重复建**，出锁后等对方建好。
                if (key !in connectingKeys) {
                    connectingKeys.add(key)
                    claimed = true
                }
            }
        }
        // 锁外关闭，避免一条慢关堵住整个句柄池。
        closeAll(toClose)
        reusable?.let { return it }
        if (!claimed) {
            // 等对方建连（最多 20 秒握手 + 一点余量），成功则直接复用。
            val deadline = System.currentTimeMillis() + 25_000L
            while (System.currentTimeMillis() < deadline) {
                synchronized(previewLock) {
                    previewHandles[key]?.takeIf { !it.evicted }?.let {
                        it.lastAccess = System.currentTimeMillis()
                        it.busy = true
                        reusable = it
                    }
                }
                reusable?.let { return it }
                if (key !in connectingKeys) break
                try {
                    Thread.sleep(50)
                } catch (ie: InterruptedException) {
                    // 抽帧被用户离开页面 / 超时中断：这一轮放弃，别把中断状态留在池里
                    Thread.interrupted()
                    throw java.io.IOException("等待预览句柄时被中断", ie)
                }
            }
            // 对方失败或超时：本轮放弃，让上层按「网络异常」处理（不计失败次数）
            throw java.io.IOException("预览句柄建立超时，稍后重试")
        }
        // **建连放到锁外**（2026-12-10 关键修复）。
        //
        // `randomAccessPreview` 内部会 `withConnection`，冷启动/断线重连时可能
        // 卡在 20 秒握手超时上。原来它整个在 `synchronized(previewLock)` 里执行，
        // 于是**一台服务器建连慢，就能把全应用所有文件的抽帧请求一起冻住** ——
        // 症状正是「图不再新增，连其它目录也打不开，退出刷新才恢复」。
        try {
            val reader = randomAccessPreview(server, url)
            val handle = PreviewHandle(reader, System.currentTimeMillis(), busy = true)
            synchronized(previewLock) { previewHandles[key] = handle }
            return handle
        } finally {
            synchronized(previewLock) { connectingKeys.remove(key) }
        }
    }

    /** 正在建立句柄的 key 集合（防止并发首读同一文件时重复建连） */
    private val connectingKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 在**锁外**关闭一批句柄。
     *
     * smbj 的 `close()` 要发 SMB 请求，慢连接上能等满 soTimeout；
     * 持 `previewLock` 调它会把整个池冻住。
     */
    private fun closeAll(readers: List<SmbRandomReader>) {
        readers.forEach { runCatching { it.close() } }
    }

    private fun evictPreviewHandle(key: String, force: Boolean = false) {
        val entry = synchronized(previewLock) { previewHandles.remove(key) } ?: return
        // 正常情况下，另一个线程正在这条句柄上读时不能直接 close（会把它当场打断）。
        // 但那正是 [readRange] 看门狗要对的情形：读已经卡了超过 READ_WATCHDOG_MS，
        // 不打断它，锁和句柄就永远回不来 —— 表现为整个 SMB 卡死。
        //
        // 所以分两种：
        //  · 普通驱逐（force=false）：只从表里摘掉，让它自己读完退出；
        //  · 强制驱逐（force=true）：标死 + 立刻 close，用断连把阻塞的 read 拽出来。
        //    这会让那次读抛 IOException（调用方本来就把失败当 null），代价可接受。
        if (force || !entry.busy) {
            entry.evicted = true
            runCatching { entry.reader.close() }
        }
    }

    /**
     * 从远程文件任意位置读一段字节（预览专用连接）。
     *
     * ## 返回值与异常的分工（2026-12-10 重定，修复「生几个图后永久不再新增」）
     *
     * 原来这里用 `runCatching{...}.getOrNull()` **把一切都吞成 null**，
     * 于是上层（抽帧）无法区分两件性质完全不同的事：
     *
     *  · 读到了，但这块数据本身没有画面 → 该记一次失败、可判死；
     *  · 连接建不起来 / 读超时 / 被看门狗打断 → 只是这一轮不走运，**绝不能判死**。
     *
     * 被吞成 null 之后，后者也走上「连续两次失败 → 落 `.nothumb3`」的判死路径，
     * 这个文件的缩略图就永久消失 —— 用户看到的正是「前面几张好好的，
     * 之后再也不出新图」，而且越进越糟（前一张判死的文件越多，能用的连接越少）。
     *
     * 现在：
     *  · **返回 null** 只表示「读到了但为空 / 位置越界」这类确定性结果；
     *  · 握手失败、读超时、被强制驱逐、SMB 会话错误一律 **抛 IOException**，
     *    上层的 `catch (io: IOException)` 会把这一轮判为「不计失败」并安排重试。
     */
    suspend fun readRange(
        server: SmbServer,
        url: String,
        position: Long,
        length: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (length <= 0) return@withContext null
        // 全局带宽闸门（7.5MB/s + 2MB 突发）：按本次读长度预扣令牌。
        // 必须放在拿句柄锁、起看门狗之前 —— ① delay 是挂起函数，若持 ReentrantLock
        // 期间挂起，恢复时可能换到别的线程，非持有线程 unlock 会抛异常；② 让看门狗
        // 只计量真实 IO 阻塞，不被限速等待占用预算。多路并发各自预扣，令牌池按
        // 7.5MB/s 补充，天然把总吞吐压在 7.5MB/s，避免 50MB/s 洪峰挤占列目录/首帧。
        val waitMs = chargePreviewBandwidth(length)
        if (waitMs > 0) delay(waitMs)
        val key = previewHandleKey(server, url)
        val handle = try {
            acquirePreviewHandle(server, url)
        } catch (io: java.io.IOException) {
            // 建连失败 / 同一文件并发建连超时：交给上层按「网络异常」重试
            throw io
        } catch (t: Throwable) {
            // 其它异常（smbj 内部错误、鉴权失败等）也统一成 IOException：
            // 上层只把 IOException 当「这一轮不走运、可重试」，
            // 直接漏出去的 RuntimeException 会被记成「真的没画面」→ 判死文件。
            throw java.io.IOException("预览连接失败：${t.javaClass.simpleName}", t)
        }
        // **watchdog 必做**（2026-12-10 真机修复「SMB 被抽帧卡死」）。
        //
        // 问题：`synchronized(handle.lock)` 是**阻塞锁**，里面的 `reader.read()`
        // 最长要等 smbj 的 60 秒 soTimeout。而抽帧那侧只给 30 秒
        // （`withTimeoutOrNull`），协程被取消后 `withPermit` 立刻把许可还回去 ——
        // **许可回来了，线程却还卡在 read 里、锁还持有、`busy` 还停在 true**。
        //
        // 于是后续所有用到同一 url 的请求都会：
        //   1. 从池里拿到这条 `busy` 的句柄（`acquirePreviewHandle` 不查 busy）；
        //   2. 排在那把永远不会释放的锁上；
        //   3. 各自再等满自己的超时。
        // 累计起来就是「生成几张之后不再新增」+「SMB 连接卡死、进不去共享」，
        // 而「退出再刷新」能恢复，是因为走了 `dropAllConnections` 重建句柄池。
        //
        // 修法：读之前起一个看门狗，超过 [READ_WATCHDOG_MS] 就**主动 close 这条
        // 句柄并把它从池里摘掉**。`SmbRandomReader.close()` 会关闭底层 smbj File，
        // 正在阻塞的 read 会当场抛异常返回（这是唯一能打断它的手段）；
        // 之后新请求拿到的是另一条句柄，不会再被死锁拖住。
        var aborted = false
        var watchdog: java.util.concurrent.ScheduledFuture<*>? = null
        val result: ByteArray? = try {
            // **用 tryLock 取代 synchronized**（2026-12-10 关键修复）。
            //
            // `synchronized(handle.lock)` 是无限期阻塞：前一个请求卡在
            // `reader.read()`（smbj soTimeout 最长 60 秒）时，后面的全部排队，
            // 各自再叠自己的超时 —— 这就是「SMB 卡死、进不去共享」的直接形态。
            //
            // 换成带超时的 tryLock 后：等不到锁就直接放弃这一轮（抛 IOException，
            // 上层按「网络异常」重试，不计失败）。宁可少出一张图，也绝不能让
            // 一个卡死的读把整条链路串成死结。
            if (!handle.lock.tryLock(READ_LOCK_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw java.io.IOException("SMB 句柄正被占用（等待 ${READ_LOCK_WAIT_MS}ms），稍后重试")
            }
            try {
                // **看门狗要在拿到锁之后才起**（2026-12-10 修正误杀）。
                // 若在等锁期间就起，等到 tryLock 超时放弃时，看门狗的计时还在走，
                // 几秒后它会把一条**正被别人正常使用**的句柄强杀。
                watchdog = READ_WATCHDOG.schedule({
                    Log.w("SmbClient", "readRange 超时，强制回收句柄：$url @$position+$length")
                    evictPreviewHandle(key, force = true)
                }, READ_WATCHDOG_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                handle.reader.seek(position)
                val buffer = ByteArray(length)
                var off = 0
                while (off < length) {
                    val read = handle.reader.read(buffer, off, length - off)
                    if (read <= 0) break
                    // 每块检查一次是否已被看门狗判死：句柄被 close 后 read 会返回 -1，
                    // 这里也主动退出，避免拿着已回收的句柄继续空转。
                    if (handle.evicted) {
                        aborted = true
                        break
                    }
                    off += read
                }
                when {
                    aborted -> null
                    off <= 0 -> null
                    off == length -> buffer
                    else -> buffer.copyOf(off)
                }
            } finally {
                handle.lock.unlock()
            }
        } catch (io: java.io.IOException) {
            // **不要在这里强制驱逐**（2026-12-10 修正误伤）。
            //
            // tryLock 等待超时说明**别的线程正在正常地用这条句柄读**，
            // 它只是慢，不是死了。此时 force 驱逐会把它当场 close 掉，
            // 那一路的读随即失败 —— 本来只该「这一轮放弃」，却变成了
            // 「顺手把邻居干掉」，一张慢就废掉两张。
            // 真正的强制驱逐只交给看门狗（它只在读真的卡超过 READ_WATCHDOG_MS 时动手）。
            throw io
        } catch (t: Throwable) {
            // 这里是「我们已经拿到锁、读的过程炸了」，句柄确实坏了，可以驱逐
            evictPreviewHandle(key, force = true)
            throw java.io.IOException("SMB 预览读失败：${t.javaClass.simpleName}", t)
        } finally {
            watchdog?.cancel(false)
            handle.busy = false
        }
        if (aborted) {
            // 读被看门狗打断：这条句柄已经半死，交给上层重试（不计失败）
            throw java.io.IOException("SMB 预览读超时（${READ_WATCHDOG_MS}ms），稍后重试")
        }
        result
    }

    /**
     * 只读取文件头部，用于网络视频抽帧。
     * 抽帧只需要片头几秒的画面，读固定长度（默认 3MB）比让解码器一路 seek 便宜得多。
     */
    /**
     * 主动中断某条预览读（重置缩略图时先取消旧任务）。
     *
     * 旧自动任务可能正阻塞在同一条句柄的 `read()` 上，只取消协程打不断阻塞读；
     * 强制驱逐并关闭句柄能让它立刻抛异常退出、及时归还顺序闸槽位，
     * 否则手动重置会排在旧任务后面空等十几秒，旧结果还可能回写覆盖新图。
     */
    fun abortPreviewRead(server: SmbServer, url: String) {
        evictPreviewHandle(previewHandleKey(server, url), force = true)
    }

    suspend fun readHead(server: SmbServer, url: String, maxBytes: Int): ByteArray? =
        readRange(server, url, 0L, maxBytes)
}

/**
 * 供 MediaMetadataRetriever 使用的 SMB 随机读数据源，
 * 这样网络视频也能像本地文件一样抽取缩略图与时长。
 */
class SmbMediaDataSource(
    private val server: SmbServer,
    private val url: String,
    /**
     * 总读取预算：超过就返回 EOF 中止解码，避免解码器把整个文件拉下来。
     *
     * **24 → 48MB**（2026-12-10 真机）。MP4 的 moov 常在文件尾部，MMR 读索引时
     * 是「跳着读」的：先跳尾部、再跳回首个关键帧附近、再逐段往前，
     * 每次未命中都按 [READ_AHEAD_BYTES] 拉一个 1MB 窗口。
     * 1GB 的 MP4 上实测几十次跳读就把 24MB 用完，之后 readAt 一律返回 EOF，
     * MMR 认为文件损坏、反复重试直到外层 18 秒超时 —— 真机日志整批
     * `数据源抽帧超时 18000ms`，一集封面都出不来。
     * 48MB 覆盖 moov（通常 <2MB）+ 首簇 + 邻近跳读，仍是有界预算。
     */
    private val budgetBytes: Long = 128L * 1024 * 1024,
    /**
     * 是否纳入预览带宽令牌桶（7.5MB/s）。
     *
     * 缩略图抽帧 / 时长探测用的实例传 true；播放与字幕读取传 false，避免拖慢首帧。
     * 此前这个数据源完全绕过 [SmbClient.chargePreviewBandwidth]，大视频走 MMR 抽帧时
     * 每次 miss 读 1MB、连读几十 MB，实测瞬时带宽冲到 26MB/s，把列目录与抽帧一起挤住。
     */
    private val rateLimited: Boolean = false,
) : MediaDataSource() {

    @Volatile
    private var handle: SmbRandomReader? = null
    private var size: Long = -1L
    private var consumed = 0L
    private var requests = 0
    @Volatile
    private var closed = false

    /**
     * 多槽预读窗口。
     *
     * 两个作用：
     * 1. Android 的 MediaExtractor 通过 MediaDataSource 读容器是按页来的 —— 实测每次
     *    只要 2048 字节。一次 SMB 请求只回 2KB 的话，一个 MKV 的头部解析要几百次请求、
     *    十几秒。一次读满 [READ_AHEAD_BYTES] 后，窗口内的请求纯内存返回。
     * 2. 解码器会在「片尾的 Cues 索引」和「第一个视频块」之间反复横跳。
     *    单窗口时每次跳回来都要重新下载同一段（实测大半是重复读），
     *    多留几槽后两处都常驻，网络请求数直接降到原来的几分之一。
     */
    private class Window(val start: Long, val length: Int, val data: ByteArray)
    private val windows = ArrayList<Window>(WINDOW_SLOTS)

    /**
     * 复用的窗口缓冲池（2026-12-10 真机修复 LOS 堆积）。
     *
     * 原来 `readAt` 每次 miss 都 `ByteArray(1MB)` —— 每个都是 LOS 大对象，
     * 被 [Window] 短暂持有、淘汰后仍要等 full GC 才能回收；一次抽帧几十次
     * miss 就是几十 MB LOS（真机 GC 日志 `freed 799(202MB) LOS objects`），
     * 堆到上限触发秒级 full concurrent copying GC，所有分配线程冻在
     * `WaitForGcToComplete`。改成 [WINDOW_SLOTS] 个缓冲循环复用，
     * LOS 恒定只有这 4MB。仅 `synchronized(this)` 内访问，无并发问题。
     */
    private val windowBufs = Array(WINDOW_SLOTS) { ByteArray(READ_AHEAD_BYTES) }
    private var windowBufCursor = 0

    private fun serveFromCache(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val itr = windows.listIterator()
        while (itr.hasNext()) {
            val w = itr.next()
            val rel = position - w.start
            // 必须整段都落在窗口里才算命中：只回一部分（短读）会被 MediaExtractor
            // 当成「流到底了」，解码器随即放弃，表现为「读了好几 MB 却一帧都取不到」
            if (rel < 0 || rel + size > w.length) continue
            System.arraycopy(w.data, rel.toInt(), buffer, offset, size)
            itr.remove()
            windows.add(0, w)
            return size
        }
        return -1
    }

    val bytesRead: Long get() = consumed

    private fun ensure(): SmbRandomReader {
        handle?.let { return it }
        val reader = SmbClient.randomAccessPreview(server, url)
        handle = reader
        size = reader.length()
        return reader
    }

    /**
     * **提前建立句柄**（2026-12-10 真机修复 MMR 卡死）。
     *
     * 原来句柄是在第一次 `readAt` 里才建的，而那次建立要过 `SmbClient` 的
     * 全局预览锁、还可能撞上「另一个文件正在 connect」的 25 秒轮询等待。
     * 更糟的是它在 `synchronized(this)` 里做：MMR 的读线程一旦进到那里，
     * 所有并发 readAt（MMR 是**多线程**读容器的）全部被挡在同一把锁上，
     * 表现为整个抽帧任务「不出错、不返回、90 秒也不完成」——
     * 真机实锤：给到 90 秒超时，`数据源读取` 日志仍然一条都没有。
     *
     * 现在在数据源创建时就一次性把句柄建好（此时还没有任何并发读进来），
     * readAt 里只做「查窗口 / 顺序读」，不再有建连这种长耗时操作。
     */
    fun prepare(): Boolean = runCatching {
        handle != null || ensure().length() >= 0L
    }.getOrDefault(false)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (buffer.isEmpty()) return 0
        // 已经 close（抽帧超时先撤了）就一律 EOF，绝不再碰连接
        if (closed) return -1
        if (consumed >= budgetBytes) return -1
        // windows 是普通 ArrayList，部分 ROM 的 MediaMetadataRetriever 会多线程并发调
        // readAt/getSize：第一次窗口查找也必须进锁，否则遍历与另一线程的结构性修改
        // （add/removeAt）并发，轻则读到撕裂窗口，重则 ConcurrentModificationException。
        val hit = synchronized(this) { serveFromCache(position, buffer, offset, size) }
        if (hit > 0) return hit

        return synchronized(this) {
            val reader = ensure()
            // 进锁后再查一次：并发调用时别人可能已经把这段读进来了
            val again = serveFromCache(position, buffer, offset, size)
            if (again > 0) return@synchronized again

            // 2) 未命中：一次读一大块进窗口（不超过预算），再把请求的那段拷出去。
            // 注意要按「窗口大小」读，而不是按请求大小读 —— 解码器每次只要 2KB，
            // 照单全收就等于把几百次小往返原样放过来了。
            requests++
            // 循环取一个复用缓冲：上一轮的 Window 已经/即将被淘汰出列表，
            // 它持有的缓冲安全可复用（serveFromCache 只访问 windows 列表内的窗口）
            val chunk = windowBufs[windowBufCursor]
            windowBufCursor = (windowBufCursor + 1) % windowBufs.size
            reader.seek(position)
            val target = maxOf(READ_AHEAD_BYTES.toLong(), size.toLong())
            // 请求超过单个窗口缓冲（ROM 一次要几 MB）时也只读一个窗口的大小：
            // 短读会被上层分多次请求补齐，不影响正确性（见 serveFromCache 的整段命中）
            val want = minOf(target, budgetBytes - consumed, chunk.size.toLong())
                .toInt().coerceAtLeast(1)
            if (want <= 0) return@synchronized -1
            // 预览读纳入全局 7.5MB/s 令牌桶：readAt 是阻塞接口（MediaDataSource），
            // 只能 Thread.sleep；有界等待，且不占 readRange 的句柄锁与看门狗预算。
            if (rateLimited) {
                val waitMs = SmbClient.chargePreviewBandwidth(want)
                // 分段短睡：MMR 是多线程读，长时间持锁 sleep 会让另一路读线程
                // 卡在窗口查找上，解码器容易输出半帧/半黑图；每段 ≤100ms 且随
                // closed 及时退出，7.5MB/s 下 1MB 窗口最多等 ~85ms，通常无需分段。
                var left = waitMs
                while (left > 0 && !closed) {
                    val slice = minOf(left, 100L)
                    runCatching { Thread.sleep(slice) }
                    left -= slice
                }
                if (closed) return@synchronized -1
            }
            // 单次 read 不保证填满，循环读到 want 或真正 EOF 为止
            var read = 0
            while (read < want) {
                val n = reader.read(chunk, read, want - read)
                if (n <= 0) break
                read += n
            }
            if (read <= 0) return@synchronized if (consumed >= budgetBytes) -1 else 0
            consumed += read
            windows.add(0, Window(position, read, chunk))
            while (windows.size > WINDOW_SLOTS) windows.removeAt(windows.size - 1)
            val n = minOf(size, read)
            System.arraycopy(chunk, 0, buffer, offset, n)
            n
        }
    }

    private companion object {
        /** 预读窗口：一次 SMB 读满 1MB，把「每次 2KB 一小口」的往返开销摊到最薄 */
        const val READ_AHEAD_BYTES = 1024 * 1024

        /** 常驻窗口数：容器头 / Cues 索引 / 视频块 三处需要同时在线 */
        const val WINDOW_SLOTS = 4
    }

    override fun getSize(): Long {
        if (size >= 0) return size
        return try {
            synchronized(this) { ensure().length().also { size = it } }
        } catch (t: Throwable) {
            -1L
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            runCatching { handle?.close() }
            handle = null
        }
    }
}
