package com.loopsai.chat.internal

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.loopsai.analytics.AnalyticsColdStart
import com.loopsai.analytics.AnalyticsCollectorConfig
import com.loopsai.analytics.AnalyticsCollectorRules
import com.loopsai.analytics.AnalyticsInitProvider
import com.loopsai.analytics.AutoTracker
import com.loopsai.analytics.DataLayerCollector
import com.loopsai.analytics.LoopsAIAnalytics
import com.loopsai.analytics.LoopsAIAnalyticsConfig
import com.loopsai.chat.LoopsAIChatConfig
import org.json.JSONObject

/**
 * Chat SDK ↔ Loops AI Analytics coordinator — fetches `zestConfig` via
 * `/api/widget-config/{agentId}?platform=android`, auto-runs
 * `LoopsAIAnalytics.configure`, and applies consent/collector/auto-track
 * decisions from one place.
 *
 * `LoopsAIChatConfig.init` → `attach(config)`:
 * 1. `analytics.loopsAIAnalytics.enabled == false` → nothing happens.
 * 2. SWR: an enabled `remoteConfig_<agentId>` cache under the analytics
 *    prefs starts analytics immediately with (stale) rules.
 * 3. Otherwise `LoopsAIAnalytics.beginRemoteConfigDecision()` — the first
 *    events wait in the 50-entry buffer until the fetch or the 2 s timeout
 *    resolves the decision.
 * 4. On fetch, `resolveRemoteConfig(enabled, rules, captureQuery)` and the
 *    cache is persisted via `AnalyticsColdStart.persist` for the next cold
 *    start.
 *
 * Generation guard: every state-changing `attach`/disable call bumps
 * [generation]. Every piece of async work scheduled from that call (the
 * timeout, the HTTP completion) captures that generation and re-checks it
 * against the live value before touching the shared [LoopsAIAnalytics]
 * singleton. A stale callback from a superseded agent/config is therefore a
 * silent no-op everywhere, instead of each call site needing its own ad hoc
 * "is this still the active agent" guard.
 */
internal object LoopsAnalyticsCoordinator {

    private const val FETCH_TIMEOUT_MS = 2_000L
    private const val DEFAULT_IDLE_MS = 30L * 60 * 1000
    private const val DEFAULT_INGEST = "https://ingest.loopsai.com"
    private const val TEST_INGEST = "https://ingest.test.loopsai.com"

    private var generation = 0
    private var pendingTimeout: Runnable? = null

    /** The agent this coordinator is currently driving the singleton
     * [LoopsAIAnalytics] collector for — a second, disabled/switched agent's
     * callbacks must not shut down or reconfigure a still-active agent. */
    private var activeAgentId: String? = null

    internal val pendingAgentId: String?
        @Synchronized get() = activeAgentId

    /** Fingerprint of the last configuration actually applied for
     * [activeAgentId] — a later `attach` for the same agent with *different*
     * host overrides (e.g. an availability probe's defaults, then the real
     * chat config) must still take effect instead of being treated as a
     * no-op duplicate attach. */
    private var activeSignature: String? = null

    /** The last host CMP verdict from `applyConsent` — later `configure`
     * calls must not let remote `consent_mode: auto_grant` squash a revoke. */
    private var hostConsent: Boolean? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }

    private fun signatureOf(config: LoopsAIChatConfig): String {
        val o = config.analytics.loopsAIAnalytics
        return listOf(
            config.baseUrl, o?.enabled, o?.endpoint.orEmpty(), o?.consentGiven, o?.captureQuery,
            o?.autoTrackScreens, o?.autoTrackTouches, o?.autoHookFirebase,
        ).joinToString("|")
    }

    /** True while [generation] still matches the coordinator live value --
     * the one check every deferred callback below performs before mutating
     * the shared collector. Caller must hold the coordinator monitor. */
    private fun isCurrent(gen: Int, agentId: String): Boolean =
        generation == gen && activeAgentId == agentId

    // MARK: - attach

    @Synchronized
    fun attach(config: LoopsAIChatConfig) {
        val options = config.analytics.loopsAIAnalytics
        val agentId = config.agentId
        if (options?.enabled == false) {
            if (activeAgentId == null || activeAgentId == agentId) {
                pendingTimeout?.let { main.removeCallbacks(it) }
                pendingTimeout = null
                generation++
                activeAgentId = null
                activeSignature = null
                AnalyticsInitProvider.appContext?.let { AnalyticsColdStart.markDisabled(it, agentId) }
                LoopsAIAnalytics.resolveRemoteConfig(enabled = false)
            }
            return
        }
        val signature = signatureOf(config)
        // True no-op duplicate (an availability probe re-attach or a chat
        // init racing a cold-start probe for the same agent+config) — an
        // in-flight remote decision for the current generation stays valid.
        if (activeAgentId == agentId && activeSignature == signature &&
            (LoopsAIAnalytics._currentAgentId == agentId || pendingTimeout != null)) {
            return
        }
        pendingTimeout?.let { main.removeCallbacks(it) }
        pendingTimeout = null
        generation++
        val gen = generation
        activeAgentId = agentId
        activeSignature = signature

        options?.autoHookFirebase?.let { DataLayerCollector.autoHookFirebase = it }
        options?.autoTrackScreens?.let { AutoTracker.autoTrackScreens = it }
        options?.autoTrackTouches?.let { AutoTracker.autoTrackTouches = it }

        val app = AnalyticsInitProvider.appContext ?: return

        when (val cached = AnalyticsColdStart.cachedConfig(app, agentId)) {
            null -> beginPending(app, config, gen)
            else -> if (cached.enabled) {
                configureAnalytics(app, config, cached)
            } else {
                LoopsAIAnalytics.resolveRemoteConfig(enabled = false)
            }
        }

        fetchRemote(app, config, gen)
    }

    fun applyConsent(granted: Boolean) {
        synchronized(this) { hostConsent = granted }
        AnalyticsInitProvider.appContext?.let { AnalyticsColdStart.updateConsent(it, granted) }
        LoopsAIAnalytics.setConsent(granted)
        LoopsChatWebViewPool.broadcastAnalyticsConsent(granted)
    }

    // MARK: - Pending (pre-config buffer)

    private fun beginPending(app: Context, config: LoopsAIChatConfig, gen: Int) {
        val options = config.analytics.loopsAIAnalytics
        if (options?.enabled == true) {
            // Explicit host enable promises not to wait for the remote
            // decision: start immediately on host-supplied settings; rules/
            // capture_query/consent_mode still merge in via fetchRemote.
            configureAnalytics(app, config, null)
            return
        }
        LoopsAIAnalytics.beginRemoteConfigDecision()
        LoopsAIAnalytics.configure(
            app,
            LoopsAIAnalyticsConfig(
                agentId = config.agentId,
                endpoint = endpointOf(config, null),
                consentGiven = consentOf(config, null),
                idleTimeoutMs = DEFAULT_IDLE_MS,
                captureQuery = options?.captureQuery ?: false,
                autoTrackScreens = options?.autoTrackScreens ?: true,
                autoTrackTouches = options?.autoTrackTouches ?: false,
            )
        )
        val agentId = config.agentId
        val timeout = Runnable {
            synchronized(this) {
                if (!isCurrent(gen, agentId) || pendingTimeout == null) return@Runnable
                pendingTimeout = null
                LoopsAIAnalytics.resolveRemoteConfig(
                    enabled = config.analytics.loopsAIAnalytics?.enabled == true)
            }
        }
        pendingTimeout = timeout
        main.postDelayed(timeout, FETCH_TIMEOUT_MS)
    }

    // MARK: - Fetch + SWR

    private fun fetchRemote(app: Context, config: LoopsAIChatConfig, gen: Int) {
        val agentId = config.agentId
        val url = "${config.baseUrl.trimEnd('/')}/api/widget-config/$agentId?platform=android"
        LoopsHttp.get(url) { response ->
            val zestNode = response.body?.let {
                runCatching { JSONObject(it).optJSONObject("zestConfig") }.getOrNull()
            }
            val remote = zestNode?.let { AnalyticsCollectorConfig.parse(it) }
            synchronized(this) {
                if (!isCurrent(gen, agentId)) return@get
                pendingTimeout?.let { main.removeCallbacks(it) }
                pendingTimeout = null
                val effectiveRemote = remote ?: AnalyticsColdStart.cachedConfig(app, agentId)
                val enabled = enabledOf(config, effectiveRemote)
                if (enabled) {
                    configureAnalytics(app, config, effectiveRemote)
                } else {
                    LoopsAIAnalytics.resolveRemoteConfig(enabled = false)
                }
                if (remote != null && zestNode != null) {
                    val options = config.analytics.loopsAIAnalytics
                    AnalyticsColdStart.persist(
                        app, agentId,
                        endpoint = endpointOf(config, remote),
                        consentGiven = consentOf(config, remote),
                        configJson = zestNode,
                        captureQuery = options?.captureQuery ?: remote.captureQuery ?: false,
                        autoTrackScreens = autoTrackScreensOf(config, remote),
                        autoTrackTouches = autoTrackTouchesOf(config, remote),
                    )
                }
            }
        }
    }

    // MARK: - Analytics lifecycle

    private fun configureAnalytics(
        app: Context,
        config: LoopsAIChatConfig,
        remote: AnalyticsCollectorConfig?,
    ) {
        val options = config.analytics.loopsAIAnalytics
        val endpoint = endpointOf(config, remote)
        val idleMs = remote?.idleTimeoutMs ?: DEFAULT_IDLE_MS
        val consentGiven = consentOf(config, remote)
        val trackScreens = autoTrackScreensOf(config, remote)
        val trackTouches = autoTrackTouchesOf(config, remote)
        AutoTracker.autoTrackScreens = trackScreens
        AutoTracker.autoTrackTouches = trackTouches
        DataLayerCollector.autoHookFirebase = autoHookFirebaseOf(config, remote)
        if (endpoint != LoopsAIAnalytics._currentEndpoint ||
            config.agentId != LoopsAIAnalytics._currentAgentId ||
            idleMs != LoopsAIAnalytics._currentIdleTimeoutMs) {
            LoopsAIAnalytics.configure(
                app,
                LoopsAIAnalyticsConfig(
                    agentId = config.agentId,
                    endpoint = endpoint,
                    consentGiven = consentGiven,
                    idleTimeoutMs = idleMs,
                    captureQuery = options?.captureQuery ?: remote?.captureQuery ?: false,
                    autoTrackScreens = trackScreens,
                    autoTrackTouches = trackTouches,
                )
            )
            (app as? android.app.Application)?.let { AutoTracker.install(it) }
        }
        // Rules/capture_query land BEFORE consent starts draining the
        // pre-config buffer — events replayed on grant must already carry
        // the remote ruleset.
        remote?.let {
            LoopsAIAnalytics._applyRemoteRules(
                AnalyticsCollectorRules(it),
                captureQuery = options?.captureQuery ?: it.captureQuery,
            )
        }
        LoopsAIAnalytics.applyRemoteConsent(consentGiven)
        LoopsAIAnalytics.resolveRemoteConfig(
            enabled = true,
            rules = remote?.let { AnalyticsCollectorRules(it) },
            captureQuery = options?.captureQuery ?: remote?.captureQuery,
        )
    }

    /** Enable precedence: explicit host override → remote config →
     * fail-closed (no remote decision, no host opt-in → collector off). */
    internal fun enabledOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): Boolean =
        config.analytics.loopsAIAnalytics?.enabled ?: remote?.enabled ?: false

    /** Auto-track precedence: explicit host override → remote config →
     * opt-in default (screens on, touches off). */
    internal fun autoTrackScreensOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): Boolean =
        config.analytics.loopsAIAnalytics?.autoTrackScreens ?: remote?.autoTrackScreens ?: true

    internal fun autoTrackTouchesOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): Boolean =
        config.analytics.loopsAIAnalytics?.autoTrackTouches ?: remote?.autoTrackTouches ?: false

    private fun autoHookFirebaseOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): Boolean =
        config.analytics.loopsAIAnalytics?.autoHookFirebase ?: remote?.autoHookFirebase ?: true

    /**
     * Endpoint priority: explicit host override → remote `zestConfig.endpoint`
     * → the dedicated ingest host (`chat.*` bases never hosted `/v1/z/m`).
     */
    private fun endpointOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): String {
        config.analytics.loopsAIAnalytics?.endpoint?.takeIf { it.isNotEmpty() }?.let { return it }
        remote?.endpoint?.let { return it }
        val host = runCatching {
            android.net.Uri.parse(config.baseUrl.trimEnd('/')).host.orEmpty()
        }.getOrDefault("")
        return if (host.startsWith("chat.test.") || host.contains(".test.") || host.startsWith("test-")) TEST_INGEST else DEFAULT_INGEST
    }

    /// Consent precedence: the latest host CMP verdict (in-memory, then the
    /// persisted one — a denial must survive process restarts and cached/
    /// remote auto-grants), then the host's construction-time option, then
    /// remote `consent_mode` (absent/`auto_grant` grants; unknown remote
    /// fails closed rather than assuming a dashboard granted).
    private fun consentOf(config: LoopsAIChatConfig, remote: AnalyticsCollectorConfig?): Boolean =
        synchronized(this) { hostConsent }
            ?: AnalyticsInitProvider.appContext?.let { AnalyticsColdStart.persistedHostConsent(it) }
            ?: config.analytics.loopsAIAnalytics?.consentGiven
            ?: (remote != null && (remote.consentMode == null || remote.consentMode == "auto_grant"))
}
