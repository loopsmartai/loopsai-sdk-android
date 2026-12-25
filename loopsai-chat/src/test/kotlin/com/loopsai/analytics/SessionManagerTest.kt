package com.loopsai.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Session semantics — 30-min idle rotation, restore-on-launch. */
class SessionManagerTest {

    private fun make(
        idleTimeoutMs: Long = 1_800_000,
    ): Triple<SessionManager, IdentityStore, MutableClock> {
        val clock = MutableClock()
        val store = IdentityStore(MapStore()) { clock.now }
        val mgr = SessionManager(store, idleTimeoutMs)
        mgr.now = { clock.now }
        return Triple(mgr, store, clock)
    }

    @Test
    fun `first touch creates session`() {
        val (mgr, _, _) = make()
        assertTrue(mgr.touch())
        assertTrue(mgr.currentSessionId.isNotEmpty())
        assertTrue(mgr.isNew)
    }

    @Test
    fun `touch within idle window keeps session`() {
        val (mgr, _, clock) = make()
        mgr.touch()
        val id = mgr.currentSessionId
        clock.advance(60_000)
        assertFalse(mgr.touch())
        assertEquals(id, mgr.currentSessionId)
    }

    @Test
    fun `touch after idle rotates`() {
        val (mgr, _, clock) = make()
        mgr.touch()
        val id = mgr.currentSessionId
        mgr.markNotNew()
        clock.advance(1_801_000)
        assertTrue(mgr.touch())
        assertNotEquals(id, mgr.currentSessionId)
        assertTrue(mgr.isNew)
    }

    @Test
    fun `restore resumes live session`() {
        val (mgr, store, clock) = make()
        mgr.touch()
        val id = mgr.currentSessionId
        mgr.markNotNew()

        val mgr2 = SessionManager(store, 1_800_000)
        mgr2.now = { clock.now }
        clock.advance(60_000)
        mgr2.restore()
        assertEquals(id, mgr2.currentSessionId)
        assertFalse(mgr2.isNew)
    }

    @Test
    fun `restore rotates stale session`() {
        val (mgr, store, clock) = make()
        mgr.touch()
        val id = mgr.currentSessionId
        clock.advance(2_000_000)

        val mgr2 = SessionManager(store, 1_800_000)
        mgr2.now = { clock.now }
        mgr2.restore()
        assertNotEquals(id, mgr2.currentSessionId)
        assertTrue(mgr2.isNew)
    }

    @Test
    fun `reset clears state`() {
        val (mgr, _, _) = make()
        mgr.touch()
        mgr.markNotNew()
        mgr.reset()
        assertTrue(mgr.isNew)
        assertEquals("", mgr.currentSessionId)
    }
}
