package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Payload hygiene — port of the web collector's `core/sanitizer.ts`.
 *
 * Same contract as web: no free text, no PII-shaped values, bounded lengths.
 * Merchant-supplied properties pass through this before they reach the wire —
 * it is defense-in-depth, not a trusted boundary.
 */
internal object Sanitizer {

    // MARK: - String bounds

    /** Trim + cap; null for empty/non-string. Port of `boundedString`. */
    fun boundedString(value: Any?, max: Int = 200): String? {
        val s = (value as? String)?.trim() ?: return null
        if (s.isEmpty()) return null
        return if (s.length > max) s.substring(0, max) else s
    }

    /** Bounded + email/phone-like values dropped. Port of `safeCode`. */
    fun safeCode(value: Any?, max: Int = 60): String? {
        val s = boundedString(value, max) ?: return null
        if (EMAIL_RE.containsMatchIn(s) || LONG_DIGITS_RE.containsMatchIn(s)) return null
        return s
    }

    fun safeProductCode(value: Any?, max: Int = 120): String? {
        val s = boundedString(value, max) ?: return null
        if (EMAIL_RE.containsMatchIn(s) || !SAFE_PRODUCT_CODE_RE.matches(s)) return null
        return s
    }

    /** Bounded free text with only email-shaped values dropped — unlike
     * [safeCode], a model number or variant label is free to contain a long
     * digit run (product names/variants are not phone numbers). */
    fun safeText(value: Any?, max: Int = 200): String? {
        val s = boundedString(value, max) ?: return null
        return if (EMAIL_RE.containsMatchIn(s)) null else s
    }

    // MARK: - Path sanitize (port of sanitizePathname)

    private val SENSITIVE_ROUTE_KEYS = setOf(
        "account", "my-account", "profile", "user", "users", "customer", "customers",
        "member", "members", "patient", "patients", "lead", "leads", "me", "u",
        "order", "orders", "order_id", "order-id", "order-confirmation", "order-received",
        "thank-you", "invoice", "invoices", "receipt", "token", "access-token", "api-token",
        "reset", "reset-password", "password-reset", "invite", "verify", "verification",
        "verify-email", "email-verification", "confirm", "confirmation", "unsubscribe",
        "subscription", "subscriptions", "track", "tracking", "auth", "session",
        "email", "phone", "user_id", "user-id", "customer_id", "customer-id",
        // TR routes
        "hesap", "hesabim", "hesabım", "profil", "uye", "üye", "uyelik", "üyelik",
        "musteri", "müşteri", "kullanici", "kullanıcı", "siparis", "sipariş",
        "siparislerim", "siparişlerim", "sifre", "şifre", "sifre-sifirla", "şifre-sıfırla",
        "sifremi-unuttum", "dogrulama", "doğrulama", "davet", "fatura", "faturalar",
        "takip", "kargo-takip", "abonelik", "sepetim",
        // TR order-confirmation / thank-you routes — later path segments may
        // carry order numbers or personal data.
        "siparis-onay", "siparis-onayi", "sipariş-onayı", "siparis-sonuc", "siparis-sonucu",
        "odeme-sonuc", "odeme-sonucu", "tesekkur", "tesekkurler", "teşekkür", "teşekkürler",
    )

    private val UNSAFE_SEGMENT_CHARS_RE = Regex("""[/?#\\]""")
    private val IDENTIFIER_RES = listOf(
        Regex("""^\+?[\d(). -]{7,}$"""),
        Regex("""^\d{5,}$"""),
        Regex("""^[0-9a-f]{8}-[0-9a-f-]{27,}$""", RegexOption.IGNORE_CASE),
        Regex("""^[0-9a-f]{16,}$""", RegexOption.IGNORE_CASE),
        Regex("""^(?=.*[a-z])(?=.*[A-Z])(?=.*\d)[a-zA-Z0-9_-]{20,}$"""),
        Regex("""^(?=.*\d)[a-zA-Z0-9]{20,}$"""),
        Regex("""^[a-zA-Z0-9]{24,}$"""),
        Regex("""^[a-zA-Z0-9_-]{40,}$"""),
    )

    private fun looksLikeIdentifier(segment: String): Boolean {
        if (EMAIL_RE.containsMatchIn(segment)) return true
        if (segment.count { it.isDigit() } >= 6) return true
        return IDENTIFIER_RES.any { it.matches(segment) }
    }

    /**
     * `/`-prefixed, query/hash-free route with sensitive segments redacted.
     * Output contract: starts with `/`, no `?`/`#`, ≤200 chars.
     */
    fun sanitizePath(path: String): String {
        var p = path
        val schemeIdx = p.indexOf("://")
        if (schemeIdx >= 0) {
            p = p.substring(schemeIdx + 3)
            val slash = p.indexOf('/')
            p = if (slash >= 0) p.substring(slash) else "/"
        }
        p = p.substringBefore('?').substringBefore('#')

        val segments = p.split('/').filter { it.isNotEmpty() }
        var redactRest = false
        val safeSegments = segments.take(12).map { raw ->
            val segment = try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (_: Exception) {
                raw
            }
            val lower = segment.lowercase()
            when {
                redactRest -> ":redacted"
                SENSITIVE_ROUTE_KEYS.contains(lower) -> {
                    redactRest = true
                    lower
                }
                looksLikeIdentifier(segment) -> ":redacted"
                else -> boundedString(segment.replace(UNSAFE_SEGMENT_CHARS_RE, ""), 60) ?: ":redacted"
            }
        }
        val safePath = "/" + safeSegments.joinToString("/")
        return if (safePath.length > 200) safePath.substring(0, 197) + "..." else safePath
    }

    // MARK: - Properties hygiene (port of sanitizeWidgetProperties)

    private const val MAX_NAME_LEN = 80
    private const val MAX_PROP_KEYS = 60
    private const val MAX_KEY_LEN = 60
    private const val MAX_STRING_LEN = 120
    private const val MAX_ITEMS = 20
    private const val MAX_ITEM_KEYS = 20
    private const val MAX_VARIANT_IDS = 20
    private const val MAX_PROPS_BYTES = 8 * 1024

    private val SAFE_KEY_RE = Regex("""^[A-Za-z0-9_.:-]+$""")
    private val DENY_KEY_RE = Regex(
        """(^|[_.:-])(e[_-]?mail|phone|tel|mobile|password|passwd|secret|token|auth|ssn|card|iban|address|adres|street|postcode|zip|latitude|longitude|lat|lng|coordinates?|url|uri|href|link|referrer|path|image|thumbnail|src|name|search|query|q|keyword|message|prompt|question|answer|reply|comment|text|utterance|input)($|[_.:-])""",
        RegexOption.IGNORE_CASE,
    )
    private val COUNT_KEY_RE = Regex("""_(length|count|len)$""")
    private val SAFE_NAME_KEY_RE = Regex("""^(item_name|item_list_name|list_name|promotion_name|creative_name)$""")
    private val SAFE_PROPERTY_KEYS = setOf(
        "search_source", "is_search_mode", "is_product_search", "is_auto_message",
        "message_id", "card_action", "product_card_id", "link_type", "link_domain",
        "click_source", "question_source",
    )

    /** camelCase boundary: `DENY_KEY_RE` only sees delimiter-split tokens, so
     * `shippingAddress` / `firstName` are delimited before the check. */
    private fun delimitKey(k: String): String =
        k.replace(Regex("""([a-z0-9])([A-Z])"""), "$1_$2")

    /** Long product/barcode ids exempt from phone-like redaction. */
    private val SAFE_ID_VALUE_KEYS = setOf(
        "item_id", "product_id", "product_main_id", "sku", "conversation_id",
        "message_id", "outfit_id", "transaction_id", "widget_config_version",
        "agent_version",
    )
    private val SAFE_PRODUCT_CODE_RE = Regex("""^[A-Za-z0-9_.:/-]{1,120}$""")
    private val FORBIDDEN_PROP_KEYS = setOf("__proto__", "constructor", "prototype")

    private val EMAIL_RE = Regex("""[\w.+-]+@[\w.-]+\.[a-z]{2,}""", RegexOption.IGNORE_CASE)
    private val LONG_DIGITS_RE = Regex("""\d[\d\s().-]{8,}\d""")

    /** null = drop the value (JS `undefined` semantics). `key` carries the
     * safe-id exemption. */
    private fun cleanPrimitive(v: Any?, key: String? = null): Any? = when (v) {
        null, JSONObject.NULL -> JSONObject.NULL
        is Boolean -> v
        is Int, is Long, is Double, is Float -> {
            val d = (v as Number).toDouble()
            if (d.isFinite()) v else null
        }
        is String -> {
            val exemptFromLongDigits =
                key != null && SAFE_ID_VALUE_KEYS.contains(key) && SAFE_PRODUCT_CODE_RE.matches(v)
            if (EMAIL_RE.containsMatchIn(v) || (!exemptFromLongDigits && LONG_DIGITS_RE.containsMatchIn(v))) null
            else if (v.length > MAX_STRING_LEN) v.substring(0, MAX_STRING_LEN)
            else v
        }
        else -> null
    }

    /** `variant_ids`: every variant code of the product (the backend appends
     * them to `match_keys`). Safe product-code shape, deduped, at most 20. */
    private fun cleanVariantIds(v: Any?): JSONArray? {
        val arr = when (v) {
            is JSONArray -> v
            is List<*> -> JSONArray(v)
            else -> return null
        }
        val out = JSONArray()
        val seen = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val t = (arr.opt(i) as? String)?.trim() ?: continue
            if (!SAFE_PRODUCT_CODE_RE.matches(t) || !seen.add(t)) continue
            out.put(t)
            if (out.length() >= MAX_VARIANT_IDS) break
        }
        return if (out.length() > 0) out else null
    }

    private fun cleanItem(raw: Any?): JSONObject? {
        val dict = raw as? JSONObject ?: (raw as? Map<*, *>)?.let { JSONObject(it) } ?: return null
        val out = JSONObject()
        var n = 0
        for (k in dict.keys()) {
            if (n >= MAX_ITEM_KEYS) break
            if (FORBIDDEN_PROP_KEYS.contains(k) || k.length > MAX_KEY_LEN || !SAFE_KEY_RE.matches(k)) continue
            if (k == "variant_ids") {
                cleanVariantIds(dict.opt(k))?.let { out.put("variant_ids", it); n++ }
                continue
            }
            if (DENY_KEY_RE.containsMatchIn(delimitKey(k)) && !SAFE_NAME_KEY_RE.matches(k)) continue
            val c = cleanPrimitive(dict.opt(k), k) ?: continue
            if (c === JSONObject.NULL) continue
            out.put(k, c)
            n++
        }
        if (!out.has("category")) {
            out.optString("item_category").takeIf { it.isNotEmpty() }?.let { out.put("category", it) }
        }
        return if (n > 0) out else null
    }

    /**
     * Sanitize merchant-supplied `properties`: primitives only + bounded
     * `items[]`. Port of the host-side `sanitizeWidgetProperties` — same
     * limits, same deny rules.
     */
    fun sanitizeProperties(raw: Map<String, Any?>): JSONObject {
        val out = JSONObject()
        var itemsTruncated = false
        for ((k, v) in raw) {
            if (FORBIDDEN_PROP_KEYS.contains(k) || k.length > MAX_KEY_LEN || !SAFE_KEY_RE.matches(k)) continue
            if (COUNT_KEY_RE.containsMatchIn(k)) {
                if (v is Number && v.toDouble().isFinite()) out.put(k, v)
                continue
            }
            if (DENY_KEY_RE.containsMatchIn(delimitKey(k)) && !SAFE_NAME_KEY_RE.matches(k) && !SAFE_PROPERTY_KEYS.contains(k)) continue
            when (k) {
                "items" -> {
                    val arr = when (v) {
                        is JSONArray -> v
                        is List<*> -> JSONArray(v)
                        else -> null
                    }
                    if (arr != null) {
                        val items = JSONArray()
                        for (i in 0 until minOf(arr.length(), MAX_ITEMS)) {
                            cleanItem(arr.opt(i))?.let { items.put(it) }
                        }
                        out.put("items", items)
                        // Truncated rows: the backend must not prorate `value`
                        // over the surviving 20 lines.
                        if (arr.length() > MAX_ITEMS) itemsTruncated = true
                    }
                }
                "items_truncated" -> if (v == true) itemsTruncated = true
                "variant_ids" -> cleanVariantIds(v)?.let { out.put("variant_ids", it) }
                "item" -> cleanItem(v)?.let { out.put("item", it) }
                else -> cleanPrimitive(v, k)?.takeIf { it !== JSONObject.NULL }?.let { out.put(k, it) }
            }
        }
        if (itemsTruncated) out.put("items_truncated", true)
        if (jsonByteSize(out) > MAX_PROPS_BYTES) {
            out.remove("items")
            out.remove("item")
            if (jsonByteSize(out) > MAX_PROPS_BYTES) {
                return JSONObject().put("truncated", true)
            }
        }
        return out
    }

    /** Ingest's property-key ceiling. Overflowing tail keys are dropped;
     * `items` and the truncation flags are kept so the event isn't rejected
     * wholesale. Port of `enforcePropKeyBudget`. */
    private val PROP_KEY_BUDGET_ESSENTIALS = setOf("items", "items_truncated", "truncated")

    fun enforcePropKeyBudget(props: JSONObject, max: Int = MAX_PROP_KEYS): JSONObject {
        // Sorted so which non-essential keys survive the cap is deterministic.
        val keys = props.keys().asSequence().toList().sorted()
        if (keys.size <= max) return props
        var room = max - keys.count { PROP_KEY_BUDGET_ESSENTIALS.contains(it) }
        val out = JSONObject()
        for (k in keys) {
            if (PROP_KEY_BUDGET_ESSENTIALS.contains(k)) {
                out.put(k, props.opt(k))
                continue
            }
            if (room <= 0) continue
            out.put(k, props.opt(k))
            room--
        }
        return out
    }

    private val SAFE_ID_RE = Regex("""^[A-Za-z0-9_-]{1,128}$""")
    private val RESERVED_ID_RE = Regex("""^__.*__$""")

    fun isSafeId(value: String?): Boolean =
        !value.isNullOrEmpty() && SAFE_ID_RE.matches(value) && !RESERVED_ID_RE.matches(value)

    private val UUID_FORMAT_RE =
        Regex("""^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""", RegexOption.IGNORE_CASE)

    fun isUuid(value: String?): Boolean = value != null && UUID_FORMAT_RE.matches(value)

    fun sanitizeEventName(name: String): String? {
        val t = name.trim()
        return if (t.isEmpty() || t.length > MAX_NAME_LEN || !SAFE_KEY_RE.matches(t)) null else t
    }

    /**
     * transaction_id normalization: DOM "#1001" and dataLayer "1001" are the
     * same order. Leading/trailing whitespace and leading '#'s are stripped;
     * email-shaped values are rejected. The backend applies the same rule.
     */
    fun normalizeTransactionId(raw: String?): String? {
        raw ?: return null
        var v = raw.trim()
        while (v.startsWith("#")) v = v.removePrefix("#").trim()
        if (v.isEmpty() || EMAIL_RE.containsMatchIn(v)) return null
        return v
    }

    /** Web `compact`: drop null / empty object / empty array at every level. */
    fun compact(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONArray -> {
            val out = JSONArray()
            for (i in 0 until value.length()) {
                compact(value.opt(i))?.let { out.put(it) }
            }
            if (out.length() == 0) null else out
        }
        is JSONObject -> {
            val out = JSONObject()
            for (k in value.keys()) {
                compact(value.opt(k))?.let { out.put(k, it) }
            }
            if (out.length() == 0) null else out
        }
        else -> value
    }

    fun compactObject(obj: JSONObject): JSONObject =
        (compact(obj) as? JSONObject) ?: JSONObject()

    fun jsonByteSize(obj: JSONObject): Int = obj.toString().toByteArray(Charsets.UTF_8).size

    // MARK: - Number/currency helpers (port of core/utils.ts)

    /** ISO-4217 (3 letters) → uppercased; otherwise null. */
    fun normalizeCurrency(v: Any?): String? {
        val s = boundedString(v, 8) ?: return null
        val up = s.uppercase()
        return if (Regex("""^[A-Z]{3}$""").matches(up)) up else null
    }

    /** Locale-aware parse: "1.234,56" (tr), "1,234.56" (en), "999.95", "999,95". */
    fun parseNumber(v: Any?): Double? {
        if (v is Number) {
            val d = v.toDouble()
            return if (d.isFinite()) d else null
        }
        val raw = v as? String ?: return null
        // Reject letter-bearing strings that aren't a currency code or a
        // label prefix ("Total:") — "Nike Air Max 90" must not parse to 90.
        var s = raw.trim()
        s = s.replace(Regex("""^[^\d]{0,24}:\s*"""), "")
        s = s.replace(Regex("""^[A-Za-z]{1,3}\s?\p{Sc}\s*"""), "")
        s = s.replace(Regex("""^[A-Za-z]{3}\s+"""), "")
            .replace(Regex("""\s+[A-Za-z]{3}$"""), "")
        if (Regex("[A-Za-z]").containsMatchIn(s)) return null
        val trimmed = s.replace(Regex("""[^\d.,-]"""), "")
        if (trimmed.isEmpty()) return null
        val lastComma = trimmed.lastIndexOf(',')
        val lastDot = trimmed.lastIndexOf('.')
        val normalized = if (lastComma >= 0 && lastDot >= 0) {
            if (lastComma > lastDot) {
                trimmed.replace(".", "").replace(",", ".")
            } else {
                trimmed.replace(",", "")
            }
        } else if (lastComma >= 0) {
            val tail = trimmed.substring(lastComma + 1)
            if (tail.length == 1 || tail.length == 2) trimmed.replace(",", ".")
            else trimmed.replace(",", "")
        } else if (lastDot >= 0) {
            val tail = trimmed.substring(lastDot + 1)
            val dots = trimmed.count { it == '.' }
            if (dots == 1 && (tail.length == 1 || tail.length == 2)) trimmed
            else trimmed.replace(".", "")
        } else {
            trimmed
        }
        val n = normalized.toDoubleOrNull()
        return if (n != null && n.isFinite()) n else null
    }
}
