package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Device/app facts the web gets from UA/headers; native sends explicitly.
 * `{app_version, device, os_version, locale}` — attached to every event.
 */
internal class AnalyticsContext(
    var appVersion: String? = null,
    var device: String? = null,
    var osVersion: String? = null,
    var locale: String? = null,
) {
    internal fun wireObject(): JSONObject = Sanitizer.compactObject(JSONObject()
        .put("app_version", appVersion)
        .put("device", device)
        .put("os_version", osVersion)
        .put("locale", locale))
}

// MARK: - Item shapes (mirror web types.ts)

/** Visible product on a listing/search surface. */
class AnalyticsListItem(
    var productId: String = "",
    var itemId: String? = null,
    var productMainId: String? = null,
    var sku: String? = null,
    var name: String? = null,
    var category: String? = null,
    var brand: String? = null,
    var variant: String? = null,
    var position: Int? = null,
    var price: Double? = null,
    var currency: String? = null,
) {
    internal fun wireObject(): JSONObject = Sanitizer.compactObject(JSONObject()
        .put("product_id", Sanitizer.safeProductCode(productId, 120))
        .put("item_id", Sanitizer.safeProductCode(itemId, 120))
        .put("product_main_id", Sanitizer.safeProductCode(productMainId, 120))
        .put("sku", Sanitizer.safeProductCode(sku, 120))
        .put("name", Sanitizer.safeText(name, 200))
        .put("category", Sanitizer.safeText(category, 80))
        .put("brand", Sanitizer.safeText(brand, 80))
        .put("variant", Sanitizer.safeText(variant, 80))
        .put("position", position)
        .put("price", price)
        .put("currency", Sanitizer.normalizeCurrency(currency)))
}

/** Product on a detail screen. */
class AnalyticsDetailItem(
    var productId: String = "",
    var itemId: String? = null,
    var productMainId: String? = null,
    var sku: String? = null,
    var name: String? = null,
    var category: String? = null,
    var brand: String? = null,
    var variant: String? = null,
    var price: Double? = null,
    var currency: String? = null,
) {
    internal fun wireObject(): JSONObject = Sanitizer.compactObject(JSONObject()
        .put("product_id", Sanitizer.safeProductCode(productId, 120))
        .put("item_id", Sanitizer.safeProductCode(itemId, 120))
        .put("product_main_id", Sanitizer.safeProductCode(productMainId, 120))
        .put("sku", Sanitizer.safeProductCode(sku, 120))
        .put("name", Sanitizer.safeText(name, 200))
        .put("category", Sanitizer.safeText(category, 80))
        .put("brand", Sanitizer.safeText(brand, 80))
        .put("variant", Sanitizer.safeText(variant, 80))
        .put("price", price)
        .put("currency", Sanitizer.normalizeCurrency(currency)))

    /** The best validated identifier for this item (`safeProductCode`
     * parity) — never the raw unsanitized field. */
    val safeProductId: String?
        get() = Sanitizer.safeProductCode(productMainId, 120)
            ?: Sanitizer.safeProductCode(itemId, 120)
            ?: Sanitizer.safeProductCode(productId, 120)
}

/** Cart / checkout / purchase line — `quantity` always on the wire. */
class AnalyticsLineItem(
    var productId: String = "",
    var itemId: String? = null,
    var productMainId: String? = null,
    var sku: String? = null,
    var name: String? = null,
    var category: String? = null,
    var brand: String? = null,
    var variant: String? = null,
    var quantity: Int = 1,
    var price: Double? = null,
    var currency: String? = null,
) {
    internal fun wireObject(): JSONObject = Sanitizer.compactObject(JSONObject()
        .put("product_id", Sanitizer.safeProductCode(productId, 120))
        .put("quantity", quantity)
        .put("item_id", Sanitizer.safeProductCode(itemId, 120))
        .put("product_main_id", Sanitizer.safeProductCode(productMainId, 120))
        .put("sku", Sanitizer.safeProductCode(sku, 120))
        .put("name", Sanitizer.safeText(name, 200))
        .put("category", Sanitizer.safeText(category, 80))
        .put("brand", Sanitizer.safeText(brand, 80))
        .put("variant", Sanitizer.safeText(variant, 80))
        .put("price", price)
        .put("currency", Sanitizer.normalizeCurrency(currency)))

    /** The best validated identifier for this line (`safeProductCode`
     * parity) — never the raw unsanitized field. */
    val safeProductId: String?
        get() = Sanitizer.safeProductCode(productMainId, 120)
            ?: Sanitizer.safeProductCode(itemId, 120)
            ?: Sanitizer.safeProductCode(productId, 120)
}

// MARK: - Screen context (screen_view.properties.screen_context)

/** Compact per-screen payload — mirrors web `page_context` kinds. */
sealed class AnalyticsScreenContext {
    class Listing(
        val items: List<AnalyticsListItem>,
        val category: String? = null,
        val resultCount: Int? = null,
    ) : AnalyticsScreenContext()

    class Detail(val item: AnalyticsDetailItem?) : AnalyticsScreenContext()

    class Cart(
        val items: List<AnalyticsLineItem>,
        val cartTotal: Double? = null,
        val currency: String? = null,
    ) : AnalyticsScreenContext()

    class Checkout(
        val items: List<AnalyticsLineItem>,
        val cartTotal: Double? = null,
        val currency: String? = null,
    ) : AnalyticsScreenContext()

    class Search(
        val items: List<AnalyticsListItem>,
        val queryLength: Int? = null,
        val resultCount: Int? = null,
    ) : AnalyticsScreenContext()

    internal fun wireObject(): JSONObject = Sanitizer.compactObject(when (this) {
        is Listing -> JSONObject()
            .put("kind", "listing")
            .put("items", JSONArray().apply { items.take(20).forEach { put(it.wireObject()) } })
            .put("category", Sanitizer.safeText(category, 80))
            .put("result_count", resultCount)
        is Detail -> JSONObject()
            .put("kind", "detail")
            .put("item", item?.wireObject())
        is Cart -> JSONObject()
            .put("kind", "cart")
            .put("items", JSONArray().apply { items.take(20).forEach { put(it.wireObject()) } })
            .put("cart_total", cartTotal)
            .put("currency", Sanitizer.normalizeCurrency(currency))
        is Checkout -> JSONObject()
            .put("kind", "checkout")
            .put("items", JSONArray().apply { items.take(20).forEach { put(it.wireObject()) } })
            .put("cart_total", cartTotal)
            .put("currency", Sanitizer.normalizeCurrency(currency))
        is Search -> JSONObject()
            .put("kind", "search")
            .put("items", JSONArray().apply { items.take(20).forEach { put(it.wireObject()) } })
            .put("query_length", queryLength)
            .put("result_count", resultCount)
    })

    internal fun firstProductId(): String? = when (this) {
        is Detail -> item?.let {
            it.productMainId ?: it.itemId ?: it.productId.takeIf { p -> p.isNotEmpty() }
        }
        is Listing -> items.firstOrNull()?.productId?.takeIf { it.isNotEmpty() }
        is Cart -> items.firstOrNull()?.productId?.takeIf { it.isNotEmpty() }
        is Checkout -> items.firstOrNull()?.productId?.takeIf { it.isNotEmpty() }
        is Search -> items.firstOrNull()?.productId?.takeIf { it.isNotEmpty() }
    }
}

/** Read-only identity/session snapshot for host → backend Search API joins.
 * Never mints ids; null when analytics is not emitting. */
data class LoopsAIAnalyticsClientContext(
    val id: String,
    val sessionId: String,
    val userId: String? = null,
)
