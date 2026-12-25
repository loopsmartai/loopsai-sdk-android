package com.loopsai.analytics

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import org.json.JSONObject

/**
 * Zero-touch startup — `ContentProvider.onCreate` runs BEFORE
 * `Application.onCreate`; `context.applicationContext` is captured here.
 *
 * 1. `AutoTracker` activity lifecycle callbacks are installed — the host
 *    calls nothing and screen/touch/deep-link observation is ready.
 * 2. If `SharedPreferences` still holds `last_agent_id` + an enabled
 *    `remoteConfig_<agentId>` from a previous run, analytics starts
 *    immediately on cold start without waiting for the remote fetch
 *    (SWR — the coordinator applies the fresh config later).
 */
class AnalyticsInitProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return false
        appContext = app
        AnalyticsColdStart.restoreAutoTrackToggles(app)
        AutoTracker.install(app)
        AnalyticsColdStart.maybeStart(app)
        return true
    }

    companion object {
        /** App context captured before `Application.onCreate` — the
         * `:loopsai-chat` coordinator resolves context from here. Not meant
         * for host-app use. */
        @Volatile
        @JvmStatic
        var appContext: Application? = null
            private set
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ) = 0
}

/**
 * Cold-start decision — reads the persisted cache written by
 * `LoopsAnalyticsCoordinator`. Keys live under the analytics prefs
 * (`com.loopsai.analytics`).
 *
 * `public` but SDK-internal API: the `:loopsai-chat` module writes the same
 * cache.
 */
object AnalyticsColdStart {

    const val KEY_LAST_AGENT_ID = "last_agent_id"
    const val KEY_LAST_API_BASE = "last_api_base_url"
    const val KEY_CONSENT_GIVEN = "consent_given"
    const val KEY_LAST_CAPTURE_QUERY = "last_capture_query"
    const val KEY_AUTO_TRACK_SCREENS = "last_auto_track_screens"
    const val KEY_AUTO_TRACK_TOUCHES = "last_auto_track_touches"
    /** Explicit host CMP verdict — kept separate from `KEY_CONSENT_GIVEN`
     * (remote-derived) so a later auto-grant write can't resurrect a denial. */
    const val KEY_HOST_CONSENT = "host_consent_verdict"
    const val KEY_HOST_CONSENT_PRESENT = "host_consent_present"

    fun remoteConfigKey(agentId: String) = "remoteConfig_$agentId"

    /** Latest persisted host CMP verdict, or `null` when none was given. */
    fun persistedHostConsent(context: Context): Boolean? {
        val prefs = context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
        return if (prefs.getBoolean(KEY_HOST_CONSENT_PRESENT, false)) {
            prefs.getBoolean(KEY_HOST_CONSENT, false)
        } else null
    }

    fun cachedConfig(context: Context, agentId: String): AnalyticsCollectorConfig? {
        val prefs = context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(remoteConfigKey(agentId), null) ?: return null
        return runCatching { AnalyticsCollectorConfig.parse(JSONObject(raw)) }.getOrNull()
    }

    @JvmOverloads
    fun persist(
        context: Context,
        agentId: String,
        endpoint: String,
        consentGiven: Boolean,
        configJson: JSONObject?,
        captureQuery: Boolean? = null,
        autoTrackScreens: Boolean? = null,
        autoTrackTouches: Boolean? = null,
    ) {
        context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_AGENT_ID, agentId)
            .putString(KEY_LAST_API_BASE, endpoint)
            .putBoolean(KEY_CONSENT_GIVEN, consentGiven)
            .apply {
                if (captureQuery != null) putBoolean(KEY_LAST_CAPTURE_QUERY, captureQuery)
                if (autoTrackScreens != null) putBoolean(KEY_AUTO_TRACK_SCREENS, autoTrackScreens)
                if (autoTrackTouches != null) putBoolean(KEY_AUTO_TRACK_TOUCHES, autoTrackTouches)
                if (configJson != null) putString(remoteConfigKey(agentId), configJson.toString())
            }
            .apply()
    }

    fun updateConsent(context: Context, granted: Boolean) {
        context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CONSENT_GIVEN, granted)
            .putBoolean(KEY_HOST_CONSENT, granted)
            .putBoolean(KEY_HOST_CONSENT_PRESENT, true)
            .apply()
    }

    /** Host disabled analytics for `agentId` — the enabled cold-start cache
     * must not resurrect collection on the next launch before the host can
     * re-attach its disabled config. */
    fun markDisabled(context: Context, agentId: String) {
        val prefs = context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(remoteConfigKey(agentId), null)
        prefs.edit().apply {
            if (raw != null) {
                runCatching {
                    JSONObject(raw).put("enabled", false).toString()
                }.getOrNull()?.let { putString(remoteConfigKey(agentId), it) }
            }
            if (prefs.getString(KEY_LAST_AGENT_ID, null) == agentId) {
                remove(KEY_LAST_AGENT_ID)
            }
        }.apply()
    }

    /** Persisted host autoTrack overrides — applied before `AutoTracker`
     * install so a host that disabled automatic screens/touches never has
     * them collected in the pre-attach window, even when no cached config
     * exists for the cold-start configure path. */
    fun restoreAutoTrackToggles(context: Context) {
        val prefs = context.applicationContext
            .getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_AUTO_TRACK_SCREENS)) {
            AutoTracker.autoTrackScreens = prefs.getBoolean(KEY_AUTO_TRACK_SCREENS, true)
        }
        if (prefs.contains(KEY_AUTO_TRACK_TOUCHES)) {
            AutoTracker.autoTrackTouches = prefs.getBoolean(KEY_AUTO_TRACK_TOUCHES, false)
        }
    }

    fun maybeStart(app: Application) {
        val prefs = app.getSharedPreferences(IdentityStore.PREFS_NAME, Context.MODE_PRIVATE)
        val agentId = prefs.getString(KEY_LAST_AGENT_ID, null) ?: return
        val rawEndpoint = prefs.getString(KEY_LAST_API_BASE, null) ?: return
        if (!Sanitizer.isSafeId(agentId)) return
        val config = cachedConfig(app, agentId) ?: return
        if (!config.enabled) return

        val endpoint = migrateEndpoint(rawEndpoint)
        val captureQuery = if (prefs.contains(KEY_LAST_CAPTURE_QUERY)) {
            prefs.getBoolean(KEY_LAST_CAPTURE_QUERY, false)
        } else {
            config.captureQuery ?: false
        }
        val autoTrackScreens = if (prefs.contains(KEY_AUTO_TRACK_SCREENS)) {
            prefs.getBoolean(KEY_AUTO_TRACK_SCREENS, true)
        } else config.autoTrackScreens ?: true
        val autoTrackTouches = if (prefs.contains(KEY_AUTO_TRACK_TOUCHES)) {
            prefs.getBoolean(KEY_AUTO_TRACK_TOUCHES, false)
        } else config.autoTrackTouches ?: false
        DataLayerCollector.autoHookFirebase = config.autoHookFirebase ?: true

        val consent = if (prefs.getBoolean(KEY_HOST_CONSENT_PRESENT, false)) {
            prefs.getBoolean(KEY_HOST_CONSENT, false)
        } else {
            prefs.getBoolean(KEY_CONSENT_GIVEN, false)
        }
        LoopsAIAnalytics.configure(
            app,
            LoopsAIAnalyticsConfig(
                agentId = agentId,
                endpoint = endpoint,
                consentGiven = consent,
                idleTimeoutMs = config.idleTimeoutMs ?: 30L * 60 * 1000,
                captureQuery = captureQuery,
                autoTrackScreens = autoTrackScreens,
                autoTrackTouches = autoTrackTouches,
            )
        )
        LoopsAIAnalytics.resolveRemoteConfig(
            enabled = true,
            rules = AnalyticsCollectorRules(config),
            captureQuery = captureQuery,
        )
    }

    /** Chat-base URLs never hosted `/v1/z/m`; the ingest endpoints do.
     * Only Loops-hosted legacy chat bases are rewritten — a persisted
     * resolved collector URL (e.g. a host-supplied `test-*` override)
     * must round-trip unchanged. */
    internal fun migrateEndpoint(raw: String): String {
        val trimmed = raw.trimEnd('/')
        val host = runCatching { Uri.parse(trimmed).host.orEmpty() }.getOrDefault("")
        if (host.startsWith("ingest.")) return trimmed
        val loopsHosted = host == "loopsai.com" || host.endsWith(".loopsai.com")
        if (!loopsHosted) return trimmed
        return when {
            host.startsWith("chat.test.") || host.startsWith("test-") ->
                "https://ingest.test.loopsai.com"
            host.startsWith("chat.") -> trimmed.replaceFirst("chat.", "ingest.")
            else -> trimmed
        }
    }
}
