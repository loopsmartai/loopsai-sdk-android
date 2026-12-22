package com.loopsai.chat

import org.json.JSONObject

enum class LoopsCartOperation(val raw: String) {
    ADD_TO_CART("addToCart"),
    REMOVE_FROM_CART("removeFromCart"),
    UPDATE_QUANTITY("updateQuantity"),
    GET_CART("getCart");

    companion object {
        private val byRaw = entries.associateBy { it.raw }
        fun from(raw: String): LoopsCartOperation? = byRaw[raw]
    }
}

enum class LoopsCartReason(val raw: String) {
    NOT_SUPPORTED("NOT_SUPPORTED"),
    OUT_OF_STOCK("OUT_OF_STOCK"),
    INVALID_VARIANT("INVALID_VARIANT"),
    INVALID_QUANTITY("INVALID_QUANTITY"),
    MAX_QUANTITY("MAX_QUANTITY"),
    PRODUCT_NOT_AVAILABLE("PRODUCT_NOT_AVAILABLE"),
    UNKNOWN_ERROR("UNKNOWN_ERROR");

    companion object {
        private val byRaw = entries.associateBy { it.raw }
        fun from(raw: String): LoopsCartReason? = byRaw[raw]
    }
}

data class LoopsCartRequest(
    val requestId: String,
    val operation: LoopsCartOperation,
    val productCode: String? = null,
    val quantity: Int? = null
)

data class LoopsCartItem(
    val productCode: String,
    val quantity: Int,
    val name: String? = null,
    val imageUrl: String? = null,
    val size: String? = null,
    val color: String? = null,
    val unitPrice: Double? = null,
    val lineTotal: Double? = null,
    val currency: String? = null,
    val productUrl: String? = null,
    val brand: String? = null,
    val itemGroupId: String? = null,
    val category: String? = null,
    val category2: String? = null,
    val category3: String? = null,
    val category4: String? = null,
    val category5: String? = null,
    val discount: Double? = null,
    val affiliation: String? = null,
    val coupon: String? = null
) {
    internal fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("productCode", productCode)
        json.put("quantity", quantity)
        name?.let { json.put("name", it) }
        imageUrl?.let { json.put("imageUrl", it) }
        size?.let { json.put("size", it) }
        color?.let { json.put("color", it) }
        unitPrice?.let { json.put("unitPrice", it) }
        lineTotal?.let { json.put("lineTotal", it) }
        currency?.let { json.put("currency", it) }
        productUrl?.let { json.put("productUrl", it) }
        brand?.let { json.put("brand", it) }
        itemGroupId?.let { json.put("itemGroupId", it) }
        category?.let { json.put("category", it) }
        category2?.let { json.put("category2", it) }
        category3?.let { json.put("category3", it) }
        category4?.let { json.put("category4", it) }
        category5?.let { json.put("category5", it) }
        discount?.let { json.put("discount", it) }
        affiliation?.let { json.put("affiliation", it) }
        coupon?.let { json.put("coupon", it) }
        return json
    }
}

data class LoopsCartSnapshot(
    val items: List<LoopsCartItem>,
    val itemCount: Int? = null,
    val subtotal: Double? = null,
    val total: Double? = null,
    val currency: String? = null,
    val cartUrl: String? = null,
    val checkoutUrl: String? = null
) {
    internal fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("items", org.json.JSONArray(items.map { it.toJson() }))
        itemCount?.let { json.put("itemCount", it) }
        subtotal?.let { json.put("subtotal", it) }
        total?.let { json.put("total", it) }
        currency?.let { json.put("currency", it) }
        cartUrl?.let { json.put("cartUrl", it) }
        checkoutUrl?.let { json.put("checkoutUrl", it) }
        return json
    }
}

data class LoopsCartResult(
    val requestId: String,
    val success: Boolean,
    val reason: LoopsCartReason? = null,
    val cart: LoopsCartSnapshot? = null
) {
    companion object {
        @JvmStatic
        fun success(requestId: String, cart: LoopsCartSnapshot? = null): LoopsCartResult =
            LoopsCartResult(requestId = requestId, success = true, cart = cart)

        @JvmStatic
        fun failure(requestId: String, reason: LoopsCartReason, cart: LoopsCartSnapshot? = null): LoopsCartResult =
            LoopsCartResult(requestId = requestId, success = false, reason = reason, cart = cart)
    }
}

fun interface LoopsAICartHandler {
    fun onCartRequest(request: LoopsCartRequest, callback: (LoopsCartResult) -> Unit)
}
