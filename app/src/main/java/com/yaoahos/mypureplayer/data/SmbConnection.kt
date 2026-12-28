package com.yaoahos.mypureplayer.data

import android.util.Log

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * 一条到某台服务器的 SMB 会话（TCP 连接 + 认证会话 + 若干共享）。
 *
 * 与 jcifs 的 CIFSContext 相比，这里最关键的差别是**并发模型**：
 * jcifs 的同一条会话上一次只能有一个请求在途，播放读和抽帧读会互相排队，旧代码
 * 只能靠「播放用一套 context、预览用另一套」绕开；smbj 的 Connection 内置
 * SequenceWindow，同一连接上可以同时挂多个 READ，播放与抽帧各开各的句柄就不再互堵。
 * 即便如此，上层仍保留两套连接（播放 / 预览），因为抽帧一屏十几个文件并发读
 * 会占满窗口，让播放请求排在后面 —— 分开更稳，代价只是多一条 TCP。
 */
internal class SmbConnection(
    val server: SmbServer,
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    /** 实际通过的登录方式（匿名 / 访客 / 账号名），用于日志与诊断 */
    val authMode: String = "",
) : Closeable {

    private val shares = HashMap<String, DiskShare>()
    private val shareLock = Any()

    /** 当前还开着几个随机读句柄（播放流、预览句柄池）；>0 时连接不能被当作空闲丢弃 */
    private val openReaders = java.util.concurrent.atomic.AtomicInteger(0)

    /** 最近一次有请求落到这条连接上的时间，用于识别「空闲到可能已被服务端静默断开」的旧连接 */
    @Volatile
    var lastUsedAt: Long = System.currentTimeMillis()
        private set

    fun markUsed() {
        lastUsedAt = System.currentTimeMillis()
    }

    /**
     * 连接是否已经空闲到不能直接复用。
     *
     * 2026-12-28 真机实测：进入一个目录后空闲约 4 分钟，下一条目录请求复用旧连接时
     * `Session.connectTree` 等了整整 25 秒才报 Timeout，页面上就是「连接超时 / 刷新超时」。
     * 服务端或系统省电把空闲 SMB 会话静默回收后，本机 socket 仍是 ESTABLISHED、`isAlive`
     * 照样 true，只能等满请求超时才发现。超过 [IDLE_REUSE_MS] 且没有打开的读句柄时，
     * 直接换一条新连接（一次 TCP+认证握手，百毫秒级），比把用户按在 25 秒超时上划算得多。
     */
    fun isIdleUnused(now: Long, idleMs: Long): Boolean =
        openReaders.get() == 0 && now - lastUsedAt >= idleMs

    val isAlive: Boolean get() = runCatching { connection.isConnected }.getOrDefault(false)

    /** 已协商的方言，用于日志与「为什么这么慢」的排查 */
    val dialect: String
        get() = runCatching {
            connection.negotiatedProtocol?.dialect?.toString() ?: "SMB2/3"
        }.getOrDefault("SMB2/3")

    /**
     * 拿到共享；同一连接内复用 TREE_CONNECT，断开的共享会自动重连一次。
     *
     * **`session.connectShare` 必须挪到锁外**（2026-12-14 真机实锤「进文件夹转圈」）。
     *
     * 原实现整段包在 `synchronized(shareLock)`：
     * ```
     * fun diskShare(name) = synchronized(shareLock) {
     *     ...
     *     val share = session.connectShare(name) as? DiskShare   // ← 网络往返，TREE_CONNECT
     * }
     * ```
     * 而 `shareLock` 本意只保护 `shares` 这个 HashMap。
     *
     * 真机日志（进 BBC Planet Earth III 目录，8 集）：
     * ```
     * Long monitor contention with owner DefaultDispatcher-worker-1 (31571)
     *   at SmbConnection.diskShare(...) waiters=0 **for 20.001s**
     * SmbClient: 连接失效，重建一次
     *   TimeoutException: Timeout expired   (Session.connectTree)
     * ```
     * 一张卡片的 `diskShare` 撞上一次慢的 TREE_CONNECT（或该共享已失效要重连），
     * **持锁期间所有其它卡片、目录列取、播放预检全部陪等**，
     * 20 秒后集体超时、连接被重建。用户看到的就是
     * 「进入文件夹先转圈二十秒，然后才陆续出图」。
     *
     * 修法与 [openReader] 同一思路：锁内只做 HashMap 读写，网络操作放到锁外。
     * 同一 share 被两个线程同时 connect 的代价只是多一次 TREE_CONNECT
     * （smbj 幂等，且这种竞争只在「首次取共享」和「失效重连」两种冷路径上发生），
     * 比「全局陪等 20 秒」划算得多。
     */
    fun diskShare(name: String): DiskShare {
        // 快路径：锁内只查表，命中就直接返回（绝大多数调用走这里，零网络）
        synchronized(shareLock) {
            shares[name]?.takeIf { it.isConnected }?.let { return it }
            // 失效的先摘掉、锁外再 close（close 也可能有网络往返）
        }
        val stale = synchronized(shareLock) { shares.remove(name) }
        if (stale != null) runCatching { stale.close() }

        // 慢路径：网络往返在锁外，不阻塞其它线程
        val share = session.connectShare(name) as? DiskShare
            ?: throw SmbFailure("「$name」不是文件共享，无法浏览")

        // 写回表时再抢一次锁，且**把并发者刚建好的那份让给它**，
        // 避免两个线程都 connect 后互相覆盖、多留一个没人管的 share。
        synchronized(shareLock) {
            val existing = shares[name]
            if (existing != null && existing.isConnected && existing !== share) {
                runCatching { share.close() }
                return existing
            }
            shares[name] = share
        }
        return share
    }

    fun list(loc: SmbPath.Loc): List<FileIdBothDirectoryInformation> {
        if (loc.share.isEmpty()) throw SmbFailure(NoShareHint)
        return diskShare(loc.share).list(loc.path)
    }

    /**
     * 枚举服务器上的可浏览共享名（SMB2 `IPC$` → `srvsvc` 命名管道 → NetrShareEnum）。
     *
     * 返回空列表表示服务器能连、但枚举被拒或没有磁盘共享；调用方据此决定退回
     * 「请填写共享目录」。失败抛 [SmbFailure]，由上层提示。
     */
    fun listShares(): List<String> {
        // IPC$ 被服务器禁用/拒绝访问属于「无法列共享」，不是登录凭据失败：
        // 在这里统一包成 SmbFailure，避免上层把它当成认证失败拦住后续手动填写共享目录。
        val ipc = try {
            session.connectShare("IPC$")
        } catch (t: Throwable) {
            Log.i("SmbClient", "IPC$ 不可用，无法枚举共享：${t.javaClass.simpleName} ${t.message}")
            throw SmbFailure("服务器不允许查询共享列表，请手动填写共享文件夹", short = "无法列出共享", cause = t)
        }
        try {
            try {
                val pipeShare = ipc as? com.hierynomus.smbj.share.PipeShare
                    ?: throw SmbFailure("服务器不支持共享列表查询")
                val named = pipeShare.open(
                    "srvsvc",
                    com.hierynomus.mssmb2.SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_WRITE_DATA),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                )
                try {
                    return SmbShareEnum.listShares(object : SmbShareEnum.SmbConnectionLike {
                        override fun openPipe(name: String): SmbShareEnum.Pipe = object : SmbShareEnum.Pipe {
                            override fun call(pdu: ByteArray): ByteArray? {
                                // 不能调用 NamedPipe.transact(pdu)：它把 maxOutput 设成输入长度，
                                // 而 Bind/枚举的响应比请求长得多，会被截断。这里显式给输出缓冲。
                                val out = ByteArray(64 * 1024)
                                val n = runCatching { named.transact(pdu, 0, pdu.size, out, 0, out.size) }
                                    .getOrDefault(0)
                                return if (n > 0) out.copyOf(n) else null
                            }
                            override fun next(): ByteArray? {
                                // SMB READ 在管道上直接返回已就绪的数据；没有数据时返回空数组
                                val buf = ByteArray(64 * 1024)
                                val n = runCatching { named.read(buf) }.getOrDefault(0)
                                return if (n > 0) buf.copyOf(n) else null
                            }
                            override fun close() = runCatching { named.close() }.let { }
                        }
                    }, SmbShareEnum.serverNameFor(server.host))
                } finally {
                    runCatching { named.close() }
                }
            } catch (t: Throwable) {
                if (t is SmbFailure) throw t
                // 已经连上 IPC$、但打开 srvsvc / 枚举被拒（例如 STATUS_ACCESS_DENIED）：
                // 这属于服务器不允许列出共享，不要让它以「认证失败」或原始 NTSTATUS 冒出。
                throw SmbFailure("服务器不允许查询共享列表，请手动填写共享文件夹", short = "无法列出共享", cause = t)
            }
        } finally {
            runCatching { ipc.close() }
        }
    }

    /** 打开共享内的文件做随机读。调用方负责 close()。 */
    fun openReader(loc: SmbPath.Loc): SmbRandomReader {
        if (loc.share.isEmpty()) throw SmbFailure(NoShareHint)
        if (loc.path.isEmpty()) throw SmbFailure("这是一个共享根文件夹，不是文件")
        // **网络往返必须在锁外**（2026-12-14 真机实锤「出图越来越低 + 动不动超时」）。
        //
        // 原实现把「取共享 + openFile()(CREATE) + getLength()(QUERY_INFO)」整段包进
        // synchronized(shareLock)，而 shareLock 本意只是保护 shares 这个 HashMap。
        // 后果：一屏几十张卡片并发抽帧时，每个 openReader 都要串行抢这把锁，
        // 真机日志 `Long monitor contention ... openReader(SmbConnection.kt:74)`
        // 的 waiters 从 3 一路涨到 14+ —— 锁持有者被一次慢网络读拖住，后面全部陪等
        // 并各自叠超时，最终 readRange 的 tryLock(3s) 超时 → IOException → 全局熔断，
        // 连目录浏览/播放预检都跟着超时。用户重试之所以能恢复，是因为重试触发连接
        // 重建、短暂清空了排队。
        //
        // smbj 的 Connection 内置 SequenceWindow，同一连接本就支持并发多请求，
        // openFile/getLength 并不需要在上层串行。这里只在锁内取到共享的强引用，
        // 真正的网络操作放到锁外；若恰好撞上另一线程重建连接并 close 了旧 share，
        // openFile 会抛 SMBRuntimeException("...closed...")，这个异常属于
        // SmbClient.isTransportFailure 的匹配范围，会由 withConnection 重建一次并重试。
        val share = diskShare(loc.share)
        val file = share.openFile(
            loc.path,
            // 只读：只要数据与属性，不给写权限，避免服务器把文件标成占用
            EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        )
        val total = runCatching { file.getLength() }.getOrDefault(0L)
        openReaders.incrementAndGet()
        return SmbRandomReader(file, total) { openReaders.updateAndGet { maxOf(0, it - 1) } }
    }

    /**
     * 按名字问一次文件属性：文件还在返回 true，确定不存在返回 false。
     *
     * 存在的意义是识破「文件已经被删掉、但旧句柄还开着」这种状态。
     * SMB 服务器允许删除一个仍有打开句柄的文件：它只是把文件标成 delete-on-close，
     * 内容继续可读，磁盘空间等最后一个句柄关闭才释放。于是应用里那个缓存着句柄的
     * 视频，在被删之后仍能完整播放、还能拖进度 —— 用户看到的就是「源文件删了还能播」。
     * 按名字查询命中的是目录索引，文件一旦被删就查不到，正好能发现这件事。
     *
     * 走已有连接（一次 QUERY_INFO，局域网个位数毫秒），不新建会话。
     * 只在锁内取共享引用，QUERY_INFO 在锁外做（与 [openReader] 同理，2026-12-14）；
     * 闭包异常由 SmbClient.withConnection 的传输失败重建逻辑兜底重试。
     */
    fun fileExists(loc: SmbPath.Loc): Boolean {
        if (loc.share.isEmpty() || loc.path.isEmpty()) return false
        // 与 openReader 同理（2026-12-14）：只在锁内取共享引用，
        // getFileInformation 是一次网络往返，必须在锁外做，否则起播校验也会被
        // 并发抽帧堵在同一把 shareLock 上。闭包异常由 withConnection 重建重试。
        val share = diskShare(loc.share)
        return try {
            share.getFileInformation(loc.path)
            true
        } catch (t: Throwable) {
            // 只有「名字找不到」才算不存在；超时、权限、连接断开都往上抛，
            // 由调用方当成「判断不了」照常播放，不能因为一次抖动就拦下正常视频
            if (SmbErrors.isNotFound(t)) false else throw t
        }
    }

    override fun close() {
        synchronized(shareLock) {
            shares.values.forEach { runCatching { it.close() } }
            shares.clear()
            // 会话与底层连接也放进同一把锁：防止另一线程正在 connectShare/openFile
            // 时把连接抽掉（同样会产生已关闭共享/连接的伪业务错误）。
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    companion object {

        /** 列表/读取缺少共享名时的兜底提示（正常浏览会先经 IPC$ 枚举，不会走到这里） */
        const val NoShareHint =
            "请填写共享文件夹，例如 media"

        /**
         * 全局共享的配置。
         *
         * - 方言：明确列出 SMB 2.0.2 ~ 3.1.1；
         * - 关闭 DFS：家用共享不需要 DFS 引用，开着会让根目录枚举挂住（沿用旧实现的取舍）；
         * - 关闭目录租约：租约会让「别人改了目录」的可见性变复杂，浏览场景不需要；
         * - 缓冲：读 1MB，配合上层 512KB 的分块读，尽量把往返压到最少；
         * - 超时：控制/事务请求 3s（认证、TREE_CONNECT、列目录、QUERY_INFO、CLOSE），
         *   读 25s（单次 1MB 读），socket 静默窗口 45s。SMB 是用来边看边读的：
         *   控制类请求卡住时用户几乎什么都做不了，秒级失败才有体验；读取保留足够
         *   余量，避免 4K 片源或机械盘寻道时把一次正常读误判成断连。
         */
        fun buildConfig(): SmbConfig = SmbConfig.builder()
            .withDialects(
                SMB2Dialect.SMB_2_0_2,
                SMB2Dialect.SMB_2_1,
                SMB2Dialect.SMB_3_0,
                SMB2Dialect.SMB_3_0_2,
                SMB2Dialect.SMB_3_1_1,
            )
            .withDfsEnabled(false)
            .withDirectoryLeasingEnabled(false)
            .withMultiProtocolNegotiate(false)
            .withReadBufferSize(1024 * 1024)
            .withTransactBufferSize(1024 * 1024)
            // 关键：smbj 默认用 ProxySocketFactory，建 socket 时既不设 SO_RCVBUF/
            // SO_SNDBUF 也不开 TCP_NODELAY，全用系统默认（Android 约 64KB）。
            // 2.4G Wi-Fi 实测 RTT ~20ms，TCP 吞吐上限 ≈ 窗口/RTT ≈ 64KB/20ms ≈ 3MB/s，
            // 这正是过去「网络视频只有 1.8MB/s、起播/快进都慢」的真正瓶颈 —— 不是网络，
            // 是客户端 TCP 窗口。把收发缓冲提到 1MB（窗口/RTT ≈ 50MB/s，远超内网所需），
            // 并关掉 Nagle（小控制包不等 40ms 凑包），吞吐立刻回到网络本身的速度。
            .withSocketFactory(TunedSocketFactory)
            // 控制类请求（列目录、认证后查询、TREE_CONNECT、关闭）给短超时：SMB 是用来
            // 看视频的，点开/测试/保存时卡十几秒不可接受；单次 1MB 读仍保留 45s，
            // 避免服务端刚唤醒或机械盘寻道较慢时把正常播放读误杀。
            // 之前 withTimeout(20s) 同时把读、写、事务设成 20s，稍慢的 4K 抽帧/播放读
            // 会被打断；现在分别设置：
            .withTransactTimeout(3, TimeUnit.SECONDS)
            // 预览读的 10s 写等待同样会打断大片段 READ 请求（真机 s75: Timed out
            // waiting for 10000 ms），与读/通用超时一并对齐到 25s。
            .withWriteTimeout(25, TimeUnit.SECONDS)
            .withReadTimeout(25, TimeUnit.SECONDS)
            // smbj 默认的 `withTimeout` 只有 10 秒（控制请求等待应答），
            // 真机日志 `s75: Timed out waiting for 10000 ms` 正是它打断了 4K 蓝光
            // 26~38MB 片段的 READ 应答等待。补上与 withReadTimeout 同档的 25 秒，
            // 让大体积视频有足够时间返回，不再反复超时、始终出不了图。
            .withTimeout(25, TimeUnit.SECONDS)
            // **soTimeout / readTimeout 从 60s 收到 20s**（2026-12-13 用户报
            // 「偶尔出图时还是会导致连接超时」）。
            //
            // 这三个超时是一套的，原来却差了 3 倍：
            //   · withTimeout(20s)     —— SMB 协议请求的应答等待
            //   · withSoTimeout(60s)   —— socket 层「等下一个字节」的上限
            //   · withReadTimeout(60s) —— 一次读操作的整体上限
            // 落差直接造成了下面这条链路：
            //   抽帧的 withExtractTimeout 25 秒到点 → 协程取消、finally 把并发许可还回去
            //   → **但那个 IO 线程还卡在 reader.read() 里，最长再卡 35 秒**
            //   → 许可数字看着正常，实际有线程仍占着这条句柄锁
            //   → 后面所有读在 tryLock 上排队，用户看到的是「偶尔来一次连接超时」。
            //
            // 收到 20 秒（≤ 协议超时）之后，阻塞读会在抽帧超时到点前后自己抛出，
            // 线程与句柄锁真正释放。20 秒对读取本身完全够用：预读块 1MB、
            // 实测吞吐 17~19MB/s，正常一次读 60ms 量级；只有「对端失联」才会用满。
            // **45 秒，不是 20**（2026-13 第二次修正）。
            //
            // 上一版为了「让抽帧超时后阻塞读能自己抛出」，把这两个从 60s 收到 20s。
            // 实测立刻反弹：4K HDR 单张缩略图要读 26MB、正常耗时 5~6 秒，
            // 服务端稍忙就超过 20 秒 —— 用户直接撞上「网络位置无法访问：连接超时」。
            //
            // 45 秒的取法：
            //   · 覆盖最坏情况：26MB @ 0.6MB/s（服务端降速）≈ 43 秒；
            //   · 仍比原来的 60 秒收敛，抽帧协程在 25 秒取消后，
            //     底层读最多再等 20 秒就自然抛出，不会像 60s 那样长期占着句柄锁。
            // 换句话说：**正常读不该被超时打断，异常读也不该赖着不走**，
            // 45 秒是这两条线的交点。
            .withSoTimeout(45, TimeUnit.SECONDS)
            .build()

        fun open(server: SmbServer): SmbConnection {
            // host 里可能带端口（192.168.3.6:1000）：不填走 445，填了按填的连。
            val target = SmbInput.parse(server.host)
            // 用户名留空时不只发匿名（anonymous）：Windows「关闭密码保护共享 / Everyone
            // 或 Guest 权限」的共享只认内置 Guest 账户，单单 anonymous 会被拒。按
            // 匿名 → 访客(Guest) 的顺序试，哪个先成功用哪个；用户不必自己填 guest。
            // 用户名填了但密码留空时仍按该账号（空密码 NTLM）登录，不会混进匿名单。
            val candidates: List<Pair<AuthenticationContext, String>> = when {
                server.username.isNotBlank() -> listOf(
                    AuthenticationContext(
                        server.username,
                        server.password.toCharArray(),
                        server.domain,
                    ) to server.username,
                )
                else -> listOf(
                    AuthenticationContext.anonymous() to "匿名",
                    AuthenticationContext.guest() to "访客(Guest)",
                )
            }
            var lastAuthError: Throwable? = null
            for ((auth, label) in candidates) {
                val client = SMBClient(buildConfig())
                val connection = try {
                    client.connect(target.host, target.port)
                } catch (t: Throwable) {
                    runCatching { client.close() }
                    // 连 TCP 都失败与账号无关，换一种登录方式没有意义，直接抛出
                    throw t
                }
                // 密码/账号错误会在 authenticate 抛异常；此时 connect 建立的 TCP 连接与
                // 配置了 1MB 缓冲的 SMBClient 都不会有人 close，反复试密码会持续泄漏
                // socket、线程与大缓冲区。认证失败必须成对释放后再试下一种/抛给调用方翻译。
                val session = try {
                    connection.authenticate(auth)
                } catch (t: Throwable) {
                    runCatching { connection.close() }
                    runCatching { client.close() }
                    lastAuthError = t
                    // 只有确定是认证被拒才换下一种；超时/传输失败换登录方式只会白等一遍
                    if (!SmbErrors.isAuthFailure(t)) throw t
                    continue
                }
                Log.i("SmbClient", "SMB 登录方式=$label 服务器=${server.name}")
                return SmbConnection(server, client, connection, session, label)
            }
            throw lastAuthError ?: SmbFailure("SMB 认证失败")
        }
    }
}

/**
 * 为 SMB 传输调优的 TCP Socket 工厂。
 *
 * smbj 的 [SmbConfig.Builder.withSocketFactory] 会在连接时调用 [createSocket]。
 * 必须在大缓冲区 connect 之前设置 SO_RCVBUF / SO_SNDBUF，Linux/Android 上连接之后再设
 * 不会生效（只会保留系统默认的小窗口）。TCP_NODELAY 同理，关掉 Nagle 后 SMB 的
 * CREATE / QUERY_INFO 这类小控制包不必等 ACK 凑包，目录列举和 seek 的往返更短。
 *
 * 1MB 是保守值：局域网 RTT 20ms 时理论吞吐 ≈ 1MB/20ms = 50MB/s，已经高于 2.4G
 * 实际可用带宽；再大只会浪费内存（每条连接收发各 1MB），不会更快。
 */
private object TunedSocketFactory : SocketFactory() {
    private const val SOCKET_BUFFER_BYTES = 1024 * 1024

    /**
     * TCP 建连超时（等 SYN 应答的时间）。
     *
     * 这一项和 smbj 的 `withTimeout` 不是一回事：后者约束的是 SMB 协议请求，
     * 而 `Socket.connect()` 不传超时走的是系统默认值 —— Android 上 SYN 重试要
     * 20~130 秒才返回。局域网内正常握手在几十到几百毫秒；Wi-Fi 省电休眠时可能
     * 要 1~2 秒才响应，4 秒足够覆盖且不会让「点开网络位置」白等 8 秒。
     * 不在同一网段的情况已由 NetworkState.lanMismatch 提前拦下，这里只兜底
     * 「同网段但主机确实没开机 / 丢包」的网络故障。
     */
    private const val CONNECT_TIMEOUT_MS = 4_000

    private fun tune(socket: Socket): Socket {
        runCatching {
            socket.receiveBufferSize = SOCKET_BUFFER_BYTES
            socket.sendBufferSize = SOCKET_BUFFER_BYTES
            socket.tcpNoDelay = true
        }
        return socket
    }

    /**
     * 建一条已调优的 socket。
     *
     * 顺序不能换：收发缓冲与 TCP_NODELAY 必须在 connect 之前设置，
     * Linux/Android 上连接之后再改只对后续数据生效，窗口仍按建连时的值协商。
     */
    private fun open(
        address: java.net.InetSocketAddress,
        local: java.net.InetSocketAddress? = null,
    ): Socket = tune(Socket()).also { socket ->
        if (local != null) socket.bind(local)
        socket.connect(address, CONNECT_TIMEOUT_MS)
    }

    override fun createSocket(): Socket = tune(Socket())

    override fun createSocket(host: String?, port: Int): Socket =
        open(java.net.InetSocketAddress(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        open(
            java.net.InetSocketAddress(host, port),
            java.net.InetSocketAddress(localHost, localPort),
        )

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        open(java.net.InetSocketAddress(host, port))

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = open(
        java.net.InetSocketAddress(address, port),
        java.net.InetSocketAddress(localAddress, localPort),
    )
}

/** 目录项是不是目录：smbj 给的是原始 FILE_ATTRIBUTE_* 位图 */
internal fun FileIdBothDirectoryInformation.isDirectoryEntry(): Boolean =
    (fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
