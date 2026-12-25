package com.loopsai.analytics

/**
 * Session product catalog — widget↔native product memory.
 *
 * Product signals seen inside the chat widget (`view_item_list`,
 * `product_card_click`, `vto_generate_success` items; `openProduct` /
 * `openExternalUrl` payloads; `updateProductContext`) are kept in memory so
 * the native AutoTracker can resolve a touched cell or a detail screen back to
 * a real product id/title/price instead of guessing.
 */
internal object ProductCatalog {

    data class Product(
        val productId: String,
        val name: String? = null,
        val price: Double? = null,
        val currency: String? = null,
        val brand: String? = null,
        val category: String? = null,
        val variant: String? = null,
        val sku: String? = null,
    )

    private const val MAX_PRODUCTS = 100

    private val lock = Any()
    private var products = LinkedHashMap<String, Product>()

    fun remember(product: Product) {
        if (product.productId.isEmpty()) return
        synchronized(lock) {
            products.remove(product.productId)
            products[product.productId] = product
            while (products.size > MAX_PRODUCTS) {
                val eldest = products.entries.first()
                products.remove(eldest.key)
            }
        }
    }

    /** Per-key sanitization, not just extraction — an untrusted widget
     * payload can put a PII-shaped value (e.g. `item_name: "a@b.com"`) under
     * an otherwise-expected key, which must still be dropped before it can
     * ride along in a `sanitize = false` items_inferred fallback. */
    fun remember(items: List<Map<String, Any?>>) {
        for (raw in items.take(20)) {
            val pid = listOf("product_id", "item_id", "product_main_id", "sku")
                .firstNotNullOfOrNull { k -> Sanitizer.safeProductCode(raw[k], 120) }
                ?: continue
            remember(Product(
                productId = pid,
                name = Sanitizer.safeText(raw["item_name"], 200)
                    ?: Sanitizer.safeText(raw["name"], 200)
                    ?: Sanitizer.safeText(raw["title"], 200),
                price = Sanitizer.parseNumber(raw["price"]),
                currency = Sanitizer.normalizeCurrency(raw["currency"]),
                brand = Sanitizer.safeText(raw["item_brand"], 80) ?: Sanitizer.safeText(raw["brand"], 80),
                category = Sanitizer.safeText(raw["item_category"], 80) ?: Sanitizer.safeText(raw["category"], 80),
                variant = Sanitizer.safeText(raw["item_variant"], 80) ?: Sanitizer.safeText(raw["variant"], 80),
                sku = Sanitizer.safeProductCode(raw["sku"], 120),
            ))
        }
    }

    fun lookup(productId: String): Product? = synchronized(lock) { products[productId] }

    fun findByName(name: String): Product? = synchronized(lock) {
        val target = normalize(name)
        products.values.firstOrNull { it.name?.let { n -> normalize(n) == target } == true }
    }

    fun findByTitleFragment(fragment: String): Product? = synchronized(lock) {
        val target = normalize(fragment)
        if (target.length < 3) return null
        products.values.firstOrNull { it.name?.let { n -> normalize(n).contains(target) } == true }
    }

    fun all(): List<Product> = synchronized(lock) { products.values.toList() }

    fun clear() = synchronized(lock) { products.clear() }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("""\s+"""), " ").trim()
}
