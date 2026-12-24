package com.yaoahos.mypureplayer.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * SmbShareEnum 的 JVM 单测：验证 DCE/RPC BIND/REQUEST 编码与
 * NetrShareEnum Level 1 响应 NDR 解码（含系统共享过滤）。
 */
class SmbShareEnumTest {

    @Test
    fun bindRequestHeaderAndPresentationContext() {
        val pdu = SmbShareEnum.buildBind(callId = 7)
        assertEquals(5, pdu[0].toInt())
        assertEquals(0, pdu[1].toInt())
        assertEquals(11, pdu[2].toInt()) // BIND
        assertEquals(0x03, pdu[3].toInt()) // FIRST|LAST
        assertEquals(pdu.size, le16(pdu, 8))
        assertEquals(7, le32(pdu, 12))
        assertEquals(72, pdu.size)
        // abstract syntax UUID 位于偏移 32
        assertArrayEquals(
            byteArrayOf(
                0xC8.toByte(), 0x4F, 0x32, 0x4B, 0x70, 0x16, 0xD3.toByte(), 0x01,
                0x12, 0x78, 0x5A, 0x47, 0xBF.toByte(), 0x6E, 0xE1.toByte(), 0x88.toByte(),
            ),
            pdu.copyOfRange(32, 48),
        )
        assertEquals(3, le32(pdu, 48))
        // transfer syntax NDR 位于偏移 52
        assertArrayEquals(
            byteArrayOf(
                0x04, 0x5D, 0x88.toByte(), 0x8A.toByte(), 0xEB.toByte(), 0x1C, 0xC9.toByte(), 0x11,
                0x9F.toByte(), 0xE8.toByte(), 0x08, 0x00, 0x2B, 0x10, 0x48, 0x60,
            ),
            pdu.copyOfRange(52, 68),
        )
        assertEquals(2, le32(pdu, 68))
    }

    @Test
    fun netShareEnumRequestOpnumAndStub() {
        val pdu = SmbShareEnum.buildNetShareEnumRequest(2, "\\\\NAS")
        assertEquals(0, pdu[2].toInt()) // REQUEST
        assertEquals(3, pdu[3].toInt()) // FIRST|LAST
        assertEquals(15, le16(pdu, 22)) // opnum
        assertEquals(pdu.size - 24, le32(pdu, 16))
        val stub = pdu.copyOfRange(24, pdu.size)
        // 开头是 unique string 指针 + MaxCount(含 NUL 的 6 个 UTF-16 单元) + Offset + ActualCount
        val buf = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x00020000, buf.getInt(0))
        assertEquals(6, buf.getInt(4))
        assertEquals(0, buf.getInt(8))
        assertEquals(6, buf.getInt(12))
        // "\\NAS" 的 UTF-16LE 字节
        assertEquals('\\'.code, buf.getChar(16).code)
        assertEquals('N'.code, buf.getChar(20).code)
    }

    @Test
    fun emptyServerNameUsesEmptyStubString() {
        val stub = SmbShareEnum.buildNetShareEnumStub("")
        val buf = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, buf.getInt(4)) // 仅 NUL
        assertEquals(1, buf.getInt(12))
    }

    @Test
    fun parseResponseKeepsOnlyBrowsableDiskShares() {
        val pdu = buildEnumResponse(
            arrayOf(
                "Media" to 0,
                "IPC\$" to 0x8000_0003.toInt(),
                "C\$" to 0x8000_0000.toInt(),
                "Backup" to 0,
                "HP-Printer" to 1,
                "Admin" to 0x8000_0000.toInt(),
            ),
        )
        val names = SmbShareEnum.parseResponse(pdu)
        assertEquals(listOf("Media", "Backup"), names)
    }

    @Test
    fun parseResponseHandlesEmptyContainer() {
        val pdu = buildEmptyEnumResponse()
        assertEquals(emptyList<String>(), SmbShareEnum.parseResponse(pdu))
    }

    @Test
    fun bindAckRejectsErrorResult() {
        val ack = buildBindAck(result = 2)
        assertTrue(runCatching { SmbShareEnum.ensureBindAccepted(ack) }.isFailure)
    }

    @Test
    fun bindAckAcceptsSuccess() {
        SmbShareEnum.ensureBindAccepted(buildBindAck(result = 0))
    }

    @Test
    fun serverNameForUsesUncPrefixAndStripsPort() {
        assertEquals("\\\\192.168.1.10", SmbShareEnum.serverNameFor("192.168.1.10:445"))
        assertEquals("\\\\nas", SmbShareEnum.serverNameFor("smb://nas/media"))
        assertEquals("", SmbShareEnum.serverNameFor(" "))
    }

    @Test
    fun responseFragmentReportsLastFlag() {
        val single = buildEnumResponse(arrayOf("Media" to 0))
        val (stub, last) = SmbShareEnum.parseResponseFragment(single)
        assertTrue(last)
        assertEquals(0, stub.size % 4)
        // 把 LAST 标志清掉，模拟分片
        val first = single.copyOf()
        first[3] = 0x01
        assertFalse(SmbShareEnum.parseResponseFragment(first).second)
    }

    // ---------------------------------------------------------------- 构造测试报文

    private fun buildBindAck(result: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(5); out.write(0); out.write(12); out.write(0x03)
        out.write(byteArrayOf(0x10, 0, 0, 0))
        out.write(0); out.write(0) // frag len 回填位置 8
        out.write(0); out.write(0)
        out.write(byteArrayOf(1, 0, 0, 0)) // call id
        u16(out, 4280); u16(out, 4280); u32(out, 0)
        val sec = "\\PIPE\\srvsvc".toByteArray()
        u16(out, sec.size); out.write(sec)
        val pad = (4 - ((2 + sec.size) % 4)) % 4
        repeat(pad) { out.write(0) }
        out.write(1); out.write(0); out.write(0); out.write(0) // num results
        u16(out, result); u16(out, 0); u16(out, 0); u16(out, 0)
        val a = out.toByteArray()
        a[8] = (a.size and 0xFF).toByte()
        a[9] = ((a.size ushr 8) and 0xFF).toByte()
        return a
    }

    private fun buildEmptyEnumResponse(): ByteArray {
        val stub = ByteArrayOutputStream()
        u32(stub, 1); u32(stub, 1); u32(stub, 0) // level, disc, NULL container
        return wrapResponse(stub.toByteArray())
    }

    private fun buildEnumResponse(entries: Array<Pair<String, Int>>): ByteArray {
        val stub = ByteArrayOutputStream()
        u32(stub, 1)   // level
        u32(stub, 1)   // discriminant
        u32(stub, 0x00020004) // container pointer
        u32(stub, entries.size) // EntriesRead
        u32(stub, 0x00020008)   // array pointer
        u32(stub, entries.size) // MaxCount
        // 固定部分：namePtr, type, commentPtr
        entries.forEachIndexed { i, (_, type) ->
            u32(stub, 0x00030000 + i)
            u32(stub, type)
            u32(stub, 0)
        }
        // 延迟字符串（UTF-16LE conformant varying）
        entries.forEach { (name, _) ->
            val units = name.toCharArray().map { it.code } + 0
            u32(stub, units.size)
            u32(stub, 0)
            u32(stub, units.size)
            units.forEach { unit ->
                stub.write(unit and 0xFF); stub.write((unit ushr 8) and 0xFF)
            }
            while (stub.size() % 4 != 0) stub.write(0)
        }
        return wrapResponse(stub.toByteArray())
    }

    private fun wrapResponse(stub: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(5); out.write(0); out.write(2); out.write(0x03)
        out.write(byteArrayOf(0x10, 0, 0, 0))
        out.write(0); out.write(0) // frag len placeholder
        out.write(0); out.write(0)
        out.write(byteArrayOf(2, 0, 0, 0)) // call id
        u32(out, stub.size) // alloc hint
        u16(out, 0)         // context id
        out.write(0); out.write(0) // cancel count + reserved
        out.write(stub)
        val a = out.toByteArray()
        a[8] = (a.size and 0xFF).toByte()
        a[9] = ((a.size ushr 8) and 0xFF).toByte()
        return a
    }

    private fun u16(o: ByteArrayOutputStream, v: Int) {
        o.write(v and 0xFF); o.write((v ushr 8) and 0xFF)
    }

    private fun u32(o: ByteArrayOutputStream, v: Int) {
        o.write(v and 0xFF); o.write((v ushr 8) and 0xFF)
        o.write((v ushr 16) and 0xFF); o.write((v ushr 24) and 0xFF)
    }

    private fun le16(a: ByteArray, off: Int): Int =
        (a[off].toInt() and 0xFF) or ((a[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(a: ByteArray, off: Int): Int =
        (a[off].toInt() and 0xFF) or ((a[off + 1].toInt() and 0xFF) shl 8) or
            ((a[off + 2].toInt() and 0xFF) shl 16) or ((a[off + 3].toInt() and 0xFF) shl 24)
}
