package com.loopsai.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class LoopsAIChatConfigTest {

    @Test
    fun `chatUrl contains agentId and required query params`() {
        val url = LoopsAIChatConfig(agentId = "test_agent").chatUrl(null, null)
        assertTrue(url.contains("test_agent"))
        assertTrue(url.contains("embedded=true"))
        assertTrue(url.contains("mode=sdk"))
        assertTrue(url.contains("platform=android"))
        assertTrue(url.contains("isMobile=true"))
        assertTrue(url.contains("hostManagedVisibility=true"))
    }

    @Test
    fun `chatUrl injects natively-owned session as _lsuid and _lscid`() {
        val url = LoopsAIChatConfig(agentId = "agt").chatUrl(anonUserId = "anon123", conversationId = "cnv789")
        assertTrue(url.contains("_lsuid=anon123"))
        assertTrue(url.contains("_lscid=cnv789"))
    }

    @Test
    fun `chatUrl omits session params when absent`() {
        val url = LoopsAIChatConfig(agentId = "agt").chatUrl(null, null)
        assertFalse(url.contains("_lsuid"))
        assertFalse(url.contains("_lscid"))
    }

    @Test
    fun `chatUrl includes locale when set and omits when null`() {
        assertTrue(LoopsAIChatConfig(agentId = "agt", locale = "tr").chatUrl(null, null).contains("locale=tr"))
        assertFalse(LoopsAIChatConfig(agentId = "agt", locale = null).chatUrl(null, null).contains("locale"))
    }

    @Test
    fun `chatUrl normalizes a regional locale to its base language`() {
        for (raw in listOf("tr_TR", "tr-TR", "TR", " tr ")) {
            val url = LoopsAIChatConfig(agentId = "agt", locale = raw).chatUrl(null, null)
            assertTrue("expected locale=tr for $raw", url.contains("locale=tr"))
            assertFalse(url.lowercase().contains("tr_tr"))
            assertFalse(url.lowercase().contains("tr-tr"))
        }
    }

    @Test
    fun `chatUrl omits a blank locale`() {
        assertFalse(
            LoopsAIChatConfig(agentId = "agt", locale = "   ").chatUrl(null, null).contains("locale")
        )
    }

    @Test
    fun `entryPoint normalizes valid slugs`() {
        assertEquals("story_banner", LoopsAIChatConfig(agentId = "agt", entryPoint = "story_banner").normalizedEntryPoint)
        assertEquals("9-story_banner", LoopsAIChatConfig(agentId = "agt", entryPoint = " \t9-STORY_BANNER\n").normalizedEntryPoint)
        val maxLength = "a".repeat(64)
        assertEquals(maxLength, LoopsAIChatConfig(agentId = "agt", entryPoint = maxLength).normalizedEntryPoint)
    }

    @Test
    fun `entryPoint rejects invalid and reserved slugs`() {
        val invalid = listOf("", " \n", "_story", "-story", "story banner", "story.banner", "story\nbanner", "öykü", "a".repeat(65))
        val reserved = listOf(
            "bubble", "search_escalation", "product_page", "product_view",
            "quick_question", "pdp_question", "product_question", "suggest_size",
            "size_guide", "sidebar_deep_link", "bottom_bar_deep_link",
            "bubble_deep_link", "campaign_deep_link", "deep_link"
        )
        for (raw in invalid + reserved.map { " ${it.uppercase()}\n" }) {
            assertNull("entryPoint: $raw", LoopsAIChatConfig(agentId = "agt", entryPoint = raw).normalizedEntryPoint)
        }
        assertNull(LoopsAIChatConfig(agentId = "agt").normalizedEntryPoint)
    }

    @Test
    fun `chatUrl only includes openIntent when passed`() {
        val config = LoopsAIChatConfig(agentId = "agt", entryPoint = " Story_Banner ")
        val params = query(config, fresh = true, entryPoint = config.normalizedEntryPoint)
        assertEquals("story_banner", params["openIntent"])
        assertEquals("true", params["fresh"])
        assertFalse(query(config).containsKey("openIntent"))
    }

    @Test
    fun `webCacheKey ignores entryPoint`() {
        val base = LoopsAIChatConfig(agentId = "agt")
        val story = base.copy(entryPoint = "story_banner")
        val footer = base.copy(entryPoint = "footer")
        assertEquals(base.webCacheKey, story.webCacheKey)
        assertEquals(story.webCacheKey, footer.webCacheKey)
    }

    @Test
    fun `webCacheKey ignores locale spelling`() {
        assertEquals(
            LoopsAIChatConfig(agentId = "agt", locale = "tr-TR").webCacheKey,
            LoopsAIChatConfig(agentId = "agt", locale = "tr").webCacheKey
        )
    }

    @Test
    fun `webCacheKey differs on preview token`() {
        assertNotEquals(
            LoopsAIChatConfig(agentId = "agt").webCacheKey,
            LoopsAIChatConfig(agentId = "agt", previewToken = "tok").webCacheKey
        )
    }

    @Test
    fun `webCacheKey separates header settings`() {
        val base = LoopsAIChatConfig(agentId = "agt").webCacheKey
        val layout = LoopsHeaderLayout(
            left = listOf(LoopsHeaderAction.HISTORY),
            right = listOf(LoopsHeaderAction.FAVORITES)
        )
        assertNotEquals(base, LoopsAIChatConfig(agentId = "agt", showCloseButton = false).webCacheKey)
        assertNotEquals(base, LoopsAIChatConfig(agentId = "agt", closeButtonSlotWidthDp = 48).webCacheKey)
        assertNotEquals(base, LoopsAIChatConfig(agentId = "agt", headerLayout = layout).webCacheKey)
    }

    @Test
    fun `default environment is production`() {
        assertEquals("https://chat.loopsai.com", LoopsAIChatConfig(agentId = "agt").baseUrl)
    }

    @Test
    fun `fresh load omits _lscid and adds fresh flag`() {
        val url = LoopsAIChatConfig(agentId = "agt")
            .chatUrl(anonUserId = "anon123", conversationId = "cnv789", fresh = true)
        assertTrue(url.contains("_lsuid=anon123"))
        assertFalse(url.contains("_lscid"))
        assertTrue(url.contains("fresh=true"))
    }

    @Test
    fun `allowedHosts includes the production host and the custom host`() {
        val config = LoopsAIChatConfig(
            agentId = "agt",
            environment = LoopsEnvironment.Custom("https://custom.example.com")
        )
        val hosts = config.allowedHosts
        assertTrue(hosts.contains("chat.loopsai.com"))
        assertFalse(hosts.contains("test-webchat.loopsai.com"))
        assertTrue(hosts.contains("custom.example.com"))
    }

    @Test
    fun `allowedOriginRules keep the scheme and port of a custom host`() {
        val config = LoopsAIChatConfig(
            agentId = "agt",
            environment = LoopsEnvironment.Custom("http://10.0.2.2:3001")
        )
        assertEquals(setOf("https://chat.loopsai.com", "http://10.0.2.2:3001"), config.allowedOriginRules)
    }

    @Test
    fun `showCloseButton defaults to true`() {
        assertTrue(LoopsAIChatConfig(agentId = "agt").showCloseButton)
    }

    @Test
    fun `trailing slash in custom baseUrl is trimmed`() {
        val config = LoopsAIChatConfig(
            agentId = "agt",
            environment = LoopsEnvironment.Custom("https://chat.loopsai.com/")
        )
        assertFalse(config.chatUrl(null, null).contains("com//agt"))
    }
    @Test
    fun `version preview url preserves identity and encodes token`() {
        val params = query(LoopsAIChatConfig(agentId = "agt", developmentMode = true, widgetVersion = " \nv7\t ", previewToken = " \ntoken+with/&=value\t ", agentVersion = " \nv3\t "))
        assertEquals("v7", params["wv"])
        assertEquals("token+with/&=value", params["pt"])
        assertEquals("v3", params["av"])
        assertEquals("1", params["dev"])
        assertEquals("anon_42", params["_lsuid"])
        assertEquals("cnv_7", params["_lscid"])
        assertEquals("android", params["platform"])
    }

    @Test
    fun `default release url leaves assignment to runtime`() {
        val params = query(LoopsAIChatConfig(agentId = "agt"))
        assertEquals("anon_42", params["_lsuid"])
        for (key in listOf("wv", "pt", "av", "dev", "rv")) assertFalse(params.containsKey(key))
    }

    @Test
    fun `blank versions do not send preview credential`() {
        val params = query(LoopsAIChatConfig(agentId = "agt", widgetVersion = " \n\t ", previewToken = "secret", agentVersion = " \n\t "))
        for (key in listOf("wv", "pt", "av")) assertFalse(params.containsKey(key))
    }

    @Test
    fun `test pointer does not require preview credential`() {
        val params = query(LoopsAIChatConfig(agentId = "agt", widgetVersion = "test"), fresh = true)
        assertEquals("test", params["wv"])
        assertEquals("anon_42", params["_lsuid"])
        assertEquals("true", params["fresh"])
        assertFalse(params.containsKey("pt"))
        assertFalse(params.containsKey("_lscid"))
    }

    @Test
    fun `runtime cache separates version selection`() {
        val base = LoopsAIChatConfig(agentId = "agt", widgetVersion = "v7", previewToken = "one", agentVersion = "v3")
        val variants = listOf(base.copy(widgetVersion = "v8"), base.copy(previewToken = "two"), base.copy(previewToken = null), base.copy(agentVersion = "v4"), base.copy(developmentMode = true), LoopsAIChatConfig(agentId = "agt"))
        for (config in variants) assertNotEquals(base.webCacheKey, config.webCacheKey)
        assertEquals(base.webCacheKey, base.copy(widgetVersion = " \nv7 ", previewToken = " one\n", agentVersion = "\tv3\n").webCacheKey)
    }

    private fun query(
        config: LoopsAIChatConfig,
        fresh: Boolean = false,
        entryPoint: String? = null
    ): Map<String, String> =
        URI(config.chatUrl("anon_42", "cnv_7", fresh, entryPoint)).rawQuery.split("&").associate { entry ->
            val pair = entry.split("=", limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
        }


    @Test
    fun `chatUrl encodes initialSearch with suppressWelcome`() {
        val url = LoopsAIChatConfig(
            agentId = "agt",
            initialSearchQuery = "linen shirt"
        ).chatUrl(null, null)
        assertTrue(url.contains("initialSearch=linen%20shirt"))
        assertTrue(url.contains("searchProductsOnly=true"))
        assertTrue(url.contains("suppressWelcome=true"))
    }

    @Test
    fun `chatUrl encodes searchProductsOnly false`() {
        val url = LoopsAIChatConfig(
            agentId = "agt",
            initialSearchQuery = "shoes",
            initialSearchProductsOnly = false
        ).chatUrl(null, null)
        assertTrue(url.contains("initialSearch=shoes"))
        assertTrue(url.contains("searchProductsOnly=false"))
    }

    @Test
    fun `chatUrl omits initialSearch params when includeInitialSearch is false`() {
        val url = LoopsAIChatConfig(
            agentId = "agt",
            initialSearchQuery = "linen shirt",
            initialSearchProductsOnly = false
        ).chatUrl(null, null, includeInitialSearch = false)
        assertFalse(url.contains("initialSearch"))
        assertFalse(url.contains("searchProductsOnly"))
        assertFalse(url.contains("suppressWelcome"))
    }

    @Test
    fun `chatUrl omits initialSearch params when null or blank`() {
        val nullUrl = LoopsAIChatConfig(agentId = "agt").chatUrl(null, null)
        assertFalse(nullUrl.contains("initialSearch"))
        assertFalse(nullUrl.contains("suppressWelcome"))
        val blankUrl = LoopsAIChatConfig(agentId = "agt", initialSearchQuery = "   ").chatUrl(null, null)
        assertFalse(blankUrl.contains("initialSearch"))
        assertFalse(blankUrl.contains("suppressWelcome"))
    }
}
