package com.loopsai.analytics

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Native data-layer collector — dispatcher feed, dedup gates, screen contexts. */
class DataLayerCollectorTest {

    private lateinit var f: EmitterFixture
    private lateinit var core: LoopsAIAnalytics.Core

    @Before
    fun setUp() {
        Dedup.reset()
        Dedup.now = { System.currentTimeMillis() }
        ProductCatalog.clear()
        SessionAttribution.clear()
        f = EmitterFixture()
        core = f.makeCore()
        LoopsAIAnalytics.core = core
        core.start()
        f.flush()
    }

    @After
    fun tearDown() {
        LoopsAIAnalytics.core = null
        Dedup.reset()
        Dedup.now = { System.currentTimeMillis() }
        ProductCatalog.clear()
        SessionAttribution.clear()
    }

    private fun flush() = f.flush()

    @Test
    fun `add to cart ingests and remembers item`() {
        DataLayerCollector.ingest("add_to_cart",
            JSONObject("""{"items": [{"product_id": "p1", "price": 10.0}]}"""))
        flush()
        assertEquals(listOf("app_session_start", "add_to_cart"), f.transport.names)
        assertEquals(listOf("p1"), f.store.rememberedCartItems().map { it["product_id"] })
    }

    @Test
    fun `widget add to cart swallows dispatcher echo`() {
        f.emitter.emitWidgetEvent("add_to_cart", null, "widget", mapOf("product_id" to "p1"))
        flush()
        DataLayerCollector.ingest("add_to_cart",
            JSONObject("""{"items": [{"product_id": "p1"}]}"""))
        flush()
        assertEquals(listOf("app_session_start", "add_to_cart"), f.transport.names)
        assertTrue(f.store.rememberedCartItems().isEmpty())
    }

    @Test
    fun `remove from cart forgets item`() {
        f.store.rememberCartItem(mapOf("product_id" to "p1"))
        DataLayerCollector.ingest("remove_from_cart",
            JSONObject("""{"items": [{"product_id": "p1"}]}"""))
        flush()
        assertTrue(f.store.rememberedCartItems().isEmpty())
        assertEquals("remove_from_cart", f.transport.names.last())
    }

    @Test
    fun `search submit debounced by query length`() {
        DataLayerCollector.ingest("search", JSONObject("""{"search_term": "shoes"}"""))
        DataLayerCollector.ingest("search", JSONObject("""{"search_term": "bootss"}"""))
        flush()
        assertEquals(2, f.transport.names.count { it == "search_submit" })
        DataLayerCollector.ingest("search", JSONObject("""{"search_term": "boatss"}"""))
        flush()
        assertEquals(2, f.transport.names.count { it == "search_submit" })
    }

    @Test
    fun `search query only when captureQuery`() {
        DataLayerCollector.ingest("search", JSONObject("""{"search_term": "shoes"}"""))
        flush()
        val props = f.transport.all.last().getJSONObject("properties")
        assertEquals(5, props.getInt("query_length"))
        assertTrue(!props.has("query"))
        core.remoteCaptureQuery = true
        Dedup.reset()
        DataLayerCollector.ingest("search", JSONObject("""{"search_term": "boots"}"""))
        flush()
        assertEquals("boots", f.transport.all.last().getJSONObject("properties").getString("query"))
    }

    @Test
    fun `begin checkout gated per visit`() {
        DataLayerCollector.ingest("begin_checkout", JSONObject("{}"))
        DataLayerCollector.ingest("begin_checkout", JSONObject("{}"))
        flush()
        assertEquals(1, f.transport.names.count { it == "begin_checkout" })
        f.emitter.screen("cart", "/cart", null)
        flush()
        DataLayerCollector.ingest("begin_checkout", JSONObject("{}"))
        flush()
        assertEquals(2, f.transport.names.count { it == "begin_checkout" })
    }

    @Test
    fun `purchase gated per visit and marks dom purchase`() {
        DataLayerCollector.ingest("purchase",
            JSONObject("""{"transaction_id": "tx-1", "value": 10.0}"""))
        DataLayerCollector.ingest("purchase",
            JSONObject("""{"transaction_id": "tx-2", "value": 20.0}"""))
        flush()
        assertEquals(1, f.transport.names.count { it == "purchase_completed" })
        val props = f.transport.all.last().getJSONObject("properties")
        assertTrue(props.getBoolean("client_observed"))
        assertEquals("tx-1", props.getString("transaction_id"))
    }

    @Test
    fun `widget purchase swallows dispatcher echo`() {
        f.emitter.emitWidgetEvent("purchase_completed", null, "widget",
            mapOf("transaction_id" to "tx-9", "value" to 10.0))
        flush()
        DataLayerCollector.ingest("purchase",
            JSONObject("""{"transaction_id": "tx-9", "value": 10.0}"""))
        flush()
        assertEquals(1, f.transport.names.count { it == "purchase_completed" })
    }

    @Test
    fun `view item list loopsai skipped`() {
        DataLayerCollector.ingest("view_item_list",
            JSONObject("""{"item_list_id": "loopsai", "items": [{"product_id": "p1"}]}"""))
        flush()
        assertTrue(f.transport.all.isEmpty())
    }

    @Test
    fun `view item list emits listing screen`() {
        DataLayerCollector.ingest("view_item_list",
            JSONObject("""{"item_list_id": "cat-shoes", "items": [{"product_id": "p1"}]}"""))
        flush()
        val ev = f.transport.all.last()
        assertEquals("screen_view", ev.getString("name"))
        assertEquals("listing",
            ev.getJSONObject("properties").getJSONObject("screen_context").getString("kind"))
    }

    @Test
    fun `view item emits detail screen`() {
        DataLayerCollector.ingest("view_item",
            JSONObject("""{"items": [{"product_id": "p9", "item_name": "Oxford", "price": 99.0}]}"""))
        flush()
        val ev = f.transport.all.last()
        assertEquals("screen_view", ev.getString("name"))
        val ctx = ev.getJSONObject("properties").getJSONObject("screen_context")
        assertEquals("detail", ctx.getString("kind"))
        assertEquals("p9", ctx.getJSONObject("item").getString("product_id"))
    }

    @Test
    fun `listing item click remembered in catalog`() {
        DataLayerCollector.ingest("select_item",
            JSONObject("""{"items": [{"product_id": "p7", "item_name": "Deri"}]}"""))
        flush()
        assertEquals("listing_item_click", f.transport.names.last())
        assertTrue(ProductCatalog.lookup("p7") != null)
    }

    @Test
    fun `variant filter sort events pass through`() {
        DataLayerCollector.ingest("variant_change",
            JSONObject("""{"items": [{"product_id": "p1", "item_variant": "L"}]}"""))
        DataLayerCollector.ingest("filter_apply",
            JSONObject("""{"filter_name": "size", "filter_value": "42"}"""))
        DataLayerCollector.ingest("sort_change", JSONObject("""{"sort_by": "price_asc"}"""))
        flush()
        assertEquals(
            listOf("app_session_start", "variant_change", "filter_apply", "sort_change"),
            f.transport.names,
        )
        val filter = f.transport.all[2].getJSONObject("properties")
        assertEquals("size", filter.getString("filter_name"))
        assertEquals("42", filter.getString("filter_value"))
    }

    @Test
    fun `remote disabled core drops events`() {
        core.stop()
        DataLayerCollector.ingest("add_to_cart",
            JSONObject("""{"items": [{"product_id": "p1"}]}"""))
        flush()
        assertTrue(f.transport.all.isEmpty())
    }

    @Test
    fun `link click classifies contact and external`() {
        DataLayerCollector.ingest("link_click", JSONObject("""{"href": "tel:+905551112233"}"""))
        DataLayerCollector.ingest("link_click",
            JSONObject("""{"url": "https://shop.example.com/item?secret=1"}"""))
        flush()
        val links = f.transport.all.filter { it.getString("name") == "link_click" }
        assertEquals(2, links.size)
        assertEquals("contact", links[0].getJSONObject("properties").getString("link_type"))
        assertEquals("external", links[1].getJSONObject("properties").getString("link_type"))
        assertEquals("shop.example.com", links[1].getJSONObject("properties").getString("link_target"))
    }

    @Test
    fun `search results update carries timing and zero results`() {
        DataLayerCollector.ingest("search_results_update",
            JSONObject("""{"search_id": "s-1", "trigger": "filter", "result_count": 0, "response_ms": 120, "api_ms": 80}"""))
        flush()
        val ev = f.transport.all.last { it.getString("name") == "search_results_update" }
        val p = ev.getJSONObject("properties")
        assertEquals("s-1", p.getString("search_id"))
        assertEquals("filter", p.getString("trigger"))
        assertEquals(true, p.getBoolean("zero_results"))
        assertEquals(120, p.getInt("response_ms"))
        assertEquals(80, p.getInt("api_ms"))
    }

    @Test
    fun `scroll depth included on screen exit`() {
        f.emitter.screen("home", "/home", null)
        f.flush()
        AutoTracker.recordScrollDepthPct(75)
        f.emitter.screen("next", "/next", null)
        f.flush()
        val exit = f.transport.all.last { it.getString("name") == "screen_exit" }
        assertEquals(75, exit.getJSONObject("properties").getInt("scroll_depth_pct"))
    }
}
