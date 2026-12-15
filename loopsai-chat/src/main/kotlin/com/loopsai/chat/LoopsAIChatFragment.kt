package com.loopsai.chat

import android.content.Intent
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.loopsai.chat.internal.LoopsAIBridgeProtocol
import com.loopsai.chat.internal.LoopsAIChatRegistry
import com.loopsai.chat.internal.LoopsChatEngine
import com.loopsai.chat.internal.LoopsChatWebViewPool
import org.json.JSONObject

/**
 * The chat container fragment — the Android analogue of the iOS
 * `LoopsAIChatViewController`. It borrows a warm [LoopsChatEngine] (which owns the
 * WebView, bridge, session and analytics), exposes the same public methods, and
 * routes the same host callbacks.
 */
open class LoopsAIChatFragment : Fragment() {

    companion object {
        internal fun newInstance(config: LoopsAIChatConfig, listener: LoopsAIChatListener?): LoopsAIChatFragment {
            val token = LoopsAIChatRegistry.register(config, listener)
            return forToken(token)
        }

        /** Build a fragment bound to an already-registered token (Activity host). */
        internal fun forToken(token: String): LoopsAIChatFragment = LoopsAIChatFragment().apply {
            arguments = Bundle().apply { putString(LoopsAIChatRegistry.ARG_TOKEN, token) }
        }
    }

    var listener: LoopsAIChatListener? = null
        set(value) {
            field = value
            LoopsAIChatRegistry.setListener(token, value)
        }

    /** Natively-owned anonymous session. */
    lateinit var sessionStore: LoopsSessionStore
        private set

    private var token: String? = null
    private lateinit var config: LoopsAIChatConfig
    private lateinit var engine: LoopsChatEngine
    private var reusedWarmEngine = false
    private var progressBar: ProgressBar? = null
    private var errorView: LinearLayout? = null
    private var closeButton: ImageButton? = null
    private var closeButtonDim: View? = null

    /** One-shot: when set, the next load starts a fresh conversation. */
    private var startFreshOnNextLoad = false

    private var pendingSearch: Pair<String, Boolean>? = null
    private var pendingEntryPoint: String? = null
    private var entryPointConsumed = false
    private var reportedWidgetVisible: Boolean? = null
    private var isNotifyingReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = requireArguments().getString(LoopsAIChatRegistry.ARG_TOKEN)
        config = LoopsAIChatRegistry.config(token)
            ?: throw IllegalStateException(
                "LoopsAIChatConfig not found — present the chat via LoopsAIChat (the config did not survive process death)."
            )
        listener = listener ?: LoopsAIChatRegistry.listener(token)
        startFreshOnNextLoad = config.startFresh
        entryPointConsumed = entryPointConsumed ||
            savedInstanceState?.getBoolean("loopsai_entry_point_consumed", false) == true
        pendingEntryPoint = if (entryPointConsumed) {
            null
        } else {
            savedInstanceState?.getString("loopsai_pending_entry_point") ?: config.normalizedEntryPoint
        }
        if (pendingSearch == null) {
            savedInstanceState?.getString("loopsai_pending_search_query")?.let {
                pendingSearch = it to savedInstanceState.getBoolean("loopsai_pending_search_products_only")
            }
        }
        if (pendingSearch != null) {
            pendingEntryPoint = null
            entryPointConsumed = true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_loopsai_chat, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        progressBar = view.findViewById(R.id.progressBar)
        errorView = view.findViewById(R.id.errorView)
        closeButton = view.findViewById(R.id.closeButton)
        closeButtonDim = view.findViewById(R.id.closeButtonDim)

        acquireEngine()
        sessionStore = engine.sessionStore
        engine.presenter = this
        attachWebView(view as ViewGroup)

        setupCloseButton()
        setupRetryButton(view)

        if (reusedWarmEngine && !config.startFresh) {
            // Warm path: the runtime is already loaded + ready — reattach with no
            // network, no reload, no JS re-execution. Instant reopen.
            resumeWarmEngine()
        } else {
            if (reusedWarmEngine) engine.isWebReady = false
            bootstrapSessionThenLoad()
        }
    }

    private fun acquireEngine() {
        val key = config.webCacheKey
        val warm = if (config.keepAliveEnabled) LoopsChatWebViewPool.borrow(key) else null
        if (warm != null) {
            engine = warm
            reusedWarmEngine = true
        } else {
            val webView = LoopsChatEngine.makeWebView(requireContext().applicationContext)
            engine = LoopsChatEngine(webView, config, LoopsSessionStore.create(requireContext()))
            engine.setup()
            reusedWarmEngine = false
            if (config.keepAliveEnabled) LoopsChatWebViewPool.store(key, engine)
        }
    }

    private fun attachWebView(container: ViewGroup) {
        val wv = engine.webView
        (wv.context as? MutableContextWrapper)?.baseContext = requireActivity()
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.addView(
            wv,
            0,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun setupCloseButton() {
        closeButton?.visibility = View.GONE
        closeButton?.setOnClickListener {
            if (engine.webOverlayCount > 0) closeOverlays() else listener?.onCloseRequested(this)
        }
        onWebOverlayStateChanged()
    }

    private fun setupRetryButton(view: View) {
        view.findViewById<View>(R.id.retryButton)?.setOnClickListener { loadChat() }
    }

    // MARK: - Session + load

    /**
     * Resolves the anon session natively, then loads the runtime
     * with `_lsuid` / `_lscid` injected. Falls back to the cached session (or none)
     * if bootstrap fails — the web runtime can still self-bootstrap.
     */
    private fun bootstrapSessionThenLoad() {
        val bootstrapper = LoopsSessionBootstrapper(config.baseUrl, sessionStore)
        bootstrapper.bootstrap(config.agentId) { outcome ->
            view?.post {
                if (!isAdded) return@post
                if (outcome is LoopsSessionBootstrapper.Outcome.Failure) {
                    listener?.onError(this, outcome.error)
                }
                loadChat()
            }
        }
    }

    private fun loadChat() {
        reportedWidgetVisible = null
        errorView?.visibility = View.GONE
        progressBar?.visibility = View.VISIBLE
        engine.webView.alpha = 0f
        closeButton?.alpha = 0f
        closeButton?.visibility = View.GONE
        closeButtonDim?.alpha = 0f
        // `startFreshOnNextLoad` is one-shot: consume it so a later reload (e.g.
        // retry) resumes normally once the new conversation has been persisted.
        val fresh = startFreshOnNextLoad
        startFreshOnNextLoad = false
        val url = config.chatUrl(
            anonUserId = sessionStore.anonUserId,
            conversationId = if (fresh) null else sessionStore.conversationId(config.agentId),
            fresh = fresh,
            entryPoint = pendingEntryPoint
        )
        engine.load(url)
    }

    private fun resumeWarmEngine() {
        // borrow() only hands out ready engines, so fire the ready path directly.
        onEngineReady()
    }

    private fun revealContent() {
        progressBar?.visibility = View.GONE
        engine.webView.animate().alpha(1f).setDuration(250).start()
        if (config.showCloseButton) {
            closeButton?.visibility = View.VISIBLE
            closeButton?.animate()?.alpha(1f)?.setDuration(250)?.start()
        }
        onWebOverlayStateChanged()
    }

    // MARK: - Engine callbacks (web → native, UI-facing)

    internal fun onEngineLoadStarted() {
        reportedWidgetVisible = null
    }

    internal fun onEngineReady() {
        revealContent()
        pendingSearch?.let { (query, productsOnly) ->
            pendingSearch = null
            pendingEntryPoint = null
            entryPointConsumed = true
            engine.bridge.send(
                engine.webView,
                LoopsAIBridgeProtocol.NativeAction.SEARCH_ESCALATION,
                JSONObject().put("query", query).put("isOnlySearchProducts", productsOnly)
            )
        }
        isNotifyingReady = true
        try {
            listener?.onReady(this)
        } finally {
            isNotifyingReady = false
        }
        if (engine.presenter === this && view != null && !isRemoving && activity?.isFinishing != true) {
            sendWidgetVisibility(!isHidden)
        }
    }

    internal fun onEnginePageVisible() {
        revealContent()
    }

    internal fun onWebOverlayStateChanged() {
        val dimmed = config.showCloseButton && engine.webOverlayCount > 0 && closeButton?.visibility == View.VISIBLE
        closeButtonDim?.animate()?.alpha(if (dimmed) 1f else 0f)?.setDuration(200)?.start()
        closeButton?.contentDescription = getString(
            if (engine.webOverlayCount > 0) R.string.loopsai_chat_closes_panel else R.string.loopsai_chat_closes_chat
        )
    }

    internal fun onEngineLoadError(description: String) {
        progressBar?.visibility = View.GONE
        errorView?.visibility = View.VISIBLE
        listener?.onError(this, LoopsError.Load(description))
    }

    // MARK: - Public API (native → web)

    fun updateContext(context: LoopsAIChatContext) {
        if (!engine.isWebReady) return
        engine.bridge.sendUpdateContext(engine.webView, context)
    }

    fun sendMessage(message: String) {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.SEND_USER_MESSAGE, JSONObject().put("message", message))
    }

    fun startVirtualTryOn(product: Map<String, String>) {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.START_VIRTUAL_TRY_ON, JSONObject().put("product", JSONObject(product)))
    }

    /** Try on the product currently quoted in the conversation. */
    fun startTryOnFromQuote() {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.START_TRY_ON_FROM_QUOTE)
    }

    /**
     * Quote a specific product in the conversation (`quoteProduct`):
     * the runtime shows that product as a card **above the input** so the user can
     * ask their own question about it. No message is sent. Pairs with
     * [clearProductQuote] and [startTryOnFromQuote].
     * @param product product context; must include `productCode` (or `code`).
     */
    fun quoteProduct(product: Map<String, String>) {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.QUOTE_PRODUCT, JSONObject().put("product", JSONObject(product)))
    }

    /**
     * Clear the active product quote (`clearProductQuote`). Pairs with
     * [LoopsAIChatListener.onProductQuoteChanged]: when your app dismisses its native
     * quote chip, call this so the web runtime drops the quote too.
     */
    fun clearProductQuote() {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.CLEAR_PRODUCT_QUOTE)
    }

    fun suggestSize() {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.SUGGEST_SIZE)
    }

    /**
     * Open the chat in AI search / escalation mode with a prefilled query.
     * @param productsOnly restrict to product search (no chat escalation).
     */
    fun openWithSearch(query: String, productsOnly: Boolean = false) {
        pendingEntryPoint = null
        entryPointConsumed = true
        if (!::engine.isInitialized || view == null || engine.presenter !== this || !engine.isWebReady) {
            pendingSearch = query to productsOnly
            return
        }
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SEARCH_ESCALATION,
            JSONObject().put("query", query).put("isOnlySearchProducts", productsOnly)
        )
    }

    /**
     * Sync a known customer into the conversation (`syncCustomerDetails`).
     * Use when your app already knows who the user is (e.g.
     * after login) so chat / size / recommendations are personalized.
     */
    fun syncCustomerDetails(customerId: String) {
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SYNC_CUSTOMER_DETAILS,
            JSONObject().put("customerId", customerId)
        )
    }

    /**
     * Match the chat typography to your app (`setWebsiteFont`).
     * @param fontFamily a CSS `font-family` value the web runtime applies.
     */
    fun setWebsiteFont(fontFamily: String) {
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SET_WEBSITE_FONT,
            JSONObject().put("fontFamily", fontFamily)
        )
    }

    /**
     * Close any open web overlay — size input, sidebars, drawers — without unloading
     * the WebView (`closeOverlays`). Wire this to a back gesture so a
     * system back closes the overlay first instead of tearing down the chat.
     */
    fun closeOverlays() {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.CLOSE_OVERLAYS)
    }

    /**
     * Start a brand-new conversation, discarding the resume pointer. Reloads the
     * runtime with `fresh=true` so no prior conversation is restored. The fresh
     * conversation is persisted back natively once the web runtime reports it
     * (`persistSession`), so a later relaunch resumes *it*.
     */
    fun startNewConversation() {
        sessionStore.setConversationId(null, config.agentId)
        startFreshOnNextLoad = true
        engine.isWebReady = false
        loadChat()
    }

    /**
     * Set the analytics consent state from your app's consent management platform
     * (`setAnalyticsConsent`). `true` lets analytics dispatch, `false`
     * denies it (stops every adapter, including the always-on Loops sink). Call this
     * whenever the user updates their consent; it is forward-compatible.
     * @param granted `true` to grant analytics consent, `false` to deny it.
     */
    fun setAnalyticsConsent(granted: Boolean) {
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SET_ANALYTICS_CONSENT,
            JSONObject().put("granted", granted)
        )
    }

    private fun sendIfReady(action: LoopsAIBridgeProtocol.NativeAction, payload: JSONObject = JSONObject()) {
        if (!engine.isWebReady) return
        engine.bridge.send(engine.webView, action, payload)
    }

    private fun sendWidgetVisibility(visible: Boolean) {
        if (!visible) {
            dispatchWidgetVisibility(false)
            return
        }
        val currentView = view ?: return
        currentView.post {
            if (
                view === currentView &&
                viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                !isNotifyingReady &&
                !isHidden &&
                !isRemoving &&
                activity?.isFinishing != true
            ) {
                dispatchWidgetVisibility(true)
            }
        }
    }

    private fun dispatchWidgetVisibility(visible: Boolean) {
        if (!::engine.isInitialized || view == null || engine.presenter !== this || !engine.isWebReady) return
        if (reportedWidgetVisible == visible) return
        reportedWidgetVisible = visible
        val payload = JSONObject().put("visible", visible)
        if (visible && pendingEntryPoint != null) {
            payload.put("openSource", pendingEntryPoint)
            pendingEntryPoint = null
            entryPointConsumed = true
        }
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.WIDGET_VISIBILITY, payload)
    }

    internal fun openExternalUrl(url: String) {
        val ctx = context ?: return
        val uri = Uri.parse(url)
        try {
            CustomTabsIntent.Builder().build().launchUrl(ctx, uri)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * On rotation / size change, tell the web runtime whether the layout is compact
     * (`mobileStateChange`). The initial state is seeded in the load
     * URL; this keeps the runtime in sync afterwards (hosts that handle config
     * changes themselves).
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.MOBILE_STATE_CHANGE,
            JSONObject().put("isMobile", newConfig.screenWidthDp < 600)
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("loopsai_entry_point_consumed", entryPointConsumed)
        pendingEntryPoint?.let { outState.putString("loopsai_pending_entry_point", it) }
        pendingSearch?.let { (query, productsOnly) ->
            outState.putString("loopsai_pending_search_query", query)
            outState.putBoolean("loopsai_pending_search_products_only", productsOnly)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (!isNotifyingReady && !isRemoving && activity?.isFinishing != true) {
            sendWidgetVisibility(!isHidden)
        }
    }

    override fun onStop() {
        if (activity?.isChangingConfigurations != true) {
            sendWidgetVisibility(false)
        }
        super.onStop()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (isNotifyingReady || isRemoving || activity?.isFinishing == true) return
        sendWidgetVisibility(!isHidden)
    }

    override fun onDestroyView() {
        if (engine.presenter === this) {
            // Cold mode disposes the engine outright. With keep-alive on, the engine
            // normally stays warm in the pool for an instant reopen — but if it was
            // superseded in the pool (e.g. a newer presentation of the same agent),
            // this fragment owns the only reference, so dispose it to avoid a leak.
            val shouldDispose = !config.keepAliveEnabled || !LoopsChatWebViewPool.isPooled(engine)
            val retiringEngine = engine
            if (shouldDispose) {
                if (engine.isWebReady) {
                    engine.bridge.send(
                        engine.webView,
                        LoopsAIBridgeProtocol.NativeAction.WIDGET_VISIBILITY,
                        JSONObject().put("visible", false),
                        onDelivered = { retiringEngine.teardown() }
                    )
                } else {
                    retiringEngine.teardown()
                }
            } else if (activity?.isChangingConfigurations != true) {
                sendWidgetVisibility(false)
            }
            (engine.webView.parent as? ViewGroup)?.removeView(engine.webView)
            // Revert to the application context so a warm engine never retains the
            // Activity (the next presentation swaps its own Activity back in).
            (engine.webView.context as? MutableContextWrapper)?.baseContext =
                requireContext().applicationContext
            engine.presenter = null
        }
        reportedWidgetVisible = null
        progressBar = null
        errorView = null
        closeButton = null
        closeButtonDim = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        // Release the registry entry only on a real teardown, not a config change.
        if (activity?.isChangingConfigurations != true) {
            LoopsAIChatRegistry.release(token)
        }
        super.onDestroy()
    }
}
