package com.loopsai.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Emit pipeline — session ordering, envelope stamping, widget identity, consent, dedup. */
class EmitterTest {

    // MARK: - Session ordering (web parity: session_start → screen_view → event)

    @Test
    fun `first event emits session start first`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.track("add_to_cart", "/products/1", emptyMap())
        f.flush()
        assertEquals(listOf("app_session_start", "add_to_cart"), f.transport.names)
    }

    @Test
    fun `screen view after session start is not duplicated`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        assertEquals(listOf("app_session_start", "screen_view"), f.transport.names)
    }

    @Test
    fun `resumed session does not emit session start`() {
        val f = EmitterFixture()
        f.sessionManager.touch()
        f.sessionManager.markNotNew()
        f.clock.advance(60_000)
        f.sessionManager.restore()

        f.emitter.track("add_to_cart", "/p", emptyMap())
        f.flush()
        assertEquals(listOf("add_to_cart"), f.transport.names)
    }

    @Test
    fun `idle rotation emits start then screen view then event`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        assertEquals(listOf("app_session_start", "screen_view"), f.transport.names)

        f.clock.advance(1_801_000)
        f.emitter.track("add_to_cart", "/home", emptyMap())
        f.flush()
        assertEquals(
            listOf("app_session_start", "screen_view", "app_session_start", "screen_view", "add_to_cart"),
            f.transport.names,
        )
    }

    @Test
    fun `foreground rotation emits start then screen view`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        f.clock.advance(1_801_000)
        f.emitter.onForeground()
        f.flush()
        assertEquals(
            listOf("app_session_start", "screen_view", "app_session_start", "screen_view"),
            f.transport.names,
        )
    }

    // MARK: - Screen lifecycle

    @Test
    fun `screen change emits exit then view`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("a", "/a", null)
        f.flush()
        f.clock.advance(5_000)
        f.emitter.screen("b", "/b", null)
        f.flush()
        assertEquals(
            listOf("app_session_start", "screen_view", "screen_exit", "screen_view"),
            f.transport.names,
        )
        val exit = f.transport.all[2]
        assertEquals("/a", exit.getString("path"))
        assertEquals(5000, exit.getJSONObject("properties").getInt("active_ms"))
    }

    @Test
    fun `screen change after idle exits old session then rotates`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("a", "/a", null)
        f.flush()
        f.clock.advance(1_801_000)
        f.emitter.screen("b", "/b", null)
        f.flush()
        assertEquals(
            listOf("app_session_start", "screen_view", "screen_exit", "app_session_start", "screen_view"),
            f.transport.names,
        )
        val oldSession = f.transport.all[0].getString("site_session_id")
        val newSession = f.transport.all[3].getString("site_session_id")
        assertEquals(oldSession, f.transport.all[2].getString("site_session_id"))
        assertNotEquals(oldSession, newSession)
    }

    @Test
    fun `background emits screen exit`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        f.clock.advance(3_000)
        f.emitter.onBackground()
        f.flush()
        assertEquals(listOf("app_session_start", "screen_view", "screen_exit"), f.transport.names)
    }

    @Test
    fun `current screen path`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("pdp", "/products/1", null)
        f.flush()
        assertEquals("/products/1", f.emitter.currentScreenPath)
    }

    // MARK: - Envelope stamping

    @Test
    fun `envelope fields stamped`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.track("x", "/a?secret=1", mapOf("k" to "v"))
        f.flush()
        val ev = f.transport.all[1]
        assertEquals("x", ev.getString("name"))
        assertEquals("app_android", ev.getString("source"))
        assertEquals("agent-1", ev.getString("agent_id"))
        assertEquals("/a", ev.getString("path"))
        assertNotNull(ev.optString("event_id", null))
        assertNotNull(ev.optString("occurred_at", null))
        assertEquals(f.store.visitorId(), ev.getString("site_visitor_id"))
        assertEquals(f.sessionManager.currentSessionId, ev.getString("site_session_id"))
        assertNotNull(ev.optJSONObject("context"))
        assertEquals("v", ev.getJSONObject("properties").getString("k"))
    }

    @Test
    fun `widget identity rides envelope`() {
        val f = EmitterFixture()
        f.chatStore.putString("anonUserId", "anon-9")
        f.chatStore.putString("conversationId_agent-1", "conv-7")
        f.bridge.markChatSessionActive("agent-1", "anon-9", "conv-7")
        f.sessionManager.restore()
        f.emitter.track("x", "/a", emptyMap())
        f.flush()
        val ev = f.transport.all[1]
        assertEquals("anon-9", ev.getString("anon_user_id"))
        assertEquals("conv-7", ev.getString("conversation_id"))
    }

    @Test
    fun `cold start does not carry old conversation id`() {
        val f = EmitterFixture()
        f.chatStore.putString("anonUserId", "anon-9")
        f.chatStore.putString("conversationId_agent-1", "conv-old")
        f.sessionManager.restore()
        f.emitter.track("x", "/a", emptyMap())
        f.flush()
        val ev = f.transport.all[1]
        assertEquals("anon-9", ev.getString("anon_user_id"))
        assertFalse(ev.has("conversation_id"))
    }

    @Test
    fun `manual identity override wins`() {
        val f = EmitterFixture()
        f.chatStore.putString("anonUserId", "anon-store")
        f.bridge.setWidgetIdentity("anon-manual", null)
        f.sessionManager.restore()
        f.emitter.track("x", "/a", emptyMap())
        f.flush()
        val ev = f.transport.all[1]
        assertEquals("anon-manual", ev.getString("anon_user_id"))
        assertFalse(ev.has("conversation_id"))
    }

    // MARK: - Trusted vs merchant props

    @Test
    fun `screen view carries screen context`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("pdp", "/products/1",
            AnalyticsScreenContext.Detail(AnalyticsDetailItem(productId = "p1", price = 9.5)))
        f.flush()
        val props = f.transport.all[1].getJSONObject("properties")
        val ctx = props.getJSONObject("screen_context")
        assertEquals("detail", ctx.getString("kind"))
        assertEquals("p1", ctx.getJSONObject("item").getString("product_id"))
    }

    @Test
    fun `merchant props drop nested objects`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.track("x", "/a", mapOf("screen_context" to mapOf("kind" to "detail"), "k" to "v"))
        f.flush()
        val props = f.transport.all[1].getJSONObject("properties")
        assertFalse(props.has("screen_context"))
        assertEquals("v", props.getString("k"))
    }

    @Test
    fun `query survives only on trusted path`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.track("search_submit", "/s",
            mapOf("query_length" to 4, "query" to "shoe"), sanitize = false)
        f.emitter.track("search_submit", "/s",
            mapOf("query_length" to 4, "query" to "shoe"), sanitize = true)
        f.flush()
        assertEquals("shoe", f.transport.all[1].getJSONObject("properties").getString("query"))
        assertFalse(f.transport.all[2].getJSONObject("properties").has("query"))
    }

    @Test
    fun `commerce events carry screen context`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("pdp", "/products/1",
            AnalyticsScreenContext.Detail(AnalyticsDetailItem(productId = "p1")))
        f.emitter.track("add_to_cart", "/products/1", mapOf("product_id" to "p1"), sanitize = false)
        f.flush()
        val props = f.transport.all[2].getJSONObject("properties")
        assertTrue(props.has("screen_context"))
        assertTrue(props.has("page_context"))
    }

    // MARK: - Consent

    @Test
    fun `revoked consent drops events`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.consent.markRevoked()
        f.emitter.track("x", "/a", emptyMap())
        f.flush()
        assertTrue(f.transport.all.isEmpty())
    }

    @Test
    fun `not-started gate drops events and mints no identity`() {
        val f = EmitterFixture()
        f.emitter.isEmittingAllowed = { false }
        f.emitter.track("x", "/a", emptyMap())
        f.flush()
        assertTrue(f.transport.all.isEmpty())
        assertNull(f.store.session())
    }

    // MARK: - Purchase dedup + normalization

    @Test
    fun `purchase dedups by transaction id`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        val props = mapOf("transaction_id" to "tx-1", "value" to 10.0, "client_observed" to true)
        f.emitter.track("purchase_completed", "/checkout", props)
        f.emitter.track("purchase_completed", "/checkout", props)
        f.flush()
        assertEquals(listOf("app_session_start", "purchase_completed"), f.transport.names)
    }

    @Test
    fun `purchase normalizes transaction id`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.track("purchase_completed", "/ty",
            mapOf("transaction_id" to " #1001 ", "value" to 10.0))
        f.emitter.track("purchase_completed", "/ty",
            mapOf("transaction_id" to "1001", "value" to 10.0))
        f.flush()
        assertEquals(listOf("app_session_start", "purchase_completed"), f.transport.names)
        assertEquals("1001", f.transport.all[1].getJSONObject("properties").getString("transaction_id"))
    }

    @Test
    fun `purchase clears remembered cart`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.store.rememberCartItem(mapOf("product_id" to "p1"))
        f.emitter.track("purchase_completed", "/ty",
            mapOf("transaction_id" to "tx-9", "value" to 10.0))
        f.flush()
        assertTrue(f.store.rememberedCartItems().isEmpty())
    }

    // MARK: - Pre-config buffer

    @Test
    fun `pending decision buffers then replays`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.beginRemoteDecision()
        f.emitter.track("a", "/a", emptyMap())
        f.emitter.screen("home", "/home", null)
        f.flush()
        assertTrue(f.transport.all.isEmpty())
        f.emitter.resolveRemoteConfig(true)
        f.flush()
        assertEquals(listOf("app_session_start", "a", "screen_view"), f.transport.names)
    }

    @Test
    fun `pending decision disabled drops buffer`() {
        val f = EmitterFixture()
        f.emitter.beginRemoteDecision()
        f.emitter.track("a", "/a", emptyMap())
        f.emitter.resolveRemoteConfig(false)
        f.flush()
        assertTrue(f.transport.all.isEmpty())
    }

    // MARK: - Widget mirror

    @Test
    fun `widget event emits with widget source`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.emitWidgetEvent("view_item", null, "widget", mapOf("product_id" to "p1"))
        f.flush()
        val ev = f.transport.all[1]
        assertEquals("view_item", ev.getString("name"))
        assertEquals("widget", ev.getString("source"))
    }

    @Test
    fun `widget event drops foreign streams`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.emitWidgetEvent("view_item", null, "b2c_canonical", emptyMap())
        f.emitter.emitWidgetEvent("view_item", null, "b2c_customer", emptyMap())
        f.flush()
        assertTrue(f.transport.all.isEmpty())
    }

    // MARK: - Client context

    @Test
    fun `clientContext returns live session ids`() {
        val f = EmitterFixture()
        f.chatStore.putString("anonUserId", "anon-9")
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        val ctx = f.emitter.clientContext()
        assertNotNull(ctx)
        assertEquals(f.store.visitorId(), ctx!!.id)
        assertEquals(f.sessionManager.currentSessionId, ctx.sessionId)
        assertEquals("anon-9", ctx.userId)
    }

    @Test
    fun `clientContext nil when not emitting`() {
        val f = EmitterFixture()
        f.emitter.isEmittingAllowed = { false }
        assertNull(f.emitter.clientContext())
    }

    @Test
    fun `clientContext returns null for stale session without rotating`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.screen("home", "/home", null)
        f.flush()
        val before = f.transport.count
        f.clock.advance(1_801_000)
        assertNull(f.emitter.clientContext())
        assertEquals(before, f.transport.count)
    }

    @Test
    fun `pending screen context merges into first screen`() {
        val f = EmitterFixture()
        f.sessionManager.restore()
        f.emitter.updateScreenContext(
            AnalyticsScreenContext.Detail(AnalyticsDetailItem(productId = "p9")))
        f.emitter.screen("pdp", "/products/9", null)
        f.flush()
        val props = f.transport.all[1].getJSONObject("properties")
        val ctx = props.getJSONObject("screen_context")
        assertEquals("detail", ctx.getString("kind"))
        assertEquals("p9", ctx.getJSONObject("item").getString("product_id"))
    }
}
