package com.yaoahos.mypureplayer.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 通过 SMB2 `IPC$` 共享的 `srvsvc` 命名管道枚举服务器上的共享列表
 * （MS-SRVS NetrShareEnum，opnum 15，Level 1）。
 *
 * SMB 协议本身不提供「列共享」的标准 IOCTL，jcifs / Samba / Windows 资源管理器
 * 都是走 DCE/RPC 的 SRVSVC 接口。smbj 没有内置 DCE/RPC，这里只实现最小子集：
 *   - 连接 `IPC$` 并打开 `srvsvc` 管道；
 *   - 发一次 BIND（srvsvc v3.0 / NDR v2.0），检查 BIND_ACK 结果；
 *   - 发一次 REQUEST（opnum 15，NDR 编码的 SHARE_ENUM_STRUCT level=1）；
 *   - 收齐 RESPONSE 分片（PFC_LAST_FRAG），按 NDR 解析 SHARE_INFO_1 数组。
 * 解析只取共享名与类型，过滤系统/管理共享（IPC$、ADMIN$、C$ 等以 $ 结尾或
 * STYPE_SPECIAL 标记的）以及打印机/设备共享，只返回可浏览的磁盘共享。
 *
 * 局限：部分服务器禁用 IPC$ 或拒绝匿名/Guest 枚举（Windows 10/11 默认关闭
 * 匿名枚举），此时会抛异常，由调用方退回「请填写共享目录」。
 */
internal object SmbShareEnum {

    /** srvsvc 抽象语法 UUID 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0 */
    private val SRVSVC_UUID = byteArrayOf(
        // DCE/RPC 传输语法按小端线格式写 UUID：前三段按小端排列
        // （4b324fc8-1670-01d3 → C8 4F 32 4B 70 16 D3 01），后 8 字节保持原序。
        0xC8.toByte(), 0x4F, 0x32, 0x4B, 0x70, 0x16, 0xD3.toByte(), 0x01,
        0x12, 0x78, 0x5A, 0x47, 0xBF.toByte(), 0x6E, 0xE1.toByte(), 0x88.toByte(),
    )
    private const val SRVSVC_VERSION = 3

    /** NDR 传输语法 UUID 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0 */
    private val NDR_UUID = byteArrayOf(
        // 8a885d04-1ceb-11c9 → 04 5D 88 8A EB 1C C9 11
        0x04, 0x5D, 0x88.toByte(), 0x8A.toByte(),
        0xEB.toByte(), 0x1C, 0xC9.toByte(), 0x11,
        0x9F.toByte(), 0xE8.toByte(), 0x08, 0x00, 0x2B, 0x10, 0x48, 0x60,
    )
    private const val NDR_VERSION = 2

    private const val PDU_REQUEST = 0
    private const val PDU_RESPONSE = 2
    private const val PDU_BIND = 11
    private const val PDU_BIND_ACK = 12
    private const val PFC_FIRST_FRAG = 0x01
    private const val PFC_LAST_FRAG = 0x02
    private const val DATA_REP = 0x10 // little-endian, ASCII, IEEE
    private const val MAX_FRAG = 4280

    private const val STYPE_DISKTREE = 0x0000_0000
    private const val STYPE_SPECIAL = 0x8000_0000.toInt()

    /**
     * 枚举服务器上可浏览的磁盘共享名。
     *
     * @param serverName 传给 NetShareEnum 的服务器名（`\\HOST` 形式）；传空串表示本机视角
     * @throws SmbFailure 服务器不支持 IPC$、拒绝 RPC 或返回格式无法解析
     */
    fun listShares(connection: SmbConnectionLike, serverName: String): List<String> {
        val pipe = connection.openPipe("srvsvc")
        try {
            val bindAck = pipe.call(buildBind(callId = 1))
                ?: throw SmbFailure("共享列表查询无响应", short = "无法列出共享")
            ensureBindAccepted(bindAck)
            var pdu = pipe.call(buildNetShareEnumRequest(callId = 2, serverName = serverName))
                ?: throw SmbFailure("共享列表查询无响应", short = "无法列出共享")
            var (stub, last) = parseResponseFragment(pdu)
            val all = java.io.ByteArrayOutputStream(stub.size + 256)
            all.write(stub)
            var fragments = 1
            while (!last && fragments < 8) {
                val next = pipe.next() ?: break
                val (more, done) = parseResponseFragment(next)
                all.write(more)
                last = done
                fragments++
            }
            return parseNetShareEnumStub(all.toByteArray())
        } finally {
            pipe.close()
        }
    }

    /** NetShareEnum 的 ServerName：Windows 惯例是 `\\HOST`，空串表示本机 */
    fun serverNameFor(host: String): String {
        val clean = SmbInput.parse(host).host.trim()
        return if (clean.isBlank()) "" else "\\\\$clean"
    }

    /** 需要的最小接口：由 [SmbConnection] 适配到 smbj 的 PipeShare / NamedPipe */
    interface SmbConnectionLike {
        fun openPipe(name: String): Pipe
    }

    /** 命名管道上的单次读写事务；[call] 返回一次完整响应（内部处理分片） */
    interface Pipe {
        /** 发一帧并读回一帧（DCE/RPC over SMB 的 write + read） */
        fun call(pdu: ByteArray): ByteArray?
        /** 读下一帧响应（用于分片响应；没有更多时返回 null） */
        fun next(): ByteArray?
        fun close()
    }

    // ---------------------------------------------------------------- DCE/RPC PDU

    internal fun buildBind(callId: Int): ByteArray {
        val b = Bytes()
        putHeader(b, PDU_BIND, callId, PFC_FIRST_FRAG or PFC_LAST_FRAG, length = 0) // 长度回填
        b.u16(MAX_FRAG); b.u16(MAX_FRAG); b.u32(0)     // max xmit / recv / assoc group
        b.u8(1); b.u8(0); b.u8(0); b.u8(0)             // NumCtxItems + 3 reserved
        b.u16(0); b.u8(1); b.u8(0)                     // ContextId / NumTransferSyntaxes / reserved
        b.bytes(SRVSVC_UUID); b.u32(SRVSVC_VERSION)
        b.bytes(NDR_UUID); b.u32(NDR_VERSION)
        return b.finishWithFragLength()
    }

    internal fun buildNetShareEnumRequest(callId: Int, serverName: String): ByteArray {
        val stub = buildNetShareEnumStub(serverName)
        val b = Bytes()
        putHeader(b, PDU_REQUEST, callId, PFC_FIRST_FRAG or PFC_LAST_FRAG, length = 0)
        b.u32(stub.size.toLong())   // alloc hint
        b.u16(0)           // context id
        b.u16(15)          // opnum: NetrShareEnum
        b.bytes(stub)
        return b.finishWithFragLength()
    }

    /**
     * NetrShareEnum 的 NDR 请求体：
     * [unique] ServerName → [in,out] SHARE_ENUM_STRUCT(Level=1) →
     * PreferedMaximumLength=MAX → [unique,out] TotalEntries → [unique,in,out] ResumeHandle。
     */
    internal fun buildNetShareEnumStub(serverName: String): ByteArray {
        val b = Bytes()
        // ServerName：unique 指针 + conformant/varying UTF-16LE 字符串（含结尾 NUL）
        val str = if (serverName.isBlank()) "" else serverName
        val units = str.toCharArray().map { it.code } + 0
        b.u32(0x00020000)                 // referent id（非空指针）
        b.u32(units.size)                 // MaxCount
        b.u32(0)                          // Offset
        b.u32(units.size)                 // ActualCount
        for (u in units) b.u16(u)
        b.align4()

        b.u32(1)                          // SHARE_ENUM_STRUCT.Level = 1
        b.u32(1)                          // union discriminant = 1
        b.u32(0x00020004)                 // pointer → SHARE_INFO_1_CONTAINER
        // SHARE_INFO_1_CONTAINER（指针引用的延迟数据）
        b.u32(0)                          // EntriesRead（服务器填）
        b.u32(0)                          // Buffer pointer（NULL 让服务器分配）
        b.u32(0xFFFF_FFFF)                // PreferedMaximumLength = MAX_PREFERRED_LENGTH
        b.u32(0)                          // TotalEntries 指针（NULL）
        b.u32(0)                          // ResumeHandle（NULL）
        return b.toByteArray()
    }

    internal fun ensureBindAccepted(ack: ByteArray) {
        if (ack.size < 24) throw SmbFailure("共享列表查询返回不完整", short = "无法列出共享")
        val type = ack[2].toInt() and 0xFF
        if (type != PDU_BIND_ACK) throw SmbFailure("共享列表查询被拒绝（PDU=$type）", short = "无法列出共享")
        // 定位 secondary address 之后的 result list
        var p = 16 + 2 + 2 + 4 + 2 // header + max xmit/recv + assoc + sec addr len
        if (p > ack.size) throw SmbFailure("共享列表查询返回不完整", short = "无法列出共享")
        val secLen = (ack[p - 2].toInt() and 0xFF) or ((ack[p - 1].toInt() and 0xFF) shl 8)
        p += secLen
        p += (4 - ((2 + secLen) % 4)) % 4
        if (p + 4 > ack.size) throw SmbFailure("共享列表查询返回不完整", short = "无法列出共享")
        val numResults = ack[p].toInt() and 0xFF
        if (numResults == 0) throw SmbFailure("共享列表查询被拒绝", short = "无法列出共享")
        val result = le16(ack, p + 4)
        if (result != 0) throw SmbFailure("共享列表查询被拒绝（reason=$result）", short = "无法列出共享")
    }

    /** 解析一帧 RESPONSE，返回（stub 数据，是否最后一片） */
    internal fun parseResponseFragment(pdu: ByteArray): Pair<ByteArray, Boolean> {
        if (pdu.size < 24) throw SmbFailure("共享列表响应过短", short = "无法列出共享")
        val type = pdu[2].toInt() and 0xFF
        if (type != PDU_RESPONSE) throw SmbFailure("共享列表响应类型异常（PDU=$type）", short = "无法列出共享")
        val flags = pdu[3].toInt() and 0xFF
        val fragLen = le16(pdu, 8)
        val header = 24
        if (fragLen < header) throw SmbFailure("共享列表响应长度异常", short = "无法列出共享")
        val stub = pdu.copyOfRange(header, minOf(fragLen, pdu.size))
        return stub to ((flags and PFC_LAST_FRAG) != 0)
    }

    /** 解析 RESPONSE 中的 NDR stub，返回磁盘共享名列表 */
    internal fun parseResponse(pdu: ByteArray): List<String> {
        val (stub, _) = parseResponseFragment(pdu)
        return parseNetShareEnumStub(stub)
    }

    internal fun parseNetShareEnumStub(stub: ByteArray): List<String> {
        val r = ByteCursor(stub)
        val level = r.u32()
        val disc = r.u32()
        if (level != 1 || disc != 1) throw SmbFailure("共享列表级别不支持（level=$level）", short = "无法列出共享")
        val containerPtr = r.u32()
        if (containerPtr == 0) return emptyList()
        val count = r.u32().toLong() and 0xFFFF_FFFFL
        val arrayPtr = r.u32()
        if (arrayPtr == 0 || count == 0L) return emptyList()
        // count 来自服务器，先按实际剩余字节收紧，避免伪造大数导致 OOM
        val fits = (r.remaining / 12).toLong()
        val n = minOf(count, fits).toInt()
        if (n <= 0) return emptyList()
        val maxCount = r.u32().toLong() and 0xFFFF_FFFFL
        if (maxCount < n) throw SmbFailure("共享列表响应不完整", short = "无法列出共享")
        class Raw(val namePtr: Int, val type: Int, val commentPtr: Int)
        val raw = ArrayList<Raw>(n)
        for (i in 0 until n) {
            val namePtr = r.u32()
            val type = r.u32()
            val commentPtr = r.u32()
            raw += Raw(namePtr, type, commentPtr)
        }
        val names = ArrayList<String>(n)
        for (e in raw) {
            val name = if (e.namePtr != 0) r.ndrString() else ""
            if (e.commentPtr != 0) r.ndrString()
            if (name.isNotEmpty() && keepShare(name, e.type)) names += name
        }
        return names
    }

    private fun keepShare(name: String, type: Int): Boolean {
        if ((type and 0xFFFF) != STYPE_DISKTREE) return false
        if ((type and STYPE_SPECIAL) != 0) return false
        if (name.endsWith("$")) return false
        if (name.equals("IPC$", true)) return false
        return true
    }

    // ---------------------------------------------------------------- 小工具

    private fun le16(a: ByteArray, off: Int): Int =
        (a[off].toInt() and 0xFF) or ((a[off + 1].toInt() and 0xFF) shl 8)

    private fun putHeader(b: Bytes, type: Int, callId: Int, flags: Int, length: Int) {
        b.u8(5); b.u8(0); b.u8(type); b.u8(flags)
        b.u8(DATA_REP); b.u8(0); b.u8(0); b.u8(0)
        b.u16(length); b.u16(0); b.u32(callId)
    }

    private class Bytes {
        private val out = ByteArrayOutputStream(128)
        fun u8(v: Int) { out.write(v and 0xFF) }
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun u32(v: Int) = u32(v.toLong() and 0xFFFF_FFFFL)
        fun u32(v: Long) {
            out.write((v and 0xFF).toInt()); out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt()); out.write(((v ushr 24) and 0xFF).toInt())
        }
        fun bytes(b: ByteArray) { out.write(b) }
        fun align4() { while (out.size() % 4 != 0) out.write(0) }
        fun toByteArray(): ByteArray = out.toByteArray()
        /** 回填 FragLength（偏移 8，小端 2 字节） */
        fun finishWithFragLength(): ByteArray {
            val a = out.toByteArray()
            val len = a.size
            a[8] = (len and 0xFF).toByte()
            a[9] = ((len ushr 8) and 0xFF).toByte()
            return a
        }
    }

    private class ByteCursor(private val data: ByteArray) {
        private val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
            private set
        val remaining: Int get() = data.size - pos
        fun u32(): Int {
            if (remaining < 4) throw SmbFailure("共享列表响应不完整", short = "无法列出共享")
            val v = buf.getInt(pos)
            pos += 4
            return v
        }
        fun u16(): Int {
            if (remaining < 2) throw SmbFailure("共享列表响应不完整", short = "无法列出共享")
            val v = buf.getShort(pos).toInt() and 0xFFFF
            pos += 2
            return v
        }
        fun skip(n: Int) { pos += n.coerceAtMost(remaining) }
        fun ndrString(): String {
            val maxCount = u32()
            val offset = u32()
            val actual = u32()
            if (actual <= 0) return ""
            val units = actual.coerceAtMost(remaining / 2)
            val chars = CharArray(units) { buf.getChar(pos + it * 2) }
            pos += units * 2
            val pad = (4 - (pos % 4)) % 4
            if (pad <= remaining) pos += pad
            val s = String(chars)
            return s.trimEnd('\u0000')
        }
    }
}
