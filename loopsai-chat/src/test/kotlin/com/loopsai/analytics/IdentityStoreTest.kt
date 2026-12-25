package com.loopsai.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Identity persistence — visitor self-heal, session, cart memory, tx dedup. */
class IdentityStoreTest {

    private fun make(): Triple<IdentityStore, MapStore, MutableClock> {
        val kv = MapStore()
        val clock = MutableClock()
        val store = IdentityStore(kv) { clock.now }
        return Triple(store, kv, clock)
    }

    @Test
    fun `visitor id mints once`() {
        val (store, _, _) = make()
        val a = store.visitorId()
        assertEquals(a, store.visitorId())
        assertTrue(Sanitizer.isUuid(a))
    }

    @Test
    fun `visitor self-heals from live session`() {
        val (store, kv, clock) = make()
        store.writeSession(IdentityStore.StoredSession("550e8400-e29b-41d4-a716-446655440000", clock.now, "660e8400-e29b-41d4-a716-446655440001"))
        val vid = store.visitorId(clock.now, 1_800_000)
        assertEquals("660e8400-e29b-41d4-a716-446655440001", vid)
        assertEquals(vid, kv.getString("visitor_id"))
    }

    @Test
    fun `session round-trips`() {
        val (store, _, clock) = make()
        val s = IdentityStore.StoredSession("550e8400-e29b-41d4-a716-446655440000", clock.now, null)
        store.writeSession(s)
        assertEquals(s, store.session())
    }

    @Test
    fun `cart remember and forget`() {
        val (store, _, _) = make()
        store.rememberCartItems(listOf(
            mapOf("product_id" to "p1", "price" to 10.0),
            mapOf("product_id" to "p2", "price" to 20.0),
        ))
        assertEquals(listOf("p1", "p2"), store.rememberedCartItems().map { it["product_id"] })
        store.forgetCartItem("p1")
        assertEquals(listOf("p2"), store.rememberedCartItems().map { it["product_id"] })
        store.clearRememberedCartItems()
        assertTrue(store.rememberedCartItems().isEmpty())
    }

    @Test
    fun `cart ignores item without product id`() {
        val (store, _, _) = make()
        store.rememberCartItem(mapOf("price" to 5.0))
        assertTrue(store.rememberedCartItems().isEmpty())
    }

    @Test
    fun `dom purchase window`() {
        val (store, _, clock) = make()
        assertFalse(store.wasRecentDomPurchase("/ty", null, clock.now))
        store.markDomPurchase("/ty", "ord-1", clock.now)
        assertTrue(store.wasRecentDomPurchase("/ty", null, clock.now))
        assertTrue(store.wasRecentDomPurchase("/ty", "ord-1", clock.now))
        assertFalse(store.wasRecentDomPurchase("/ty", "ord-2", clock.now))
        assertFalse(store.wasRecentDomPurchase("/other", null, clock.now))
        clock.advance(31 * 60 * 1000)
        assertFalse(store.wasRecentDomPurchase("/ty", null, clock.now))
    }

    @Test
    fun `transaction dedup`() {
        val (store, _, clock) = make()
        assertFalse(store.markTransactionSeen("tx-1", clock.now))
        assertTrue(store.markTransactionSeen("tx-1", clock.now))
        assertFalse(store.markTransactionSeen("tx-2", clock.now))
        clock.advance(31L * 24 * 60 * 60 * 1000)
        assertFalse(store.markTransactionSeen("tx-1", clock.now))
    }

    @Test
    fun `clearAll wipes everything`() {
        val (store, _, clock) = make()
        store.visitorId()
        store.rememberCartItem(mapOf("product_id" to "p1"))
        store.markDomPurchase("/ty", null, clock.now)
        store.markTransactionSeen("tx-1", clock.now)
        store.clearAll()
        assertEquals(null, store.session())
        assertTrue(store.rememberedCartItems().isEmpty())
        assertFalse(store.markTransactionSeen("tx-1", clock.now))
        assertNotEquals("", store.visitorId())
    }
}
