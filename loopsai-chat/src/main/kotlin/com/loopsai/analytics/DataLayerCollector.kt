package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Native `window.dataLayer` counterpart — port of web `collectors/datalayer.ts`.
 *
 * Fed from three channels:
 * 1. `LoopsAnalyticsDispatcher` — the host app's canonical events
 *    (`DataLayerCollector.ingest(name, payload)`).
 * 2. `LoopsAIChatContext` signals — `updateProductContext` already enriches
 *    the active screen; this class also accepts GA4-shaped payloads.
 * 3. Firebase/AppMeasurement events — Android has no method swizzle; the host
 *    can forward its own `FirebaseAnalytics.logEvent` calls through
 *    `ingestFirebase` (opt-out: [autoHookFirebase]).
 *
 * Everything flows through the 3 s widget dedup + 10 s search dedup + 30-day
 * transaction dedup layers; the widget mirror (`zestEvent`) prevents
 * double counting.
 */
object DataLayerCollector {

    /** Android has no runtime Firebase swizzle — events only enter via a
     * host's explicit `ingestFirebase(...)` call, so this flag is just an
     * opt-out kill-switch for that manual forwarding and defaults to `true`
     * (`LoopsAnalyticsConfig.loopsAIAnalytics.autoHookFirebase`). */
    @Volatile
    var autoHookFirebase = true

    // MARK: - Channel 1: canonical/dispatcher event

    val NORMALIZED_EVENT_NAMES = setOf(
        "view_item", "view_item_list", "select_item", "listing_item_click",
        "add_to_cart", "remove_from_cart", "add_to_wishlist", "remove_from_wishlist",
        "begin_checkout", "purchase", "purchase_completed",
        "search", "view_search_results", "search_clicked", "search_submit", "search_results_update",
        "variant_change", "filter_apply", "filter_remove", "sort_change",
        "link_click", "product_questions_shown",
    )

    /** Feed channel of the event — dispatcher fan-out vs GA4 dataLayer vs
     * the Firebase hook. The same user action can arrive on two channels;
     * `Dedup.consumeHostEcho` swallows the second copy. */
    enum class IngestSource { DATALAYER, DISPATCHER, FIREBASE }

    @JvmOverloads
    fun ingest(
        name: String,
        payload: JSONObject,
        explicitPath: String? = null,
        source: IngestSource = IngestSource.DATALAYER,
    ) {
        // A core can exist but not be started yet (cold-start pending-decision
        // window with consent not yet resolved) — buffer there too, but an
        // explicitly denied/stopped core must drop, not buffer: a later
        // setConsent(true) must not replay pre-consent events.
        val core = LoopsAIAnalytics.coreSnapshot
        if (core == null) {
            LoopsAIAnalytics.bufferPreCoreIngest(name, payload, explicitPath)
            return
        }
        if (!core.started) {
            if (core.emitter.pendingRemoteDecision && !core.consent.isRevoked) {
                LoopsAIAnalytics.bufferPreCoreIngest(name, payload, explicitPath)
            }
            return
        }
        if (core.consent.isRevoked) return
        val canonical = canonicalName(name)
        val routePath = explicitPath ?: core.emitter.routeAttributionPath ?: "/"
        val pidKey = firstProductId(payload).orEmpty()

        val mappedByRules = core.remoteRules?.let {
            val engine = RulesEngine(it)
            engine.enrichPayload(
                payload, routePath,
                SessionAttribution.lastDeepLinkURL?.let { u ->
                    runCatching { android.net.Uri.parse(u) }.getOrNull() })
            // Canonicalize the mapped name only when it resolves to a known
            // funnel event — a rule targeting a custom `loops_ai_*` event
            // must keep its prefix or reports keyed to the configured name
            // miss those events.
            engine.matchDataLayerEvent(name)?.let { m ->
                canonicalName(m).takeIf { NORMALIZED_EVENT_NAMES.contains(it) } ?: m
            }
        }
        // A rules-mapped name that resolves to a known funnel event (e.g. a
        // merchant's `custom_add` -> `add_to_cart`) must still get cart
        // memory, dedup and ecommerce.items parsing, not the raw default
        // passthrough.
        val dispatchName = mappedByRules?.takeIf { NORMALIZED_EVENT_NAMES.contains(it) } ?: canonical

        when (dispatchName) {
            "view_item" -> {
                val item = detailItem(payload) ?: return
                if (!emitOnce(dispatchName, routePath, establishesScreen = true)) return
                if (!core.ifPermitted {
                        ProductCatalog.remember(listOf(jsonToMap(item.wireObject())))
                    }) return
                val ctx = AnalyticsScreenContext.Detail(item)
                core.emitter.updateScreenContext(ctx)
                core.emitter.screen(screenNameOf(routePath), routePath, ctx, fromDataLayer = true)
            }
            "view_item_list", "listing_item_click" -> {
                // The widget's own list ("loopsai") is not a host catalog screen.
                val listId = payload.optString("item_list_id")
                    .ifEmpty { payload.optJSONObject("ecommerce")?.optString("item_list_id").orEmpty() }
                if (listId == "loopsai") return
                if (dispatchName != "listing_item_click" && !emitOnce(dispatchName, routePath, establishesScreen = true)) return
                val items = listItems(payload)
                if (!core.ifPermitted { ProductCatalog.remember(itemsOf(payload)) }) return
                if (dispatchName == "listing_item_click") {
                    if (Dedup.consumeWidgetAction(dispatchName)) return
                    val props = commerceProps(payload).toMutableMap()
                    val pos = (payload.opt("position") as? Number)?.toInt()
                        ?: (payload.opt("index") as? Number)?.toInt()
                    pos?.let { props["position"] = it }
                    Sanitizer.safeCode(payload.opt("search_id") as? String, 80)
                        ?.let { props["search_id"] = it }
                    core.emitter.track(dispatchName, routePath, props, sanitize = false)
                    return
                }
                val term = searchTerm(payload)
                val ctx: AnalyticsScreenContext = if (term != null) {
                    AnalyticsScreenContext.Search(items, term.length, items.size.takeIf { it > 0 })
                } else {
                    AnalyticsScreenContext.Listing(items)
                }
                core.emitter.updateScreenContext(ctx)
                core.emitter.screen(screenNameOf(routePath), routePath, ctx, fromDataLayer = true)
            }
            "add_to_wishlist", "remove_from_wishlist", "variant_change",
            "filter_apply", "filter_remove", "sort_change",
            "product_questions_shown" -> {
                if (Dedup.consumeWidgetAction(dispatchName)) return
                if (Dedup.consumeNativeFallback(dispatchName, pidKey)) return
                if (source != IngestSource.DATALAYER &&
                    Dedup.consumeHostEcho(dispatchName, pidKey, source.name)) return
                if (dispatchName == "add_to_wishlist" || dispatchName == "remove_from_wishlist") {
                    Dedup.markDomFire(dispatchName, firstProductId(payload).orEmpty())
                }
                val props = commerceProps(payload).toMutableMap()
                for (k in listOf("item_variant", "variant", "filter_name", "filter_value", "sort_by", "question_source")) {
                    if (props[k] == null) {
                        Sanitizer.safeCode(payload.opt(k), 120)?.let { props[k] = it }
                    }
                }
                core.emitter.track(dispatchName, routePath, props, sanitize = false)
            }
            "search_submit" -> {
                val term = searchTerm(payload)
                val qlen = term?.length ?: (payload.opt("query_length") as? Number)?.toInt()
                if (Dedup.wasRecentSearchSubmit(qlen)) return
                val props = mutableMapOf<String, Any?>()
                qlen?.let { props["query_length"] = it }
                ((payload.opt("result_count") as? Number)?.toInt()
                    ?: (payload.opt("item_count") as? Number)?.toInt())
                    ?.let {
                        props["result_count"] = it
                        if (it == 0) props["zero_results"] = true
                    }
                Sanitizer.safeCode(payload.opt("search_id") as? String, 80)
                    ?.let { props["search_id"] = it }
                (payload.opt("response_ms") as? Number)?.toInt()?.takeIf { it >= 0 }
                    ?.let { props["response_ms"] = it }
                (payload.opt("api_ms") as? Number)?.toInt()?.takeIf { it >= 0 }
                    ?.let { props["api_ms"] = it }
                if (core.effectiveCaptureQuery) {
                    Sanitizer.safeCode(term, 100)?.let { props["query"] = it }
                }
                qlen?.let { Dedup.markSearchSubmit(it) }
                core.emitter.track("search_submit", routePath, props, sanitize = false)
            }
            "search_results_update" -> {
                val props = mutableMapOf<String, Any?>()
                Sanitizer.safeCode(payload.opt("search_id") as? String, 80)
                    ?.let { props["search_id"] = it }
                Sanitizer.safeCode(payload.opt("trigger") as? String, 40)
                    ?.let { props["trigger"] = it }
                ((payload.opt("result_count") as? Number)?.toInt()
                    ?: (payload.opt("item_count") as? Number)?.toInt())
                    ?.let {
                        props["result_count"] = it
                        if (it == 0) props["zero_results"] = true
                    }
                (payload.opt("response_ms") as? Number)?.toInt()?.takeIf { it >= 0 }
                    ?.let { props["response_ms"] = it }
                (payload.opt("api_ms") as? Number)?.toInt()?.takeIf { it >= 0 }
                    ?.let { props["api_ms"] = it }
                val items = listItems(payload)
                if (items.isNotEmpty()) {
                    props["items"] = JSONArray().apply { items.forEach { put(it.wireObject()) } }
                    ProductCatalog.remember(items.map { jsonToMap(it.wireObject()) })
                }
                core.emitter.track("search_results_update", routePath, props, sanitize = false)
            }
            "link_click" -> {
                val linkProps = classifyLinkPayload(payload) ?: return
                core.emitter.track("link_click", routePath, linkProps, sanitize = false)
            }
            "add_to_cart" -> {
                if (Dedup.consumeWidgetAction("add_to_cart")) return
                if (Dedup.consumeNativeFallback("add_to_cart", pidKey)) return
                if (source != IngestSource.DATALAYER &&
                    Dedup.consumeHostEcho("add_to_cart", pidKey, source.name)) return
                val lines = lineItems(payload)
                val detail = if (lines.isEmpty()) detailItem(payload) else null
                val fallbackPid = if (lines.isEmpty() && detail == null) firstProductId(payload) else null
                if (!core.ifPermitted { c ->
                        when {
                            lines.isNotEmpty() -> for (line in lines) {
                                Dedup.markDomFire("add_to_cart", line.productId)
                                val wire = jsonToMap(line.wireObject())
                                c.store.rememberCartItem(wire)
                                ProductCatalog.remember(listOf(wire))
                            }
                            detail != null -> {
                                Dedup.markDomFire("add_to_cart", detail.productId)
                                val wire = jsonToMap(detail.wireObject())
                                c.store.rememberCartItem(wire)
                                ProductCatalog.remember(listOf(wire))
                            }
                            fallbackPid != null -> {
                                Dedup.markDomFire("add_to_cart", fallbackPid)
                                c.store.rememberCartItem(mapOf("product_id" to fallbackPid))
                            }
                        }
                    }) return
                core.emitter.track("add_to_cart", routePath,
                    commerceProps(payload), sanitize = false)
            }
            "remove_from_cart" -> {
                if (Dedup.consumeWidgetAction("remove_from_cart")) return
                if (Dedup.consumeNativeFallback("remove_from_cart", pidKey)) return
                if (source != IngestSource.DATALAYER &&
                    Dedup.consumeHostEcho("remove_from_cart", pidKey, source.name)) return
                val lines = lineItems(payload)
                val fallbackPid = if (lines.isEmpty()) firstProductId(payload) else null
                if (!core.ifPermitted { c ->
                        if (lines.isNotEmpty()) {
                            for (line in lines) {
                                Dedup.markDomFire("remove_from_cart", line.productId)
                                c.store.forgetCartItem(line.productId)
                            }
                        } else if (fallbackPid != null) {
                            Dedup.markDomFire("remove_from_cart", fallbackPid)
                            c.store.forgetCartItem(fallbackPid)
                        }
                    }) return
                core.emitter.track("remove_from_cart", routePath,
                    commerceProps(payload), sanitize = false)
            }
            "begin_checkout" -> {
                if (Dedup.consumeWidgetAction("begin_checkout")) return
                if (source != IngestSource.DATALAYER &&
                    Dedup.consumeHostEcho("begin_checkout", pidKey, source.name)) return
                if (Dedup.consumeCheckoutEmission()) return
                core.emitter.track("begin_checkout", routePath,
                    commerceProps(payload), sanitize = false)
            }
            "purchase_completed" -> {
                if (Dedup.consumeWidgetAction("purchase_completed")) return
                val props = commerceProps(payload).toMutableMap()
                val rawTxPresent = payload.has("transaction_id") || payload.has("order_id") ||
                    (payload.optJSONObject("ecommerce")?.let {
                        it.has("transaction_id") || it.has("order_id") } ?: false)
                if (rawTxPresent && props["transaction_id"] == null) return
                // Validate before consuming the once-flag: an invalid
                // transaction id must not suppress a later valid purchase.
                if (Dedup.consumePurchaseEmission()) return
                // No route-keyed emitOnce here: the atomic visit-flag consume
                // is the single purchase dedup layer. A route-scoped counter
                // survives data-layer navigation while the visit flag resets,
                // so it could reject a purchase after the flag was already
                // claimed — blocking every later purchase this visit.
                props["client_observed"] = true
                core.emitter.track("purchase_completed", routePath,
                    props, sanitize = false)
            }
            else -> {
                val mapped = mappedByRules ?: return
                core.emitter.track(mapped, routePath,
                    jsonToMap(Sanitizer.sanitizeProperties(jsonToMap(payload))))
            }
        }
    }

    /** Channel 2: raw GA4-shaped payload — same gate as `ingest`. */
    fun ingestDataLayer(event: JSONObject) {
        val name = event.optString("event").ifEmpty { event.optString("name") }
        if (name.isEmpty()) return
        ingest(name, event)
    }

    // MARK: - Channel 3: Firebase/AppMeasurement feed (best-effort)

    fun ingestFirebase(name: String, parameters: JSONObject) {
        if (!autoHookFirebase || !GA4_EVENTS.contains(name)) return
        ingest(name, parameters, source = IngestSource.FIREBASE)
    }

    // MARK: - Screen-emission dedup (visit-scoped)

    private val emitCountLock = Any()
    private val screenEmitCount = mutableMapOf<String, Int>()
    private var lastScreenEstablishingRoute: String? = null
    /** True only for the first screen-emission of this name per visit — the
     * dispatcher AND the Firebase hook can both forward `view_item_list`,
     * and unlike line events they install screen context, so dedup uses a
     * hard once-counter rather than the product-keyed channel window.
     * A data-layer event that establishes a new route starts a fresh visit:
     * counters reset BEFORE the once-check so this event's own mark survives,
     * while same-route echoes of it still dedupe. */
    private fun emitOnce(
        name: String,
        routePath: String? = null,
        establishesScreen: Boolean = false,
    ): Boolean = synchronized(emitCountLock) {
        // Keyed per name+route: a purchase or commerce view carrying a
        // different attribution path must not clobber the active screen's
        // counters, and `get`/`?:` avoids the API24+ `getOrDefault` default
        // method (minSdk 21). Screen-establishing events additionally track
        // navigation: with automatic screens disabled the data layer IS the
        // navigation signal, so re-entering a previously visited route must
        // re-emit — its keys are invalidated when the establishing route
        // changes back, while same-screen echoes still dedupe.
        if (establishesScreen && routePath != null &&
            lastScreenEstablishingRoute != null && lastScreenEstablishingRoute != routePath) {
            screenEmitCount.keys.removeAll { it.endsWith("@$routePath") }
        }
        if (establishesScreen && routePath != null) lastScreenEstablishingRoute = routePath
        val key = if (routePath != null) "$name@$routePath" else name
        val n = screenEmitCount[key] ?: 0
        screenEmitCount[key] = n + 1
        n == 0
    }

    /** Visit boundary — a second `view_item_list` on a NEW screen is a
     * different listing and must re-emit. Also called on full teardown. */
    fun resetVisitScopedFlags() {
        synchronized(emitCountLock) {
            screenEmitCount.clear()
            lastScreenEstablishingRoute = null
        }
    }

    private val GA4_EVENTS = setOf(
        "view_item", "view_item_list", "select_item", "add_to_cart", "remove_from_cart",
        "add_to_wishlist", "begin_checkout", "purchase", "search", "view_search_results",
    )

    // MARK: - Mapping helpers

    private fun canonicalName(name: String): String {
        val n = name.removePrefix("loops_ai_")
        return when (n) {
            "purchase" -> "purchase_completed"
            "search", "view_search_results", "search_clicked" -> "search_submit"
            "select_item" -> "listing_item_click"
            else -> n
        }
    }

    private fun searchTerm(payload: JSONObject): String? =
        listOf("search_term", "query", "searchQuery")
            .firstNotNullOfOrNull { k -> payload.optString(k).takeIf { it.isNotEmpty() } }

    private fun itemsOf(payload: JSONObject): List<Map<String, Any?>> {
        val rawItems: JSONArray? = payload.optJSONArray("items")
            ?: payload.optJSONObject("ecommerce")?.optJSONArray("items")
        rawItems ?: return emptyList()
        return (0 until minOf(rawItems.length(), 20)).mapNotNull { i ->
            rawItems.optJSONObject(i)?.let { obj ->
                val out = mutableMapOf<String, Any?>()
                for (k in obj.keys()) out[k] = obj.opt(k)
                out
            }
        }
    }

    private fun firstItemDict(payload: JSONObject): JSONObject? =
        payload.optJSONObject("item")
            ?: payload.optJSONArray("items")?.optJSONObject(0)
            ?: payload.optJSONObject("ecommerce")?.optJSONArray("items")?.optJSONObject(0)

    private fun firstProductId(payload: JSONObject): String? {
        val dict = firstItemDict(payload) ?: payload
        return listOf("product_id", "item_id", "product_main_id", "sku")
            .firstNotNullOfOrNull { k -> dict.optString(k).takeIf { it.isNotEmpty() } }
    }

    private fun detailItem(payload: JSONObject): AnalyticsDetailItem? {
        val dict = firstItemDict(payload) ?: payload
        val pid = firstProductId(payload) ?: return null
        return AnalyticsDetailItem(
            productId = pid,
            itemId = dict.opt("item_id") as? String,
            productMainId = dict.opt("product_main_id") as? String,
            sku = dict.opt("sku") as? String,
            name = Sanitizer.boundedString(
                dict.optString("item_name").ifEmpty { dict.optString("name") }, 200),
            category = Sanitizer.boundedString(
                dict.optString("item_category").ifEmpty { dict.optString("category") }, 80),
            brand = Sanitizer.boundedString(
                dict.optString("item_brand").ifEmpty { dict.optString("brand") }, 80),
            variant = Sanitizer.boundedString(
                dict.optString("item_variant").ifEmpty { dict.optString("variant") }, 80),
            price = Sanitizer.parseNumber(dict.opt("price")),
            currency = Sanitizer.normalizeCurrency(
                dict.optString("currency").ifEmpty { payload.optString("currency") }),
        )
    }

    private fun listItems(payload: JSONObject): List<AnalyticsListItem> {
        val rawItems: JSONArray? = payload.optJSONArray("items")
            ?: payload.optJSONObject("ecommerce")?.optJSONArray("items")
        rawItems ?: return emptyList()
        return (0 until minOf(rawItems.length(), 20)).mapNotNull { i ->
            val dict = rawItems.optJSONObject(i) ?: return@mapNotNull null
            val pid = listOf("product_id", "item_id", "product_main_id", "sku")
                .firstNotNullOfOrNull { k -> dict.optString(k).takeIf { it.isNotEmpty() } }
                ?: return@mapNotNull null
            AnalyticsListItem(
                productId = pid,
                itemId = dict.opt("item_id") as? String,
                productMainId = dict.opt("product_main_id") as? String,
                sku = dict.opt("sku") as? String,
                name = Sanitizer.boundedString(
                    dict.optString("item_name").ifEmpty { dict.optString("name") }, 200),
                category = Sanitizer.boundedString(
                    dict.optString("item_category").ifEmpty { dict.optString("category") }, 80),
                brand = Sanitizer.boundedString(
                    dict.optString("item_brand").ifEmpty { dict.optString("brand") }, 80),
                variant = Sanitizer.boundedString(
                    dict.optString("item_variant").ifEmpty { dict.optString("variant") }, 80),
                price = Sanitizer.parseNumber(dict.opt("price")),
                position = (dict.opt("index") as? Number)?.toInt() ?: (i + 1),
            )
        }
    }

    private fun lineItems(payload: JSONObject): List<AnalyticsLineItem> {
        val rawItems: JSONArray? = payload.optJSONArray("items")
            ?: payload.optJSONObject("ecommerce")?.optJSONArray("items")
        rawItems ?: return emptyList()
        return (0 until minOf(rawItems.length(), 20)).mapNotNull { i ->
            val dict = rawItems.optJSONObject(i) ?: return@mapNotNull null
            val pid = listOf("product_id", "item_id", "product_main_id", "sku")
                .firstNotNullOfOrNull { k -> dict.optString(k).takeIf { it.isNotEmpty() } }
                ?: return@mapNotNull null
            AnalyticsLineItem(
                productId = pid,
                itemId = dict.opt("item_id") as? String,
                productMainId = dict.opt("product_main_id") as? String,
                sku = dict.opt("sku") as? String,
                name = Sanitizer.boundedString(
                    dict.optString("item_name").ifEmpty { dict.optString("name") }, 200),
                variant = Sanitizer.boundedString(
                    dict.optString("item_variant").ifEmpty { dict.optString("variant") }, 80),
                quantity = (dict.opt("quantity") as? Number)?.toInt() ?: 1,
                price = Sanitizer.parseNumber(dict.opt("price")),
                currency = Sanitizer.normalizeCurrency(
                    dict.optString("currency").ifEmpty { payload.optString("currency") }),
            )
        }
    }

    private fun commerceProps(payload: JSONObject): Map<String, Any?> {
        val props = mutableMapOf<String, Any?>()
        val ecom = payload.optJSONObject("ecommerce")
        val rawTx = payload.optString("transaction_id")
            .ifEmpty { payload.optString("order_id") }
            .ifEmpty { ecom?.optString("transaction_id").orEmpty() }
            .ifEmpty { ecom?.optString("order_id").orEmpty() }
        Sanitizer.normalizeTransactionId(rawTx)?.let { props["transaction_id"] = it }
        Sanitizer.parseNumber(
            payload.opt("value") ?: payload.opt("revenue") ?: payload.opt("total")
                ?: ecom?.opt("value") ?: ecom?.opt("revenue") ?: ecom?.opt("total")
        )?.let { props["value"] = it }
        Sanitizer.normalizeCurrency(
            payload.optString("currency").ifEmpty { ecom?.optString("currency").orEmpty() }
        )?.let { props["currency"] = it }
        val lines = lineItems(payload)
        if (lines.isNotEmpty()) {
            props["items"] = JSONArray().apply { lines.forEach { put(it.wireObject()) } }
            if (lines.size == 1 && props["transaction_id"] == null) {
                lines[0].safeProductId?.let { props["product_id"] = it }
            }
            val rawCount = (payload.optJSONArray("items")
                ?: ecom?.optJSONArray("items"))?.length() ?: 0
            val truncated = rawCount > 20 || payload.opt("items_truncated") == true
            if (truncated) {
                props["items_truncated"] = true
            } else if (props["value"] == null && lines.all { (it.price ?: -1.0) >= 0.0 }) {
                val sum = lines.sumOf { (it.price ?: 0.0) * maxOf(it.quantity ?: 1, 1) }
                props["value"] = kotlin.math.round(sum * 100.0) / 100.0
            }
        } else {
            detailItem(payload)?.let { item ->
                val wire = item.wireObject()
                val qty = ((payload.opt("quantity") as? Number)?.toInt())?.takeIf { it > 0 }
                qty?.let { wire.put("quantity", it) }
                props["items"] = JSONArray().put(wire)
                if (props["transaction_id"] == null) {
                    item.safeProductId?.let { props["product_id"] = it }
                }
                if (props["value"] == null) {
                    item.price?.takeIf { it >= 0.0 }?.let { price ->
                        props["value"] = kotlin.math.round(price * (qty ?: 1) * 100.0) / 100.0
                    }
                }
            }
        }
        return props
    }

    internal fun classifyLinkPayload(payload: JSONObject): Map<String, Any?>? {
        if ((payload.opt("link_type") as? String) == "contact") {
            return mapOf("link_type" to "contact")
        }
        val raw = listOf("link_target", "href", "url")
            .firstNotNullOfOrNull { k -> (payload.opt(k) as? String)?.takeIf { it.isNotEmpty() } }
            ?: return null
        return classifyLinkUrlString(raw)
    }

    internal fun classifyLinkUrlString(raw: String): Map<String, Any?>? {
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        if (lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            return mapOf("link_type" to "contact")
        }
        return try {
            val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val u = java.net.URI(candidate)
            val scheme = u.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = Sanitizer.safeCode(u.host, 80) ?: return null
            mapOf("link_type" to "external", "link_target" to host)
        } catch (_: Exception) {
            null
        }
    }

    private fun screenNameOf(path: String): String =
        path.split('/').lastOrNull { it.isNotEmpty() } ?: "root"

    private fun jsonToMap(obj: JSONObject): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        for (k in obj.keys()) out[k] = obj.opt(k)
        return out
    }
}
