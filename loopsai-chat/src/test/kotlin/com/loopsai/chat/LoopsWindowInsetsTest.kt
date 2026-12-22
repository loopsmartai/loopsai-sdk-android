package com.loopsai.chat

import com.loopsai.chat.internal.LoopsWindowInsets
import org.junit.Assert.assertEquals
import org.junit.Test

class LoopsWindowInsetsTest {

    private fun padding(
        viewLeft: Int,
        viewTop: Int,
        viewWidth: Int,
        viewHeight: Int,
        rootWidth: Int,
        rootHeight: Int,
        barLeft: Int = 0,
        barTop: Int = 121,
        barRight: Int = 0,
        barBottom: Int = 62,
        imeBottom: Int = 0
    ) = LoopsWindowInsets.computeOverlapPadding(
        viewLeft, viewTop, viewWidth, viewHeight, rootWidth, rootHeight,
        barLeft, barTop, barRight, barBottom, imeBottom
    )

    @Test
    fun `full screen unpadded host pads all bars`() {
        val result = padding(0, 0, 1080, 2400, 1080, 2400)
        assertEquals(121, result.top)
        assertEquals(62, result.bottom)
        assertEquals(0, result.left)
        assertEquals(0, result.right)
    }

    @Test
    fun `full screen unpadded host expands bottom to ime when keyboard opens`() {
        val result = padding(0, 0, 1080, 2400, 1080, 2400, imeBottom = 952)
        assertEquals(952, result.bottom)
    }

    @Test
    fun `already padded activity host gets zero double padding`() {
        val viewTop = 121
        val viewHeight = 2400 - 121 - 62
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400)
        assertEquals(0, result.top)
        assertEquals(0, result.bottom)
        assertEquals(0, result.left)
        assertEquals(0, result.right)
    }

    @Test
    fun `already padded activity host stays zero when ime open because activity already resized`() {
        val viewTop = 121
        val viewHeight = 2400 - 121 - 952
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400, imeBottom = 952)
        assertEquals(0, result.bottom)
    }

    @Test
    fun `compose sheet padded at top gets nav bar bottom when keyboard closed`() {
        val viewTop = 150
        val viewHeight = 2400 - 150
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400)
        assertEquals(0, result.top)
        assertEquals(62, result.bottom)
    }

    @Test
    fun `compose sheet padded at top gets full ime bottom when keyboard opens`() {
        val viewTop = 150
        val viewHeight = 2400 - 150
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400, imeBottom = 952)
        assertEquals(0, result.top)
        assertEquals(952, result.bottom)
    }

    @Test
    fun `host bottom navigation covers nav bar inset when keyboard closed`() {
        val viewTop = 0
        val viewHeight = 2400 - 200
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400)
        assertEquals(0, result.bottom)
    }

    @Test
    fun `host bottom navigation partially covers ime when keyboard opens`() {
        val viewTop = 0
        val viewHeight = 2400 - 200
        val result = padding(0, viewTop, 1080, viewHeight, 1080, 2400, imeBottom = 952)
        assertEquals(752, result.bottom)
    }

    @Test
    fun `zero sized pre layout view falls back to full bars and ime`() {
        val result = padding(0, 0, 0, 0, 1080, 2400, imeBottom = 952)
        assertEquals(121, result.top)
        assertEquals(952, result.bottom)
    }

    @Test
    fun `zero sized root falls back to full bars and ime`() {
        val result = padding(0, 0, 1080, 2400, 0, 0, imeBottom = 952)
        assertEquals(121, result.top)
        assertEquals(952, result.bottom)
    }
}
