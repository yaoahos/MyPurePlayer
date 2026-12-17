package com.yaoahos.mypureplayer.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取帧目标时刻的边界测试。
 *
 * 背景（2026-12-15 用户反馈）：一个 5 秒的视频，点「重置缩略图」第一次成功，
 * 之后每次都报「取不到其它画面」。
 *
 * 根因：原实现无论片长都写
 * `(duration * ratio).coerceIn(20_000L, duration - 60_000L)`。
 * 片长 5 秒时上界是 `5000 - 60000 = -55000`，**上界小于下界**，
 * Kotlin 的 `coerceIn` 会抛 IllegalArgumentException —— 取帧流程直接被打断，
 * 表面上就是「取不到画面」。
 *
 * 第一次之所以成功，是因为首次走的是系统缩略图路径，没有经过这里。
 */
class ThumbnailVariantTargetTest {

    private fun target(durationMs: Long, variant: Int) =
        Thumbnails.variantTargetFor(durationMs, variant)

    @Test
    fun `短片不会因上界小于下界而抛异常`() {
        // 逐个覆盖会触发旧实现异常的片长
        for (d in listOf(1_000L, 2_090L, 3_003L, 4_505L, 5_000L, 6_502L, 9_999L)) {
            for (v in 0 until 6) {
                // 不抛异常本身就是主要断言
                val t = target(d, v)
                assertTrue("片长 $d 档位 $v 目标点不应为负（实际 $t）", t >= 0L)
                assertTrue("片长 $d 档位 $v 目标点应小于片长（实际 $t）", t < d)
            }
        }
    }

    @Test
    fun `5秒视频的每一档都落在不同位置`() {
        val d = 5_000L
        val n = Thumbnails.effectiveVariantCount(d)
        val points = (0 until n).map { target(d, it) }
        // 全部有效档位必须彼此不同，否则重置遍历时会撞上同一张画面
        assertEquals("$n 档目标点应互不相同：$points", n, points.distinct().size)
        points.forEach {
            assertTrue("目标点 $it 应在 (0, ${d - 400}) 之间", it in 0..(d - 400))
        }
    }

    @Test
    fun `所有短片的有效档位都不重复`() {
        for (d in listOf(1_000L, 2_000L, 3_003L, 4_505L, 5_000L, 8_000L, 15_000L,
            30_000L, 59_000L, 60_000L, 61_000L, 90_000L, 110_000L)) {
            val n = Thumbnails.effectiveVariantCount(d)
            val pts = (0 until n).map { target(d, it) }
            assertEquals("片长 $d 的档位有重复：$pts", n, pts.distinct().size)
        }
    }

    @Test
    fun `长片也要有互不相同的档位`() {
        for (d in listOf(120_000L, 42 * 60_000L, 150 * 60_000L)) {
            val n = Thumbnails.effectiveVariantCount(d)
            val pts = (0 until n).map { target(d, it) }
            assertEquals("片长 $d 的档位有重复：$pts", n, pts.distinct().size)
        }
    }

    // ---------- 档数随片长变化 ----------

    @Test
    fun `档数按片长决定而不是固定六档`() {
        // 用户要求：3~4 秒的视频不该按 6 档抽帧（多档必然取不到，白等）。
        // 短片保证至少 2 档（否则点重置永远不会变），但绝不凑到 6 档。
        assertEquals("3 秒视频只该试 2 档", 2, Thumbnails.effectiveVariantCount(3_000L))
        assertEquals("4.2 秒视频只该试 2 档", 2, Thumbnails.effectiveVariantCount(4_200L))
        assertEquals("5 秒视频该试 3 档", 3, Thumbnails.effectiveVariantCount(5_000L))
        assertEquals("6 秒视频该试 3 档", 3, Thumbnails.effectiveVariantCount(6_000L))
        assertEquals("8 秒视频该试 4 档", 4, Thumbnails.effectiveVariantCount(8_000L))
        assertEquals("12 秒视频可用满 6 档", 6, Thumbnails.effectiveVariantCount(12_000L))
        // 长片永远是满档
        assertEquals(6, Thumbnails.effectiveVariantCount(42 * 60_000L))
        // 极短片只给 1 档（确实只有一帧可取）
        assertEquals(1, Thumbnails.effectiveVariantCount(800L))
    }

    @Test
    fun `短片档数远少于满档以省等待`() {
        // 核心诉求：3~5 秒的视频不该跑 6 轮
        for (d in listOf(3_000L, 3_500L, 4_200L, 5_000L)) {
            val n = Thumbnails.effectiveVariantCount(d)
            assertTrue("片长 $d 只该试少数几档（实际 $n）", n <= 3)
        }
    }

    @Test
    fun `档数永远在 1 到 6 之间`() {
        for (d in listOf(100L, 500L, 1_000L, 2_000L, 3_000L, 10_000L,
                            60_000L, 600_000L, 3 * 3600_000L)) {
            val n = Thumbnails.effectiveVariantCount(d)
            assertTrue("片长 $d 档数 $n 越界", n in 1..Thumbnails.VARIANT_COUNT)
        }
    }

    @Test
    fun `大 GOP 片源的档数会相应减少`() {
        // 网络侧已知真实 GOP（例如 4K x265 的 8 秒）时，30 秒视频只剩 3~4 档，
        // 而不是硬试 6 档然后每档都等到超时
        val d = 30_000L
        assertTrue(
            "8 秒 GOP 时档数应少于满档",
            Thumbnails.effectiveVariantCount(d, gopMs = 8_000L) <
                Thumbnails.effectiveVariantCount(d),
        )
    }

    @Test
    fun `超出档数的序号会回绕到有效范围`() {
        // 3 秒视频只有 2 档：序号 2、3、4、5 都应回绕到 0、1、0、1
        val d = 3_000L
        val n = Thumbnails.effectiveVariantCount(d)
        assertEquals("前提：3 秒应为 2 档", 2, n)
        for (v in 0 until 6) {
            val expected = Thumbnails.variantTargetFor(d, v % n, slots = n)
            assertEquals(
                "序号 $v 应回绕到第 ${v % n} 档",
                expected,
                Thumbnails.variantTargetFor(d, v, slots = n),
            )
        }
    }

    @Test
    fun `长片保持原有的比例分档`() {
        val d = 42 * 60_000L // 42 分钟剧集
        val pts = (0 until 5).map { target(d, it) }
        // 8% / 20% / 35% / 50% / 70%
        assertEquals(listOf(201_600L, 504_000L, 882_000L, 1_260_000L, 1_764_000L), pts)
    }

    @Test
    fun `一分钟以内的上界不会越界`() {
        // 60 秒：旧实现上界为 0，会把目标点压到 0（片头第一帧，往往是黑场）
        val d = 60_000L
        val pts = (0 until 5).map { target(d, it) }
        pts.forEach {
            assertTrue("目标点 $it 应为正数且小于片长", it > 0L && it < d)
        }
        assertEquals("五档应互不相同", 5, pts.distinct().size)
    }

    @Test
    fun `时长未知时退回固定递进`() {
        val d = 0L
        // auto 传入 20 秒，与调用点默认一致
        assertEquals(20_000L, Thumbnails.variantTargetFor(d, 0, 20_000L))
        assertEquals(50_000L, Thumbnails.variantTargetFor(d, 1, 20_000L))
    }

    // ---------- 重置换图判定 ----------

    @Test
    fun `同一帧经有损重压不算换图`() {
        val old = IntArray(64) { 80 + it % 40 }
        // JPEG 重压带来的逐像素 ±1~2 误差
        val recompressed = IntArray(64) { old[it] + if (it % 2 == 0) 1 else -1 }
        assertFalse(
            "同一帧轻微像素差不应判为换了画面",
            Thumbnails.frameChanged(old, recompressed),
        )
    }

    @Test
    fun `明显不同的画面算换图`() {
        val old = IntArray(64) { 80 }
        val another = IntArray(64) { 40 }
        assertTrue("整体亮度大幅变化应判为换了画面", Thumbnails.frameChanged(old, another))
    }

    @Test
    fun `局部主体变化也能量出来`() {
        val old = IntArray(64) { 100 }
        val now = old.copyOf().also { a ->
            // 右下角 4×4 区域换成很暗的内容（16 个格点，达到显著差异数门槛）
            for (y in 4 until 8) for (x in 4 until 8) a[y * 8 + x] = 40
        }
        assertTrue("局部主体大幅变化应判为换了画面", Thumbnails.frameChanged(old, now))
    }
}
