package com.yaoahos.mypureplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 随机播放一轮的顺序与上下曲可用性 */
class ShuffleDeckTest {

    @Test
    fun firstVideo_hasNextButNoPrevious() {
        val deck = ShuffleDeck()
        deck.reset(5, 0)
        assertEquals(0, deck.currentIndex)
        assertFalse(deck.hasPrevious)
        assertTrue(deck.hasNext)
        assertEquals(4, deck.remaining)
    }

    @Test
    fun advanceToSecond_preservesPreviousAndNext() {
        val deck = ShuffleDeck()
        deck.reset(5, 0)
        val b = deck.next()!!
        assertTrue(deck.hasPrevious)
        assertTrue(deck.hasNext)
        assertEquals(0, deck.previous())
        assertEquals(0, deck.currentIndex)
        assertFalse(deck.hasPrevious)
        assertEquals(b, deck.next())
    }

    @Test
    fun oneRound_visitsEveryVideoOnce_thenStops() {
        val deck = ShuffleDeck()
        deck.reset(4, 2)
        val seen = mutableListOf(deck.currentIndex)
        while (deck.hasNext) seen.add(deck.next()!!)
        assertEquals(setOf(0, 1, 2, 3), seen.toSet())
        assertEquals(4, seen.size)
        assertNull(deck.next())
        assertFalse(deck.hasNext)
        assertTrue(deck.hasPrevious)
    }

    @Test
    fun ensure_keepsRoundWhenCurrentIsInOrder() {
        val deck = ShuffleDeck()
        deck.reset(5, 0)
        val b = deck.next()!!
        assertFalse(deck.ensure(5, b))
        assertTrue(deck.hasPrevious)
        assertTrue(deck.hasNext)
        assertEquals(b, deck.currentIndex)
    }

    @Test
    fun ensure_rebuildsWhenQueueChanges() {
        val deck = ShuffleDeck()
        deck.reset(5, 0)
        deck.next()
        assertTrue(deck.ensure(3, 2))
        assertEquals(2, deck.currentIndex)
        assertFalse(deck.hasPrevious)
        assertTrue(deck.hasNext)
        assertEquals(setOf(2, 0, 1), buildList {
            add(deck.currentIndex)
            while (deck.hasNext) add(deck.next()!!)
        }.toSet())
    }

    @Test
    fun ensure_pickingAnotherVideo_startsFreshRoundWithItFirst() {
        val deck = ShuffleDeck()
        deck.reset(5, 0)
        // 走到本轮最后一集（旧顺序的末尾）
        val last = buildList {
            add(deck.currentIndex)
            while (deck.hasNext) add(deck.next()!!)
        }.last()
        assertFalse(deck.hasNext)
        // 用户此时从列表里点播了另一集：应以它为首开新轮，而不是停在旧顺序末尾
        val picked = (0 until 5).first { it != last }
        assertTrue(deck.ensure(5, picked))
        assertEquals(picked, deck.currentIndex)
        assertFalse(deck.hasPrevious)
        assertTrue(deck.hasNext)
        val seen = buildList {
            add(deck.currentIndex)
            while (deck.hasNext) add(deck.next()!!)
        }
        assertEquals(5, seen.size)
        assertEquals(setOf(0, 1, 2, 3, 4), seen.toSet())
    }

    @Test
    fun singleItem_hasNoPreviousOrNext() {
        val deck = ShuffleDeck()
        deck.reset(1, 0)
        assertFalse(deck.hasPrevious)
        assertFalse(deck.hasNext)
        assertNull(deck.next())
        assertNull(deck.previous())
    }
}
