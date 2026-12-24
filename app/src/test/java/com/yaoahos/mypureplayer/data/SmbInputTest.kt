package com.yaoahos.mypureplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 地址解析与历史坏数据修复：带自定义端口的地址不能被「修」成另一台机器 */
class SmbInputTest {

    @Test
    fun hostWithPort_keepsLastOctetAndPort() {
        val p = SmbInput.parse("192.168.1.100:1445")
        assertEquals("192.168.1.100", p.host)
        assertEquals(1445, p.port)
        assertEquals("", p.share)
        assertEquals("192.168.1.100:1445", SmbInput.address(p))
    }

    @Test
    fun repair_doesNotSplitPortAddress() {
        assertNull(SmbInput.repair("192.168.1.100:1445", ""))
    }

    @Test
    fun repair_restoresBrokenPortAddress() {
        val p = SmbInput.repair("192.168.1.10", "0:1445")
        @Suppress("UNCHECKED_CAST")
        checkNotNull(p)
        assertEquals("192.168.1.100", p!!.host)
        assertEquals(1445, p!!.port)
        assertEquals("", p!!.share)
        assertEquals("192.168.1.100:1445", SmbInput.address(p!!))
    }

    @Test
    fun repair_legacyIpSuffixStillWorks() {
        val p = SmbInput.repair("192.168.1.5Backup", "")
        checkNotNull(p)
        assertEquals("192.168.1.5", p!!.host)
        assertEquals("Backup", p!!.share)
        assertEquals(445, p!!.port)
    }
}
