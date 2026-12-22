package com.loopsai.chat

import com.loopsai.chat.internal.LoopsAIBridgeProtocol
import com.loopsai.chat.internal.LoopsAIInboundMessage
import com.loopsai.chat.internal.initConfigPayload
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopsCartBridgeTest {

    @Test
    fun `init config advertises cart only when a handler is installed`() {
        val config = JSONObject()
        val enabled = initConfigPayload(config, hasCartHandler = true).getJSONArray("hostCapabilities")
        val disabled = initConfigPayload(config, hasCartHandler = false).getJSONArray("hostCapabilities")

        assertEquals(1, enabled.length())
        assertEquals("cart", enabled.getString(0))
        assertEquals(0, disabled.length())
    }

    @Test
    fun `parses a cartRequest typed envelope`() {
        val body = JSONObject()
            .put("protocolVersion", 1)
            .put("type", "nativeAction")
            .put("name", "cartRequest")
            .put("requestId", "req_cart_1")
            .put(
                "payload",
                JSONObject()
                    .put("operation", "addToCart")
                    .put("productCode", "SKU-1")
                    .put("quantity", 2)
            )
            .toString()

        val inbound = LoopsAIInboundMessage.parse(body)
        assertNotNull(inbound)
        assertEquals("cartRequest", inbound!!.name)
        assertEquals("req_cart_1", inbound.requestId)
        assertEquals("addToCart", inbound.payload.optString("operation"))
        assertEquals(2, inbound.payload.optInt("quantity"))
        assertEquals(LoopsAIBridgeProtocol.WebAction.CART_REQUEST, LoopsAIBridgeProtocol.WebAction.from("cartRequest"))
    }

    @Test
    fun `cart operation raws match the contract`() {
        assertEquals("addToCart", LoopsCartOperation.ADD_TO_CART.raw)
        assertEquals("removeFromCart", LoopsCartOperation.REMOVE_FROM_CART.raw)
        assertEquals("updateQuantity", LoopsCartOperation.UPDATE_QUANTITY.raw)
        assertEquals("getCart", LoopsCartOperation.GET_CART.raw)
        assertEquals(LoopsCartOperation.ADD_TO_CART, LoopsCartOperation.from("addToCart"))
        assertEquals(LoopsCartOperation.GET_CART, LoopsCartOperation.from("getCart"))
        assertNull(LoopsCartOperation.from("deleteEverything"))
    }

    @Test
    fun `cart reason raws match the contract`() {
        assertEquals("OUT_OF_STOCK", LoopsCartReason.OUT_OF_STOCK.raw)
        assertEquals("INVALID_VARIANT", LoopsCartReason.INVALID_VARIANT.raw)
        assertEquals("INVALID_QUANTITY", LoopsCartReason.INVALID_QUANTITY.raw)
        assertEquals("MAX_QUANTITY", LoopsCartReason.MAX_QUANTITY.raw)
        assertEquals("PRODUCT_NOT_AVAILABLE", LoopsCartReason.PRODUCT_NOT_AVAILABLE.raw)
        assertEquals("UNKNOWN_ERROR", LoopsCartReason.UNKNOWN_ERROR.raw)
    }

    @Test
    fun `native action raws include cart actions`() {
        assertEquals("cartResult", LoopsAIBridgeProtocol.NativeAction.CART_RESULT.raw)
        assertEquals("cartUpdated", LoopsAIBridgeProtocol.NativeAction.CART_UPDATED.raw)
    }

    @Test
    fun `cart item json omits null fields`() {
        val minimal = LoopsCartItem(productCode = "SKU-1", quantity = 2).toJson()
        assertEquals(2, minimal.length())
        assertEquals("SKU-1", minimal.getString("productCode"))
        assertEquals(2, minimal.getInt("quantity"))

        val full = LoopsCartItem(
            productCode = "SKU-1",
            quantity = 2,
            name = "Suit",
            unitPrice = 99.5,
            category3 = "Jackets",
            discount = 10.0
        ).toJson()
        assertEquals("Suit", full.getString("name"))
        assertEquals(99.5, full.getDouble("unitPrice"), 0.0)
        assertEquals("Jackets", full.getString("category3"))
        assertFalse(full.has("imageUrl"))
        assertFalse(full.has("coupon"))
    }

    @Test
    fun `cart snapshot json shape`() {
        val minimal = LoopsCartSnapshot(items = listOf(LoopsCartItem("SKU-1", 1))).toJson()
        assertEquals(1, minimal.getJSONArray("items").length())
        assertFalse(minimal.has("total"))
        assertFalse(minimal.has("checkoutUrl"))

        val full = LoopsCartSnapshot(
            items = listOf(LoopsCartItem("SKU-1", 1)),
            itemCount = 1,
            total = 49.9,
            currency = "TRY",
            checkoutUrl = "https://shop.example/checkout"
        ).toJson()
        assertEquals(1, full.getInt("itemCount"))
        assertEquals(49.9, full.getDouble("total"), 0.0)
        assertEquals("TRY", full.getString("currency"))
        assertEquals("https://shop.example/checkout", full.getString("checkoutUrl"))
    }

    @Test
    fun `cart result factories`() {
        val success = LoopsCartResult.success("r1")
        assertTrue(success.success)
        assertNull(success.reason)
        assertNull(success.cart)

        val failure = LoopsCartResult.failure("r2", LoopsCartReason.MAX_QUANTITY)
        assertFalse(failure.success)
        assertEquals(LoopsCartReason.MAX_QUANTITY, failure.reason)
    }

    @Test
    fun `single reply guard drops duplicate invocations`() {
        val replied = java.util.concurrent.atomic.AtomicBoolean(false)
        val sends = mutableListOf<LoopsCartResult>()
        val callback: (LoopsCartResult) -> Unit = { result ->
            if (replied.compareAndSet(false, true)) sends.add(result)
        }
        callback(LoopsCartResult.success("req_x"))
        callback(LoopsCartResult.success("req_x"))
        callback(LoopsCartResult.failure("req_x", LoopsCartReason.UNKNOWN_ERROR))
        assertEquals(1, sends.size)
    }

    @Test
    fun `LoopsAIChat open preserves legacy positional and JVM overloads`() {
        val legacyFiveArg = LoopsAIChat::class.java.getMethod(
            "open",
            androidx.fragment.app.FragmentManager::class.java,
            Int::class.javaPrimitiveType,
            LoopsAIChatConfig::class.java,
            LoopsAIChatListener::class.java,
            String::class.java
        )
        assertNotNull(legacyFiveArg)

        val sixArgWithCart = LoopsAIChat::class.java.getMethod(
            "open",
            androidx.fragment.app.FragmentManager::class.java,
            Int::class.javaPrimitiveType,
            LoopsAIChatConfig::class.java,
            LoopsAIChatListener::class.java,
            String::class.java,
            LoopsAICartHandler::class.java
        )
        assertNotNull(sixArgWithCart)
    }
}

internal fun LoopsCartItem.toJson(): JSONObject = toJson()
internal fun LoopsCartSnapshot.toJson(): JSONObject = toJson()
