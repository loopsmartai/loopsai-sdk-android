package com.loopsai.analytics

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

// MARK: - Remote `analyticsConfig` model (widget-config `zestConfig` node parity)

data class AnalyticsPageRule(
    val pageType: String,
    val matchSource: String,
    val matchTarget: String,
    val priority: String?,
)

data class AnalyticsEventTriggerRule(
    val event: String,
    val triggerType: String,
    val attrName: String?,
    val value: String,
)

data class AnalyticsFieldExtractorRule(
    val targetField: String,
    val sourceType: String,
    val key: String,
    val transform: String?,
    val priority: String?,
)

/** `/api/widget-config/{agentId}?platform=android` response `zestConfig` node. */
data class AnalyticsCollectorConfig(
    val enabled: Boolean,
    val consentMode: String?,
    val captureQuery: Boolean?,
    val idleTimeoutMs: Long?,
    val platformPreset: String?,
    val endpoint: String?,
    val autoTrackScreens: Boolean?,
    val autoTrackTouches: Boolean?,
    val autoHookFirebase: Boolean?,
    val pageRules: List<AnalyticsPageRule>,
    val eventTriggers: List<AnalyticsEventTriggerRule>,
    val fieldExtractors: List<AnalyticsFieldExtractorRule>,
) {
    companion object {
        private const val MAX_RULES = 30

        fun parse(json: JSONObject?): AnalyticsCollectorConfig? {
            json ?: return null
            if (!json.has("enabled") || json.opt("enabled") !is Boolean) return null
            return AnalyticsCollectorConfig(
                enabled = json.getBoolean("enabled"),
                consentMode = if (json.isNull("consent_mode")) null
                    else json.optString("consent_mode", null as String?),
                captureQuery = if (json.isNull("capture_query")) null else json.optBoolean("capture_query"),
                idleTimeoutMs = if (json.isNull("idle_timeout_ms")) null else json.optLong("idle_timeout_ms"),
                platformPreset = if (json.isNull("platform_preset")) null
                    else json.optString("platform_preset", null as String?),
                // `optString` turns an explicit JSON `null` into the literal
                // text "null" (org.json quirk), not the fallback — check
                // isNull first; a non-URL value would also crash Transport.
                endpoint = if (json.isNull("endpoint")) null
                    else json.optString("endpoint", null as String?)
                        ?.takeIf { it.isNotEmpty() }
                        ?.takeIf { ep ->
                            runCatching { java.net.URL(ep) }.getOrNull()
                                ?.let { (it.protocol == "https" || it.protocol == "http") &&
                                    !it.host.isNullOrEmpty() } == true
                        },
                autoTrackScreens = if (json.isNull("auto_track_screens")) null else json.optBoolean("auto_track_screens"),
                autoTrackTouches = if (json.isNull("auto_track_touches")) null else json.optBoolean("auto_track_touches"),
                autoHookFirebase = if (json.isNull("auto_hook_firebase")) null else json.optBoolean("auto_hook_firebase"),
                pageRules = parsePageRules(json.optJSONArray("page_rules")),
                eventTriggers = parseTriggers(json.optJSONArray("event_triggers")),
                fieldExtractors = parseExtractors(json.optJSONArray("field_extractors")),
            )
        }

        private fun parsePageRules(arr: JSONArray?): List<AnalyticsPageRule> {
            arr ?: return emptyList()
            return (0 until minOf(arr.length(), MAX_RULES)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val pt = o.optString("page_type").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val ms = o.optString("match_source").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val mt = o.optString("match_target").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                AnalyticsPageRule(pt, ms, mt, o.optString("priority", null as String?))
            }
        }

        private fun parseTriggers(arr: JSONArray?): List<AnalyticsEventTriggerRule> {
            arr ?: return emptyList()
            return (0 until minOf(arr.length(), MAX_RULES)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val ev = o.optString("event").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val tt = o.optString("trigger_type").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                AnalyticsEventTriggerRule(ev, tt,
                    o.optString("attr_name", null as String?),
                    o.optString("value"))
            }
        }

        private fun parseExtractors(arr: JSONArray?): List<AnalyticsFieldExtractorRule> {
            arr ?: return emptyList()
            return (0 until minOf(arr.length(), MAX_RULES)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val tf = o.optString("target_field").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val st = o.optString("source_type").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val key = o.optString("key").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                AnalyticsFieldExtractorRule(tf, st, key,
                    o.optString("transform", null as String?),
                    o.optString("priority", null as String?))
            }
        }
    }
}

/** `page_rules + event_triggers + field_extractors` combined view. */
data class AnalyticsCollectorRules(
    val pageRules: List<AnalyticsPageRule>,
    val eventTriggers: List<AnalyticsEventTriggerRule>,
    val fieldExtractors: List<AnalyticsFieldExtractorRule>,
) {
    constructor(config: AnalyticsCollectorConfig) : this(
        config.pageRules, config.eventTriggers, config.fieldExtractors,
    )
}

// MARK: - Native rules engine

/**
 * Web `rules-engine.ts` counterpart — same rule vocabulary, native signals:
 * `url_path_*` → screen path + deep-link query; `dom_*`/`click_*` →
 * View hierarchy; `datalayer_event_name` → canonical event name;
 * `confirm_*` → screen name + heading texts (dual-gated).
 */
internal class RulesEngine(val rules: AnalyticsCollectorRules) {

    companion object {
        private val FAILURE_HEADING_RE = Regex(
            """hata|error|fail|ba[şs]ar[ıi]s[ıi]z|iade|iptal|refund|cancel|declin|[öo]deme\s*al[ıi]?namad""",
            RegexOption.IGNORE_CASE)
        private val CONFIRM_HEADING_RE = Regex(
            """teşekkür|tesekkur|thank ?you|sipariş\w*\s*al[ıi]?n\w*|order\w*\s*(confirm|receiv|complet|success)|sat[ıi]?n al""",
            RegexOption.IGNORE_CASE)
        private val FORBIDDEN_PATH_SEGMENTS = setOf("__proto__", "constructor", "prototype")

        val ORDER_NO_RE = Regex(
            """(?:(?:sipari[şs]\s*(?:no|numaras[ıi]|kodu|#)|order\s*(?:no|number|id|#)|#)\s*[:#-]?\s*([A-Za-z0-9-]{4,40})|(?:sipari[şs]|order|numara)\s*[:#-]?\s*(?=[A-Za-z0-9-]*\d)([A-Za-z0-9-]{4,40}))""",
            RegexOption.IGNORE_CASE)

        private val GRAND_TOTAL_RE = Regex(
            """(?:genel\s*toplam|ödenecek\s*tutar|grand\s*total|order\s*total)\s*[:#.]?\s*(?:TL|₺|TRY|\$|USD|€|EUR|£|GBP)?\s*([0-9][0-9.,\s]{0,15})""",
            RegexOption.IGNORE_CASE)

        private val TOTAL_RE = Regex(
            """(?:toplam|total|amount)\s*[:#.]?\s*(?:TL|₺|TRY|\$|USD|€|EUR|£|GBP)?\s*([0-9][0-9.,\s]{0,15})""",
            RegexOption.IGNORE_CASE)

        private val SUBTOTAL_EXCLUDE_RE = Regex(
            """sub\s*-?\s*total|ara\s*toplam|tax|vergi|kdv|shipping|kargo|teslimat|discount|indirim""",
            RegexOption.IGNORE_CASE)
    }

    // MARK: - Page rules

    fun matchPageType(
        path: String,
        deepLinkUri: Uri?,
        classNames: List<String>,
        identifiers: List<String>,
    ): String? {
        val sorted = rules.pageRules.sortedByDescending {
            (it.priority ?: "fallback") == "override"
        }
        for (rule in sorted) {
            if (matchesPage(rule, path, deepLinkUri, classNames, identifiers)) return rule.pageType
        }
        return null
    }

    private fun matchesPage(
        rule: AnalyticsPageRule,
        path: String,
        deepLinkUri: Uri?,
        classNames: List<String>,
        identifiers: List<String>,
    ): Boolean {
        val target = rule.matchTarget.lowercase()
        return when (rule.matchSource) {
            "url_path_contains" -> path.lowercase().contains(target)
            // Segment-boundary match: `/p` hits `/product` but not `/profile`.
            // A target already ending in "/" ("/p/", "/") is already
            // segment-bounded — requiring one more "/" after it would reject
            // every descendant ("/p/42", any non-root path).
            "url_path_prefix" -> {
                val p = path.lowercase()
                if (target.endsWith("/")) p.startsWith(target) else p == target || p.startsWith("$target/")
            }
            "url_query_param" ->
                deepLinkUri?.takeIf { it.isHierarchical }
                    ?.queryParameterNames?.any { it.lowercase() == target } == true
            "dom_class_exists" -> classNames.any { it.lowercase().contains(target) }
            "dom_id_exists" -> identifiers.any { it == rule.matchTarget }
            else -> false
        }
    }

    // MARK: - Triggers

    fun matchTouchEvent(
        buttonText: String?,
        identifier: String?,
        className: String,
        dataAttrValue: ((String) -> String?)? = null,
    ): String? {
        val text = buttonText?.lowercase()
        for (rule in rules.eventTriggers) {
            when (rule.triggerType) {
                "click_button_text" ->
                    if (text != null && text.contains(rule.value.lowercase())) return rule.event
                "click_id_equals" ->
                    if (identifier == rule.value) return rule.event
                "click_data_attr_equals" -> {
                    val attr = rule.attrName ?: continue
                    val v = dataAttrValue?.invoke(attr) ?: continue
                    if (rule.value.isEmpty() || v == rule.value) return rule.event
                }
                "click_class_contains" ->
                    if (className.lowercase().contains(rule.value.lowercase())) return rule.event
                else -> {}
            }
        }
        return null
    }

    fun matchDataLayerEvent(name: String): String? =
        rules.eventTriggers
            .firstOrNull { it.triggerType == "datalayer_event_name" && it.value == name }
            ?.event

    /** Dual-gated order confirmation — `confirm_*` rules + negative guard. */
    fun isOrderConfirmation(path: String, headingTexts: List<String>): Boolean {
        val hasUrlRule = rules.eventTriggers.any {
            it.triggerType == "confirm_url_contains" &&
                path.lowercase().contains(it.value.lowercase())
        }
        val headingRules = rules.eventTriggers.filter { it.triggerType == "confirm_heading_contains" }
        val headingHit = headingRules.isNotEmpty() && headingTexts.any { text ->
            CONFIRM_HEADING_RE.containsMatchIn(text) && headingRules.any { rule ->
                rule.value.isEmpty() || text.lowercase().contains(rule.value.lowercase())
            }
        }
        if (headingTexts.any { FAILURE_HEADING_RE.containsMatchIn(it) }) return false
        return hasUrlRule || headingHit
    }

    fun extractOrderFields(headingTexts: List<String>): Pair<String?, Double?> {
        var orderNo: String? = null
        var specificTotal: Double? = null
        var fallbackTotal: Double? = null
        val stopWords = setOf(
            "confirmed", "received", "completed", "success",
            "alindi", "alındı", "tamamlandi", "tamamlandı"
        )
        for (text in headingTexts) {
            if (orderNo == null) {
                val m = ORDER_NO_RE.find(text)
                val raw = m?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
                    ?: m?.groupValues?.getOrNull(2)?.takeIf { it.isNotEmpty() }
                if (raw != null && raw.lowercase() !in stopWords) {
                    orderNo = Sanitizer.normalizeTransactionId(raw)
                }
            }
            val grand = GRAND_TOTAL_RE.find(text)?.groupValues?.getOrNull(1)
                ?.let { Sanitizer.parseNumber(it) }
            if (grand != null) {
                specificTotal = grand
            } else if (!SUBTOTAL_EXCLUDE_RE.containsMatchIn(text)) {
                TOTAL_RE.find(text)?.groupValues?.getOrNull(1)
                    ?.let { Sanitizer.parseNumber(it) }
                    ?.let { fallbackTotal = it }
            }
        }
        return orderNo to (specificTotal ?: fallbackTotal)
    }

    // MARK: - Field extractors

    fun extractFields(
        path: String,
        deepLinkUri: Uri?,
        datalayerEvent: JSONObject?,
    ): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (rule in rules.fieldExtractors) {
            if (out.containsKey(rule.targetField) && (rule.priority ?: "fallback") != "override") continue
            val raw = rawValue(rule, path, deepLinkUri, datalayerEvent) ?: continue
            val value = applyTransform(raw, rule.transform ?: "none") ?: continue
            if (value.isNotEmpty()) out[rule.targetField] = value
        }
        return out
    }

    fun enrichPayload(payload: JSONObject, path: String, deepLinkUri: Uri? = null): JSONObject {
        if (rules.fieldExtractors.isEmpty()) return payload
        for (rule in rules.fieldExtractors) {
            val key = canonicalTargetKey(rule.targetField)
            val isOverride = (rule.priority ?: "fallback") == "override"
            val raw = rawValue(rule, path, deepLinkUri, payload) ?: continue
            val value = applyTransform(raw, rule.transform ?: "none")?.takeIf { it.isNotEmpty() } ?: continue
            if (rule.targetField.startsWith("item.")) {
                applyToFirstItem(payload, key, value, isOverride)
            } else {
                if (!isOverride && payload.has(key) && !payload.isNull(key)) continue
                payload.put(key, value)
            }
        }
        return payload
    }

    /** `item.*` targets apply inside the nested item object the collector
     * actually parses (`item` → `items[0]` → `ecommerce.items[0]`), not as a
     * flattened outer key the parser would never read. */
    private fun applyToFirstItem(payload: JSONObject, key: String, value: String, override: Boolean) {
        fun apply(into: JSONObject) {
            if (override || !into.has(key) || into.isNull(key)) into.put(key, value)
        }
        val item = payload.optJSONObject("item")
        val items = payload.optJSONArray("items")
        val ecom = payload.optJSONObject("ecommerce")
        when {
            item != null -> apply(item)
            items != null && items.length() > 0 -> items.optJSONObject(0)?.let(::apply)
            ecom?.optJSONArray("items")?.length() ?: 0 > 0 ->
                ecom!!.optJSONArray("items")!!.optJSONObject(0)?.let(::apply)
            else -> payload.put("item", JSONObject().put(key, value))
        }
    }

    private fun canonicalTargetKey(targetField: String): String = when (targetField) {
        "item.product_id", "product_code" -> "product_id"
        "item.item_id" -> "item_id"
        "item.product_main_id" -> "product_main_id"
        "item.sku" -> "sku"
        "item.name" -> "item_name"
        "item.category" -> "item_category"
        "item.brand" -> "item_brand"
        "item.variant" -> "item_variant"
        "item.price" -> "price"
        "item.currency", "purchase.currency", "cart.currency" -> "currency"
        "item.quantity" -> "quantity"
        "purchase.transaction_id", "tx" -> "transaction_id"
        "purchase.value", "cart.value" -> "value"
        else -> targetField
    }

    private fun rawValue(
        rule: AnalyticsFieldExtractorRule,
        path: String,
        deepLinkUri: Uri?,
        datalayerEvent: JSONObject?,
    ): String? = when (rule.sourceType) {
        "url_path_segment" -> pathSegment(path, rule.key)
        "url_query_param" -> deepLinkUri?.takeIf { it.isHierarchical }?.getQueryParameter(rule.key)
        "datalayer_path" -> datalayerValue(datalayerEvent, rule.key)
        "dom_id_text" ->
            // Native view-hierarchy snapshot (AutoTracker) — identifier →
            // visible text. `dom_data_attr` maps to content descriptions.
            datalayerEvent?.optJSONObject("__dom_ids")?.optString(rule.key)
                ?.takeIf { it.isNotEmpty() } ?: datalayerValue(datalayerEvent, rule.key)
        "dom_class_text" ->
            datalayerEvent?.optJSONObject("__dom_classes")?.optString(rule.key)
                ?.takeIf { it.isNotEmpty() } ?: datalayerValue(datalayerEvent, rule.key)
        "dom_data_attr" ->
            datalayerEvent?.optJSONObject("__dom_attrs")?.optString(rule.key)
                ?.takeIf { it.isNotEmpty() } ?: datalayerValue(datalayerEvent, rule.key)
        else -> null
    }

    private fun pathSegment(path: String, key: String): String? {
        val segs = path.split('/').filter { it.isNotEmpty() }
        return when (key) {
            "first" -> segs.firstOrNull()
            "second" -> segs.getOrNull(1)
            "last" -> segs.lastOrNull()
            "after_p_dash" -> {
                val last = segs.lastOrNull() ?: return null
                val dash = last.lastIndexOf('-')
                if (dash > 0 && last.substring(0, dash).lowercase().endsWith("p")) {
                    last.substring(dash + 1)
                } else null
            }
            else -> key.toIntOrNull()?.takeIf { it in segs.indices }?.let { segs[it] }
        }
    }

    private fun datalayerValue(event: JSONObject?, path: String): String? {
        event ?: return null
        val normalized = path.replace(Regex("""\[(\d+)\]"""), ".$1")
        val segments = normalized.split('.').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > 10 ||
            segments.any { FORBIDDEN_PATH_SEGMENTS.contains(it) }) return null
        var current: Any? = event
        for (seg in segments) {
            current = when (current) {
                is JSONObject -> current.opt(seg)
                is JSONArray -> seg.toIntOrNull()?.let { idx ->
                    if (idx in 0 until current.length()) current.opt(idx) else null
                }
                else -> null
            }
            if (current == null || current === JSONObject.NULL) return null
        }
        return when (current) {
            is String -> current
            is Number -> current.toString()
            else -> null
        }
    }

    private fun applyTransform(raw: String, transform: String): String? = when (transform) {
        "none" -> raw
        "before_dash" -> raw.substringBefore('-')
        "after_dash" -> raw.substringAfter('-', "")
        "digits_only" -> raw.filter { it.isDigit() }.takeIf { it.isNotEmpty() }
        "parse_price" -> Sanitizer.parseNumber(raw)?.toString()
        "uppercase" -> raw.uppercase()
        else -> raw
    }
}
