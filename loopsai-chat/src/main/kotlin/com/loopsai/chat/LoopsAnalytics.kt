package com.loopsai.chat

import com.loopsai.chat.internal.LoopsHttp

/**
 * A transport for canonical analytics events — the event schema shared with the
 * web runtime. Each adapter relabels/delivers to one target; the dispatcher
 * never knows the target.
 *
 * Mirror of the iOS `LoopsAnalyticsAdapter`. Implementations may run delivery off
 * the main thread, so they must be safe to share.
 */
interface LoopsAnalyticsAdapter {
    val id: String
    fun send(event: LoopsAnalyticsEvent)
}

/**
 * Fans a canonical event out to the always-on Loops sink plus an optional
 * per-agent customer adapter (mirrors the web dispatcher).
 * The sink is isolated: a customer adapter can never suppress it.
 *
 * Mirror of the iOS `LoopsAnalyticsDispatcher`. Public so a host can emit its
 * own native events (e.g. a commerce funnel) through the same pipeline the
 * bridge uses — every event also feeds `DataLayerCollector`, so the app
 * needs zero collector code for catalog/favorite/search to be picked up.
 */
class LoopsAnalyticsDispatcher(
    private val sink: LoopsAnalyticsAdapter?,
    private val customer: LoopsAnalyticsAdapter?
) {
    /**
     * Host-originated dispatch: fans out to the adapters AND the native
     * data-layer collector (`source: "app_android"`).
     */
    fun dispatch(event: LoopsAnalyticsEvent) {
        com.loopsai.analytics.DataLayerCollector.ingest(event.event, event.payload)
        sink?.send(event)
        customer?.send(event)
    }

    /**
     * Widget-originated dispatch (`trackEvent` bridge passthrough): adapters
     * only. The collector must not re-ingest widget events as fake host
     * events — they already arrive via `zestEvent` with `source: "widget"`.
     */
    internal fun dispatchFromWidget(event: LoopsAnalyticsEvent) {
        sink?.send(event)
        customer?.send(event)
    }
}

// MARK: - Built-in adapters

/**
 * Always-on sink → our backend ingest (Firestore via a `functions` endpoint).
 * Carries the canonical event unrelabelled.
 *
 * Mirror of the iOS `LoopsSinkAdapter`.
 */
class LoopsSinkAdapter(private val endpoint: String) : LoopsAnalyticsAdapter {
    override val id = "loops-sink"
    override fun send(event: LoopsAnalyticsEvent) {
        LoopsHttp.postFireAndForget(endpoint, event.payload.toString())
    }
}

/**
 * Generic POST of the canonical event to a customer webhook (Mode A, provider-
 * agnostic). For warehouses / CDPs that accept raw JSON.
 *
 * Mirror of the iOS `HttpWebhookAdapter`.
 */
class HttpWebhookAdapter(
    private val endpoint: String,
    private val headers: Map<String, String> = emptyMap()
) : LoopsAnalyticsAdapter {
    override val id = "http-webhook"
    override fun send(event: LoopsAnalyticsEvent) {
        LoopsHttp.postFireAndForget(endpoint, event.payload.toString(), headers)
    }
}

/**
 * Closure-backed adapter — the decoupling point for on-device provider SDKs
 * (Firebase `logEvent`, Mixpanel, Segment) **without the core SDK depending on
 * them**. The host wires its provider in the lambda:
 *
 * ```kotlin
 * BlockAnalyticsAdapter("firebase") { event ->
 *     firebaseAnalytics.logEvent(event.event, event.payload.toBundle())
 * }
 * ```
 *
 * Mirror of the iOS `BlockAnalyticsAdapter`.
 */
class BlockAnalyticsAdapter(
    override val id: String,
    private val handler: (LoopsAnalyticsEvent) -> Unit
) : LoopsAnalyticsAdapter {
    override fun send(event: LoopsAnalyticsEvent) = handler(event)
}

/**
 * Per-agent analytics configuration: which always-on sink and which customer
 * adapter to fan out to (selection happens server-side; the SDK is told the
 * resolved choice here — no per-customer native code).
 *
 * Mirror of the iOS `LoopsAnalyticsConfig`.
 */
data class LoopsAnalyticsConfig(
    /** Always-on Loops sink endpoint (`null` disables the sink — e.g. tests). */
    val loopsSinkEndpoint: String? = null,
    /** The customer destination, if any (webhook / provider via [BlockAnalyticsAdapter]). */
    val customerAdapter: LoopsAnalyticsAdapter? = null,

    /**
     * Loops AI Analytics host overrides — any field left `null` falls back to
     * the remote `zestConfig` decision (or the built-in ingest default).
     * `enabled: false` disables the native collector entirely.
     */
    val loopsAIAnalytics: com.loopsai.analytics.LoopsAIAnalyticsOptions? = null
) {
    internal fun makeDispatcher(): LoopsAnalyticsDispatcher {
        val sink = loopsSinkEndpoint?.let { LoopsSinkAdapter(it) }
        return LoopsAnalyticsDispatcher(sink = sink, customer = customerAdapter)
    }

    companion object {
        @JvmField
        val DEFAULT = LoopsAnalyticsConfig()
    }
}
