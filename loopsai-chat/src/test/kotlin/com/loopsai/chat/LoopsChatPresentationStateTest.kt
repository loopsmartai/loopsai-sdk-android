package com.loopsai.chat

import com.loopsai.chat.internal.LoopsChatPresentationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopsChatPresentationStateTest {

    @Test
    fun `consecutive loads reset reveal state and advance generation`() {
        val state = LoopsChatPresentationState()
        val firstGen = state.beginLoad(includesInitialSearchInUrl = false)
        assertTrue(state.tryReveal(firstGen))
        assertTrue(state.contentRevealed)
        assertFalse(state.tryReveal(firstGen))

        val secondGen = state.beginLoad(includesInitialSearchInUrl = false)
        assertTrue(secondGen > firstGen)
        assertFalse(state.contentRevealed)
        assertTrue(state.tryReveal(secondGen))
        assertTrue(state.contentRevealed)
    }

    @Test
    fun `stale deferred reveal callback from older load generation is ignored`() {
        val state = LoopsChatPresentationState()
        val firstGen = state.beginLoad(includesInitialSearchInUrl = false)
        val secondGen = state.beginLoad(includesInitialSearchInUrl = false)

        assertFalse(state.tryReveal(firstGen))
        assertFalse(state.contentRevealed)

        assertTrue(state.tryReveal(secondGen))
        assertTrue(state.contentRevealed)
    }

    @Test
    fun `destroy view invalidates pending deferred reveal generation`() {
        val state = LoopsChatPresentationState()
        val gen = state.beginLoad(includesInitialSearchInUrl = false)

        state.onDestroyView()

        assertFalse(state.tryReveal(gen))
        assertFalse(state.contentRevealed)
    }

    @Test
    fun `successful url load consumes startup search across rotation and warm bridge resume`() {
        val state = LoopsChatPresentationState()
        assertTrue(state.shouldIncludeInitialSearchInUrl("linen shirt"))

        state.beginLoad(includesInitialSearchInUrl = true)
        state.onLoadSucceeded()
        assertTrue(state.initialSearchConsumed)
        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt"))
        assertNull(state.consumeInitialSearchForBridge("linen shirt"))

        val restoredAfterRotation = LoopsChatPresentationState(initialSearchConsumed = state.initialSearchConsumed)
        assertFalse(restoredAfterRotation.shouldIncludeInitialSearchInUrl("linen shirt"))
        assertNull(restoredAfterRotation.consumeInitialSearchForBridge("linen shirt"))
    }

    @Test
    fun `warm bridge startup search consumes shared state so later url load omits it`() {
        val state = LoopsChatPresentationState()
        state.beginWarmResume()
        assertEquals("linen shirt", state.consumeInitialSearchForBridge("  linen shirt  "))
        assertTrue(state.initialSearchConsumed)
        assertTrue(state.consumeDispatchedEntryAction())
        assertFalse(state.consumeDispatchedEntryAction())

        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt"))
        assertNull(state.consumeInitialSearchForBridge("linen shirt"))
    }

    @Test
    fun `failed first load preserves unconsumed startup search for retry even if page finished fires`() {
        val state = LoopsChatPresentationState()
        assertTrue(state.shouldIncludeInitialSearchInUrl("linen shirt"))

        state.beginLoad(includesInitialSearchInUrl = true)
        state.onLoadError()
        state.onLoadSucceeded()
        assertFalse(state.initialSearchConsumed)
        assertTrue(state.shouldIncludeInitialSearchInUrl("linen shirt"))

        state.beginLoad(includesInitialSearchInUrl = true)
        state.onLoadSucceeded()
        assertTrue(state.initialSearchConsumed)
        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt"))
    }

    @Test
    fun `explicit startNewConversation marks startup search consumed`() {
        val state = LoopsChatPresentationState()
        assertTrue(state.shouldIncludeInitialSearchInUrl("linen shirt"))

        state.markInitialSearchConsumed()
        assertTrue(state.initialSearchConsumed)
        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt"))
        assertNull(state.consumeInitialSearchForBridge("linen shirt"))
    }

    @Test
    fun `pending product question or pending search suppresses url startup search`() {
        val state = LoopsChatPresentationState()
        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt", hasPendingProductQuestion = true))
        assertFalse(state.shouldIncludeInitialSearchInUrl("linen shirt", hasPendingSearch = true))
        assertFalse(state.shouldIncludeInitialSearchInUrl("   "))
        assertFalse(state.shouldIncludeInitialSearchInUrl(null))
    }

    @Test
    fun `configured product question consumes startup search so rotation after ack never replays it`() {
        val state = LoopsChatPresentationState()
        state.markInitialSearchConsumed()

        val restoredAfterRotation = LoopsChatPresentationState(initialSearchConsumed = state.initialSearchConsumed)
        assertFalse(restoredAfterRotation.shouldIncludeInitialSearchInUrl("linen shirt", hasPendingProductQuestion = false))
        assertNull(restoredAfterRotation.consumeInitialSearchForBridge("linen shirt"))
    }
}
