package com.loopsai.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported hygiene rules — same behavior as the web collector's `core/sanitizer.ts`. */
class SanitizerTest {

    @Test
    fun `boundedString trims and caps`() {
        assertEquals("hi", Sanitizer.boundedString("  hi  ", 10))
        assertEquals("abcd", Sanitizer.boundedString("abcdefghij", 4))
        assertNull(Sanitizer.boundedString("   "))
        assertNull(Sanitizer.boundedString(42))
        assertNull(Sanitizer.boundedString(null))
    }

    @Test
    fun `safeCode drops email and phone-like`() {
        assertNull(Sanitizer.safeCode("a@b.com"))
        assertNull(Sanitizer.safeCode("+90 532 111 22 33"))
        assertEquals("red", Sanitizer.safeCode("red"))
    }

    @Test
    fun `path normalized to slash prefix`() {
        assertEquals("/products/42", Sanitizer.sanitizePath("products/42"))
        assertEquals("/products/42", Sanitizer.sanitizePath("/products/42"))
    }

    @Test
    fun `path strips query and hash`() {
        assertEquals("/products/42", Sanitizer.sanitizePath("/products/42?ref=x#y"))
    }

    @Test
    fun `path strips scheme and host`() {
        assertEquals("/products/42", Sanitizer.sanitizePath("https://shop.example.com/products/42?utm=a"))
    }

    @Test
    fun `path redacts sensitive segments`() {
        assertEquals("/account/:redacted/:redacted", Sanitizer.sanitizePath("/account/orders/123"))
        assertEquals("/user/:redacted", Sanitizer.sanitizePath("/user/abc"))
        assertEquals("/hesabim/:redacted", Sanitizer.sanitizePath("/hesabim/siparisler"))
    }

    @Test
    fun `path redacts identifier segments`() {
        assertEquals("/orders/:redacted", Sanitizer.sanitizePath("/orders/123456"))
        assertEquals("/x/:redacted", Sanitizer.sanitizePath("/x/550e8400-e29b-41d4-a716-446655440000"))
        assertEquals("/m/:redacted", Sanitizer.sanitizePath("/m/a@b.com"))
    }

    @Test
    fun `path keeps safe segments`() {
        assertEquals("/products/shoes", Sanitizer.sanitizePath("/products/shoes"))
    }

    @Test
    fun `path bounded`() {
        val long = "/" + "a".repeat(60) + "/" + "b".repeat(300)
        val out = Sanitizer.sanitizePath(long)
        assertTrue(out.startsWith("/"))
        assertTrue(out.length <= 200)
    }

    @Test
    fun `properties keep primitives`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("product_id" to "p1", "quantity" to 2, "price" to 9.5, "flag" to true)
        )
        assertEquals("p1", out.getString("product_id"))
        assertEquals(2, out.getInt("quantity"))
        assertEquals(9.5, out.getDouble("price"), 0.001)
        assertTrue(out.getBoolean("flag"))
    }

    @Test
    fun `properties drop deny keys`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("email" to "a@b.com", "user_token" to "x", "safe" to "y")
        )
        assertFalse(out.has("email"))
        assertFalse(out.has("user_token"))
        assertEquals("y", out.getString("safe"))
    }

    @Test
    fun `properties drop email and phone values`() {
        assertFalse(Sanitizer.sanitizeProperties(mapOf("note" to "mail me a@b.com")).has("note"))
        assertFalse(Sanitizer.sanitizeProperties(mapOf("ref" to "call 0532 111 22 33")).has("ref"))
    }

    @Test
    fun `properties cap strings and keys`() {
        val out = Sanitizer.sanitizeProperties(mapOf("v" to "x".repeat(500)))
        assertEquals(120, out.getString("v").length)
        assertTrue(Sanitizer.sanitizeProperties(mapOf("k".repeat(61) to "v")).length() == 0)
    }

    @Test
    fun `properties drop unsafe key chars`() {
        val out = Sanitizer.sanitizeProperties(mapOf("bad key!" to "v", "good_key" to "w"))
        assertFalse(out.has("bad key!"))
        assertEquals("w", out.getString("good_key"))
    }

    @Test
    fun `properties count keys numbers only`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("query_length" to 4, "result_count" to "many")
        )
        assertEquals(4, out.getInt("query_length"))
        assertFalse(out.has("result_count"))
    }

    @Test
    fun `properties items bounded and cleaned`() {
        val items = (0 until 25).map { mapOf("product_id" to "p$it", "email" to "x@y.z") }
        val out = Sanitizer.sanitizeProperties(mapOf("items" to items))
        val arr = out.getJSONArray("items")
        assertEquals(20, arr.length())
        assertEquals("p0", arr.getJSONObject(0).getString("product_id"))
        assertFalse(arr.getJSONObject(0).has("email"))
    }

    @Test
    fun `properties over 20 items flag truncation`() {
        val items = (0 until 25).map { mapOf("product_id" to "p$it") }
        val out = Sanitizer.sanitizeProperties(mapOf("items" to items))
        assertEquals(20, out.getJSONArray("items").length())
        assertTrue(out.getBoolean("items_truncated"))
    }

    @Test
    fun `properties item object cleaned`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("item" to mapOf("product_id" to "p9", "name" to "should-drop", "variant" to "m"))
        )
        val item = out.getJSONObject("item")
        assertEquals("p9", item.getString("product_id"))
        assertEquals("m", item.getString("variant"))
        assertFalse(item.has("name"))
    }

    @Test
    fun `item category mirrors item_category`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("item" to mapOf("product_id" to "p9", "item_category" to "Shoes"))
        )
        assertEquals("Shoes", out.getJSONObject("item").getString("category"))
    }

    @Test
    fun `variant ids kept as bounded safe array`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("item" to mapOf(
                "product_id" to "p9",
                "variant_ids" to listOf("v1", "v2", "bad id!", "v1"),
            ))
        )
        val ids = out.getJSONObject("item").getJSONArray("variant_ids")
        assertEquals(2, ids.length())
        assertEquals("v1", ids.getString(0))
        assertEquals("v2", ids.getString(1))
    }

    @Test
    fun `properties drop non primitive values`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("obj" to mapOf("nested" to "x"), "arr" to listOf(1, 2))
        )
        assertFalse(out.has("obj"))
        assertFalse(out.has("arr"))
    }

    @Test
    fun `camelCase keys delimited before deny check`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("shippingAddress" to "x", "firstName" to "y", "productId" to "p1")
        )
        assertFalse(out.has("shippingAddress"))
        assertFalse(out.has("firstName"))
        assertEquals("p1", out.getString("productId"))
    }

    @Test
    fun `question source survives deny check`() {
        val out = Sanitizer.sanitizeProperties(
            mapOf("question_source" to "faq", "question" to "what size")
        )
        assertEquals("faq", out.getString("question_source"))
        assertFalse(out.has("question"))
    }

    @Test
    fun `enforcePropKeyBudget keeps essentials`() {
        val props = org.json.JSONObject()
        for (i in 0 until 70) props.put("k$i", i)
        props.put("items", org.json.JSONArray())
        val out = Sanitizer.enforcePropKeyBudget(props, 60)
        assertTrue(out.length() <= 60)
        assertTrue(out.has("items"))
    }

    @Test
    fun `normalizeTransactionId strips hash and whitespace`() {
        assertEquals("1001", Sanitizer.normalizeTransactionId("  #1001 "))
        assertEquals("ABC-9", Sanitizer.normalizeTransactionId("##ABC-9"))
        assertNull(Sanitizer.normalizeTransactionId("a@b.com"))
        assertNull(Sanitizer.normalizeTransactionId("   "))
        assertNull(Sanitizer.normalizeTransactionId(null))
    }

    @Test
    fun `event name bounds`() {
        assertEquals("add_to_cart", Sanitizer.sanitizeEventName(" add_to_cart "))
        assertNull(Sanitizer.sanitizeEventName(""))
        assertNull(Sanitizer.sanitizeEventName("n".repeat(81)))
    }

    @Test
    fun `compact drops empties`() {
        val out = Sanitizer.compactObject(
            org.json.JSONObject()
                .put("a", org.json.JSONObject.NULL)
                .put("b", org.json.JSONObject())
                .put("c", org.json.JSONArray())
                .put("d", 0)
                .put("e", false)
        )
        assertFalse(out.has("a"))
        assertFalse(out.has("b"))
        assertFalse(out.has("c"))
        assertEquals(0, out.getInt("d"))
        assertFalse(out.getBoolean("e"))
    }

    @Test
    fun `parseNumber locale variants`() {
        assertEquals(1234.56, Sanitizer.parseNumber("1.234,56")!!, 0.001)
        assertEquals(1234.56, Sanitizer.parseNumber("1,234.56")!!, 0.001)
        assertEquals(999.95, Sanitizer.parseNumber("999.95")!!, 0.001)
        assertEquals(999.95, Sanitizer.parseNumber("999,95")!!, 0.001)
        assertEquals(42.0, Sanitizer.parseNumber(42)!!, 0.001)
        assertNull(Sanitizer.parseNumber("abc"))
    }

    @Test
    fun `normalizeCurrency iso only`() {
        assertEquals("TRY", Sanitizer.normalizeCurrency("try"))
        assertEquals("USD", Sanitizer.normalizeCurrency("USD"))
        assertNull(Sanitizer.normalizeCurrency("TL"))
        assertNull(Sanitizer.normalizeCurrency("dollar"))
    }
}
