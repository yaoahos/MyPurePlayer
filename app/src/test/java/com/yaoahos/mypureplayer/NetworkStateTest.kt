package com.yaoahos.mypureplayer

import com.yaoahos.mypureplayer.data.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NetworkState 里纯 IP 判断函数的 JVM 单测。
 *
 * 只测不碰 Android API 的整数版本：真机上的 LinkAddress / RouteInfo 入口只是把
 * 地址拆成整数后委托给这里，所以这些用例覆盖的就是实际判定逻辑。
 */
class NetworkStateTest {

    private fun ip(value: String): Int = NetworkState.ipv4ToInt(value)!!

    @Test
    fun ipv4ToIntParsesDottedLiteral() {
        assertEquals(0x0A000001, ip("10.0.0.1"))
        assertEquals(0x7F000001, ip("127.0.0.1"))
        assertEquals(0, ip("0.0.0.0"))
    }

    @Test
    fun ipv4ToIntRejectsMalformedInput() {
        assertNull(NetworkState.ipv4ToInt(""))
        assertNull(NetworkState.ipv4ToInt("10.0.0"))
        assertNull(NetworkState.ipv4ToInt("10.0.0.256"))
        assertNull(NetworkState.ipv4ToInt("10.0.0.a"))
        assertNull(NetworkState.ipv4ToInt("1.2.3.4.5"))
        assertNull(NetworkState.ipv4ToInt("-1.0.0.1"))
    }

    @Test
    fun isPrivateV4RejectsPublicAddress() {
        assertFalse(NetworkState.isPrivateV4(ip("8.8.8.8")))
        assertFalse(NetworkState.isPrivateV4(ip("172.32.0.1")))
    }

    @Test
    fun isPrivateV4AcceptsPrivateAndLinkLocalRanges() {
        assertTrue(NetworkState.isPrivateV4(ip("10.0.0.1")))
        assertTrue(NetworkState.isPrivateV4(ip("172.16.0.1")))
        assertTrue(NetworkState.isPrivateV4(ip("172.31.255.255")))
        assertTrue(NetworkState.isPrivateV4(ip("192.168.1.5")))
        assertTrue(NetworkState.isPrivateV4(ip("169.254.1.1")))
    }

    @Test
    fun sameSubnetMatchesSameOctetAcrossSlash8() {
        assertTrue(NetworkState.sameSubnet(ip("10.0.0.1"), 8, ip("10.0.0.200")))
    }

    @Test
    fun sameSubnetMismatchesDifferentSlash24Networks() {
        assertFalse(NetworkState.sameSubnet(ip("192.168.1.5"), 24, ip("192.168.2.5")))
    }

    @Test
    fun sameSubnetMatchesInsideSlash24() {
        assertTrue(NetworkState.sameSubnet(ip("192.168.1.5"), 24, ip("192.168.1.200")))
    }

    @Test
    fun sameSubnetWithSlash0IsAlwaysTrue() {
        // 保留原语义：接口地址 prefix=0 视为与任何地址同网段
        assertTrue(NetworkState.sameSubnet(ip("10.0.0.1"), 0, ip("8.8.8.8")))
    }

    @Test
    fun routeCoversDefaultRouteIsNotEvidence() {
        assertFalse(NetworkState.routeCovers(ip("0.0.0.0"), 0, ip("10.0.0.1")))
        assertFalse(NetworkState.routeCovers(ip("0.0.0.0"), 0, ip("192.168.1.5")))
    }

    @Test
    fun routeCoversConcretePrefix() {
        assertTrue(NetworkState.routeCovers(ip("10.0.0.0"), 8, ip("10.1.2.3")))
        assertFalse(NetworkState.routeCovers(ip("192.168.1.0"), 24, ip("192.168.2.5")))
        assertTrue(NetworkState.routeCovers(ip("192.168.1.0"), 24, ip("192.168.1.200")))
    }
}
