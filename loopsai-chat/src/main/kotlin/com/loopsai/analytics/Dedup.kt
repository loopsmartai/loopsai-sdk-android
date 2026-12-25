package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Layered dedup — mirrors `core/dedup.ts` + `collectors/datalayer.ts` +
 * host fallback guards. Keeps the same user action from reaching the ingest
 * twice via multiple channels (native touch fallback, host dispatcher,
 * widget mirror). "Consumable" queries delete the marker on first match so
 * back-to-back repeats count separately.
 *
 * (The 30-day transaction dedup lives in `IdentityStore.markTransactionSeen`,
 * alongside the other persisted state.)
 */
internal object Dedup {

    const val DOM_WINDOW_MS = 3_000L
    const val WIDGET_ACTION_WINDOW_MS = 3_000L
    const val SEARCH_WINDOW_MS = 10_000L
    const val CHECKOUT_WINDOW_MS = 2_000L
    private const val WIDGET_CART_ANY = "__cart_any__"
    private const val CLEANUP_THRESHOLD = 500

    /** Injectable clock (epoch ms) for tests. */
    var now: () -> Long = { System.currentTimeMillis() }

    private val lock = Any()

    // MARK: - 1) DOM/touch fallback fires (3s, consumable)

    private var recentDomFires = mutableMapOf<String, MutableList<Long>>()

    fun markDomFire(name: String, productId: String) = synchronized(lock) {
        val k = "$name:$productId"
        val list = recentDomFires[k] ?: mutableListOf()
        list.add(now())
        recentDomFires[k] = list
        cleanupIfNeeded()
    }

    /** True (and consumes) when a DOM fire exists inside the window for the
     * same (name, productId). */
    fun wasRecentlyFiredViaDom(name: String, productId: String): Boolean = synchronized(lock) {
        val k = "$name:$productId"
        val list = recentDomFires[k] ?: return false
        val t = now()
        val idx = list.indexOfFirst { t - it < DOM_WINDOW_MS }
        if (idx < 0) {
            recentDomFires.remove(k)
            return false
        }
        list.subList(0, idx + 1).clear()
        if (list.isEmpty()) recentDomFires.remove(k)
        true
    }

    // MARK: - 2) Widget-originated actions (3s, consumable)

    private var pendingWidgetActions = mutableMapOf<String, MutableList<Long>>()

    fun markWidgetAction(name: String) = synchronized(lock) {
        val list = pendingWidgetActions[name] ?: mutableListOf()
        list.add(now())
        pendingWidgetActions[name] = list
        cleanupIfNeeded()
    }

    /** Wildcard marker for direction-ambiguous cart mutations (`updateQuantity`). */
    fun markWidgetCartMutation() = markWidgetAction(WIDGET_CART_ANY)

    /** Called on widget-mirror emit — if the same action's host
     * dispatcher/Firebase reflection arrives inside the window it gets
     * swallowed by `consumeWidgetAction`. Product ids in the payload are also
     * stamped onto the product-scoped DOM window so a touch-fallback fire
     * for the same product is deduped too. */
    fun markWidgetItemsFired(name: String, properties: Map<String, Any?>) {
        markWidgetAction(name)
        for (productId in productIds(properties)) markDomFire(name, productId)
    }

    private fun productIds(properties: Map<String, Any?>): List<String> {
        val ids = mutableListOf<String>()
        val keys = listOf("item_id", "product_id", "product_main_id", "sku")
        when (val items = properties["items"]) {
            is JSONArray -> {
                for (i in 0 until minOf(items.length(), 20)) {
                    items.optJSONObject(i)?.let { item ->
                        for (k in keys) {
                            (item.opt(k) as? String)?.takeIf { it.isNotEmpty() }?.let(ids::add)
                        }
                    }
                }
            }
            is List<*> -> {
                for (item in items.take(20)) {
                    for (k in keys) {
                        val v = when (item) {
                            is Map<*, *> -> item[k] as? String
                            is JSONObject -> item.opt(k) as? String
                            else -> null
                        }
                        v?.takeIf { it.isNotEmpty() }?.let(ids::add)
                    }
                }
            }
        }
        for (k in keys) {
            (properties[k] as? String)?.takeIf { it.isNotEmpty() }?.let(ids::add)
        }
        return ids
    }

    /** True (and consumes) when a marked widget action is inside the window. */
    fun consumeWidgetAction(name: String): Boolean = synchronized(lock) {
        val t = now()
        val keys = if (name == "add_to_cart" || name == "remove_from_cart") {
            listOf(name, WIDGET_CART_ANY)
        } else {
            listOf(name)
        }
        for (k in keys) {
            val list = pendingWidgetActions[k] ?: continue
            val idx = list.indexOfFirst { t - it < WIDGET_ACTION_WINDOW_MS }
            if (idx >= 0) {
                list.subList(0, idx + 1).clear()
                if (list.isEmpty()) pendingWidgetActions.remove(k)
                return true
            }
            pendingWidgetActions.remove(k)
        }
        false
    }

    // MARK: - 3) Search submit (10s window, same query length)

    private var lastSearch: Pair<Long, Int>? = null

    fun markSearchSubmit(queryLength: Int) = synchronized(lock) {
        lastSearch = now() to queryLength
    }

    fun wasRecentSearchSubmit(queryLength: Int?): Boolean = synchronized(lock) {
        val last = lastSearch ?: return false
        queryLength != null && queryLength == last.second &&
            now() - last.first < SEARCH_WINDOW_MS
    }

    // MARK: - 4) Checkout (2s + visit-scoped)

    private var checkoutEmittedThisVisit = false
    private var lastCheckoutEmittedAt = 0L

    /** Atomic check-and-mark of the checkout visit flag — concurrent ingest
     * calls on separate host threads must not both pass a split check/mark. */
    fun consumeCheckoutEmission(): Boolean = synchronized(lock) {
        if (wasCheckoutEmittedThisVisit()) return true
        markCheckoutEmitted()
        false
    }

    /** Atomic check-and-mark of the purchase visit flag. */
    fun consumePurchaseEmission(): Boolean = synchronized(lock) {
        if (wasPurchaseEmittedThisVisit()) return true
        markPurchaseEmitted()
        false
    }

    fun markCheckoutEmitted() = synchronized(lock) {
        checkoutEmittedThisVisit = true
        lastCheckoutEmittedAt = now()
    }

    fun wasCheckoutEmittedThisVisit(): Boolean = synchronized(lock) {
        checkoutEmittedThisVisit ||
            (lastCheckoutEmittedAt > 0 && now() - lastCheckoutEmittedAt < CHECKOUT_WINDOW_MS)
    }

    fun clearCheckoutDedup() = synchronized(lock) {
        checkoutEmittedThisVisit = false
        lastCheckoutEmittedAt = 0
    }

    // MARK: - 5) Purchase (visit-scoped emit flags; 30-day tx lives in store)

    private var dlPurchaseEmittedThisVisit = false
    private var domPurchaseEmittedThisVisit = false

    fun markPurchaseEmitted() = synchronized(lock) { dlPurchaseEmittedThisVisit = true }
    fun markDomPurchaseEmitted() = synchronized(lock) { domPurchaseEmittedThisVisit = true }
    fun wasPurchaseEmittedThisVisit(): Boolean = synchronized(lock) {
        dlPurchaseEmittedThisVisit || domPurchaseEmittedThisVisit
    }
    fun wasDomPurchaseEmittedThisVisit(): Boolean = synchronized(lock) { domPurchaseEmittedThisVisit }

    // MARK: - 6) Host-channel echoes (dispatcher ↔ Firebase hook, 3s)

    private val hostFires = mutableMapOf<String, Pair<String, Long>>()

    /** Same action arriving via a SECOND host channel inside the window is
     * consumed; same-source repeats are not suppressed. */
    fun consumeHostEcho(name: String, productId: String, source: String): Boolean = synchronized(lock) {
        val k = "$name:$productId"
        val t = now()
        val prev = hostFires[k]
        if (prev == null || t - prev.second >= DOM_WINDOW_MS) {
            hostFires[k] = source to t
            return false
        }
        if (prev.first == source) {
            hostFires[k] = source to t
            return false
        }
        // Cross-source echo — consume but KEEP the marker anchored at the
        // first sighting so further echoes of the same action (dispatcher +
        // Firebase can each forward once) are swallowed within the window.
        true
    }

    // MARK: - 7) Native-fallback → late host reflection (3s)

    private var nativeFallbackFires = mutableMapOf<String, MutableList<Long>>()

    /** Called after a touch-fallback emit — a host/Firebase reflection of
     * the same action arriving late is consumed instead of double-emitting. */
    fun markNativeFallback(name: String, productId: String) = synchronized(lock) {
        val k = "$name:$productId"
        val list = nativeFallbackFires.getOrPut(k) { mutableListOf() }
        list.add(now())
    }

    fun consumeNativeFallback(name: String, productId: String): Boolean = synchronized(lock) {
        val t = now()
        for (key in listOf("$name:$productId", "$name:")) {
            val list = nativeFallbackFires[key] ?: continue
            val idx = list.indexOfFirst { t - it < DOM_WINDOW_MS }
            if (idx >= 0) {
                repeat(idx + 1) { list.removeAt(0) }
                if (list.isEmpty()) nativeFallbackFires.remove(key)
                return true
            }
            nativeFallbackFires.remove(key)
        }
        false
    }

    // MARK: - session lifecycle

    /** Reset on every screen (visit) change and on teardown/revoke — the 2s
     * checkout safety window must not carry into a new screen, and a second
     * order on a later screen must be allowed. */
    fun resetVisitScopedFlags(resetDataLayerCounters: Boolean = true) = synchronized(lock) {
        dlPurchaseEmittedThisVisit = false
        domPurchaseEmittedThisVisit = false
        checkoutEmittedThisVisit = false
        lastCheckoutEmittedAt = 0
        if (resetDataLayerCounters) DataLayerCollector.resetVisitScopedFlags()
    }

    fun reset() = synchronized(lock) {
        recentDomFires.clear()
        pendingWidgetActions.clear()
        hostFires.clear()
        nativeFallbackFires.clear()
        lastSearch = null
        checkoutEmittedThisVisit = false
        lastCheckoutEmittedAt = 0
        dlPurchaseEmittedThisVisit = false
        domPurchaseEmittedThisVisit = false
        DataLayerCollector.resetVisitScopedFlags()
    }

    /** Triggered on the total marker count across both maps (not the
     * distinct-key count) and prunes each surviving list down to its
     * still-live timestamps — a handful of keys with long-unconsumed
     * widget/DOM marks would otherwise never shrink. */
    private fun cleanupIfNeeded() {
        val totalMarkers = recentDomFires.values.sumOf { it.size } +
            pendingWidgetActions.values.sumOf { it.size } +
            nativeFallbackFires.values.sumOf { it.size } + hostFires.size
        if (totalMarkers <= CLEANUP_THRESHOLD) return
        val domHorizon = now() - DOM_WINDOW_MS
        val widgetHorizon = now() - WIDGET_ACTION_WINDOW_MS
        recentDomFires = recentDomFires
            .mapValues { (_, ts) -> ts.filter { it >= domHorizon }.toMutableList() }
            .filterValues { it.isNotEmpty() }
            .toMutableMap()
        pendingWidgetActions = pendingWidgetActions
            .mapValues { (_, ts) -> ts.filter { it >= widgetHorizon }.toMutableList() }
            .filterValues { it.isNotEmpty() }
            .toMutableMap()
        nativeFallbackFires = nativeFallbackFires
            .mapValues { (_, ts) -> ts.filter { it >= domHorizon }.toMutableList() }
            .filterValues { it.isNotEmpty() }
            .toMutableMap()
        hostFires.entries.removeAll { it.value.second < domHorizon }
    }
}
