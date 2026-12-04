package com.yaoahos.mypureplayer.data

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
) : Closeable {

    private val shares = HashMap<String, DiskShare>()
    private val shareLock = Any()

    val isAlive: Boolean get() = runCatching { connection.isConnected }.getOrDefault(false)

    /** 已协商的方言，用于日志与「为什么这么慢」的排查 */
    val dialect: String
        get() = runCatching {
            connection.negotiatedProtocol?.dialect?.toString() ?: "SMB2/3"
        }.getOrDefault("SMB2/3")

    /** 拿到共享；同一连接内复用 TREE_CONNECT，断开的共享会自动重连一次 */
    fun diskShare(name: String): DiskShare = synchronized(shareLock) {
        shares[name]?.takeIf { it.isConnected }?.let { return it }
        shares.remove(name)?.let { runCatching { it.close() } }
        val share = session.connectShare(name) as? DiskShare
            ?: throw SmbFailure("「$name」不是文件共享，无法浏览")
        shares[name] = share
        share
    }

    fun list(loc: SmbPath.Loc): List<FileIdBothDirectoryInformation> {
        if (loc.share.isEmpty()) throw SmbFailure(NoShareHint)
        return diskShare(loc.share).list(loc.path)
    }

    /** 打开共享内的文件做随机读。调用方负责 close()。 */
    fun openReader(loc: SmbPath.Loc): SmbRandomReader {
        if (loc.share.isEmpty()) throw SmbFailure(NoShareHint)
        if (loc.path.isEmpty()) throw SmbFailure("这是一个共享根目录，不是文件")
        // 必须把「取共享 + CREATE 文件」与 close() 放在同一把锁里：
        // 另一线程遇到传输错误会重建连接并 close() 旧连接，若它恰好插在 diskShare()
        // 与 openFile() 之间，smbj 就会抛 "DiskShare has already been closed"，
        // 表现为播放列表里多个条目同时报「Source error」。
        return synchronized(shareLock) {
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
            SmbRandomReader(file, total)
        }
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
     * 与 [openReader] 共用一把锁：连接被另一线程重建时不会查到已关闭的共享上。
     */
    fun fileExists(loc: SmbPath.Loc): Boolean {
        if (loc.share.isEmpty() || loc.path.isEmpty()) return false
        return synchronized(shareLock) {
            try {
                diskShare(loc.share).getFileInformation(loc.path)
                true
            } catch (t: Throwable) {
                // 只有「名字找不到」才算不存在；超时、权限、连接断开都往上抛，
                // 由调用方当成「判断不了」照常播放，不能因为一次抖动就拦下正常视频
                if (SmbErrors.isNotFound(t)) false else throw t
            }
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

        /** 用户没填共享名时的统一提示：SMB 协议本身没有「列共享」的能力，只能引导填写 */
        const val NoShareHint =
            "请填写共享名，例如 media"

        /**
         * 全局共享的配置。
         *
         * - 方言：明确列出 SMB 2.0.2 ~ 3.1.1；
         * - 关闭 DFS：家用共享不需要 DFS 引用，开着会让根目录枚举挂住（沿用旧实现的取舍）；
         * - 关闭目录租约：租约会让「别人改了目录」的可见性变复杂，浏览场景不需要；
         * - 缓冲：读 1MB，配合上层 512KB 的分块读，尽量把往返压到最少；
         * - 超时：握手 20s、读写 60s。读写必须留足 60s：smbj 的 soTimeout 同时是后台
         *   读线程的静默窗口，一旦 25s 没收到包，smbj 会自己把 socket 关掉——健康的
         *   空闲连接被误判成死连接，下一次列目录/播放又走一遍 20s 握手。半开连接靠
         *   isTransportFailure 的异常重建处理，不靠缩短这个窗口。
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
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .withReadTimeout(60, TimeUnit.SECONDS)
            .build()

        fun open(server: SmbServer): SmbConnection {
            val client = SMBClient(buildConfig())
            // host 里可能带端口（192.168.3.6:1000）：不填走 445，填了按填的连。
            val target = SmbInput.parse(server.host)
            val connection = try {
                client.connect(target.host, target.port)
            } catch (t: Throwable) {
                runCatching { client.close() }
                throw t
            }
            val auth = if (server.username.isBlank()) {
                AuthenticationContext.anonymous()
            } else {
                AuthenticationContext(server.username, server.password.toCharArray(), server.domain)
            }
            // 密码/账号错误会在 authenticate 抛异常；此时 connect 建立的 TCP 连接与
            // 配置了 1MB 缓冲的 SMBClient 都不会有人 close，反复试密码会持续泄漏
            // socket、线程与大缓冲区。认证失败必须成对释放后再把异常抛给调用方翻译。
            val session = try {
                connection.authenticate(auth)
            } catch (t: Throwable) {
                runCatching { connection.close() }
                runCatching { client.close() }
                throw t
            }
            return SmbConnection(server, client, connection, session)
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
     * 20~130 秒才返回。局域网内丢包极少，3 秒还没握手基本就是「对方不在这个网里」，
     * 典型场景是出门用移动数据、从历史里点开一条局域网共享里的视频：
     * 以前要转圈半分钟以上才报错，现在三秒内就失败并给出提示。
     */
    private const val CONNECT_TIMEOUT_MS = 3_000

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
