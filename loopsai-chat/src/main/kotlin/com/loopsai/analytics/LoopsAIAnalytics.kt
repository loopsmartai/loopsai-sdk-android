package com.loopsai.analytics

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Loops AI Analytics — the behavioral event collector for native apps.
 *
 * The native counterpart of the web host-side collector: same envelope,
 * same `POST {endpoint}/v1/z/m` single-event wire, same consent gate and
 * session rules.
 *
 * Configure once at app start (after the CMP resolves consent); then call
 * [screen] on screen changes and [track] for funnel events. The collector
 * auto-manages `site_session_id` rotation (30-min idle) and emits
 * `app_session_start` / `screen_exit`.
 *
 * ```kotlin
 * LoopsAIAnalytics.configure(app, LoopsAIAnalyticsConfig(
 *     agentId = "…",
 *     endpoint = "https://ingest.loopsai.com",
 *     consentGiven = consent.analytics,
 * ))
 * ```
 */
object LoopsAIAnalytics {

    private const val TAG = "LoopsAIAnalytics"
    private const val PRE_CORE_BUFFER_MAX = 50

    /** Holds the live pipeline after [configure]. `app` is null only in
     * unit tests (lifecycle install needs a real Application). */
    class Core internal constructor(
        internal val app: Application?,
        val config: LoopsAIAnalyticsConfig,
        internal val store: IdentityStore,
        internal val sessionManager: SessionManager,
        internal val identityBridge: IdentityBridge,
        internal val transport: Transporting,
        internal val consent: Consent,
        internal val context: AnalyticsContext,
        internal val emitter: Emitter,
        internal val lifecycle: Lifecycle?,
    ) {

        @Volatile
        internal var remoteRules: AnalyticsCollectorRules? = null

        @Volatile
        internal var remoteCaptureQuery: Boolean? = null

        @Volatile
        var started = false
            internal set

        internal val effectiveCaptureQuery: Boolean
            get() = remoteCaptureQuery ?: config.captureQuery

        init {
            emitter.isEmittingAllowed = { started && !consent.isRevoked }
        }

        @Synchronized
        internal fun start() {
            if (started) return
            started = true
            // Scroll depth is sampled on every touch regardless of consent;
            // discard any pre-consent high-water-mark so the first granted
            // screen's exit does not carry pre-consent browsing behavior.
            AutoTracker.takeMaxScrollDepthPct()
            emitter.restoreSession()
            app?.let {
                lifecycle?.install(it)
                AutoTracker.install(it)
            }
            transport.flush()
        }

        /** Replaced by a newer `configure` — releases resources but KEEPS the
         * persisted identity (the visitor is the same person). */
        @Synchronized
        internal fun shutdown() {
            // Held first: events drained during teardown are persisted, never uploaded.
            transport.setHeld(true)
            emitter.shutdown()
            transport.cancelAll()
            app?.let { lifecycle?.uninstall(it) }
            started = false
        }

        /** Runs [block] only while the core is still started and unrevoked,
         * holding the core monitor so a concurrent [stop]'s storage wipe is
         * strictly ordered after any permitted persistent write. */
        @Synchronized
        internal fun ifPermitted(block: (Core) -> Unit): Boolean {
            if (!started || consent.isRevoked) return false
            block(this)
            return true
        }

        /** Consent revoke → cancel sends, unhook lifecycle, wipe identities. */
        @Synchronized
        internal fun stop() {
            started = false
            consent.markRevoked()
            transport.cancelAll()
            transport.clearPersistedQueue()
            emitter.clearPendingBuffer()
            emitter.shutdown()
            app?.let {
                lifecycle?.uninstall(it)
                // Revoke must also detach the touch/screen observers — left
                // installed they keep sampling scroll depth and buffering
                // settle callbacks into the post-revoke window.
                AutoTracker.uninstall(it)
            }
            store.clearAll()
            sessionManager.reset()
            Dedup.reset()
            ProductCatalog.clear()
            SessionAttribution.clear()
        }

        companion object {
            internal fun create(
                app: Application,
                config: LoopsAIAnalyticsConfig,
                identityBridge: IdentityBridge? = null,
            ): Core {
                val store = IdentityStore(SharedPrefsStore.named(app, IdentityStore.PREFS_NAME))
                val sessionManager = SessionManager(store, idleTimeoutMs = config.idleTimeoutMs)
                val identityBridge = identityBridge ?: IdentityBridge(app)
                val consent = Consent()
                val transport: Transporting = Transport(
                    config.endpoint,
                    isRevoked = { consent.isRevoked },
                    diskQueue = DiskQueue(app, config.agentId, config.endpoint),
                )
                val context = deviceContext(app, config.agentId)
                val emitter = Emitter(
                    config, store, sessionManager, identityBridge, transport, consent, context)
                val lifecycle = Lifecycle(
                    onForeground = {
                        emitter.onForeground()
                        transport.flush()
                    },
                    onBackground = { emitter.onBackground { transport.flush() } },
                )
                return Core(
                    app, config, store, sessionManager, identityBridge,
                    transport, consent, context, emitter, lifecycle)
            }
        }
    }

    internal var core: Core? = null
    private val coreLock = Any()

    /** Lock-protected core snapshot — Firebase/dispatcher ingestion can run
     * on arbitrary host threads while configure/setConsent/
     * resolveRemoteConfig replace or clear the core concurrently. */
    internal val coreSnapshot: Core?
        get() = synchronized(coreLock) { core }

    // MARK: - Cold-start pre-core buffer

    private var preCoreBuffer = ArrayDeque<Emitter.PendingEmit>()
    private var remoteDisabled = false
    private var pendingRemoteDecisionFlag = false
    private var pendingConsent: Boolean? = null

    private fun bufferPreCore(entry: Emitter.PendingEmit) {
        if (pendingConsent == false) return
        preCoreBuffer.addLast(entry)
        while (preCoreBuffer.size > PRE_CORE_BUFFER_MAX) preCoreBuffer.removeFirst()
    }

    /** [DataLayerCollector] has no handle on [coreLock] — it buffers through
     * this entry point so a cold-start data-layer event isn't dropped. */
    internal fun bufferPreCoreIngest(name: String, payload: JSONObject, path: String?) {
        synchronized(coreLock) {
            if (!remoteDisabled) {
                bufferPreCore(Emitter.PendingEmit.Track(
                    name, path, jsonToMap(payload), true, null))
            }
        }
    }

    private fun claimStartupBatch(): Pair<AnalyticsScreenContext?, List<Emitter.PendingEmit>> {
        val ctx = pendingProductContext
        pendingProductContext = null
        val buffered = preCoreBuffer.toList()
        preCoreBuffer.clear()
        return ctx to buffered
    }

    private fun replayClaimedBatch(
        into: Core,
        parkedContext: AnalyticsScreenContext?,
        buffered: List<Emitter.PendingEmit>,
    ) {
        parkedContext?.let { into.emitter.updateScreenContext(it) }
        for (entry in buffered) {
            if (entry is Emitter.PendingEmit.Track && entry.sanitize && entry.sourceOverride == null) {
                DataLayerCollector.ingest(
                    entry.name, mapToJson(entry.properties), entry.path)
                continue
            }
            into.emitter.replay(listOf(entry))
        }
    }

    // MARK: - Configuration

    /** Configure the collector. Safe to call before consent — pass
     * `consentGiven: false` and nothing is collected or sent until
     * [setConsent] grants it. Calling again replaces the config. */
    @JvmStatic
    fun configure(context: Context, config: LoopsAIAnalyticsConfig) {
        val app = context.applicationContext as? Application ?: return
        synchronized(coreLock) {
            remoteDisabled = false
            if (!Sanitizer.isSafeId(config.agentId)) {
                core?.shutdown()
                core = null
                return
            }
            val sameAgent = core?.config?.agentId == config.agentId
            if (core != null && !sameAgent) preCoreBuffer.clear()
            val prevPending = if (sameAgent) core?.emitter?.snapshotPendingState() else null
            val prevRules = if (sameAgent) core?.remoteRules else null
            val prevCapture = if (sameAgent) core?.remoteCaptureQuery else null
            // Same-agent reconfiguration keeps the bridge — an endpoint or
            // idle-timeout refresh must not drop live-conversation identity.
            val prevBridge = if (sameAgent) core?.identityBridge else null
            val prevSessionIsNew = sameAgent && core?.started == true && core?.sessionManager?.isNew == true
            core?.shutdown()
            val c = Core.create(app, config, identityBridge = prevBridge)
            if (prevSessionIsNew) c.sessionManager.preservePendingSessionStart()
            c.remoteRules = prevRules
            c.remoteCaptureQuery = prevCapture
            if (pendingRemoteDecisionFlag || prevPending?.first == true) {
                c.emitter.restorePendingState(true, prevPending?.second ?: emptyList())
            } else if (!prevPending?.second.isNullOrEmpty()) {
                c.emitter.restorePendingState(false, prevPending!!.second)
            }
            core = c
            AutoTracker.autoTrackScreens = config.autoTrackScreens
            AutoTracker.autoTrackTouches = config.autoTrackTouches
            AutoTracker.install(app)
            val effectiveConsent = pendingConsent ?: config.consentGiven
            val claimed = if (effectiveConsent) {
                c.start()
                claimStartupBatch()
            } else null
            c to claimed
        }?.let { (started, claimed) ->
            if (started.started && claimed != null) {
                replayClaimedBatch(started, claimed.first, claimed.second)
            }
        }
    }

    @JvmStatic
    fun setConsent(granted: Boolean) = applyConsentState(granted, hostVerdict = true)

    /** Remote `consent_mode` application — identical effect to [setConsent]
     * but does not become the sticky host verdict (`pendingConsent`) and is
     * not persisted as the host CMP verdict. */
    @JvmStatic
    fun applyRemoteConsent(granted: Boolean) = applyConsentState(granted, hostVerdict = false)

    private fun applyConsentState(granted: Boolean, hostVerdict: Boolean) {
        synchronized(coreLock) {
            if (!granted) {
                preCoreBuffer.clear()
                pendingProductContext = null
                (core?.app ?: AnalyticsInitProvider.appContext)?.let {
                    if (hostVerdict) DiskQueue.removeAllPersisted(it)
                    else core?.let { c -> DiskQueue.removePersisted(it, c.config.agentId) }
                }
            }
            if (hostVerdict) {
                pendingConsent = granted
                (core?.app ?: AnalyticsInitProvider.appContext)?.let {
                    AnalyticsColdStart.updateConsent(it, granted)
                }
            }
            val c = core ?: run {
                // Revocation without a live core still wipes persisted
                // identity, cart memory and shared singletons.
                if (!granted) {
                    AnalyticsInitProvider.appContext?.let { app ->
                        IdentityStore(SharedPrefsStore.named(app, IdentityStore.PREFS_NAME)).clearAll()
                    }
                    Dedup.reset()
                    ProductCatalog.clear()
                    SessionAttribution.clear()
                }
                return
            }
            var toDrain: Core? = null
            var blockedCore: Core? = null
            if (granted) {
                val app = c.app
                if (c.consent.isRevoked && app != null) {
                    val fresh = Core.create(app, c.config)
                    fresh.remoteRules = c.remoteRules
                    fresh.remoteCaptureQuery = c.remoteCaptureQuery
                    if (pendingRemoteDecisionFlag) {
                        fresh.emitter.beginRemoteDecision()
                    }
                    core = fresh
                    fresh.start()
                    toDrain = fresh
                } else {
                    c.start()
                    toDrain = c
                }
                blockedCore = toDrain
            } else {
                c.stop()
            }
            val claimed = if (toDrain != null) claimStartupBatch() else null
            Triple(toDrain, blockedCore, claimed)
        }.let { (drain, blocked, claimed) ->
            if (drain != null && claimed != null) {
                replayClaimedBatch(drain, claimed.first, claimed.second)
            }
            blocked?.emitter?.emitBlockedScreenIfNeeded()
        }
    }

    /** `updateProductContext` arriving before the first core (or while
     * collection is gated) — parked and applied when the pipeline starts. */
    private var pendingProductContext: AnalyticsScreenContext? = null

    // MARK: - Tracking

    /** Emit a screen view. Call on every screen change. Emits `screen_exit`
     * for the outgoing screen automatically. */
    @JvmStatic
    fun screen(name: String, path: String, context: AnalyticsScreenContext? = null) {
        val c: Core?
        val disabled: Boolean
        synchronized(coreLock) { c = core; disabled = remoteDisabled }
        if (disabled) return
        if (c != null) {
            c.emitter.screen(name, path, context)
        } else {
            synchronized(coreLock) {
                bufferPreCore(Emitter.PendingEmit.Screen(name, path, context))
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun track(name: String, properties: Map<String, Any?> = emptyMap()) {
        val c: Core?
        val disabled: Boolean
        synchronized(coreLock) { c = core; disabled = remoteDisabled }
        if (disabled) return
        if (c != null) {
            val trimmed = name.trim()
            val stripped = trimmed.removePrefix("loops_ai_")
            if (DataLayerCollector.NORMALIZED_EVENT_NAMES.contains(stripped)) {
                DataLayerCollector.ingest(
                    trimmed, mapToJson(properties),
                    source = DataLayerCollector.IngestSource.DISPATCHER)
                return
            }
            c.emitter.track(name, c.emitter.currentScreenPath ?: "/", properties)
        } else {
            synchronized(coreLock) {
                bufferPreCore(Emitter.PendingEmit.Track(name, null, properties, true, null))
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun track(name: String, path: String, properties: Map<String, Any?> = emptyMap()) {
        val c: Core?
        val disabled: Boolean
        synchronized(coreLock) { c = core; disabled = remoteDisabled }
        if (disabled) return
        if (c != null) {
            val trimmed = name.trim()
            val stripped = trimmed.removePrefix("loops_ai_")
            if (DataLayerCollector.NORMALIZED_EVENT_NAMES.contains(stripped)) {
                DataLayerCollector.ingest(
                    trimmed, mapToJson(properties), path,
                    DataLayerCollector.IngestSource.DISPATCHER)
                return
            }
            c.emitter.track(name, path, properties)
        } else {
            synchronized(coreLock) {
                bufferPreCore(Emitter.PendingEmit.Track(name, path, properties, true, null))
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun trackPurchase(
        transactionId: String,
        value: Double,
        currency: String,
        items: List<AnalyticsLineItem> = emptyList(),
    ) {
        val props = mutableMapOf<String, Any?>(
            "transaction_id" to transactionId,
            "value" to value,
            "currency" to currency,
            "client_observed" to true,
        )
        if (items.isNotEmpty()) {
            props["items"] = JSONArray().apply { items.take(20).forEach { put(it.wireObject()) } }
            if (items.size > 20) props["items_truncated"] = true
        }
        val c = synchronized(coreLock) {
            if (remoteDisabled) return
            core ?: run {
                bufferPreCore(Emitter.PendingEmit.Track("purchase_completed", null, props, false, null))
                return
            }
        }
        c.emitter.track("purchase_completed", c.emitter.currentScreenPath ?: "/", props, sanitize = false)
    }

    @JvmStatic
    @JvmOverloads
    fun trackSearchSubmit(
        queryLength: Int? = null,
        resultCount: Int? = null,
        query: String? = null,
        searchId: String? = nilString(),
        responseMs: Int? = null,
        apiMs: Int? = null,
    ) {
        val qlen = queryLength ?: query?.length
        val props = mutableMapOf<String, Any?>()
        qlen?.let { props["query_length"] = it }
        resultCount?.let {
            props["result_count"] = it
            if (it == 0) props["zero_results"] = true
        }
        Sanitizer.safeCode(searchId, 80)?.let { props["search_id"] = it }
        responseMs?.takeIf { it >= 0 }?.let { props["response_ms"] = it }
        apiMs?.takeIf { it >= 0 }?.let { props["api_ms"] = it }
        val c = synchronized(coreLock) {
            if (remoteDisabled) return
            core ?: run {
                if (pendingConsent != false && !Dedup.wasRecentSearchSubmit(qlen)) {
                    qlen?.let { Dedup.markSearchSubmit(it) }
                    bufferPreCore(Emitter.PendingEmit.Track("search_submit", null, props, false, null))
                }
                return
            }
        }
        if (Dedup.wasRecentSearchSubmit(qlen)) return
        if (c.effectiveCaptureQuery) {
            Sanitizer.safeCode(query, 100)?.let { props["query"] = it }
        }
        qlen?.let { Dedup.markSearchSubmit(it) }
        c.emitter.track("search_submit", c.emitter.currentScreenPath ?: "/", props, sanitize = false)
    }

    @JvmStatic
    @JvmOverloads
    fun trackSearchResultsUpdate(
        searchId: String? = null,
        resultCount: Int? = null,
        trigger: String? = null,
        responseMs: Int? = null,
        apiMs: Int? = null,
        items: List<AnalyticsListItem> = emptyList(),
    ) {
        val props = mutableMapOf<String, Any?>()
        Sanitizer.safeCode(searchId, 80)?.let { props["search_id"] = it }
        Sanitizer.safeCode(trigger, 40)?.let { props["trigger"] = it }
        resultCount?.let {
            props["result_count"] = it
            if (it == 0) props["zero_results"] = true
        }
        responseMs?.takeIf { it >= 0 }?.let { props["response_ms"] = it }
        apiMs?.takeIf { it >= 0 }?.let { props["api_ms"] = it }
        val capped = items.take(20)
        if (capped.isNotEmpty()) {
            props["items"] = JSONArray().apply { capped.forEach { put(it.wireObject()) } }
        }
        val c = synchronized(coreLock) {
            if (remoteDisabled) return
            core ?: run {
                if (pendingConsent != false && capped.isNotEmpty()) {
                    ProductCatalog.remember(capped.map { Emitter.jsonToMap(it.wireObject()) })
                }
                bufferPreCore(Emitter.PendingEmit.Track("search_results_update", null, props, false, null))
                return
            }
        }
        if (capped.isNotEmpty() && !c.consent.isRevoked) {
            ProductCatalog.remember(capped.map { Emitter.jsonToMap(it.wireObject()) })
        }
        c.emitter.track("search_results_update", c.emitter.currentScreenPath ?: "/", props, sanitize = false)
    }

    @JvmStatic
    @JvmOverloads
    fun trackListingItemClick(
        item: AnalyticsListItem,
        position: Int? = null,
        searchId: String? = null,
    ) {
        val safePid = Sanitizer.safeProductCode(
            item.productMainId ?: item.itemId ?: item.productId, 120) ?: return
        val wire = item.wireObject()
        position?.let { wire.put("position", it) }
        val props = mutableMapOf<String, Any?>(
            "product_id" to safePid,
            "items" to JSONArray().put(wire),
        )
        (position ?: item.position)?.let { props["position"] = it }
        Sanitizer.safeCode(searchId, 80)?.let { props["search_id"] = it }
        val c = synchronized(coreLock) {
            if (remoteDisabled) return
            core ?: run {
                if (pendingConsent != false && !Dedup.consumeWidgetAction("listing_item_click")) {
                    ProductCatalog.remember(listOf(Emitter.jsonToMap(wire)))
                    bufferPreCore(Emitter.PendingEmit.Track("listing_item_click", null, props, false, null))
                }
                return
            }
        }
        if (Dedup.consumeWidgetAction("listing_item_click")) return
        if (!c.consent.isRevoked) {
            ProductCatalog.remember(listOf(Emitter.jsonToMap(wire)))
        }
        c.emitter.track("listing_item_click", c.emitter.currentScreenPath ?: "/", props, sanitize = false)
    }

    @JvmStatic
    fun trackLinkClick(url: String) {
        val props = DataLayerCollector.classifyLinkUrlString(url) ?: return
        val c = synchronized(coreLock) {
            if (remoteDisabled) return
            core ?: run {
                bufferPreCore(Emitter.PendingEmit.Track("link_click", null, props, false, null))
                return
            }
        }
        c.emitter.track("link_click", c.emitter.currentScreenPath ?: "/", props, sanitize = false)
    }

    private fun nilString(): String? = null

    private fun mapToJson(map: Map<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((k, v) in map) {
            when (v) {
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    out.put(k, mapToJson(v as Map<String, Any?>))
                }
                is List<*> -> {
                    val arr = JSONArray()
                    for (el in v) {
                        if (el is Map<*, *>) {
                            @Suppress("UNCHECKED_CAST")
                            arr.put(mapToJson(el as Map<String, Any?>))
                        } else arr.put(el)
                    }
                    out.put(k, arr)
                }
                else -> out.put(k, v)
            }
        }
        return out
    }

    /** Full teardown — consent revoke semantics plus dropping the core;
     * requires a fresh [configure] to collect again. */
    @JvmStatic
    fun reset() {
        val c: Core?
        synchronized(coreLock) {
            c = core
            core = null
            preCoreBuffer.clear()
            remoteDisabled = false
            pendingRemoteDecisionFlag = false
            pendingConsent = null
        }
        c?.stop()
    }

    // MARK: - Client context (Search API join)

    /** Read-only session snapshot for the host's own backend calls (Search
     * API and friends) so server-side queries join the same analytics
     * session. Returns `null` when the collector isn't started, consent was
     * revoked, or no live session exists — it never mints or rotates a
     * session, and has no side effects (web `getClientContext` parity). */
    @JvmStatic
    fun getClientContext(): LoopsAIAnalyticsClientContext? {
        val c = synchronized(coreLock) { core }
        if (c == null || !c.started) return null
        return c.emitter.clientContext()
    }

    // MARK: - Widget bridge (`zestEvent` action)

    /** Funnel for the bridge's analytics event payload (`{v, name,
     * origin_stream, mapped_name, properties}`). Valid input is forwarded
     * with `source: "widget"` + device context.
     * For the chat SDK's bridge integration — do not call directly. */
    @JvmStatic
    fun handleWidgetBridgeEvent(payload: JSONObject) {
        val name = payload.optString("name")
        val properties = payload.optJSONObject("properties")?.let { jsonToMap(it) } ?: emptyMap()
        val c: Core?
        val disabled: Boolean
        val permitted: Boolean
        synchronized(coreLock) {
            c = core
            disabled = remoteDisabled
            permitted = if (c == null) pendingConsent != false else (c.started && !c.consent.isRevoked)
        }
        if (disabled) return
        if (permitted && listOf("view_item", "view_item_list", "product_card_click",
                "vto_generate_success", "add_to_cart").contains(name)) {
            ProductCatalog.remember(listOf(properties))
            itemsOf(payload.optJSONObject("properties"))?.let { ProductCatalog.remember(it) }
        }
        if (c != null) {
            c.emitter.emitWidgetEvent(
                name = name,
                mappedName = payload.opt("mapped_name") as? String,
                originStream = payload.opt("origin_stream") as? String,
                properties = properties,
            )
        } else {
            // Same shaping as `Emitter.emitWidgetEvent` — pre-core entries
            // keep mapped_name, the stream filter, and the dedup stamps.
            val (safeName, propsMap) = Emitter.shapeWidgetEvent(
                name,
                payload.opt("mapped_name") as? String,
                payload.opt("origin_stream") as? String,
                properties,
            ) ?: return
            synchronized(coreLock) {
                bufferPreCore(Emitter.PendingEmit.Track(safeName, null, propsMap, false, "widget"))
            }
        }
    }

    /** Live-conversation identity after `persistSession` — a stale
     * `conversation_id` is never carried over a cold start; it joins the
     * envelope from this call on.
     * For the chat SDK's session-store integration — do not call directly. */
    @JvmStatic
    fun markChatSessionActive(agentId: String, anonUserId: String?, conversationId: String?) {
        val c = synchronized(coreLock) { core }
        c?.identityBridge?.markChatSessionActive(agentId, anonUserId, conversationId)
    }

    /** New-conversation start — drops the in-memory active entry so a stale
     * `conversation_id` stops attaching until the next live signal. */
    @JvmStatic
    fun invalidateChatSession(agentId: String) {
        val c = synchronized(coreLock) { core }
        c?.identityBridge?.invalidateActive(agentId)
    }

    @JvmStatic
    fun clearChatSessionIdentity() {
        val c = synchronized(coreLock) { core }
        c?.identityBridge?.clearOverride()
    }

    // MARK: - Remote config & cold-start buffer

    @JvmStatic
    fun beginRemoteConfigDecision() {
        val c = synchronized(coreLock) {
            pendingRemoteDecisionFlag = true
            core
        }
        c?.emitter?.beginRemoteDecision()
    }

    @JvmStatic
    val _currentEndpoint: String?
        get() = synchronized(coreLock) { core?.config?.endpoint }

    @JvmStatic
    val _currentAgentId: String?
        get() = synchronized(coreLock) { core?.config?.agentId }

    @JvmStatic
    val _currentIdleTimeoutMs: Long?
        get() = synchronized(coreLock) { core?.config?.idleTimeoutMs }

    @JvmStatic
    @JvmOverloads
    fun resolveRemoteConfig(
        enabled: Boolean,
        rules: AnalyticsCollectorRules? = null,
        captureQuery: Boolean? = null,
    ) {
        val c: Core?
        synchronized(coreLock) {
            pendingRemoteDecisionFlag = false
            c = core
            if (!enabled) {
                remoteDisabled = true
                preCoreBuffer.clear()
                // Under `coreLock` so a concurrent revoke wipes the disk only after pending writes land.
                core = null
                c?.emitter?.resolveRemoteConfig(false)
                c?.shutdown()
                return
            }
            remoteDisabled = false
        }
        c ?: return
        c.remoteRules = rules
        c.remoteCaptureQuery = captureQuery
        c.emitter.resolveRemoteConfig(true)
    }

    /** Applies remote rules without touching the buffer — used when the
     * pipeline is reconfigured on a new endpoint mid-flight.
     * For the coordinator — do not call directly. */
    @JvmStatic
    @JvmOverloads
    fun _applyRemoteRules(rules: AnalyticsCollectorRules, captureQuery: Boolean? = null) {
        val c = synchronized(coreLock) { core }
        c?.remoteRules = rules
        if (captureQuery != null) c?.remoteCaptureQuery = captureQuery
    }

    // MARK: - Deep-link attribution

    /** Captures an inbound deep link's UTM/click-id params; the next
     * `app_session_start` carries them. Fed automatically from Activity
     * intents when [AutoTracker] is installed. */
    @JvmStatic
    fun captureDeepLink(uri: Uri) {
        SessionAttribution.captureDeepLink(uri)
    }

    /** `initContext`/`updateContext` productContext — enriches the current
     * screen's context with the host-reported product (emits no event) and
     * remembers the product in the session catalog. */
    @JvmStatic
    @JvmOverloads
    fun updateProductContext(
        productCode: String?,
        productName: String? = null,
        productPrice: String? = null,
        productCurrency: String? = null,
        pageType: String? = null,
    ) {
        val c: Core?
        val collectingPermitted: Boolean
        synchronized(coreLock) {
            c = core
            collectingPermitted = if (c == null) pendingConsent != false else (c.started && !c.consent.isRevoked)
        }
        val code = Sanitizer.safeProductCode(productCode, 120)?.takeIf { it.isNotEmpty() } ?: return
        val item = AnalyticsDetailItem(
            productId = code,
            name = Sanitizer.boundedString(productName, 200),
            price = Sanitizer.parseNumber(productPrice),
            currency = Sanitizer.normalizeCurrency(productCurrency),
        )
        val ctx = AnalyticsScreenContext.Detail(item)
        if (collectingPermitted) {
            ProductCatalog.remember(ProductCatalog.Product(
                productId = code,
                name = item.name,
                price = item.price,
                currency = item.currency,
            ))
            synchronized(coreLock) { pendingProductContext = ctx }
        }
        if (c != null && c.started && !c.consent.isRevoked) {
            c.emitter.updateScreenContext(ctx)
        }
    }

    // MARK: - Widget identity

    /** Manual widget-identity override — wins over the chat SDK's persisted
     * keys until cleared. Normally unnecessary: the collector reads
     * `com.loopsai.chat.session` SharedPreferences automatically when the
     * chat SDK is installed. */
    @JvmStatic
    @JvmOverloads
    fun setWidgetIdentity(anonUserId: String, conversationId: String? = null) {
        val c = synchronized(coreLock) { core }
        c?.identityBridge?.setWidgetIdentity(anonUserId, conversationId)
    }

    // MARK: - Internals

    private fun itemsOf(props: JSONObject?): List<Map<String, Any?>>? {
        val arr = props?.optJSONArray("items") ?: return null
        return (0 until minOf(arr.length(), 20)).mapNotNull { i ->
            arr.optJSONObject(i)?.let { jsonToMap(it) }
        }
    }

    private fun jsonToMap(obj: JSONObject): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        for (k in obj.keys()) out[k] = obj.opt(k)
        return out
    }

    private fun deviceContext(app: Application, agentId: String): AnalyticsContext {
        var appVersion: String? = null
        try {
            appVersion = app.packageManager.getPackageInfo(app.packageName, 0).versionName
        } catch (_: PackageManager.NameNotFoundException) { }

        val cfg = app.resources.configuration
        val localeTag = if (Build.VERSION.SDK_INT >= 24) {
            cfg.locales.get(0)?.toLanguageTag()
        } else {
            @Suppress("DEPRECATION")
            cfg.locale?.toLanguageTag()
        }
        return AnalyticsContext(
            appVersion = appVersion,
            device = Build.MODEL,
            osVersion = Build.VERSION.RELEASE,
            locale = localeTag,
        )
    }
}
