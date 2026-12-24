package com.yaoahos.mypureplayer.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 右侧音量手势「系统音量 + 软件增强」连续映射的 JVM 单测。
 *
 * 重点覆盖硬件音量键把系统音量调低、而目录里仍留着增强值时的混合起手状态：
 * 旧实现把两个自由度压成一个 progress 反解，起手第一帧就会把系统音量顶上去、
 * 同时把增强清零；现在从两个当前值分别推进，travel=0 必须原样返回。
 */
class VolumeGestureTest {

    @Test
    fun zeroTravelKeepsBothLevels() {
        assertEquals(
            VolumeGestureLevel(7, 1f),
            volumeGestureLevel(7, 15, 1f, 0f),
        )
        assertEquals(
            VolumeGestureLevel(0, 0f),
            volumeGestureLevel(0, 15, 0f, 0f),
        )
        assertEquals(
            VolumeGestureLevel(15, 2f),
            volumeGestureLevel(15, 15, 2f, 0f),
        )
    }

    @Test
    fun fullScreenTravelCoversWholeRange() {
        assertEquals(
            VolumeGestureLevel(15, 2f),
            volumeGestureLevel(0, 15, 0f, 1f),
        )
        assertEquals(
            VolumeGestureLevel(0, 0f),
            volumeGestureLevel(15, 15, 2f, -1f),
        )
    }

    @Test
    fun mixedStartDoesNotJump() {
        // 起手：系统音量 7/15、增强 100%（例如按过硬件音量键之后）
        val up = volumeGestureLevel(7, 15, 1f, 0.05f)
        assertTrue("上滑不应突然顶高系统音量：${up.volume}", up.volume in 7..8)
        assertEquals("上滑应先补系统音量，增强保持", 1f, up.boost, 0.001f)

        val down = volumeGestureLevel(7, 15, 1f, -0.05f)
        assertEquals("下滑应先降增强，系统音量保持", 7, down.volume)
        assertTrue("增强应略降：${down.boost}", down.boost < 1f && down.boost > 0.7f)
    }

    @Test
    fun levelsStayMonotonicAndInBounds() {
        var prevVolume = 0
        var prevBoost = 0f
        for (i in 0..100) {
            val travel = i / 100f
            val level = volumeGestureLevel(7, 15, 1f, travel)
            assertTrue(level.volume in 0..15)
            assertTrue(level.boost in 0f..2f)
            assertTrue("系统音量应单调不减", level.volume >= prevVolume)
            assertTrue("增强应单调不减", level.boost >= prevBoost - 0.0001f)
            prevVolume = level.volume
            prevBoost = level.boost
        }
        prevVolume = 15
        prevBoost = 2f
        for (i in 0..100) {
            val travel = -i / 100f
            val level = volumeGestureLevel(7, 15, 1f, travel)
            assertTrue(level.volume in 0..15)
            assertTrue(level.boost in 0f..2f)
            assertTrue("系统音量应单调不增", level.volume <= prevVolume)
            assertTrue("增强应单调不增", level.boost <= prevBoost + 0.0001f)
            prevVolume = level.volume
            prevBoost = level.boost
        }
    }
}
