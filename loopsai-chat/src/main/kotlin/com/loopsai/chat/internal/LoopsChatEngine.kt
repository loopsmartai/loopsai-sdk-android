package com.loopsai.chat.internal

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Message
import android.net.Uri
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.loopsai.chat.BuildConfig
import com.loopsai.chat.LoopsAIChatConfig
import com.loopsai.chat.LoopsAIChatFragment
import com.loopsai.chat.LoopsCartReason
import com.loopsai.chat.LoopsCartRequest
import com.loopsai.chat.LoopsCartResult
import com.loopsai.chat.LoopsAnalyticsContext
import com.loopsai.chat.LoopsAnalyticsDispatcher
import com.loopsai.chat.LoopsAnalyticsEvent
import com.loopsai.chat.LoopsProductQuote
import com.loopsai.chat.LoopsSessionStore
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * A long-lived chat runtime: the [WebView] plus the bridge, session, analytics and
 * ready-state that belong to it. The engine — not the fragment — owns everything
 * durable, so the runtime keeps running in the background between presentations.
 * Reopening just re-parents this WebView; it is never torn down and re-fetched
 * while the app lives (unless keep-alive is off).
 *
 * Persistent web→native messages (`ready`, `persistSession`, `trackEvent`) are
 * handled here even when no fragment is attached, so nothing is dropped while the
 * chat is closed. UI-facing callbacks are forwarded to [presenter] (the currently
 * attached fragment) and simply skipped when the chat is closed.
 *
 * Mirror of the iOS `LoopsChatEngine`.
 */
internal class LoopsChatEngine(
    val webView: WebView,
    config: LoopsAIChatConfig,
    val sessionStore: LoopsSessionStore
) : LoopsAIChatBridge.BridgeHost {

    var config: LoopsAIChatConfig = config
        private set

    val bridge = LoopsAIChatBridge(config, this, webView)
    private var analyticsDispatcher: LoopsAnalyticsDispatcher = config.analytics.makeDispatcher()

    fun updateConfig(newConfig: LoopsAIChatConfig) {
        config = newConfig
        analyticsDispatcher = newConfig.analytics.makeDispatcher()
        bridge.updateConfig(newConfig)
    }

    var isWebReady = false
        set(value) {
            field = value
            if (!value) {
                didSendInit = false
                presenter?.onEngineLoadStarted()
            }
        }
    var lastProductQuestionAckId: String? = null
    private var didSendInit = false
    var loadedUrl: String? = null
    private var usesJsInterface = false

    private var presenterRef: WeakReference<LoopsAIChatFragment>? = null

    /**
     * The fragment currently presenting this engine. **Weak** so it auto-clears when
     * the fragment is destroyed — that is what makes the engine reliably available
     * for the next open.
     */
    var presenter: LoopsAIChatFragment?
        get() = presenterRef?.get()
        set(value) {
            presenterRef = value?.let { WeakReference(it) }
        }

    /** Reusable when nothing is presenting it. */
    val isAvailable: Boolean get() = presenter == null

    var webOverlayCount = 0
        private set

    @SuppressLint("SetJavaScriptEnabled")
    fun setup() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
        }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        // Origin allowlist enforced at attach time.
        if (WebMessageListenerBridge.isSupported()) {
            WebMessageListenerBridge.attach(webView, config.allowedHosts, config.allowedOriginRules, bridge)
            usesJsInterface = false
        } else {
            JavaScriptInterfaceBridge.attach(webView, bridge)
            usesJsInterface = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return true
                val host = url.host ?: return true
                if (config.allowedHosts.contains(host)) return false
                // Foreign link → surface to the host, else in-app browser.
                routeOutboundUrl(url.toString())
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                isWebReady = false
                resetWebOverlays()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // Visual readiness only — the bridge-level `ready` action drives init.
                presenter?.onEnginePageVisible()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    presenter?.onEngineLoadError(error?.description?.toString() ?: "web resource error")
                }
            }
        }

        // Grant microphone capture only to allowlisted origins; the host app still
        // needs RECORD_AUDIO. Origin-gated so it is safe regardless of which flows
        // the server enables.
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): android.graphics.Bitmap {
                return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            }
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val originHost = request.origin?.host
                    val allowed = originHost != null && config.allowedHosts.contains(originHost)
                    val fragment = presenter
                    if (!allowed || fragment == null) {
                        try {
                            request.deny()
                        } catch (_: Exception) {
                        }
                        return@post
                    }
                    fragment.onWebPermissionRequest(request)
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val callback = filePathCallback ?: return false
                return presenter?.onShowFileChooser(callback, fileChooserParams) ?: false
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // `target="_blank"` / `window.open` never reach shouldOverrideUrlLoading; a throwaway WebView captures the target URL and routes it out instead.
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val probe = WebView(view?.context ?: webView.context)
                probe.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        request?.url?.toString()?.let { routeOutboundUrl(it) }
                        probe.post { probe.destroy() }
                        return true
                    }
                }
                transport.webView = probe
                resultMsg.sendToTarget()
                return true
            }
        }

        LoopsChatWebViewPool.track(this)
    }

    private fun routeOutboundUrl(url: String) {
        val fragment = presenter ?: return
        val hostListener = fragment.listener
        if (hostListener != null) {
            hostListener.onOpenUrlRequested(fragment, url)
        } else {
            fragment.openExternalUrl(url)
        }
    }

    fun load(url: String) {
        isWebReady = false
        loadedUrl = url
        webView.loadUrl(url)
    }

    private val fileChooserCallbacks = LoopsFileChooserCallbackHolder()

    fun setPendingFilePathCallback(callback: ValueCallback<Array<Uri>>?) {
        fileChooserCallbacks.set(callback)
    }

    fun deliverFileChooserResult(uris: Array<Uri>?) {
        fileChooserCallbacks.deliver(uris)
    }

    fun cancelPendingFileChooser() {
        fileChooserCallbacks.cancel()
    }

    val hasPendingFileChooser: Boolean
        get() = fileChooserCallbacks.isPending

    fun teardown() {
        LoopsChatWebViewPool.untrack(this)
        cancelPendingFileChooser()
        if (usesJsInterface) JavaScriptInterfaceBridge.detach(webView)
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        presenter = null
    }

    // MARK: - BridgeHost (web → native)

    override fun onWebReady() {
        isWebReady = true
        if (!didSendInit) {
            didSendInit = true
            bridge.sendInitConfig(webView, hasCartHandler = presenter?.cartHandler != null)
            (LoopsChatWebViewPool.lastAnalyticsConsent
                ?: com.loopsai.analytics.AnalyticsColdStart.persistedHostConsent(webView.context)
                ?: config.analytics.loopsAIAnalytics?.consentGiven)?.let {
                bridge.send(webView, LoopsAIBridgeProtocol.NativeAction.SET_ANALYTICS_CONSENT,
                    JSONObject().put("granted", it))
            }
            bridge.sendInitContext(webView)
        }
        presenter?.onEngineReady()
    }

    override fun onTrackEvent(payload: JSONObject) {
        val context = LoopsAnalyticsContext.from(
            webView.context,
            locale = config.locale,
            anonUserId = sessionStore.anonUserId,
            conversationId = sessionStore.conversationId(config.agentId)
        )
        val event = LoopsAnalyticsEvent.from(payload, context) ?: return
        // Widget-sourced events only reach the host adapters — the native
        // data-layer collector must not re-ingest them as `app_android`
        // events (they already arrive via `zestEvent` as `source: "widget"`).
        analyticsDispatcher.dispatchFromWidget(event)
        presenter?.let { it.listener?.onAnalyticsEvent(it, event) }
    }

    override fun onWidgetAnalyticsEvent(payload: JSONObject) {
        // Widget analytics mirror: separate from `trackEvent` — this stream is
        // written into Loops AI Analytics directly with `source: "widget"`.
        // A second agent starting analytics does not stop this engine's
        // webview from staying warm and still posting events — only forward
        // when this engine's agent is the active one.
        val activeAgent = com.loopsai.analytics.LoopsAIAnalytics._currentAgentId
            ?: LoopsAnalyticsCoordinator.pendingAgentId
        if (config.agentId != activeAgent) return
        com.loopsai.analytics.LoopsAIAnalytics.handleWidgetBridgeEvent(payload)
    }

    override fun onPersistSession(payload: JSONObject) {
        sessionStore.applyPersistSession(payload)
    }

    override fun onCloseRequested() {
        val fragment = presenter ?: return
        val hostListener = fragment.listener
        if (hostListener != null) {
            hostListener.onCloseRequested(fragment)
        } else {
            fragment.closeDefault()
        }
    }

    override fun onOpenUrlRequested(url: String) {
        routeOutboundUrl(url)
    }

    override fun onMessageEvent(event: Map<String, Any?>) {
        presenter?.let { it.listener?.onMessageEvent(it, event) }
    }

    override fun onTokenRefreshRequested(requestId: String?) {
        // Reserved for an optional auth provider.
    }

    override fun onResponding(isResponding: Boolean) {
        presenter?.let { it.listener?.onResponding(it, isResponding) }
    }

    override fun onProductQuoteChanged(quote: LoopsProductQuote?) {
        presenter?.let { it.listener?.onProductQuoteChanged(it, quote) }
    }

    override fun onConversationActive() {
        com.loopsai.analytics.LoopsAIAnalytics.markChatSessionActive(
            config.agentId, null, null)
        presenter?.let { it.listener?.onConversationActive(it) }
    }

    override fun onCartRequest(request: LoopsCartRequest) {
        val fragment = presenter
        if (fragment == null) {
            bridge.sendCartResult(
                webView,
                LoopsCartResult.failure(request.requestId, LoopsCartReason.NOT_SUPPORTED),
                request.operation
            )
            return
        }
        fragment.onCartRequest(request)
    }

    override fun onProductQuestionStatus(payload: JSONObject) {
        payload.optString("intentId").takeIf { it.isNotEmpty() }
            ?.let { lastProductQuestionAckId = it }
        presenter?.didReceiveProductQuestionStatus(payload)
    }

    override fun onWebOverlayChanged(opened: Boolean) {
        webOverlayCount = (webOverlayCount + if (opened) 1 else -1).coerceAtLeast(0)
        presenter?.onWebOverlayStateChanged()
    }

    fun resetWebOverlays() {
        webOverlayCount = 0
        presenter?.onWebOverlayStateChanged()
    }

    companion object {
        /**
         * Build the reusable WebView on a [MutableContextWrapper] over the
         * application context. While presented, the fragment swaps the base to its
         * Activity (so native dropdowns / dialogs resolve a themed Activity context);
         * while warm, it reverts to the application context so the engine can outlive
         * any single Activity without leaking it.
         */
        fun makeWebView(appContext: Context): WebView = WebView(MutableContextWrapper(appContext))
    }
}
