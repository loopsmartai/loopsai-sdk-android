package com.loopsai.analytics

import java.util.UUID

/**
 * Loops AI Analytics identity persistence — the native analogue of web
 * `identity/identity.ts`.
 *
 * `site_visitor_id`: pseudonymous UUID persisted under
 * `com.loopsai.analytics` SharedPreferences. Survives app relaunches, is
 * cleared on uninstall.
 *
 * `site_session_id`: `{id, last_activity_at}` persisted in the same store —
 * the app analogue of web sessionStorage. Process death inside the idle
 * window resumes the session rather than starting a new one mid-funnel.
 *
 * All timestamps are epoch millis (the web collector's seconds are mapped to
 * `clock()`).
 */
internal class IdentityStore(
    private val kv: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class StoredSession(
        val id: String,
        val lastActivityAt: Long,
        val visitorId: String?,
    )

    companion object {
        const val PREFS_NAME = "com.loopsai.analytics"
        private const val TX_TTL_MS = 30L * 24 * 60 * 60 * 1000
        private const val TX_MAX = 50
        private const val CART_MAX = 20
        private const val DOM_PURCHASE_TTL_MS = 30L * 60 * 1000
    }

    private object Keys {
        const val VISITOR_ID = "visitor_id"
        const val SESSION_ID = "session_id"
        const val SESSION_LAST_AT = "session_last_activity_at"
        const val SESSION_VISITOR = "session_visitor_id"
        const val SEEN_TX = "seen_transactions"
        const val CART = "remembered_cart_items"
        const val DOM_PURCHASE_PATH = "dom_purchase_path"
        const val DOM_PURCHASE_AT = "dom_purchase_at"
        const val DOM_PURCHASE_ORDER = "dom_purchase_order"
    }

    private val lock = Any()

    // MARK: - Visitor id

    /** Returns the persisted visitor id, minting + storing a new one on first
     * use. Self-heal: if `visitorId` was deleted but a live StoredSession
     * still holds a valid UUID, it is written back — the visitor↔session 1:1
     * correlation is preserved. */
    fun visitorId(): String = synchronized(lock) {
        visitorIdUnlocked(clock())
    }

    fun peekVisitorId(): String? = synchronized(lock) {
        kv.getString(Keys.VISITOR_ID)?.takeIf { Sanitizer.isUuid(it) }
    }

    fun visitorId(now: Long, idleTimeoutMs: Long): String = synchronized(lock) {
        val existing = kv.getString(Keys.VISITOR_ID)
        if (existing != null && Sanitizer.isUuid(existing)) return existing
        val stored = sessionUnlocked()
        if (stored != null && now - stored.lastActivityAt <= idleTimeoutMs &&
            stored.visitorId != null && Sanitizer.isUuid(stored.visitorId)) {
            kv.putString(Keys.VISITOR_ID, stored.visitorId)
            return stored.visitorId
        }
        val id = newId()
        kv.putString(Keys.VISITOR_ID, id)
        return id
    }

    private fun visitorIdUnlocked(now: Long): String {
        val existing = kv.getString(Keys.VISITOR_ID)
        if (existing != null && Sanitizer.isUuid(existing)) return existing
        val stored = sessionUnlocked()
        if (stored != null && stored.visitorId != null && Sanitizer.isUuid(stored.visitorId)) {
            kv.putString(Keys.VISITOR_ID, stored.visitorId)
            return stored.visitorId
        }
        val id = newId()
        kv.putString(Keys.VISITOR_ID, id)
        return id
    }

    // MARK: - Session

    private fun sessionUnlocked(): StoredSession? {
        val id = kv.getString(Keys.SESSION_ID)?.takeIf { Sanitizer.isUuid(it) } ?: return null
        val last = kv.getLong(Keys.SESSION_LAST_AT) ?: return null
        return StoredSession(id = id, lastActivityAt = last, visitorId = kv.getString(Keys.SESSION_VISITOR))
    }

    fun session(): StoredSession? = synchronized(lock) { sessionUnlocked() }

    fun writeSession(session: StoredSession) = synchronized(lock) {
        kv.putString(Keys.SESSION_ID, session.id)
        kv.putLong(Keys.SESSION_LAST_AT, session.lastActivityAt)
        if (session.visitorId != null) kv.putString(Keys.SESSION_VISITOR, session.visitorId)
    }

    // MARK: - Cart memory (max 20 items — checkout attribution)

    private fun cartUnlocked(): MutableMap<String, Map<String, Any?>> {
        val raw = kv.getString(Keys.CART) ?: return mutableMapOf()
        return try {
            val obj = org.json.JSONObject(raw)
            val out = mutableMapOf<String, Map<String, Any?>>()
            for (k in obj.keys()) {
                obj.optJSONObject(k)?.let { item ->
                    val m = mutableMapOf<String, Any?>()
                    for (ik in item.keys()) m[ik] = item.opt(ik)
                    out[k] = m
                }
            }
            out
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun writeCart(cart: Map<String, Map<String, Any?>>) {
        val obj = org.json.JSONObject()
        cart.forEach { (k, v) -> obj.put(k, org.json.JSONObject(v)) }
        kv.putString(Keys.CART, obj.toString())
    }

    fun rememberCartItem(item: Map<String, Any?>) = synchronized(lock) {
        val pid = (item["product_id"] as? String)?.takeIf { it.isNotEmpty() } ?: return
        val cart = cartUnlocked()
        cart[pid] = item
        if (cart.size > CART_MAX) {
            for (key in cart.keys.sorted().drop(CART_MAX)) cart.remove(key)
        }
        writeCart(cart)
    }

    fun forgetCartItem(productId: String) = synchronized(lock) {
        val cart = cartUnlocked()
        cart.remove(productId)
        writeCart(cart)
    }

    fun rememberCartItems(items: List<Map<String, Any?>>) {
        items.forEach { rememberCartItem(it) }
    }

    fun rememberedCartItems(): List<Map<String, Any?>> = synchronized(lock) {
        val cart = cartUnlocked()
        cart.keys.sorted().mapNotNull { cart[it] }
    }

    fun clearRememberedCartItems() = synchronized(lock) {
        kv.remove(Keys.CART)
    }

    // MARK: - DOM purchase memory (30-min TTL — touch-fallback double count)

    fun markDomPurchase(path: String, orderNo: String?, now: Long = clock()) = synchronized(lock) {
        kv.putString(Keys.DOM_PURCHASE_PATH, path)
        kv.putLong(Keys.DOM_PURCHASE_AT, now)
        if (orderNo != null) kv.putString(Keys.DOM_PURCHASE_ORDER, orderNo)
        else kv.remove(Keys.DOM_PURCHASE_ORDER)
    }

    /** Order-number-aware: a second purchase on the SAME confirmation path
     * with a DIFFERENT order number is a new order, not a touch-fallback
     * duplicate. */
    fun wasRecentDomPurchase(path: String, orderNo: String?, now: Long = clock()): Boolean = synchronized(lock) {
        val p = kv.getString(Keys.DOM_PURCHASE_PATH) ?: return false
        val at = kv.getLong(Keys.DOM_PURCHASE_AT) ?: return false
        if (p != path || now - at >= DOM_PURCHASE_TTL_MS) return false
        val prev = kv.getString(Keys.DOM_PURCHASE_ORDER)
        prev == null || orderNo == null || prev == orderNo
    }

    // MARK: - Purchase transaction dedup (30-day TTL, ≤50 ids — web parity)

    /** `true` if this transaction id was already seen (and the event must be
     * dropped); otherwise records it and returns `false`. */
    fun markTransactionSeen(transactionId: String, now: Long = clock()): Boolean = synchronized(lock) {
        var seen = kv.getStringMap(Keys.SEEN_TX).filter { now - it.value < TX_TTL_MS }
        if (seen.containsKey(transactionId)) return true
        seen = seen.toMutableMap().apply { put(transactionId, now) }
        val trimmed = seen.entries.sortedByDescending { it.value }
            .take(TX_MAX).associate { it.key to it.value }
        kv.putStringMap(Keys.SEEN_TX, trimmed)
        return false
    }

    // MARK: - Wipe (consent revoke)

    fun clearAll() = synchronized(lock) {
        kv.remove(Keys.VISITOR_ID)
        kv.remove(Keys.SESSION_ID)
        kv.remove(Keys.SESSION_LAST_AT)
        kv.remove(Keys.SESSION_VISITOR)
        kv.remove(Keys.SEEN_TX)
        kv.remove(Keys.CART)
        kv.remove(Keys.DOM_PURCHASE_PATH)
        kv.remove(Keys.DOM_PURCHASE_AT)
        kv.remove(Keys.DOM_PURCHASE_ORDER)
    }

    private fun newId(): String = UUID.randomUUID().toString().lowercase()
}
