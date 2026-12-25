package com.loopsai.chat

import com.loopsai.chat.internal.LoopsAIChatBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class LoopsProductQuestionsTest {

    private fun queryMap(url: String): Map<String, String> {
        val uri = URI(url)
        return uri.rawQuery.split("&").associate { pair ->
            val (k, v) = pair.split("=", limit = 2)
            k to URLDecoder.decode(v, "UTF-8")
        }
    }

    @Test
    fun `endpoint requires code or url`() {
        assertNull(LoopsProductQuestionsEndpoint.buildUrl("agent_1", null, null, null, LoopsEnvironment.Production))
        assertNull(LoopsProductQuestionsEndpoint.buildUrl("agent_1", "  ", "\t", null, LoopsEnvironment.Production))
    }

    @Test
    fun `endpoint builds code-only request`() {
        val url = LoopsProductQuestionsEndpoint.buildUrl("agent_1", "MG-101", null, null, LoopsEnvironment.Production)!!
        assertTrue(url.startsWith("https://chat.loopsai.com/api/agents/agent_1/product-page-quick-questions?"))
        val query = queryMap(url)
        assertEquals("false", query["generate"])
        assertEquals("MG-101", query["code"])
        assertEquals("MG-101", query["pid"])
        assertNull(query["url"])
        assertNull(query["lang"])
    }

    @Test
    fun `endpoint builds url and locale request`() {
        val url = LoopsProductQuestionsEndpoint.buildUrl(
            "agent_1", "MG-101", "https://shop.example/ürün/mont?x=1", "tr_TR", LoopsEnvironment.Production
        )!!
        val query = queryMap(url)
        assertEquals("https://shop.example/ürün/mont?x=1", query["url"])
        assertEquals("tr", query["lang"])
    }

    @Test
    fun `endpoint encodes agentId in path`() {
        val url = LoopsProductQuestionsEndpoint.buildUrl(
            "agent with space", "x", null, null, LoopsEnvironment.Production
        )!!
        assertTrue(url.contains("/api/agents/agent%20with%20space/product-page-quick-questions"))
    }

    @Test
    fun `endpoint honors custom environment`() {
        val custom = LoopsEnvironment.Custom("https://chat.acme.com/")
        val url = LoopsProductQuestionsEndpoint.buildUrl("agent_1", "x", null, null, custom)!!
        assertTrue(url.startsWith("https://chat.acme.com/api/agents/"))
    }

    @Test
    fun `endpoint preserves custom environment path prefix`() {
        val custom = LoopsEnvironment.Custom("https://chat.acme.com/prefix/")
        val url = LoopsProductQuestionsEndpoint.buildUrl("agent_1", "x", null, null, custom)!!
        assertTrue(url.startsWith("https://chat.acme.com/prefix/api/agents/"))
    }

    @Test
    fun `endpoint encodes plus in query values`() {
        val url = LoopsProductQuestionsEndpoint.buildUrl(
            "agent_1", "MG+101", null, null, LoopsEnvironment.Production
        )!!
        assertTrue(url.contains("code=MG%2B101"))
        assertFalse(url.contains("code=MG+101"))
        assertEquals("MG+101", queryMap(url)["code"])
    }

    @Test
    fun `endpoint normalizes locale variants`() {
        for ((raw, expected) in listOf("TR-tr" to "tr", "en_US" to "en", "de" to "de", "   " to null)) {
            val url = LoopsProductQuestionsEndpoint.buildUrl("a", "x", null, raw, LoopsEnvironment.Production)!!
            assertEquals("locale $raw", expected, queryMap(url)["lang"])
        }
    }

    @Test
    fun `parse normalizes questions`() {
        val body = """{"quickQuestions":["  Bedenim ne? ","Bedenim ne?","",4,"Kumaşı nasıl?"],"product":{"code":"MG-101","name":"Mont"}}"""
        val result = LoopsProductQuestionsEndpoint.parse(200, body)
        assertEquals(listOf("Bedenim ne?", "Kumaşı nasıl?"), result.questions)
        assertEquals("Mont", result.product?.get("name"))
    }

    @Test
    fun `parse product adds aliases`() {
        val body = """{"quickQuestions":["q"],"product":{"code":"MG-101","image":"https://cdn/x.jpg","brand":"Acme"}}"""
        val product = LoopsProductQuestionsEndpoint.parse(200, body).product!!
        assertEquals("MG-101", product["code"])
        assertEquals("MG-101", product["productCode"])
        assertEquals("https://cdn/x.jpg", product["image"])
        assertEquals("https://cdn/x.jpg", product["imageUrl"])
        assertEquals("Acme", product["brand"])
    }

    @Test
    fun `parse empty and missing product`() {
        val result = LoopsProductQuestionsEndpoint.parse(200, """{"quickQuestions":[],"product":null}""")
        assertEquals(LoopsProductQuestionsResult(emptyList(), null), result)
    }

    @Test
    fun `parse rejects non-string product fields`() {
        val result = LoopsProductQuestionsEndpoint.parse(
            200, """{"quickQuestions":["q"],"product":{"code":42}}"""
        )
        assertNull(result.product)
        val aliased = LoopsProductQuestionsEndpoint.parse(
            200, """{"quickQuestions":["q"],"product":{"code":"C1","name":4,"image":"https://cdn/x.jpg"}}"""
        ).product!!
        assertFalse(aliased.containsKey("name"))
        assertEquals("https://cdn/x.jpg", aliased["image"])
    }

    @Test
    fun `parse fails closed on errors`() {
        val body = """{"quickQuestions":["q"],"product":{"code":"c"}}"""
        for (status in listOf(202, 400, 404, 500)) {
            assertTrue("status $status", LoopsProductQuestionsEndpoint.parse(status, body).questions.isEmpty())
        }
        assertTrue(LoopsProductQuestionsEndpoint.parse(200, null).questions.isEmpty())
        assertTrue(LoopsProductQuestionsEndpoint.parse(200, "not json").questions.isEmpty())
    }

    @Test
    fun `bridgePayload normalizes product`() {
        val payload = LoopsProductQuestion(
            "  Kumaşı nedir? ",
            mapOf("productCode" to "MG-101", "imageUrl" to "https://cdn/m.jpg", "brand" to "Acme")
        ).bridgePayload("intent-1")!!
        assertEquals("intent-1", payload.getString("intentId"))
        assertEquals("Kumaşı nedir?", payload.getString("question"))
        assertEquals("preset", payload.getString("questionSource"))
        val product = payload.getJSONObject("product")
        assertEquals("MG-101", product.getString("code"))
        assertEquals("MG-101", product.getString("id"))
        assertEquals("MG-101", product.getString("name"))
        assertEquals("https://cdn/m.jpg", product.getString("image"))
        assertEquals("Acme", product.getString("brand"))
    }

    @Test
    fun `bridgePayload custom source and explicit fields`() {
        val payload = LoopsProductQuestion(
            "Soru",
            mapOf(
                "code" to "C1", "id" to "P1", "name" to "Mont",
                "productUrl" to "https://shop/x", "description" to "d", "category" to "c"
            ),
            LoopsProductQuestionSource.CUSTOM
        ).bridgePayload("i")!!
        assertEquals("custom", payload.getString("questionSource"))
        val product = payload.getJSONObject("product")
        assertEquals("P1", product.getString("id"))
        assertEquals("Mont", product.getString("name"))
        assertEquals("https://shop/x", product.getString("productUrl"))
    }

    @Test
    fun `bridgePayload rejects invalid intents`() {
        assertNull(LoopsProductQuestion("   ", mapOf("code" to "C")).bridgePayload("i"))
        assertNull(LoopsProductQuestion("q", mapOf("name" to "no code")).bridgePayload("i"))
        assertNull(LoopsProductQuestion("q", mapOf("code" to "C")).bridgePayload(""))
    }

    @Test
    fun `bridgePayload clips question to 1000 chars`() {
        val payload = LoopsProductQuestion("a".repeat(1200), mapOf("code" to "C"))
            .bridgePayload("i")!!
        assertEquals(1000, payload.getString("question").length)
    }

    @Test
    fun `chatUrl includes openIntent`() {
        val url = LoopsAIChatConfig(agentId = "agent_123")
            .chatUrl("u", "c", fresh = true, openIntent = "product_question")
        val query = queryMap(url)
        assertEquals("product_question", query["openIntent"])
        assertEquals("true", query["fresh"])
        assertNull(query["_lscid"])
    }

    @Test
    fun `chatUrl omits openIntent by default`() {
        val url = LoopsAIChatConfig(agentId = "agent_123").chatUrl(null, null)
        assertFalse(queryMap(url).containsKey("openIntent"))
    }

    @Test
    fun `config stores productQuestion`() {
        val question = LoopsProductQuestion("Beden?", mapOf("code" to "C"), LoopsProductQuestionSource.CUSTOM)
        assertEquals(question, LoopsAIChatConfig(agentId = "a", productQuestion = question).productQuestion)
        assertNull(LoopsAIChatConfig(agentId = "a").productQuestion)
    }

    @Test
    fun `reused bridge updates initContext when reopened with a different product context`() {
        val coatConfig = LoopsAIChatConfig(
            agentId = "agent_123",
            initialContext = LoopsAIChatContext(productContext = mapOf("code" to "COAT-1"))
        )
        val shoeConfig = LoopsAIChatConfig(
            agentId = "agent_123",
            initialContext = LoopsAIChatContext(productContext = mapOf("code" to "SHOE-2")),
            productQuestion = LoopsProductQuestion("Su geçirmez mi?", mapOf("code" to "SHOE-2"))
        )
        assertEquals(coatConfig.webCacheKey, shoeConfig.webCacheKey)

        val noopHost = object : LoopsAIChatBridge.BridgeHost {
            override fun onWebReady() = Unit
            override fun onCloseRequested() = Unit
            override fun onOpenUrlRequested(url: String) = Unit
            override fun onMessageEvent(event: Map<String, Any?>) = Unit
            override fun onTokenRefreshRequested(requestId: String?) = Unit
            override fun onTrackEvent(payload: JSONObject) = Unit
            override fun onResponding(isResponding: Boolean) = Unit
            override fun onProductQuoteChanged(quote: LoopsProductQuote?) = Unit
            override fun onConversationActive() = Unit
            override fun onPersistSession(payload: JSONObject) = Unit
            override fun onWebOverlayChanged(opened: Boolean) = Unit
            override fun onWidgetAnalyticsEvent(payload: JSONObject) = Unit
            override fun onCartRequest(request: LoopsCartRequest) = Unit
            override fun onProductQuestionStatus(payload: JSONObject) = Unit
        }
        val bridge = LoopsAIChatBridge(coatConfig, noopHost)
        assertEquals(
            "COAT-1",
            bridge.initContextPayload().getJSONObject("productContext").getString("code")
        )

        bridge.updateConfig(shoeConfig)
        assertEquals(
            "SHOE-2",
            bridge.initContextPayload().getJSONObject("productContext").getString("code")
        )
    }
}
