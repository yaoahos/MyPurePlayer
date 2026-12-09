package com.yaoahos.mypureplayer

import com.yaoahos.mypureplayer.data.StreamItem
import com.yaoahos.mypureplayer.data.StreamRepo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 串流快照的存活判定。
 *
 * 这个函数同时决定三件事：点开要不要拦、能不能加入播放列表、历史里的死条目要不要清。
 * 判反的后果不对称 —— 判成「已删除」会误删用户历史，判成「还在」只是多留一条死记录。
 */
class StreamAliveTest {

    private val a = StreamItem(id = 1_000L, name = "A", url = "http://a.test/a.m3u8")
    private val b = StreamItem(id = 2_000L, name = "B", url = "http://b.test/b.m3u8")

    private fun alive(list: List<StreamItem>, id: String, uri: String) =
        StreamRepo.remembersStream(list, id, uri)

    @Test
    fun `列表来源的 id 仍在且地址未改时存活`() {
        assertTrue(alive(listOf(a, b), "stream:1000", a.url))
        assertTrue(alive(listOf(a, b), "stream:2000", b.url))
    }

    @Test
    fun `串流被删除后判失效`() {
        // 只剩 a，旧快照指向 b
        assertFalse(alive(listOf(a), "stream:2000", b.url))
    }

    @Test
    fun `只改地址时旧快照判失效`() {
        // id 不变、地址被改写：原来那条不该再被当成可用
        val edited = a.copy(url = "http://a.test/new.m3u8")
        assertFalse(alive(listOf(edited), "stream:1000", a.url))
        // 改地址后新地址生效
        assertTrue(alive(listOf(edited), "stream:1000", edited.url))
    }

    @Test
    fun `新建后立即播放的 url 形式 id 也能认`() {
        // 这条的 id 是 stream:<url>，raw 不是数字，走 url 匹配
        assertTrue(alive(listOf(a, b), "stream:${a.url}", a.url))
        // 地址已从配置里删掉
        assertFalse(alive(listOf(b), "stream:${a.url}", a.url))
    }

    @Test
    fun `配置为空时判失效`() {
        assertFalse(alive(emptyList(), "stream:1000", a.url))
        assertFalse(alive(emptyList(), "stream:${a.url}", a.url))
    }

    @Test
    fun `没有前缀的旧条目按 uri 兜底`() {
        assertTrue(alive(listOf(a), "旧版本没有前缀", a.url))
        assertFalse(alive(listOf(b), "旧版本没有前缀", a.url))
    }

    @Test
    fun `同一个地址的两条串流不会互相误判`() {
        val dup = StreamItem(id = 3_000L, name = "A 副本", url = a.url)
        // id 指向 3000、地址是 a.url：命中 3000 且地址一致 → 存活
        assertTrue(alive(listOf(a, dup), "stream:3000", a.url))
    }
}
