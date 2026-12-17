package com.yaoahos.mypureplayer.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import com.yaoahos.mypureplayer.BuildConfig
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbFileGoneException
import com.yaoahos.mypureplayer.data.SmbRandomReader
import com.yaoahos.mypureplayer.data.SmbServer
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * 注册 SMB 播放会话的连接信息。ExoPlayer 打开 smb:// DataSpec 时需要 SmbServer
 * （账号/口令/域），但 MediaItem 里只带播放 URL，所以在这里按 URL 关联一次。
 */
object SmbPlaybackRegistry {
    private data class Entry(val server: SmbServer, @Volatile var lastAccess: Long)
    private val map = ConcurrentHashMap<String, Entry>()

    /** 上限：超过后按 lastAccess 淘汰最旧的，防止会话期内无限增长（Entry 持有含口令的对象） */
    private const val MAX_ENTRIES = 96

    fun register(url: String, server: SmbServer) {
        val now = SystemClock.elapsedRealtime()
        map[url] = Entry(server, now)
        // 去掉 userinfo 的 URL 也登记一份，避免 ExoPlayer 规范化 URI 后匹配不上
        runCatching {
            val u = Uri.parse(url)
            val stripped = Uri.Builder().scheme(u.scheme).authority(u.host).path(u.path).build().toString()
            if (stripped != url) map.putIfAbsent(stripped, Entry(server, now))
        }
        // 只登记「去掉 userinfo、路径仍百分号编码」的那种形式。
        // 过去还额外把 nativeUrl（已解码）登记进去，VLC/Media3 将 smb:// 路径里的
        // %E4%B8%AD 再解一次时，#/? 这类合法文件名会被当成 fragment/query 截断，
        // 命中这条错误 key 后字幕与视频会打开失败；DataSource 自己会做 nativeUrl 转换。
        if (map.size > MAX_ENTRIES) {
            map.entries.sortedBy { it.value.lastAccess }
                .take(map.size - MAX_ENTRIES)
                .forEach { map.remove(it.key) }
        }
    }

    fun serverFor(url: String): SmbServer? {
        val e = map[url] ?: return null
        e.lastAccess = SystemClock.elapsedRealtime()
        return e.server
    }
}

/**
 * 全局共享的 SMB 随机读句柄池。seek 时复用同一句柄，避免每次 Range 都重新打开文件
 * （每次 open 都是 CREATE + QUERY_INFO 加一次 CLOSE，是「打开慢、快进卡」的主因）。
 * 同一句柄可能被多个 DataSource 实例共享，读取走 [SmbRandomReader.readAt]：
 * 定位与读在同一次加锁内完成，不同文件之间互不阻塞。
 *
 * 两个针对「快进要等一会 / 偶尔卡住」的关键点：
 *  - size 缓存：文件长度是固定属性，缓存后 seek/open 不再每次都走 length() 网络往返；
 *  - invalidate：SMB 连接断开（服务器休眠/网络切换）后立刻驱逐坏句柄，下次重建，
 *    不让失效连接滞留在池里持续报错。
 */
object SmbHandlePool {
    // smbj 的同一连接支持并发请求，句柄本身也自带锁，不再需要过去那把全局串行锁：
    // 不同文件的读可以真正同时进行（同一文件的两个 DataSource 也各自走 readAt 原子定位）。
    class Entry(val raf: SmbRandomReader, var size: Long = -1L, @Volatile var lastAccess: Long) {
        /** 正在使用该句柄的 DataSource 数：>0 时空闲回收不能关它（否则播放会被静默截断） */
        var refs: Int = 0

        /** 已被判定失效并逐出池子：最后一个使用者归还时真正关闭，不能边读边关 */
        var invalidated: Boolean = false

        /** 读取期间持续刷新访问时间，长时间顺序播放不会被别的 acquire 误回收 */
        fun touch() {
            lastAccess = SystemClock.elapsedRealtime()
        }
    }
    private val map = ConcurrentHashMap<String, Entry>()
    private val lock = Any()

    /**
     * 这个文件是否已经有一个开着的句柄。
     *
     * 直接决定起播前要不要做存在性校验：已有句柄可能指向一个**已经被删掉**的文件
     * （SMB 允许删除仍有打开句柄的文件，内容继续可读），这种情况只有按名字查一次
     * 才能发现；而新建句柄本身就是一次 CREATE，文件不在的话它自己就会报错，
     * 再查一遍纯属多一次往返。
     */
    fun isOpen(url: String): Boolean = map.containsKey(url)

    /**
     * 建连 + CREATE 文件句柄 + QUERY_INFO 长度 —— 全是网络往返，绝不能关在锁里。
     *
     * 原来这里在 `synchronized(lock)` 内调用 `SmbClient.randomAccess`，
     * 与 `SmbConnection.diskShare` 踩的是同一个坑（2026-12-14 两次实测）：
     * 播放历史视频退出后紧接着播下一条，预热 `warmUpSmbHandle` 与真正起播
     * 会并发 acquire 同一个 url，先到的线程在锁内做几百毫秒~几秒的建连，
     * 后到的线程干等 —— 表现就是「偶发连接超时」。
     *
     * smbj 的同一连接支持并发请求，句柄自带锁；这里只需用锁保护 map 的
     * 读写与 refs 计数，网络操作放到锁外，用 putIfAbsent 处理并发竞争。
     */
    fun acquire(url: String, server: SmbServer): Entry {
        val now = SystemClock.elapsedRealtime()
        // 空闲回收（纯本地判断）在锁内做
        synchronized(lock) {
            val itr = map.entries.iterator()
            while (itr.hasNext()) {
                val e = itr.next().value
                if (e.refs <= 0 && now - e.lastAccess > 3 * 60 * 1000L) {
                    runCatching { e.raf.close() }
                    itr.remove()
                }
            }
        }
        val result = synchronized(lock) {
            val existing = map[url]
            if (existing != null) {
                existing.lastAccess = now
                existing.refs++
                existing
            } else {
                // 锁内先放一个占位是不行的（SizeOf 会读到未建好的 raf）。
                // 这里只记一个「待建」标记由下面建连；为避免两个线程同时建，
                // 采用双重检查：建连在锁外，回来再 putIfAbsent。
                null
            }
        }
        if (result != null) return result

        // 网络往返在锁外
        val created = Entry(SmbClient.randomAccess(server, url), lastAccess = now).also { it.refs = 1 }
        val raced = synchronized(lock) {
            val winner = map.putIfAbsent(url, created)
            if (winner != null) {
                // 并发下另一个线程先建好了：用它的，关掉自己这份
                winner.lastAccess = now
                winner.refs++
                winner
            } else {
                created
            }
        }
        if (raced !== created) runCatching { created.raf.close() }
        return raced
    }

    /** DataSource 关闭时归还引用：降到 0 后句柄才参与空闲回收；已失效的此刻才真正关闭 */
    fun release(entry: Entry) {
        val closeNow = synchronized(lock) {
            if (entry.refs > 0) entry.refs--
            entry.touch()
            entry.invalidated && entry.refs == 0
        }
        if (closeNow) runCatching { entry.raf.close() }
    }

    /** 缓存文件长度：命中后零网络往返，这是快进秒开的关键。 */
    fun sizeOf(entry: Entry): Long {
        // QUERY_INFO 是网络往返，不能关在锁里（与 acquire 同一教训）。
        // 先在锁外读缓存值，未缓存才去问服务端。
        val cached = synchronized(lock) {
            entry.lastAccess = SystemClock.elapsedRealtime()
            entry.size
        }
        if (cached >= 0L) return cached
        val length = runCatching { entry.raf.length() }.getOrDefault(-1L)
        return synchronized(lock) {
            if (entry.size < 0L && length >= 0L) entry.size = length
            entry.lastAccess = SystemClock.elapsedRealtime()
            if (entry.size >= 0L) entry.size else length
        }
    }

    /**
     * 驱逐坏句柄，下次 acquire 会重建连接。
     *
     * 不能直接 close：同一个 Entry 可能被视频轨和外挂字幕两个 DataSource 同时引用，
     * 其中一个读失败就关掉共享句柄，另一个会「播着播着静默截断」。这里先标记失效，
     * 最后一个使用者归还时（[release]）才真正关闭。
     */
    fun invalidate(url: String) {
        var stale: Entry? = null
        var closeNow = false
        synchronized(lock) {
            val e = map.remove(url) ?: return@synchronized
            e.invalidated = true
            stale = e
            closeNow = e.refs == 0
        }
        if (closeNow) runCatching { stale?.raf?.close() }
    }
}

/**
 * 真正实现 ExoPlayer 的 DataSource 接口，让 Media3 直接随机读 SMB 文件。
 * 相比「SMB → 本地 HTTP Range → ExoPlayer」的回环中转：
 *  - 省掉每层 Range 解析与线程切换；
 *  - seek 只是一次本地 seek + 一次 SMB READ，不再重新握手；
 *  - 播放中反复 open(DataSpec) 复用同一句柄，首开与快进都是秒级。
 */
object SmbReadCache {
    /**
     * 进程级的「最近读过的块」缓存。
     *
     * 重新打开同一部影片时，Media3 一定又会读一遍文件头；mp4 的 moov 常常在文件尾，
     * 于是还要再读一次尾部。这两块每次都要重新走 SMB 往返（局域网 20ms RTT 起，
     * 加上服务器从休眠里醒来的延迟，就是用户说的「之前打开过的视频重开转圈很久」）。
     * 把最近读到的块留在内存里，重开时直接命中，省掉这两次往返。
     *
     * 只缓存 6 块（约 6MB）：再多就是拿内存换一点点首帧时间，不划算。
     * 块带 10 分钟有效期 + 文件长度校验，文件被替换后不会读到旧数据。
     */
    class Block(val start: Long, val data: ByteArray, val fileSize: Long, val at: Long) {
        val endExclusive: Long get() = start + data.size
    }

    private const val MAX_BLOCKS = 6
    private const val TTL_MS = 10 * 60 * 1000L

    private val blocks = object :
        java.util.LinkedHashMap<String, MutableList<Block>>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MutableList<Block>>?,
        ): Boolean = size > MAX_BLOCKS
    }

    /** 命中包含 [pos] 的那一块；长度对不上（文件被换过）时顺带清掉 */
    fun find(url: String, pos: Long, fileSize: Long): Block? = synchronized(blocks) {
        val list = blocks[url] ?: return@synchronized null
        val now = SystemClock.elapsedRealtime()
        list.removeAll { now - it.at > TTL_MS || it.fileSize != fileSize }
        if (list.isEmpty()) {
            blocks.remove(url)
            return@synchronized null
        }
        list.firstOrNull { pos >= it.start && pos < it.endExclusive }
    }

    fun put(url: String, start: Long, buf: ByteArray, length: Int, fileSize: Long) {
        if (length <= 0) return
        synchronized(blocks) {
            val list = blocks.getOrPut(url) { mutableListOf() }
            list.removeAll { it.start == start }
            list.add(Block(start, buf.copyOf(length), fileSize, SystemClock.elapsedRealtime()))
            // 同一文件最多留 3 块（头 + 尾 + 当前播放位置），再旧的滚出去
            while (list.size > 3) list.removeAt(0)
        }
    }
}

class SmbExoDataSource : BaseDataSource(true) {
    private var url: String = ""
    private var server: SmbServer? = null
    private var sourceUri: Uri? = null
    private var entry: SmbHandlePool.Entry? = null
    private var remaining = 0L
    private var absolutePos = 0L // 下一次 read 的绝对偏移，用于失效恢复与原子 seek
    private var opened = false

    /** 本次打开是否已做过「文件还在吗」的校验：seek 会重新 open(DataSpec)，只查一次 */
    private var existenceChecked = false

    /**
     * 预读缓冲（惰性分配）。
     *
     * ExoPlayer 每次只要 64KB，直连 SMB 时这就是一个来回；155 分钟的电影要几千个来回，
     * 首帧与快进都被这串往返拖住。这里按 1MB 一次读满，顺序播放时回来 16 次请求只发 1 次，
     * 缓冲窗口内的 seek 更是完全不用碰网络（快进后立刻有数据可解）。
     *
     * Media3 在 seek、轨道切换、字幕探测时都会重新 open(DataSpec)，过去每次 open 都
     * 立即分配 1MB，快进时就是一串分配/GC 抖动——现在推迟到首次真正读数据时才建。
     */
    private var cache: ByteArray? = null
    private var cacheStart = -1L
    private var cacheLength = 0

    /** 文件总长：判断进程级缓存块是否还覆盖当前播放位置、文件有没有被换过 */
    private var totalSize = -1L

    private fun resetCache() {
        cacheStart = -1L
        cacheLength = 0
    }

    override fun open(dataSpec: DataSpec): Long {
        val raw = dataSpec.uri.toString()
        // 播放地址是给持久化用的（路径带百分号编码），传输层不认编码后的路径，
        // 必须先还原成真实字符，否则 open 阶段就是 STATUS_OBJECT_NAME_NOT_FOUND。
        url = SmbClient.nativeUrl(raw)
        sourceUri = dataSpec.uri
        val srv = SmbPlaybackRegistry.serverFor(raw) ?: SmbPlaybackRegistry.serverFor(url)
            ?: run {
                // 这条日志是关键：命中它就说明「不是容器/extractor 的问题，
                // 而是播放地址没在注册表里」—— 之前只报一句 Source error，
                // 完全看不出是这个原因。
                Log.w("MPPplay", "SMB 注册表未命中 raw=$raw url=$url")
                throw IOException("SMB 会话已失效，请返回网络页重新打开视频")
            }
        server = srv
        // 「文件已经被删掉、但播放句柄还开着」的拦截。
        //
        // SMB 服务器允许删除一个仍有打开句柄的文件：它只把文件标成 delete-on-close，
        // 内容继续可读，磁盘空间到最后一次 close 才释放。应用为了快进不重新握手会把
        // 句柄留在池子里，于是列表没刷新时，一个已经删掉的视频仍能完整播放、还能拖进度
        // —— 用户的观感就是「源文件删了居然还能播」。
        //
        // 只在「池里已有该文件的句柄」时校验：新建句柄本身就是一次 CREATE，文件不在
        // 会自己报 STATUS_OBJECT_NAME_NOT_FOUND，再查一遍就白多一次往返。
        // 每个 DataSource 实例只在第一次 open 时判断一次：seek 也会走 open(DataSpec)，
        // 那一次再问一遍就白多一次往返、还会让拖动多等一个网络来回。
        if (!existenceChecked) {
            existenceChecked = true
            if (SmbHandlePool.isOpen(url) && SmbClient.existsNowBounded(srv, url) == false) {
                // 句柄逐出、父目录列表缓存作废：用户从「文件不存在」退回去时，
                // 列表会重新列一次，那条幽灵条目不会再出现，也不会再被点开
                SmbHandlePool.invalidate(url)
                SmbClient.forgetParentDir(srv, url)
                Log.w("MPPplay", "源文件已不在共享里：$url")
                throw SmbFileGoneException()
            }
        }
        val e = SmbHandlePool.acquire(url, srv)
        entry = e
        val total = SmbHandlePool.sizeOf(e)
        val pos = dataSpec.position.coerceAtMost(total)
        absolutePos = pos
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            (total - pos).coerceAtLeast(0L)
        } else {
            minOf(dataSpec.length, total - pos).coerceAtLeast(0L)
        }
        // Media3 的 seek 也走 open(DataSpec)，如果新位置落在预读窗口内，
        // 直接复用缓存——缓冲窗口内的快进/快退完全不碰网络，立刻有数据可解。
        // 只有位置跑到窗口外（或首次打开）才丢弃缓存重新预读。
        val hitOffset = pos - cacheStart
        if (cacheLength <= 0 || hitOffset < 0 || hitOffset >= cacheLength) {
            // 先看进程级缓存：重开同一部片子时，头部块与 moov 所在的尾部块
            // 通常还在里面，直接命中就省掉两次 SMB 往返
            val cached = SmbReadCache.find(url, pos, total)
            if (cached != null) {
                // 复用块时必须保证底层数组至少一个 READ_AHEAD 大：后续未命中时
                // 会直接往这个数组里读满一块，尾部短块容量不够会越界
                // 必须拷贝：readIntoCache 会直接往 cache 里读新位置的数据，
                // 若与进程级缓存共享同一数组，会把 Block.start 对应的数据覆盖成
                // 别处的内容 —— 下次命中同一块时读到错数据，seek 后花屏/解码失败。
                cache = cached.data.copyOf(maxOf(cached.data.size, READ_AHEAD_BYTES))
                cacheStart = cached.start
                cacheLength = cached.data.size
            } else {
                resetCache()
            }
        }
        totalSize = total
        opened = true
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val e = entry ?: return C.RESULT_END_OF_INPUT
        e.touch()
        val want = minOf(readLength.toLong(), remaining).toInt()

        // 1) 命中预读窗口：纯内存拷贝，零网络往返（快进落在窗口内时尤其明显）
        val buf = cache ?: ByteArray(READ_AHEAD_BYTES).also { cache = it }
        val hitOffset = absolutePos - cacheStart
        // 首读留一行日志：排「点了播放没反应」这类问题时，
        // 一眼能看出数据源到底有没有被打开、文件大小对不对。
        if (absolutePos == 0L && cacheLength <= 0) {
            Log.w("MPPplay", "首读 want=$want total=${SmbHandlePool.sizeOf(e)}")
        }
        if (cacheLength > 0 && hitOffset >= 0 && hitOffset < cacheLength) {
            val n = minOf(want, cacheLength - hitOffset.toInt())
            System.arraycopy(buf, hitOffset.toInt(), buffer, offset, n)
            absolutePos += n
            remaining -= n
            bytesTransferred(n)
            return n
        }

        // 2) 未命中：先看进程级缓存里有没有覆盖这个位置的历史块（重开/回到开头）
        SmbReadCache.find(url, absolutePos, totalSize)?.let { cached ->
            // 同上：绝不共享进程级缓存的数组引用，否则 readIntoCache 会污染缓存块
            cache = cached.data.copyOf(maxOf(cached.data.size, READ_AHEAD_BYTES))
            cacheStart = cached.start
            cacheLength = cached.data.size
            val hit = absolutePos - cacheStart
            if (hit >= 0 && hit < cacheLength) {
                val n = minOf(want, cacheLength - hit.toInt())
                System.arraycopy(cached.data, hit.toInt(), buffer, offset, n)
                absolutePos += n
                remaining -= n
                bytesTransferred(n)
                return n
            }
        }

        // 3) 仍未命中：一次读满 [READ_AHEAD_BYTES]（不超过剩余长度），readAt 自带原子定位
        val chunk = minOf(READ_AHEAD_BYTES.toLong(), remaining).toInt()
        val read = readIntoCache(e, chunk, buf)
        if (read <= 0) {
            remaining = 0L
            return C.RESULT_END_OF_INPUT
        }
        cacheStart = absolutePos
        cacheLength = read
        SmbReadCache.put(url, cacheStart, buf, read, totalSize)
        val n = minOf(want, read)
        System.arraycopy(buf, 0, buffer, offset, n)
        absolutePos += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    /** 把 [size] 字节从 [absolutePos] 读进预读缓冲；连接失效时重建句柄再试一次 */
    private fun readIntoCache(
        e: SmbHandlePool.Entry,
        size: Int,
        buf: ByteArray,
    ): Int {
        val first = try {
            e.raf.readAt(absolutePos, buf, 0, size)
        } catch (t: Throwable) {
            // SMB 连接失效：驱逐坏句柄、归还本 DataSource 的引用，再重建一次
            SmbHandlePool.invalidate(url)
            SmbHandlePool.release(e)
            val srv = server ?: throw IOException("SMB 会话已失效", t)
            val fresh = SmbHandlePool.acquire(url, srv)
            entry = fresh
            try {
                fresh.raf.readAt(absolutePos, buf, 0, size)
            } catch (t2: Throwable) {
                // 不能把读失败伪装成 EOF：Media3 会当成「播完了」，既不重试也不提示。
                // 抛 IOException 交给播放器按正常的网络错误处理（可重试、可提示）。
                throw IOException("SMB 读取失败：${t2.message ?: t2.javaClass.simpleName}", t2)
            }
        }
        return first
    }

    override fun getUri(): Uri? = sourceUri

    override fun close() {
        if (opened) {
            transferEnded()
            opened = false
        }
        resetCache()
        // 句柄交回池里复用（归还引用后才参与空闲回收），不在此关闭
        entry?.let { SmbHandlePool.release(it) }
        entry = null
    }

    private companion object {
        /** 预读块大小：1MB（内网吞吐下一次约 50-60ms），比 512KB 少一半请求数 */
    const val READ_AHEAD_BYTES = 1024 * 1024
    }
}

/**
 * 按 URI scheme 分发：smb:// 走直连数据源，其余（content/file/http）走 Media3 默认源。
 * DataSource.Factory.createDataSource() 拿不到 URI，只能在 open(DataSpec) 时决定，
 * 所以用一个「路由」DataSource 包一层。
 */
class SmbRoutingDataSource(private val context: Context) : BaseDataSource(false) {
    private var delegate: DataSource? = null

    /**
     * 网络片源用独立的 HTTP 源：Media3 默认关闭跨协议重定向，很多短链/网盘直链
     * 会先 302 到 https，结果表现为「能打开网页但播放器一直转圈」。
     * 同时把连接/读取超时从默认值收紧，断线时更快进入错误恢复而不是干等。
     */
    private val httpFactory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(20_000)
        .setUserAgent("MyPurePlayer/${BuildConfig.VERSION_NAME}")

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme?.lowercase()
        val d: DataSource = when (scheme) {
            "smb" -> SmbExoDataSource()
            "http", "https" -> httpFactory.createDataSource()
            // 保险箱密文：交给 VaultDataSource 按块解密。uri 的 path 就是密文的绝对路径。
            "vault" -> {
                val path = dataSpec.uri.path
                if (path.isNullOrBlank()) throw IOException("保险箱视频路径无效")
                VaultDataSource(File(path))
            }
            else -> DefaultDataSource(context, false)
        }
        delegate = d
        return d.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        // open 失败或 close 之后 Media3 异常路径再进来时不能崩：按 EOF 收场
        val d = delegate ?: return C.RESULT_END_OF_INPUT
        val n = d.read(buffer, offset, readLength)
        if (n > 0) bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = delegate?.getUri()

    override fun close() {
        delegate?.close()
        delegate = null
    }

    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = SmbRoutingDataSource(context)
    }
}
