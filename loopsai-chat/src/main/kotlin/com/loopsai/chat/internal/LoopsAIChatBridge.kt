package com.loopsai.chat.internal

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.loopsai.chat.LoopsAIChatConfig
import com.loopsai.chat.LoopsAIChatContext
import com.loopsai.chat.LoopsCartOperation
import com.loopsai.chat.LoopsCartReason
import com.loopsai.chat.LoopsCartRequest
import com.loopsai.chat.LoopsCartResult
import com.loopsai.chat.LoopsCartSnapshot
import com.loopsai.chat.LoopsProductQuote
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native side of the `mode=sdk` bridge (native channel).
 *
 * Inbound: decodes the typed envelope, enforces the name allowlist, and routes to
 * the [BridgeHost] (origin allowlist + main-frame are enforced one layer up by
 * [WebMessageListenerBridge] / the navigation gate). Outbound: wraps native→web
 * actions in the same typed envelope.
 *
 * Mirror of the iOS `LoopsAIChatBridge`.
 */
internal class LoopsAIChatBridge(
    private var config: LoopsAIChatConfig,
    private val host: BridgeHost,
    private val webView: WebView? = null
) {

    fun updateConfig(config: LoopsAIChatConfig) {
        this.config = config
    }

    /**
     * The fragment implements this; the bridge stays transport-only. Mirrors the
     * iOS split where the bridge routes to `viewController` + `delegate`.
     */
    internal interface BridgeHost {
        fun onWebReady()
        fun onCloseRequested()
        fun onOpenUrlRequested(url: String)
        fun onMessageEvent(event: Map<String, Any?>)
        fun onTokenRefreshRequested(requestId: String?)
        fun onTrackEvent(payload: JSONObject)
        fun onResponding(isResponding: Boolean)
        fun onProductQuoteChanged(quote: LoopsProductQuote?)
        fun onConversationActive()
        fun onPersistSession(payload: JSONObject)
        fun onWebOverlayChanged(opened: Boolean)
        /** `zestEvent` bridge action — the widget analytics mirror (`source: "widget"`). */
        fun onWidgetAnalyticsEvent(payload: JSONObject)
        fun onCartRequest(request: LoopsCartRequest)
        fun onProductQuestionStatus(payload: JSONObject)
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    // MARK: - Inbound (web → native)

    /** Entry point for both transports (WebMessageListener + JS interface). */
    fun handleMessage(body: String) {
        val inbound = LoopsAIInboundMessage.parse(body) ?: return
        val action = LoopsAIBridgeProtocol.WebAction.from(inbound.name) ?: return // unknown → ignored
        mainHandler.post { dispatch(action, inbound) }
    }

    private fun dispatch(action: LoopsAIBridgeProtocol.WebAction, message: LoopsAIInboundMessage) {
        val payload = message.payload
        when (action) {
            LoopsAIBridgeProtocol.WebAction.READY ->
                host.onWebReady()

            LoopsAIBridgeProtocol.WebAction.CLOSE_CHAT ->
                host.onCloseRequested()

            LoopsAIBridgeProtocol.WebAction.OPEN_PRODUCT -> {
                feedProductCatalog(payload)
                host.onMessageEvent(mapOf("action" to action.raw, "payload" to payload))
            }

            LoopsAIBridgeProtocol.WebAction.OPEN_MODULE ->
                host.onMessageEvent(mapOf("action" to action.raw, "payload" to payload))

            LoopsAIBridgeProtocol.WebAction.OPEN_EXTERNAL_URL -> {
                feedProductCatalog(payload)
                val url = payload.optString("url")
                if (url.isNotEmpty()) host.onOpenUrlRequested(url)
            }

            LoopsAIBridgeProtocol.WebAction.REQUEST_TOKEN_REFRESH ->
                host.onTokenRefreshRequested(message.requestId)

            LoopsAIBridgeProtocol.WebAction.TRACK_EVENT ->
                host.onTrackEvent(payload)

            LoopsAIBridgeProtocol.WebAction.ANALYTICS_EVENT ->
                host.onWidgetAnalyticsEvent(payload)

            LoopsAIBridgeProtocol.WebAction.RESPONDING_STATE_CHANGE ->
                host.onResponding(payload.optBoolean("isResponding", false))

            LoopsAIBridgeProtocol.WebAction.PRODUCT_QUOTE_CHANGED ->
                host.onProductQuoteChanged(parseQuote(payload))

            LoopsAIBridgeProtocol.WebAction.CONVERSATION_ACTIVE ->
                host.onConversationActive()

            LoopsAIBridgeProtocol.WebAction.NEW_CHAT_STARTED ->
                host.onMessageEvent(mapOf("action" to action.raw))

            LoopsAIBridgeProtocol.WebAction.PERSIST_SESSION ->
                host.onPersistSession(payload)

            LoopsAIBridgeProtocol.WebAction.OVERLAY_OPEN,
            LoopsAIBridgeProtocol.WebAction.OVERLAY_CLOSED -> {
                host.onWebOverlayChanged(action == LoopsAIBridgeProtocol.WebAction.OVERLAY_OPEN)
                host.onMessageEvent(mapOf("action" to action.raw))
            }

            LoopsAIBridgeProtocol.WebAction.CART_REQUEST ->
                dispatchCartRequest(message)

            LoopsAIBridgeProtocol.WebAction.PRODUCT_QUESTION_STATUS ->
                host.onProductQuestionStatus(payload)
        }
    }

    private fun dispatchCartRequest(message: LoopsAIInboundMessage) {
        val payload = message.payload
        val requestId = message.requestId ?: payload.optString("requestId")
        val operationRaw = payload.optString("operation")
        val operation = if (operationRaw.isEmpty()) null else LoopsCartOperation.from(operationRaw)
        if (operation == null) {
            webView?.let {
                sendCartResult(
                    it,
                    LoopsCartResult.failure(requestId, LoopsCartReason.UNKNOWN_ERROR),
                    operationRaw.ifEmpty { null }
                )
            }
            return
        }
        val quantity = if (payload.has("quantity")) payload.optInt("quantity") else null
        host.onCartRequest(
            LoopsCartRequest(
                requestId = requestId,
                operation = operation,
                productCode = payload.optString("productCode").ifEmpty { null },
                quantity = quantity
            )
        )
    }

    private fun parseQuote(payload: JSONObject): LoopsProductQuote? {
        // A null/empty product clears the quote.
        val product = payload.optJSONObject("product") ?: return null
        val code = product.optString("code").ifEmpty { product.optString("productCode") }
        if (code.isEmpty()) return null
        return LoopsProductQuote(
            code = code,
            name = product.optString("name").ifEmpty { null },
            image = product.optString("image").ifEmpty { null },
            vtoEnabled = product.optBoolean("vtoEnabled", false)
        )
    }

    // MARK: - Outbound (native → web)

    fun send(
        webView: WebView,
        action: LoopsAIBridgeProtocol.NativeAction,
        payload: JSONObject = JSONObject(),
        requestId: String? = null,
        onDelivered: (() -> Unit)? = null
    ) {
        val envelope = JSONObject().apply {
            put("protocolVersion", LoopsAIBridgeProtocol.VERSION)
            put("type", LoopsAIBridgeProtocol.MESSAGE_TYPE)
            put("name", action.raw)
            put("payload", payload)
            requestId?.let { put("requestId", it) }
        }
        inject(webView, envelope, onDelivered)
    }

    fun sendInitConfig(webView: WebView, hasCartHandler: Boolean = false) {
        // Merge any explicit flow-mode flag overrides; absent flags keep the
        // server-resolved agent config.
        val cfg = JSONObject().apply { put("alwaysShowCloseButton", false) }
        if (config.showCloseButton) {
            cfg.put("headerActionSlotWidthPx", config.closeButtonSlotWidthDp.coerceAtLeast(0))
        }
        config.headerLayout?.let { layout ->
            cfg.put(
                "headerActions",
                JSONObject()
                    .put("left", JSONArray(layout.left.map { it.id }))
                    .put("right", JSONArray(layout.right.map { it.id }))
            )
        }
        val flags = config.features.payload()
        val keys = flags.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            cfg.put(key, flags.get(key))
        }
        // Preview overrides: load the runtime even when the web channel is inactive
        // (mirrors the web widget's designMode / developmentMode). Only sent when on.
        if (config.developmentMode) cfg.put("developmentMode", true)
        if (config.designMode) cfg.put("designMode", true)
        send(webView, LoopsAIBridgeProtocol.NativeAction.INIT_CONFIG, initConfigPayload(cfg, hasCartHandler))
    }

    fun sendCartResult(webView: WebView, result: LoopsCartResult, operation: LoopsCartOperation) {
        sendCartResult(webView, result, operation.raw)
    }

    fun sendCartResult(webView: WebView, result: LoopsCartResult, operationRaw: String?) {
        val payload = JSONObject()
            .put("requestId", result.requestId)
            .put("success", result.success)
        operationRaw?.let { payload.put("operation", it) }
        result.reason?.let { payload.put("reason", it.raw) }
        result.cart?.let { payload.put("cart", it.toJson()) }
        send(webView, LoopsAIBridgeProtocol.NativeAction.CART_RESULT, payload, requestId = result.requestId)
    }

    fun sendCartUpdated(webView: WebView, snapshot: LoopsCartSnapshot) {
        send(
            webView,
            LoopsAIBridgeProtocol.NativeAction.CART_UPDATED,
            JSONObject().put("cart", snapshot.toJson())
        )
    }

    internal fun initContextPayload(): JSONObject =
        config.initialContext?.toPayload() ?: JSONObject()

    fun sendInitContext(webView: WebView) {
        send(webView, LoopsAIBridgeProtocol.NativeAction.INIT_CONTEXT, initContextPayload())
        feedAnalyticsProductContext(config.initialContext)
    }

    fun sendUpdateContext(webView: WebView, context: LoopsAIChatContext) {
        send(webView, LoopsAIBridgeProtocol.NativeAction.UPDATE_CONTEXT, context.toPayload())
        feedAnalyticsProductContext(context)
    }

    /** Host-reported `productContext` → the active screen's analytics context. */
    private fun feedAnalyticsProductContext(context: LoopsAIChatContext?) {
        val product = context?.productContext ?: return
        com.loopsai.analytics.LoopsAIAnalytics.updateProductContext(
            productCode = product["productCode"],
            productName = product["productName"],
            productPrice = product["productPrice"],
            productCurrency = product["productCurrency"],
            pageType = product["pageType"],
        )
    }

    /** Product ids travelling through outbound actions enrich the session
     * product catalog (native touch resolver attribution). */
    private fun feedProductCatalog(payload: JSONObject) {
        val code = payload.optString("productCode")
            .ifEmpty { payload.optString("code") }
            .ifEmpty { payload.optString("product_id") }
        if (code.isEmpty()) return
        com.loopsai.analytics.LoopsAIAnalytics.updateProductContext(
            productCode = code,
            productName = payload.optString("name").ifEmpty { payload.optString("productName") },
            productPrice = payload.optString("price").ifEmpty { payload.optString("productPrice") },
            productCurrency = payload.optString("currency").ifEmpty { payload.optString("productCurrency") },
        )
    }

    private fun inject(webView: WebView, envelope: JSONObject, onDelivered: (() -> Unit)? = null) {
        // Deliver to the web runtime's window message listener (mode=sdk).
        val js = if (onDelivered == null) {
            "window.postMessage($envelope, '*');"
        } else {
            "window.dispatchEvent(new MessageEvent('message', {data: $envelope, origin: window.location.origin, source: window}));"
        }
        mainHandler.post { webView.evaluateJavascript(js) { onDelivered?.invoke() } }
    }
}

internal fun initConfigPayload(config: JSONObject, hasCartHandler: Boolean): JSONObject =
    JSONObject()
        .put("config", config)
        .put("hostCapabilities", if (hasCartHandler) JSONArray(listOf("cart")) else JSONArray())
