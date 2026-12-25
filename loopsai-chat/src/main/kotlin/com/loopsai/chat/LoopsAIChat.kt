package com.loopsai.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.fragment.app.FragmentManager
import com.loopsai.chat.internal.LoopsAIChatRegistry
import com.loopsai.chat.internal.LoopsAnalyticsCoordinator
import com.loopsai.chat.internal.LoopsChatWebViewPool
import com.loopsai.chat.internal.LoopsHttp
import org.json.JSONObject

/**
 * Entry point for presenting the Loops AI chat experience.
 *
 * Mirror of the iOS `LoopsAIChat` enum:
 * - [openAsActivity] ≈ `present(from:config:style:delegate:)` (full-screen).
 * - [open] adds the chat fragment to a host container (sheet/embedded shells).
 * - [newFragment] hands back the fragment for manual transaction control.
 * For Jetpack Compose, use `LoopsAIChatView(config:)` instead.
 */
object LoopsAIChat {

    /** Present the chat full-screen in its own activity. */
    @JvmStatic
    @JvmOverloads
    fun openAsActivity(
        context: Context,
        config: LoopsAIChatConfig,
        listener: LoopsAIChatListener? = null,
        cartHandler: LoopsAICartHandler? = null
    ) {
        val token = LoopsAIChatRegistry.register(config, listener, cartHandler)
        LoopsAIChatActivity.start(context, token)
    }

    /** Create the chat fragment for the host to add to its own transaction. */
    @JvmStatic
    @JvmOverloads
    fun newFragment(
        config: LoopsAIChatConfig,
        listener: LoopsAIChatListener? = null,
        cartHandler: LoopsAICartHandler? = null
    ): LoopsAIChatFragment =
        LoopsAIChatFragment.newInstance(config, listener, cartHandler)

    /** Add the chat fragment to a container view (embedded / sheet shells). */
    @JvmStatic
    @JvmOverloads
    fun open(
        fragmentManager: FragmentManager,
        containerId: Int,
        config: LoopsAIChatConfig,
        listener: LoopsAIChatListener? = null,
        tag: String? = "loopsai_chat",
        cartHandler: LoopsAICartHandler? = null
    ): LoopsAIChatFragment {
        val fragment = newFragment(config, listener, cartHandler)
        @Suppress("DEPRECATION")
        fragmentManager.beginTransaction()
            .replace(containerId, fragment, tag)
            .setBreadCrumbShortTitle(fragment.requireArguments().getString(LoopsAIChatRegistry.ARG_TOKEN))
            .addToBackStack(tag)
            .commit()
        return fragment
    }

    /**
     * Query whether this Android SDK channel is **active** (server-controlled), so
     * you can show or hide your chat entry point without shipping an app update.
     * Reads the per-platform `androidEnabled` flag from the dashboard, falling back
     * to the web `embedEnabled` gate when the Android channel is unset.
     *
     * Fails **open** (`true`) on a network/parse error, matching the web behavior —
     * a transient blip should not hide a working chat. Runs off the main thread;
     * [completion] is delivered on the main thread.
     */
    @JvmStatic
    @JvmOverloads
    fun fetchAvailability(
        agentId: String,
        environment: LoopsEnvironment = LoopsEnvironment.Production,
        completion: (Boolean) -> Unit
    ) {
        // Zero-touch cold-start hook: availability checks happen on app
        // launch, and constructing `LoopsAIChatConfig` attaches the analytics
        // coordinator idempotently so tracking runs before the chat is opened.
        LoopsAIChatConfig(agentId = agentId, environment = environment)
        val url = "${environment.baseUrl.trimEnd('/')}/api/embed/$agentId/style"
        LoopsHttp.get(url) { response ->
            val available = if (response.error != null || response.body == null) {
                true
            } else {
                try {
                    val json = JSONObject(response.body)
                    if (!json.isNull("androidEnabled")) {
                        json.optBoolean("androidEnabled", true)
                    } else {
                        json.optBoolean("embedEnabled", true)
                    }
                } catch (_: Exception) {
                    true
                }
            }
            Handler(Looper.getMainLooper()).post { completion(available) }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun fetchProductQuestions(
        agentId: String,
        productCode: String? = null,
        productUrl: String? = null,
        locale: String? = null,
        environment: LoopsEnvironment = LoopsEnvironment.Production,
        completion: (LoopsProductQuestionsResult) -> Unit
    ) {
        val url = LoopsProductQuestionsEndpoint.buildUrl(agentId, productCode, productUrl, locale, environment)
        if (url == null) {
            Handler(Looper.getMainLooper()).post {
                completion(LoopsProductQuestionsResult(emptyList(), null))
            }
            return
        }
        LoopsHttp.get(url, timeoutMs = LoopsProductQuestionsEndpoint.REQUEST_TIMEOUT_MS) { response ->
            val result = LoopsProductQuestionsEndpoint.parse(response.status, response.body)
            Handler(Looper.getMainLooper()).post { completion(result) }
        }
    }

    /**
     * Host CMP consent — applied both to the native analytics collector
     * (`LoopsAIAnalytics.setConsent`) and to every open/warm chat runtime
     * (`setAnalyticsConsent`). `false` stops sends and wipes identities.
     */
    @JvmStatic
    fun setAnalyticsConsent(granted: Boolean) {
        LoopsAnalyticsCoordinator.applyConsent(granted)
    }

    /**
     * Read-only analytics identity/session snapshot for the host's own
     * backend calls (Search API and friends). `null` when the collector isn't
     * running or consent is revoked — never mints identity on its own.
     */
    @JvmStatic
    fun getAnalyticsClientContext(): com.loopsai.analytics.LoopsAIAnalyticsClientContext? =
        com.loopsai.analytics.LoopsAIAnalytics.getClientContext()

    /**
     * Drop every kept-alive chat runtime (the warm WebView pool). Call on logout /
     * account switch, or under memory pressure, so the next presentation cold-loads
     * fresh. The shared cookies / localStorage are unaffected — use [resetAllData]
     * for a full data wipe. Call on the main thread.
     */
    @JvmStatic
    fun clearWebCache() {
        LoopsChatWebViewPool.purgeAll()
    }

    /**
     * Erase **all** chat state in one shot — for a "reset" / logout / account
     * switch. This drops every warm runtime, clears the native anon session, and
     * removes the web runtime's persisted data (cookies, localStorage, IndexedDB,
     * HTTP cache). After this the next presentation cold-loads a brand-new
     * pseudonymous identity and conversation. Call on the main thread.
     *
     * @param context any context (the application context is used).
     * @param sessionStore the store to wipe (defaults to the SDK-owned store).
     * @param completion called once the web data has been cleared.
     */
    @JvmStatic
    @JvmOverloads
    fun resetAllData(
        context: Context,
        sessionStore: LoopsSessionStore = LoopsSessionStore.create(context),
        completion: (() -> Unit)? = null
    ) {
        LoopsChatWebViewPool.purgeAll()
        sessionStore.reset()
        com.loopsai.analytics.LoopsAIAnalytics.clearChatSessionIdentity()

        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        WebView(context.applicationContext).apply {
            clearCache(true)
            clearHistory()
            destroy()
        }
        completion?.invoke()
    }
}
