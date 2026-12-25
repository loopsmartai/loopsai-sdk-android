package com.loopsai.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Widget-identity bridge — reads the chat SDK's documented SharedPreferences
 * keys with no code dependency (contract test: these key strings must stay in
 * sync with `LoopsSessionStore`).
 */
class IdentityBridgeTest {

    private fun chatBacked(): Pair<IdentityBridge, MapStore> {
        val store = MapStore()
        return IdentityBridge(store) to store
    }

    @Test
    fun `reads chat sdk keys`() {
        val (bridge, store) = chatBacked()
        store.putString("anonUserId", "uid-1")
        store.putString("conversationId_agentA", "cid-1")
        // Cold-start isolation: without a live chat signal the previous
        // session's conversation_id is not carried — only anon_user_id.
        var wid = bridge.currentIdentity("agentA")
        assertEquals("uid-1", wid?.anonUserId)
        assertNull(wid?.conversationId)
        bridge.markChatSessionActive("agentA", "uid-1", "cid-1")
        wid = bridge.currentIdentity("agentA")
        assertEquals("uid-1", wid?.anonUserId)
        assertEquals("cid-1", wid?.conversationId)
    }

    @Test
    fun `conversation id scoped per agent`() {
        val (bridge, store) = chatBacked()
        store.putString("anonUserId", "uid-1")
        store.putString("conversationId_agentB", "cid-other")
        bridge.markChatSessionActive("agentA", null, null)
        val wid = bridge.currentIdentity("agentA")
        assertEquals("uid-1", wid?.anonUserId)
        assertNull(wid?.conversationId)
    }

    @Test
    fun `no chat keys returns null`() {
        val (bridge, _) = chatBacked()
        assertNull(bridge.currentIdentity("agentA"))
    }

    @Test
    fun `manual override wins`() {
        val (bridge, store) = chatBacked()
        store.putString("anonUserId", "uid-store")
        bridge.setWidgetIdentity("uid-manual", "cid-manual")
        val wid = bridge.currentIdentity("a")
        assertEquals("uid-manual", wid?.anonUserId)
        assertEquals("cid-manual", wid?.conversationId)
    }
}
