package com.loopsai.analytics

/**
 * Public configuration for Loops AI Analytics.
 *
 * - `endpoint` is the ingest base URL (`https://ingest.loopsai.com`) — events
 *   go to `{endpoint}/v1/z/m`.
 * - `consentGiven` is the host CMP verdict at configure time; `false` keeps
 *   the pipeline inert (no ids persisted, no events emitted) until
 *   `LoopsAIAnalytics.setConsent(true)` or a later configure with `true`.
 * - `autoTrack*` toggles are read by `AutoTracker` at install time.
 */
data class LoopsAIAnalyticsConfig(
    val agentId: String,
    val endpoint: String,
    val consentGiven: Boolean,
    val idleTimeoutMs: Long = 30L * 60 * 1000,
    val captureQuery: Boolean = false,
    val autoTrackScreens: Boolean = true,
    val autoTrackTouches: Boolean = false,
)

/**
 * Host-side overrides carried on `LoopsAnalyticsConfig` — any field left null
 * falls back to the remote `zestConfig` decision / defaults. Mirrors the iOS
 * `LoopsAIAnalyticsOptions` name-for-name.
 */
data class LoopsAIAnalyticsOptions(
    val enabled: Boolean? = null,
    val endpoint: String? = null,
    val consentGiven: Boolean? = null,
    val captureQuery: Boolean? = null,
    val autoTrackScreens: Boolean? = null,
    val autoTrackTouches: Boolean? = null,
    /** Android has no runtime Firebase swizzle — this flag is only an
     * opt-out kill-switch for explicit `DataLayerCollector.ingestFirebase`
     * forwarding, so the effective default stays `true`. */
    val autoHookFirebase: Boolean? = null,
)
