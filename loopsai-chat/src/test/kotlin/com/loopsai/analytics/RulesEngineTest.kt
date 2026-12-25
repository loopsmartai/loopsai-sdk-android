package com.loopsai.analytics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote collector config + rules engine — page rules, touch triggers,
 * order-confirmation dual gate, field extractors. */
class RulesEngineTest {

    private fun rulesEngine(): RulesEngine = RulesEngine(
        AnalyticsCollectorRules(
            pageRules = listOf(
                AnalyticsPageRule("product_detail", "url_path_contains", "/p-", "override"),
                AnalyticsPageRule("home", "url_path_prefix", "/home", null),
                AnalyticsPageRule("campaign", "dom_class_exists", "campaign-banner", null),
            ),
            eventTriggers = listOf(
                AnalyticsEventTriggerRule("add_to_cart", "click_button_text", null, "sepete"),
                AnalyticsEventTriggerRule("begin_checkout", "click_id_equals", null, "checkoutBtn"),
                AnalyticsEventTriggerRule("purchase_completed", "confirm_url_contains", null, "siparis-onay"),
                AnalyticsEventTriggerRule("purchase_completed", "confirm_heading_contains", null, ""),
            ),
            fieldExtractors = listOf(
                AnalyticsFieldExtractorRule("product_id", "url_path_segment", "last", "digits_only", null),
                AnalyticsFieldExtractorRule("category", "url_path_segment", "first", "none", null),
            ),
        )
    )

    @Test
    fun `page rules match path and classes`() {
        val engine = rulesEngine()
        assertEquals("product_detail",
            engine.matchPageType("/products/p-123", null, emptyList(), emptyList()))
        assertEquals("home",
            engine.matchPageType("/home/x", null, emptyList(), emptyList()))
        assertEquals("campaign",
            engine.matchPageType("/x", null, listOf("campaign-banner"), emptyList()))
        assertNull(engine.matchPageType("/other", null, emptyList(), emptyList()))
    }

    @Test
    fun `url path prefix honors segment boundary`() {
        val engine = RulesEngine(
            AnalyticsCollectorRules(
                pageRules = listOf(AnalyticsPageRule("p", "url_path_prefix", "/p", null)),
                eventTriggers = emptyList(),
                fieldExtractors = emptyList(),
            )
        )
        assertEquals("p", engine.matchPageType("/p", null, emptyList(), emptyList()))
        assertEquals("p", engine.matchPageType("/p/shoes", null, emptyList(), emptyList()))
        assertNull(engine.matchPageType("/profile", null, emptyList(), emptyList()))
    }

    @Test
    fun `touch triggers match text and identifier`() {
        val engine = rulesEngine()
        assertEquals("add_to_cart", engine.matchTouchEvent("Sepete Ekle", null, "Button"))
        assertEquals("begin_checkout", engine.matchTouchEvent(null, "checkoutBtn", "Button"))
        assertNull(engine.matchTouchEvent("random", "x", "y"))
    }

    @Test
    fun `data attr trigger resolves via callback`() {
        val engine = RulesEngine(
            AnalyticsCollectorRules(
                pageRules = emptyList(),
                eventTriggers = listOf(
                    AnalyticsEventTriggerRule("add_to_cart", "click_data_attr_equals",
                        "data-action", "add-to-cart"),
                ),
                fieldExtractors = emptyList(),
            )
        )
        val attrs = mapOf("data-action" to "add-to-cart")
        assertEquals("add_to_cart",
            engine.matchTouchEvent(null, null, "View") { attrs[it] })
        assertNull(engine.matchTouchEvent(null, null, "View") { null })
    }

    @Test
    fun `order confirmation double gate and negative guard`() {
        val engine = rulesEngine()
        assertTrue(engine.isOrderConfirmation("/siparis-onay/123", emptyList()))
        assertTrue(engine.isOrderConfirmation("/x", listOf("Siparişiniz Alındı")))
        assertFalse(engine.isOrderConfirmation("/siparis-onay/123", listOf("Ödeme Alınamadı")))
        val noRules = RulesEngine(
            AnalyticsCollectorRules(emptyList(), emptyList(), emptyList()))
        assertFalse(noRules.isOrderConfirmation("/siparis-onay/123", listOf("Teşekkürler")))
    }

    @Test
    fun `order fields extracted from headings`() {
        val (orderNo, total) = rulesEngine().extractOrderFields(
            listOf("Sipariş No: #1001", "Toplam 1.499,90 TL"))
        assertEquals("1001", orderNo)
        assertEquals(1499.90, total!!, 0.01)
    }

    @Test
    fun `field extractors parse segments and transform`() {
        val engine = rulesEngine()
        val out = engine.extractFields("/kategori/p-12345", null, null)
        assertEquals("12345", out["product_id"])
        assertEquals("kategori", out["category"])
    }

    @Test
    fun `datalayer path extractor`() {
        val engine = RulesEngine(
            AnalyticsCollectorRules(
                pageRules = emptyList(),
                eventTriggers = emptyList(),
                fieldExtractors = listOf(
                    AnalyticsFieldExtractorRule("sku", "datalayer_path",
                        "ecommerce.items.0.sku", "none", null),
                ),
            )
        )
        val dl = JSONObject("""{"ecommerce": {"items": [{"sku": "SKU-1"}]}}""")
        assertEquals("SKU-1", engine.extractFields("/", null, dl)["sku"])
    }

    @Test
    fun `collector config parses remote json`() {
        val json = JSONObject("""{
            "enabled": true,
            "consent_mode": "auto_grant",
            "capture_query": true,
            "idle_timeout_ms": 120000,
            "platform_preset": "generic",
            "endpoint": "https://ingest.example.com",
            "page_rules": [{"page_type": "pdp", "match_source": "url_path_contains", "match_target": "/p/"}],
            "event_triggers": [{"event": "add_to_cart", "trigger_type": "click_button_text", "value": "sepete"}],
            "field_extractors": [{"target_field": "sku", "source_type": "datalayer_path", "key": "ecommerce.items.0.sku"}]
        }""")
        val cfg = AnalyticsCollectorConfig.parse(json)!!
        assertTrue(cfg.enabled)
        assertEquals("auto_grant", cfg.consentMode)
        assertEquals(120000L, cfg.idleTimeoutMs)
        assertEquals("https://ingest.example.com", cfg.endpoint)
        assertEquals(1, cfg.pageRules.size)
        assertEquals("ecommerce.items.0.sku", cfg.fieldExtractors[0].key)
        assertNull(AnalyticsCollectorConfig.parse(JSONObject("""{"page_rules": []}""")))
    }

    @Test
    fun `collector config parses mobile auto-track toggles`() {
        val json = JSONObject("""{
            "enabled": true,
            "auto_track_screens": false,
            "auto_track_touches": true,
            "auto_hook_firebase": false
        }""")
        val cfg = AnalyticsCollectorConfig.parse(json)!!
        assertEquals(false, cfg.autoTrackScreens)
        assertEquals(true, cfg.autoTrackTouches)
        assertEquals(false, cfg.autoHookFirebase)

        val absent = AnalyticsCollectorConfig.parse(JSONObject("""{"enabled": true}"""))!!
        assertNull(absent.autoTrackScreens)
        assertNull(absent.autoTrackTouches)
        assertNull(absent.autoHookFirebase)
    }
}
