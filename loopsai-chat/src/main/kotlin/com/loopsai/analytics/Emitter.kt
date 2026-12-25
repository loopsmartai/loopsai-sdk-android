package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Event production layer — every public `LoopsAIAnalytics.*` call funnels
 * through here.
 *
 * Web parity (`core/emitter.ts` + `collectors/page.ts`): required envelope
 * fields are stamped here, session freshness is guaranteed before each emit
 * (`touch()` first — a rotation emits `app_session_start` + a `screen_view`
 * for the current screen ahead of the triggering event, exactly like web's
 * `site_session_start` → `page_view` → event), and the widget identity rides
 * on the envelope when known.
 *
 * All mutation happens on a serial executor so event order is preserved.
 */
internal class Emitter(
    private val config: LoopsAIAnalyticsConfig,
    private val store: IdentityStore,
    private val sessionManager: SessionManager,
    private val identityBridge: IdentityBridge,
    private val transport: Transporting,
    private val consent: Consent,
    private val context: AnalyticsContext,
) {

    companion object {
        const val SOURCE = "app_android"

        private const val PRE_CONFIG_BUFFER_MAX = 50

        private val COMMERCE_CONTEXT_EVENTS = setOf(
            "add_to_cart", "remove_from_cart",
            "add_to_wishlist", "remove_from_wishlist",
            "variant_change", "listing_item_click",
        )

        /** Widget events that mutate the cart without saying add vs remove —
         * these stamp the `__cart_any__` dedup wildcard. */
        private val WIDGET_CART_MUTATION_EVENTS = setOf(
            "cart_updated", "update_quantity", "quantity_change",
            "cart_item_updated", "update_cart", "cart_change",
        )

        internal fun jsonToMap(obj: JSONObject): Map<String, Any?> {
            val out = mutableMapOf<String, Any?>()
            for (k in obj.keys()) out[k] = obj.opt(k)
            return out
        }

        /** Shared widget-event shaping for the live path and the pre-core
         * buffer: stream filter → sanitize → `mapped_name` → dedup stamps.
         * Null means drop (denied stream or unsanitizable name). */
        internal fun shapeWidgetEvent(
            name: String,
            mappedName: String?,
            originStream: String?,
            properties: Map<String, Any?>,
        ): Pair<String, Map<String, Any?>>? {
            if (originStream != null && originStream != "widget" && originStream != "b2c_ga") {
                return null
            }
            val safeName = Sanitizer.sanitizeEventName(name) ?: return null
            val sanitized = Sanitizer.sanitizeProperties(properties)
            var resolvedMapped: String? = null
            if (mappedName != null && mappedName != safeName) {
                Sanitizer.sanitizeEventName(mappedName)?.let {
                    sanitized.put("mapped_name", it)
                    resolvedMapped = it
                }
            }
            val propsMap = jsonToMap(sanitized)
            Dedup.markWidgetItemsFired(safeName, propsMap)
            resolvedMapped?.let { Dedup.markWidgetItemsFired(it, propsMap) }
            if (safeName in WIDGET_CART_MUTATION_EVENTS ||
                (resolvedMapped != null && resolvedMapped in WIDGET_CART_MUTATION_EVENTS)) {
                Dedup.markWidgetCartMutation()
            }
            return safeName to propsMap
        }

        private val ISO_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
        }

        fun iso8601(epochMs: Long): String = ISO_FORMAT.get()!!.format(Date(epochMs))
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "loops-analytics-emitter").apply { isDaemon = true }
    }

    /** Consent gate: nothing is produced — and no `visitor_id`/`session` is
     * persisted — until the owning core reports `started == true`. Set by the
     * core right after init; defaults permissive so standalone emitter tests
     * keep working. */
    var isEmittingAllowed: () -> Boolean = { true }

    /** Injectable clock for tests — epoch millis. */
    var now: () -> Long = { System.currentTimeMillis() }

    private class CurrentScreen(
        val name: String,
        val path: String,
        val context: AnalyticsScreenContext?,
        val properties: Map<String, Any?>,
    )

    private var currentScreen: CurrentScreen? = null
    private var screenEnteredAt: Long = 0

    /** `updateScreenContext` before the first `screen_view` — parked and
     * merged into the next screen emit (keeps `pageType`-backed context alive). */
    private var pendingScreenContext: AnalyticsScreenContext? = null

    /** Latest observed navigation path — set at navigation time ahead of the
     * settle delay, so events arriving during the settle window attribute to
     * the NEW screen, not the outgoing one. */
    private var latestNavPath: String? = null

    /** A screen emit suppressed by consent — replayed on the next grant. */
    private var blockedScreen: PendingEmit.Screen? = null

    fun noteNavigation(path: String) {
        DataLayerCollector.resetVisitScopedFlags()
        safeExecute { latestNavPath = path }
    }

    /** Path for commerce/screen attribution — latest navigation wins over
     * the last emitted screen. */
    val routeAttributionPath: String?
        get() = submitAndGet(null) { latestNavPath ?: currentScreen?.path }

    // MARK: - Cold-start pre-config buffer

    @Volatile
    var pendingRemoteDecision = false
        private set

    sealed class PendingEmit {
        /** `path == null` resolves to the current screen path at playback —
         * the pre-config/pre-core window may precede the first screen emit. */
        class Track(
            val name: String, val path: String?, val properties: Map<String, Any?>,
            val sanitize: Boolean, val sourceOverride: String?,
        ) : PendingEmit()
        class Screen(
            val name: String, val path: String, val context: AnalyticsScreenContext?,
            val pageType: String? = null,
        ) : PendingEmit()
    }
    private val preConfigBuffer = ArrayDeque<PendingEmit>()

    fun restoreSession() {
        safeExecute {
            if (!isEmittingAllowed() || consent.isRevoked) return@safeExecute
            sessionManager.restore()
            blockedScreen?.let { s ->
                blockedScreen = null
                emitScreen(s.name, s.path, s.context, s.pageType)
            }
        }
    }

    // MARK: - Public emit entries (serialized)

    fun track(name: String, path: String?, properties: Map<String, Any?>, sanitize: Boolean = true) {
        safeExecute {
            if (pendingRemoteDecision) {
                bufferPending(PendingEmit.Track(name, path, properties, sanitize, null))
                return@safeExecute
            }
            emit(name, path ?: currentScreen?.path ?: "/", properties, sanitize)
        }
    }

    /** Runs [block] on the emitter executor — used by AutoTracker to
     * serialize a post-screen decision (purchase fallback) after
     * `autoScreen`'s visit-flag reset and before any later emits. */
    fun performOrdered(block: () -> Unit) = safeExecute(block)

    fun screen(
        name: String,
        path: String,
        context: AnalyticsScreenContext?,
        fromDataLayer: Boolean = false,
    ) {
        if (!fromDataLayer) DataLayerCollector.resetVisitScopedFlags()
        safeExecute {
            if (pendingRemoteDecision) {
                bufferPending(PendingEmit.Screen(name, path, context))
                return@safeExecute
            }
            emitScreen(name, path, context, pageType = null, resetDataLayerCounters = !fromDataLayer)
        }
    }

    fun autoScreen(name: String, path: String, pageType: String?, context: AnalyticsScreenContext? = null) {
        safeExecute {
            if (pendingRemoteDecision) {
                bufferPending(PendingEmit.Screen(name, path, context, pageType))
                return@safeExecute
            }
            emitScreen(name, path, context, pageType)
        }
    }

    private fun emitScreen(
        name: String,
        path: String,
        context: AnalyticsScreenContext?,
        pageType: String?,
        resetDataLayerCounters: Boolean = true,
    ) {
        // Recording currentScreen/screenEnteredAt before consent would leak
        // that screen path and active_ms through a later screen_exit once
        // consent is granted. The blocked transition is parked — on a later
        // grant it replays so the visible screen's view/context isn't lost.
        if (!isEmittingAllowed() || consent.isRevoked) {
            blockedScreen = PendingEmit.Screen(name, path, context, pageType)
            return
        }
        emitScreenExit()
        Dedup.resetVisitScopedFlags(resetDataLayerCounters = resetDataLayerCounters)
        // Always consume the parked context — a screen emitted with an
        // explicit context supersedes it, it must not leak into the next
        // automatic screen.
        val pending = takePendingScreenContext()
        val ctx = context ?: pending
        // No boundedString fallback here: that would restore a PII-shaped
        // name (email/phone) that safeCode just rejected, and screen_view
        // ships with sanitize = false.
        val safeScreen = Sanitizer.safeCode(name, 80) ?: "screen"
        val props = mutableMapOf<String, Any?>("screen" to safeScreen)
        pageType?.let { props["page_type"] = it }
        ctx?.let { props["screen_context"] = it.wireObject() }
        currentScreen = CurrentScreen(name, path, ctx, props)
        latestNavPath = path
        screenEnteredAt = now()
        emit("screen_view", path, props, sanitize = false)
    }

    /** Replays a consent-blocked screen once emission is allowed again. */
    fun emitBlockedScreenIfNeeded() {
        safeExecute {
            val s = blockedScreen ?: return@safeExecute
            if (!isEmittingAllowed() || consent.isRevoked) return@safeExecute
            blockedScreen = null
            emitScreen(s.name, s.path, s.context, s.pageType)
        }
    }

    fun onForeground() {
        safeExecute {
            if (!isEmittingAllowed() || consent.isRevoked) return@safeExecute
            screenEnteredAt = now()
            if (sessionManager.touch()) {
                AutoTracker.takeMaxScrollDepthPct()
                currentScreen?.let { screen ->
                    emitRaw("app_session_start", screen.path, SessionAttribution.consume())
                    sessionManager.markNotNew()
                    emitRaw("screen_view", screen.path, screen.properties)
                }
            }
        }
    }

    /** [completion] runs after the exit event has reached the transport. */
    fun onBackground(completion: (() -> Unit)? = null) {
        safeExecute {
            emitScreenExit()
            completion?.invoke()
        }
    }

    val currentScreenPath: String?
        get() = submitAndGet(null) { currentScreen?.path }

    val currentScreenContext: AnalyticsScreenContext?
        get() = submitAndGet(null) { currentScreen?.context }

    val currentScreenInfo: Pair<String, String>?
        get() = submitAndGet(null) { currentScreen?.let { it.name to it.path } }

    val lastScreenEmittedAt: Long
        get() = submitAndGet(0L) { screenEnteredAt }

    // MARK: - Widget mirror emit (`zestEvent` bridge action)

    /**
     * Widget bridge payload: `{v, name, origin_stream, mapped_name?, properties}`.
     * `b2c_canonical`/`b2c_customer` streams are dropped to prevent double
     * counting (canonical events already travel `trackEvent` → `onAnalyticsEvent`).
     */
    fun emitWidgetEvent(
        name: String,
        mappedName: String?,
        originStream: String?,
        properties: Map<String, Any?>,
    ) {
        safeExecute {
            val (safeName, propsMap) = shapeWidgetEvent(
                name, mappedName, originStream, properties) ?: return@safeExecute
            if (pendingRemoteDecision) {
                bufferPending(PendingEmit.Track(safeName, null, propsMap, false, "widget"))
                return@safeExecute
            }
            emit(
                safeName,
                currentScreen?.path ?: "/",
                propsMap,
                sanitize = false,
                sourceOverride = "widget",
            )
        }
    }

    // MARK: - Pre-config buffer resolution

    fun beginRemoteDecision() {
        submitAndGet(Unit) {
            pendingRemoteDecision = true
            transport.setHeld(true)
        }
    }

    fun snapshotPendingState(): Pair<Boolean, List<PendingEmit>> =
        submitAndGet(false to emptyList()) { pendingRemoteDecision to preConfigBuffer.toList() }

    fun restorePendingState(pending: Boolean, entries: List<PendingEmit>) {
        submitAndGet(Unit) {
            if (pending) {
                pendingRemoteDecision = true
                transport.setHeld(true)
            }
            for (entry in entries) bufferPending(entry)
        }
    }

    fun clearPendingBuffer() {
        submitAndGet(Unit) { preConfigBuffer.clear() }
    }

    /** Facade-level cold-start replay — entries produced before `Core`
     * existed are emitted in order once the core is started. */
    fun replay(entries: List<PendingEmit>) {
        safeExecute {
            for (entry in entries) {
                if (pendingRemoteDecision) {
                    bufferPending(entry)
                    continue
                }
                when (entry) {
                    is PendingEmit.Track -> emit(
                        entry.name, entry.path ?: currentScreen?.path ?: "/",
                        entry.properties, entry.sanitize, entry.sourceOverride)
                    is PendingEmit.Screen -> emitScreen(entry.name, entry.path, entry.context, entry.pageType)
                }
            }
        }
    }

    fun resolveRemoteConfig(enabled: Boolean) {
        safeExecute {
            val wasPending = pendingRemoteDecision
            pendingRemoteDecision = false
            val buffered = preConfigBuffer.toList()
            preConfigBuffer.clear()
            if (!enabled) return@safeExecute
            for (entry in buffered) {
                when (entry) {
                    is PendingEmit.Track -> emit(
                        entry.name, entry.path ?: currentScreen?.path ?: "/",
                        entry.properties, entry.sanitize, entry.sourceOverride)
                    is PendingEmit.Screen -> emitScreen(entry.name, entry.path, entry.context, entry.pageType)
                }
            }
            if (!wasPending) return@safeExecute
            transport.setHeld(false)
            if (isEmittingAllowed() && !consent.isRevoked) transport.flush()
        }
    }

    /** Executor-confined — callers are already inside `safeExecute`. */
    private fun bufferPending(entry: PendingEmit) {
        preConfigBuffer.addLast(entry)
        while (preConfigBuffer.size > PRE_CONFIG_BUFFER_MAX) preConfigBuffer.removeFirst()
    }

    /** Host-reported product context → `screen_context.detail` (emits no
     * event). Before the first `screen_view` it is parked and merged into the
     * next screen emit. */
    fun updateScreenContext(context: AnalyticsScreenContext) {
        safeExecute {
            val screen = currentScreen
            if (screen != null) {
                val props = screen.properties.toMutableMap()
                props["screen_context"] = context.wireObject()
                currentScreen = CurrentScreen(screen.name, screen.path, context, props)
            } else {
                pendingScreenContext = context
            }
        }
    }

    private fun takePendingScreenContext(): AnalyticsScreenContext? {
        val ctx = pendingScreenContext
        pendingScreenContext = null
        return ctx
    }

    fun flushSync() {
        submitAndGet(Unit) {}
    }

    /** Core teardown — drains queued emits, then releases the thread. */
    fun shutdown() {
        submitAndGet(Unit) {}
        executor.shutdown()
    }

    /** After `shutdown()` the executor rejects work — a dead emitter is a
     * no-op, not a crash source for the collector/bridge callers. */
    private fun safeExecute(block: () -> Unit) {
        try {
            executor.execute(block)
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun <T> submitAndGet(default: T, block: () -> T): T =
        try {
            executor.submit<T> { block() }.get()
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            default
        }

    // MARK: - Read-only client context (Search API join)

    /**
     * `getClientContext` — read-only peek of the active visitor and session
     * ids. Returns `null` when the session is absent/expired or consent was
     * revoked; never mints or rotates a session.
     */
    fun clientContext(): LoopsAIAnalyticsClientContext? = submitAndGet(null) {
        if (!isEmittingAllowed() || consent.isRevoked) return@submitAndGet null
        val vid = store.peekVisitorId()
        if (vid.isNullOrEmpty()) return@submitAndGet null
        val sid = sessionManager.peekActiveSessionId(vid)
        if (sid.isNullOrEmpty()) return@submitAndGet null
        LoopsAIAnalyticsClientContext(
            id = vid, sessionId = sid,
            userId = identityBridge.currentIdentity(config.agentId)?.anonUserId)
    }

    // MARK: - Pipeline (executor-only)

    /**
     * `screen_exit` goes straight to `emitRaw` — NO session touch. Web parity:
     * `page_exit` rides the beacon path (`emitBeacon`) because rotating the
     * session for an exit event is meaningless — the exit belongs to the
     * session that viewed the screen.
     */
    private fun emitScreenExit() {
        val screen = currentScreen ?: return
        if (screenEnteredAt <= 0) return
        val activeMs = maxOf(0L, now() - screenEnteredAt)
        val props = mutableMapOf<String, Any?>("active_ms" to activeMs)
        AutoTracker.takeMaxScrollDepthPct()?.takeIf { it > 0 }?.let {
            props["scroll_depth_pct"] = minOf(100, it)
        }
        emitRaw("screen_exit", screen.path, props)
        screenEnteredAt = 0
    }

    private fun emit(
        name: String,
        path: String,
        properties: Map<String, Any?>,
        sanitize: Boolean = true,
        sourceOverride: String? = null,
    ) {
        if (!isEmittingAllowed()) return
        val rotated = sessionManager.touch()
        if (rotated || sessionManager.isNew) {
            emitRaw("app_session_start", currentScreen?.path ?: path, SessionAttribution.consume())
            sessionManager.markNotNew()
            if (rotated && name != "screen_view") {
                screenEnteredAt = now()
                AutoTracker.takeMaxScrollDepthPct()
                currentScreen?.let { emitRaw("screen_view", it.path, it.properties) }
            }
        }
        emitRaw(name, path, properties, sanitize, sourceOverride)
    }

    private fun emitRaw(
        name: String,
        path: String,
        properties: Map<String, Any?>,
        sanitize: Boolean = false,
        sourceOverride: String? = null,
    ) {
        if (!isEmittingAllowed() || consent.isRevoked) return
        val safeName = Sanitizer.sanitizeEventName(name) ?: return

        val enriched = properties.toMutableMap()

        // transaction_id normalization + dedup: DOM "#1001" and dataLayer
        // "1001" are the same order; an email-shaped id drops the event.
        if (safeName == "purchase_completed") {
            // A submitted order must not leak its cart into the next order's
            // `items_inferred` fallback — wipe even when dedup drops this one.
            store.clearRememberedCartItems()
            val rawTx = enriched["transaction_id"] as? String
            if (rawTx != null) {
                val tx = Sanitizer.normalizeTransactionId(rawTx) ?: return
                enriched["transaction_id"] = tx
                if (store.markTransactionSeen(tx, now())) return
            }
        }

        val base = if (sanitize) Sanitizer.sanitizeProperties(enriched) else JSONObject(enriched)

        // Active screen context is attached AFTER the merchant sanitizer so
        // the JSONObject values never pass through deny-key hygiene.
        if (COMMERCE_CONTEXT_EVENTS.contains(safeName)) {
            currentScreen?.context?.let { ctx ->
                val wire = ctx.wireObject()
                if (!base.has("screen_context")) base.put("screen_context", wire)
                if (!base.has("page_context")) base.put("page_context", wire)
            }
        }

        val compacted = Sanitizer.compactObject(base)
        val budgeted = Sanitizer.enforcePropKeyBudget(compacted)

        val wid = identityBridge.currentIdentity(config.agentId)
        val event = JSONObject()
            .put("event_id", UUID.randomUUID().toString().lowercase())
            .put("name", safeName)
            .put("source", sourceOverride ?: SOURCE)
            .put("occurred_at", iso8601(now()))
            .put("agent_id", config.agentId)
            .put("site_visitor_id", store.visitorId())
            .put("site_session_id", sessionManager.currentSessionId)
            .put("path", Sanitizer.sanitizePath(path))
            .put("anon_user_id", wid?.anonUserId)
            .put("conversation_id", wid?.conversationId)
            .put("context", context.wireObject())
            .put("properties", budgeted)

        val wire = Sanitizer.compactObject(event)
        // `properties` is required by the zest ingest schema even when empty
        // (e.g. `app_session_start` without UTM params or property-less tracks).
        if (!wire.has("properties")) wire.put("properties", JSONObject())
        transport.post(wire)
    }
}
