package com.yaoahos.mypureplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** UPnP AVTransport 的 ABS_TIME / RelTime 均为 HH:MM:SS，后台续播与进度同步都依赖它 */
class DlnaProtocolTest {

    @Test
    fun formatTime_upnpClock() {
        assertEquals("00:00:00", DlnaRenderer.formatTime(0L))
        assertEquals("00:01:30", DlnaRenderer.formatTime(90_000L))
        assertEquals("01:02:03", DlnaRenderer.formatTime(3_723_000L))
        assertEquals("100:00:00", DlnaRenderer.formatTime(360_000_000L))
        assertEquals("00:00:00", DlnaRenderer.formatTime(-1L))
    }

    @Test
    fun parseTime_upnpClock() {
        assertEquals(0L, DlnaRenderer.parseTime("00:00:00"))
        assertEquals(90_000L, DlnaRenderer.parseTime("00:01:30"))
        assertEquals(3_723_500L, DlnaRenderer.parseTime("01:02:03.500"))
        assertEquals(3_723_000L, DlnaRenderer.parseTime(" 1:02:03 "))
        assertNull(DlnaRenderer.parseTime(null))
        assertNull(DlnaRenderer.parseTime(""))
        assertNull(DlnaRenderer.parseTime("NOT_IMPLEMENTED"))
    }
}
