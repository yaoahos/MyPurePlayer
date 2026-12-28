package com.yaoahos.mypureplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 字幕文件名特殊字符与 file:// 路径还原（2026-12-28） */
class FormatsSubtitleTest {

    @Test
    fun `方括号 # 波浪号 不影响的同名匹配`() {
        assertTrue(Formats.matchesVideo("[字幕组] 阿甘正传 (1994).mkv", "[字幕组] 阿甘正传 (1994).chs.srt"))
        assertTrue(Formats.matchesVideo("Movie#1.2024.mkv", "Movie#1.2024.zh.srt"))
        assertTrue(Formats.matchesVideo("Movie～1.mkv", "Movie～1.chs.srt"))
        assertTrue(Formats.matchesVideo("剧名01.mkv", "剧名01.chs.srt"))
    }

    @Test
    fun `视频带前置方括号组 字幕不带时仍能配`() {
        assertTrue(Formats.matchesVideo("[字幕组] 剧名 01.mkv", "剧名 01.chs.srt"))
        assertTrue(Formats.matchesVideo("剧名 01.mkv", "[字幕组] 剧名 01.chs.srt"))
    }

    @Test
    fun `不相关的不误配`() {
        assertFalse(Formats.matchesVideo("剧名 01.mkv", "别的剧 01.srt"))
        assertFalse(Formats.matchesVideo("", "a.srt"))
    }

    @Test
    fun `file地址含井号和百分号编码不被截断`() {
        val p = "/sdcard/Movies/[字幕组] 剧名 #01.chs.srt"
        val encoded = p.split("/").filter { it.isNotEmpty() }.joinToString("/") { seg ->
            seg.toByteArray(Charsets.UTF_8).joinToString("") { b ->
                val v = b.toInt() and 0xFF
                val keep = v in 0x30..0x39 || v in 0x41..0x5A || v in 0x61..0x7A ||
                    v == 0x2D || v == 0x5F
                if (keep) v.toChar().toString() else "%%%02X".format(v)
            }
        }
        val uri = "file:///$encoded"
        assertEquals(p, Formats.fileUriToPath(uri))
    }

    @Test
    fun `字面井号与问号在未编码file地址中保留`() {
        assertEquals("/m/a#b?c.srt", Formats.fileUriToPath("file:///m/a#b?c.srt"))
        assertEquals("/m/a+b.srt", Formats.fileUriToPath("file:///m/a+b.srt"))
    }

    @Test
    fun `非file地址返回null 绝对路径原样返回`() {
        assertNull(Formats.fileUriToPath("smb://host/a.srt"))
        assertEquals("/x/y.srt", Formats.fileUriToPath("/x/y.srt"))
        assertEquals("/x/y.srt", Formats.fileUriToPath("file://localhost/x/y.srt"))
    }
}
