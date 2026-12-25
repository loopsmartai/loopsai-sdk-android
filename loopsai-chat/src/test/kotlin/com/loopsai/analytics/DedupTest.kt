package com.loopsai.analytics

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Layered dedup — consumable DOM/widget windows, search debounce, visit flags. */
class DedupTest {

    @Before
    fun setUp() {
        Dedup.reset()
        Dedup.now = { System.currentTimeMillis() }
    }

    @After
    fun tearDown() {
        Dedup.reset()
        Dedup.now = { System.currentTimeMillis() }
    }

    @Test
    fun `dom fire is consumed once`() {
        Dedup.markDomFire("add_to_cart", "p1")
        assertTrue(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p1"))
        assertFalse(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p1"))
    }

    @Test
    fun `dom fire is product scoped`() {
        Dedup.markDomFire("add_to_cart", "p1")
        assertFalse(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p2"))
        assertFalse(Dedup.wasRecentlyFiredViaDom("begin_checkout", "p1"))
    }

    @Test
    fun `dom window expires`() {
        var t = 1_000L
        Dedup.now = { t }
        Dedup.markDomFire("add_to_cart", "p1")
        t += 3_100
        assertFalse(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p1"))
    }

    @Test
    fun `widget items fired marks action and product dom window`() {
        Dedup.markWidgetItemsFired("add_to_cart", mapOf("product_id" to "p1"))
        assertTrue(Dedup.consumeWidgetAction("add_to_cart"))
        assertTrue(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p1"))
    }

    @Test
    fun `widget action consumption swallows data layer echo`() {
        Dedup.markWidgetItemsFired("add_to_cart", emptyMap())
        assertTrue(Dedup.consumeWidgetAction("add_to_cart"))
        assertFalse(Dedup.consumeWidgetAction("add_to_cart"))
    }

    @Test
    fun `cart any wildcard covers ambiguous cart mutations`() {
        Dedup.markWidgetCartMutation()
        assertTrue(Dedup.consumeWidgetAction("add_to_cart"))
    }

    @Test
    fun `widget action window expires`() {
        var t = 1_000L
        Dedup.now = { t }
        Dedup.markWidgetAction("add_to_cart")
        t += 3_100
        assertFalse(Dedup.consumeWidgetAction("add_to_cart"))
    }

    @Test
    fun `search submit dedup is length scoped`() {
        var t = 1_000L
        Dedup.now = { t }
        Dedup.markSearchSubmit(5)
        assertTrue(Dedup.wasRecentSearchSubmit(5))
        assertFalse(Dedup.wasRecentSearchSubmit(6))
        t += 11_000
        assertFalse(Dedup.wasRecentSearchSubmit(5))
    }

    @Test
    fun `checkout visit flag clears on visit change`() {
        Dedup.markCheckoutEmitted()
        assertTrue(Dedup.wasCheckoutEmittedThisVisit())
        Dedup.resetVisitScopedFlags()
        assertFalse(Dedup.wasCheckoutEmittedThisVisit())
        Dedup.markCheckoutEmitted()
        Dedup.clearCheckoutDedup()
        assertFalse(Dedup.wasCheckoutEmittedThisVisit())
    }

    @Test
    fun `purchase visit flags`() {
        Dedup.markPurchaseEmitted()
        assertTrue(Dedup.wasPurchaseEmittedThisVisit())
        assertFalse(Dedup.wasDomPurchaseEmittedThisVisit())
        Dedup.markDomPurchaseEmitted()
        assertTrue(Dedup.wasDomPurchaseEmittedThisVisit())
        Dedup.resetVisitScopedFlags()
        assertFalse(Dedup.wasPurchaseEmittedThisVisit())
        assertFalse(Dedup.wasDomPurchaseEmittedThisVisit())
    }

    @Test
    fun `reset clears everything`() {
        Dedup.markDomFire("add_to_cart", "p1")
        Dedup.markWidgetAction("add_to_cart")
        Dedup.markSearchSubmit(3)
        Dedup.reset()
        assertFalse(Dedup.wasRecentlyFiredViaDom("add_to_cart", "p1"))
        assertFalse(Dedup.consumeWidgetAction("add_to_cart"))
        assertFalse(Dedup.wasRecentSearchSubmit(3))
    }
}
