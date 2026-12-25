package com.loopsai.chat

import android.content.Intent
import android.content.pm.PackageManager
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.webkit.PermissionRequest
import android.webkit.WebView
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import com.loopsai.chat.internal.LoopsAIBridgeProtocol
import com.loopsai.chat.internal.LoopsAIChatRegistry
import com.loopsai.chat.internal.LoopsChatEngine
import com.loopsai.chat.internal.LoopsChatPresentationState
import com.loopsai.chat.internal.LoopsChatWebViewPool
import com.loopsai.chat.internal.LoopsWebMediaHelper
import com.loopsai.chat.internal.LoopsWindowInsets
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The chat container fragment — the Android analogue of the iOS
 * `LoopsAIChatViewController`. It borrows a warm [LoopsChatEngine] (which owns the
 * WebView, bridge, session and analytics), exposes the same public methods, and
 * routes the same host callbacks.
 */
open class LoopsAIChatFragment : Fragment() {

    companion object {
        private const val STATE_INITIAL_SEARCH_CONSUMED = "loopsai_initial_search_consumed"
        private const val LEGACY_STATE_INITIAL_SEARCH_DISPATCHED = "loopsai_initial_search_dispatched"

        internal fun newInstance(
            config: LoopsAIChatConfig,
            listener: LoopsAIChatListener?,
            cartHandler: LoopsAICartHandler? = null
        ): LoopsAIChatFragment {
            val token = LoopsAIChatRegistry.register(config, listener, cartHandler)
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

    var cartHandler: LoopsAICartHandler? = null
        set(value) {
            val hadHandler = field != null
            val hasHandler = value != null
            field = value
            LoopsAIChatRegistry.setCartHandler(token, value)
            if (hadHandler != hasHandler && ::engine.isInitialized && engine.presenter === this && engine.isWebReady) {
                engine.bridge.sendInitConfig(engine.webView, hasCartHandler = hasHandler)
            }
        }

    /** Natively-owned anonymous session. */
    lateinit var sessionStore: LoopsSessionStore
        private set

    private var token: String? = null
    private var isOrphaned = false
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
    private var pendingProductQuestion: JSONObject? = null
    private var pendingEntryPoint: String? = null
    private var loadedEntryPointInUrl = false
    private var entryPointConsumed = false
    private var reportedWidgetVisible: Boolean? = null
    private var isNotifyingReady = false
    private var bootstrapInFlight = false
    private var latestWindowInsets: WindowInsetsCompat? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var pendingPermissionResources: List<String> = emptyList()

    val hasOpenWebOverlay: Boolean
        get() = ::engine.isInitialized && engine.webOverlayCount > 0

    private val mediaPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val request = pendingPermissionRequest
        val resources = pendingPermissionResources
        pendingPermissionRequest = null
        pendingPermissionResources = emptyList()
        if (request == null) return@registerForActivityResult
        val ctx = context
        val grantedMap = LoopsWebMediaHelper.requiredAndroidPermissions(resources).associateWith { permission ->
            results[permission] == true || (ctx != null && ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED)
        }
        val grantable = LoopsWebMediaHelper.grantableResources(resources, grantedMap)
        try {
            if (grantable.isNotEmpty()) {
                request.grant(grantable)
            } else {
                request.deny()
            }
        } catch (_: IllegalStateException) {
        }
    }

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val extracted = LoopsWebMediaHelper.extractPickerUris(result.resultCode, result.data)
        val ctx = context
        val safe = when {
            extracted == null -> null
            ctx == null -> null
            else -> LoopsWebMediaHelper.filterSafePickerUris(
                uris = extracted.toList(),
                hostPackageName = ctx.packageName,
                resolveProviderPackage = { authority ->
                    try {
                        ctx.packageManager.resolveContentProvider(authority, 0)?.packageName
                    } catch (_: Exception) {
                        null
                    }
                }
            )
        }
        if (::engine.isInitialized) {
            engine.deliverFileChooserResult(safe)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = requireArguments().getString(LoopsAIChatRegistry.ARG_TOKEN)
        val registeredConfig = LoopsAIChatRegistry.config(token)
        if (registeredConfig == null) {
            isOrphaned = true
            return
        }
        config = registeredConfig
        listener = listener ?: LoopsAIChatRegistry.listener(token)
        cartHandler = cartHandler ?: LoopsAIChatRegistry.cartHandler(token)
        startFreshOnNextLoad = config.startFresh
        entryPointConsumed = entryPointConsumed ||
            savedInstanceState?.getBoolean("loopsai_entry_point_consumed", false) == true
        pendingEntryPoint = if (entryPointConsumed) {
            null
        } else {
            savedInstanceState?.getString("loopsai_pending_entry_point") ?: config.normalizedEntryPoint
        }
        if (pendingSearch == null && pendingProductQuestion == null) {
            savedInstanceState?.getString("loopsai_pending_search_query")?.let {
                pendingSearch = it to savedInstanceState.getBoolean("loopsai_pending_search_products_only", true)
            }
        }
        if (savedInstanceState?.getBoolean(STATE_INITIAL_SEARCH_CONSUMED, false) == true ||
            savedInstanceState?.getBoolean(LEGACY_STATE_INITIAL_SEARCH_DISPATCHED, false) == true
        ) {
            presentationState.markInitialSearchConsumed()
        }
        if (pendingProductQuestion == null && pendingSearch == null) {
            pendingProductQuestion = if (savedInstanceState == null) {
                config.productQuestion
                    ?.bridgePayload(java.util.UUID.randomUUID().toString())
            } else {
                savedInstanceState
                    .getString("loopsai_pending_product_question")
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
            }
        }
        if (pendingProductQuestion != null) {
            presentationState.markInitialSearchConsumed()
        }
        if (pendingSearch != null) {
            pendingEntryPoint = null
            entryPointConsumed = true
            presentationState.markInitialSearchConsumed()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = if (isOrphaned) View(inflater.context) else inflater.inflate(R.layout.fragment_loopsai_chat, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (isOrphaned) {
            dismissOrphaned(view)
            return
        }

        progressBar = view.findViewById(R.id.progressBar)
        errorView = view.findViewById(R.id.errorView)
        closeButton = view.findViewById(R.id.closeButton)
        closeButtonDim = view.findViewById(R.id.closeButtonDim)

        applySystemInsets(view)

        acquireEngine()
        sessionStore = engine.sessionStore
        engine.presenter = this
        attachWebView(view as ViewGroup)

        pendingProductQuestion?.optString("intentId")
            ?.takeIf { it.isNotEmpty() && it == engine.lastProductQuestionAckId }
            ?.let { pendingProductQuestion = null }

        setupCloseButton()
        setupRetryButton(view)

        if (reusedWarmEngine && !config.startFresh && pendingProductQuestion == null) {
            // Warm path: the runtime is already loaded + ready — reattach with no
            // network, no reload, no JS re-execution. Instant reopen.
            resumeWarmEngine()
        } else {
            if (reusedWarmEngine) engine.isWebReady = false
            bootstrapSessionThenLoad()
        }
    }

    @Suppress("DEPRECATION")
    private fun dismissOrphaned(view: View) {
        val ownedToken = token ?: return
        view.post {
            if (!isAdded || isRemoving) return@post
            val fragmentManager = parentFragmentManager
            if (fragmentManager.isStateSaved) return@post
            val topEntry = fragmentManager.backStackEntryCount.takeIf { it > 0 }
                ?.let { fragmentManager.getBackStackEntryAt(it - 1) } ?: return@post
            if (topEntry.breadCrumbShortTitle?.toString() == ownedToken) {
                fragmentManager.popBackStack(topEntry.id, FragmentManager.POP_BACK_STACK_INCLUSIVE)
            }
        }
    }


    private fun applySystemInsets(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            latestWindowInsets = insets
            applyResolvedInsets(target, insets)
            WindowInsetsCompat.CONSUMED
        }
        view.addOnLayoutChangeListener { target, _, _, _, _, _, _, _, _ ->
            applyResolvedInsets(target, latestWindowInsets ?: ViewCompat.getRootWindowInsets(target))
        }
        if (view.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(view)
        } else {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    ViewCompat.requestApplyInsets(v)
                    v.removeOnAttachStateChangeListener(this)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }

    private fun applyResolvedInsets(view: View, insets: WindowInsetsCompat?) {
        val resolved = insets ?: return
        val bars = resolved.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val ime = resolved.getInsets(WindowInsetsCompat.Type.ime())
        val (leftOffset, topOffset) = LoopsWindowInsets.layoutOffsetInRoot(view)
        val padding = LoopsWindowInsets.computeOverlapPadding(
            leftOffset,
            topOffset,
            view.width,
            view.height,
            view.rootView?.width ?: 0,
            view.rootView?.height ?: 0,
            bars.left,
            bars.top,
            bars.right,
            bars.bottom,
            ime.bottom
        )
        if (view.paddingLeft != padding.left || view.paddingTop != padding.top ||
            view.paddingRight != padding.right || view.paddingBottom != padding.bottom
        ) {
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        }
    }

    private fun acquireEngine() {
        val key = config.webCacheKey
        val warm = if (config.keepAliveEnabled) LoopsChatWebViewPool.borrow(key) else null
        if (warm != null) {
            engine = warm
            engine.updateConfig(config)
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
        bootstrapInFlight = true
        val bootstrapper = LoopsSessionBootstrapper(config.baseUrl, sessionStore)
        bootstrapper.bootstrap(config.agentId) { outcome ->
            bootstrapInFlight = false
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
        cancelPendingReveal()
        val productQuestionOpen = pendingProductQuestion != null
        val fresh = startFreshOnNextLoad || productQuestionOpen
        startFreshOnNextLoad = false
        val includeInitialSearch = presentationState.shouldIncludeInitialSearchInUrl(
            initialSearchQuery = config.initialSearchQuery,
            hasPendingProductQuestion = productQuestionOpen,
            hasPendingSearch = pendingSearch != null
        )
        presentationState.beginLoad(includesInitialSearchInUrl = includeInitialSearch)
        errorView?.visibility = View.GONE
        progressBar?.visibility = View.VISIBLE
        engine.webView.animate().cancel()
        engine.webView.alpha = 0f
        closeButton?.animate()?.cancel()
        closeButton?.alpha = 0f
        closeButton?.visibility = View.GONE
        closeButtonDim?.alpha = 0f
        loadedEntryPointInUrl = pendingEntryPoint != null && !productQuestionOpen
        val url = config.chatUrl(
            anonUserId = sessionStore.anonUserId,
            conversationId = if (fresh) null else sessionStore.conversationId(config.agentId),
            fresh = fresh,
            openIntent = if (productQuestionOpen) "product_question" else pendingEntryPoint,
            includeInitialSearch = includeInitialSearch
        )
        engine.load(url)
    }

    private fun resumeWarmEngine() {
        cancelPendingReveal()
        presentationState.beginWarmResume()
        engine.bridge.sendInitConfig(engine.webView, hasCartHandler = cartHandler != null)
        if (pendingSearch == null) {
            presentationState.consumeInitialSearchForBridge(config.initialSearchQuery)?.let { initialQuery ->
                engine.bridge.send(
                    engine.webView,
                    LoopsAIBridgeProtocol.NativeAction.SEARCH_ESCALATION,
                    JSONObject().put("query", initialQuery).put("isOnlySearchProducts", config.initialSearchProductsOnly)
                )
            }
        }
        onEngineReady()
    }

    private val presentationState = LoopsChatPresentationState()
    private var pendingRevealRunnable: Runnable? = null

    private fun cancelPendingReveal() {
        val runnable = pendingRevealRunnable ?: return
        pendingRevealRunnable = null
        if (::engine.isInitialized) {
            engine.webView.removeCallbacks(runnable)
        }
    }

    private fun revealContent(expectedGeneration: Long = presentationState.loadGeneration) {
        if (!presentationState.tryReveal(expectedGeneration)) return
        cancelPendingReveal()
        progressBar?.visibility = View.GONE
        engine.webView.animate().cancel()
        engine.webView.animate().alpha(1f).setDuration(250).start()
        if (config.showCloseButton) {
            closeButton?.visibility = View.VISIBLE
            closeButton?.animate()?.cancel()
            closeButton?.animate()?.alpha(1f)?.setDuration(250)?.start()
        }
        onWebOverlayStateChanged()
    }

    internal fun onEngineLoadStarted() {
        reportedWidgetVisible = null
    }

    private fun markEntryActionDispatch() {
        if (isNotifyingReady) presentationState.markEntryActionDispatched()
    }

    private fun deferRevealAfterEntryAction(generation: Long) {
        val targetView = view ?: return
        cancelPendingReveal()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            engine.webView.postVisualStateCallback(
                System.nanoTime(),
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (isAdded && view === targetView) {
                            revealContent(generation)
                        }
                    }
                }
            )
        }
        val fallback = Runnable {
            pendingRevealRunnable = null
            if (isAdded && view === targetView) {
                revealContent(generation)
            }
        }
        pendingRevealRunnable = fallback
        engine.webView.postDelayed(fallback, 250)
    }

    internal fun onEngineReady() {
        val generation = presentationState.loadGeneration
        presentationState.onLoadSucceeded()
        var dispatched = false
        pendingSearch?.let { (query, productsOnly) ->
            pendingSearch = null
            pendingEntryPoint = null
            loadedEntryPointInUrl = false
            entryPointConsumed = true
            presentationState.markInitialSearchConsumed()
            engine.bridge.send(
                engine.webView,
                LoopsAIBridgeProtocol.NativeAction.SEARCH_ESCALATION,
                JSONObject().put("query", query).put("isOnlySearchProducts", productsOnly)
            )
            dispatched = true
        }
        pendingProductQuestion?.let { intent ->
            engine.bridge.send(
                engine.webView,
                LoopsAIBridgeProtocol.NativeAction.SEND_PRODUCT_QUESTION,
                intent
            )
        }
        isNotifyingReady = true
        try {
            listener?.onReady(this)
        } finally {
            isNotifyingReady = false
        }
        if (presentationState.consumeDispatchedEntryAction()) dispatched = true
        if (presentationState.loadGeneration != generation) return
        if (dispatched) {
            deferRevealAfterEntryAction(generation)
        } else {
            revealContent(generation)
        }
        if (engine.presenter === this && view != null && !isRemoving && activity?.isFinishing != true) {
            sendWidgetVisibility(!isHidden)
        }
    }

    internal fun onEnginePageVisible() {
        val generation = presentationState.loadGeneration
        presentationState.onLoadSucceeded()
        revealContent(generation)
    }

    internal fun onWebOverlayStateChanged() {
        val dimmed = config.showCloseButton && engine.webOverlayCount > 0 && closeButton?.visibility == View.VISIBLE
        closeButtonDim?.animate()?.alpha(if (dimmed) 1f else 0f)?.setDuration(200)?.start()
        closeButton?.contentDescription = getString(
            if (engine.webOverlayCount > 0) R.string.loopsai_chat_closes_panel else R.string.loopsai_chat_closes_chat
        )
    }

    internal fun onEngineLoadError(description: String) {
        presentationState.onLoadError()
        cancelPendingReveal()
        progressBar?.visibility = View.GONE
        errorView?.visibility = View.VISIBLE
        listener?.onError(this, LoopsError.Load(description))
    }

    // MARK: - Public API (native → web)

    fun updateContext(context: LoopsAIChatContext) {
        if (!::engine.isInitialized || !engine.isWebReady) return
        engine.bridge.sendUpdateContext(engine.webView, context)
    }

    fun sendMessage(message: String) {
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.SEND_USER_MESSAGE, JSONObject().put("message", message))
    }

    fun startVirtualTryOn(product: Map<String, String>) {
        markEntryActionDispatch()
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
        markEntryActionDispatch()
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
        markEntryActionDispatch()
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.SUGGEST_SIZE)
    }

    /**
     * Open the chat in AI search / escalation mode with a prefilled query.
     * @param productsOnly restrict to product search (no chat escalation).
     */
    @JvmOverloads
    fun openWithSearch(query: String, productsOnly: Boolean = true) {
        pendingProductQuestion = null
        pendingEntryPoint = null
        loadedEntryPointInUrl = false
        entryPointConsumed = true
        presentationState.markInitialSearchConsumed()
        if (!::engine.isInitialized || view == null || engine.presenter !== this || !engine.isWebReady) {
            pendingSearch = query to productsOnly
            return
        }
        markEntryActionDispatch()
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SEARCH_ESCALATION,
            JSONObject().put("query", query).put("isOnlySearchProducts", productsOnly)
        )
    }

    fun askProductQuestion(
        question: String,
        product: Map<String, String>,
        source: LoopsProductQuestionSource = LoopsProductQuestionSource.PRESET
    ) {
        val payload = LoopsProductQuestion(question, product, source)
            .bridgePayload(java.util.UUID.randomUUID().toString()) ?: return
        pendingProductQuestion = payload
        pendingSearch = null
        presentationState.markInitialSearchConsumed()
        if (!::engine.isInitialized || view == null || engine.presenter !== this) return
        sessionStore.setConversationId(null, config.agentId)
        engine.isWebReady = false
        if (!bootstrapInFlight) loadChat()
    }

    internal fun didReceiveProductQuestionStatus(payload: JSONObject) {
        val intentId = payload.optString("intentId")
        if (intentId.isNotEmpty() && intentId == pendingProductQuestion?.optString("intentId")) {
            pendingProductQuestion = null
        }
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
        if (isOrphaned) return
        pendingProductQuestion = null
        presentationState.markInitialSearchConsumed()
        sessionStore.setConversationId(null, config.agentId)
        com.loopsai.analytics.LoopsAIAnalytics.invalidateChatSession(config.agentId)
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
        // Global channel: the native collector and every warm runtime are
        // updated together.
        com.loopsai.chat.internal.LoopsAnalyticsCoordinator.applyConsent(granted)
        sendIfReady(
            LoopsAIBridgeProtocol.NativeAction.SET_ANALYTICS_CONSENT,
            JSONObject().put("granted", granted),
        )
    }

    private fun sendIfReady(action: LoopsAIBridgeProtocol.NativeAction, payload: JSONObject = JSONObject()) {
        if (!::engine.isInitialized || !engine.isWebReady) return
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
            if (!loadedEntryPointInUrl) {
                payload.put("openSource", pendingEntryPoint)
            }
            pendingEntryPoint = null
            loadedEntryPointInUrl = false
            entryPointConsumed = true
        }
        sendIfReady(LoopsAIBridgeProtocol.NativeAction.WIDGET_VISIBILITY, payload)
    }

    internal fun onCartRequest(request: LoopsCartRequest) {
        val handler = cartHandler
        if (handler == null) {
            engine.bridge.sendCartResult(
                engine.webView,
                LoopsCartResult.failure(request.requestId, LoopsCartReason.NOT_SUPPORTED),
                request.operation
            )
            return
        }
        val replied = AtomicBoolean(false)
        handler.onCartRequest(request) { result ->
            if (replied.compareAndSet(false, true)) {
                engine.bridge.sendCartResult(engine.webView, result, request.operation)
            }
        }
    }

    fun notifyCartUpdated(snapshot: LoopsCartSnapshot) {
        if (!::engine.isInitialized || !engine.isWebReady) return
        engine.bridge.sendCartUpdated(engine.webView, snapshot)
    }

    internal fun closeDefault() {
        activity?.onBackPressedDispatcher?.onBackPressed()
    }

    internal fun onWebPermissionRequest(request: PermissionRequest) {
        val supported = LoopsWebMediaHelper.filterSupportedMediaResources(request.resources)
        if (supported.isEmpty()) {
            request.deny()
            return
        }
        val ctx = context ?: run {
            request.deny()
            return
        }
        val required = LoopsWebMediaHelper.requiredAndroidPermissions(supported)
        val missing = required.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            request.grant(supported.toTypedArray())
            return
        }
        try {
            pendingPermissionRequest?.deny()
        } catch (_: Exception) {
        }
        pendingPermissionRequest = request
        pendingPermissionResources = supported
        mediaPermissionLauncher.launch(missing.toTypedArray())
    }

    internal fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams?
    ): Boolean {
        if (::engine.isInitialized) {
            engine.setPendingFilePathCallback(filePathCallback)
        }
        val (primaryMime, extraMimes) = LoopsWebMediaHelper.resolveMimeConfig(fileChooserParams?.acceptTypes)
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = primaryMime
            extraMimes?.let { putExtra(Intent.EXTRA_MIME_TYPES, it) }
            if (fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        return try {
            fileChooserLauncher.launch(Intent.createChooser(intent, null))
            true
        } catch (_: Exception) {
            if (::engine.isInitialized) {
                engine.cancelPendingFileChooser()
            }
            false
        }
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
        if (presentationState.initialSearchConsumed) {
            outState.putBoolean(STATE_INITIAL_SEARCH_CONSUMED, true)
        }
        pendingProductQuestion?.let {
            outState.putString("loopsai_pending_product_question", it.toString())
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
        try {
            pendingPermissionRequest?.deny()
        } catch (_: Exception) {
        }
        pendingPermissionRequest = null
        pendingPermissionResources = emptyList()
        if (::engine.isInitialized && activity?.isChangingConfigurations != true) {
            engine.cancelPendingFileChooser()
        }
        if (::engine.isInitialized && engine.presenter === this) {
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
        cancelPendingReveal()
        reportedWidgetVisible = null
        presentationState.onDestroyView()
        view?.let { ViewCompat.setOnApplyWindowInsetsListener(it, null) }
        latestWindowInsets = null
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
