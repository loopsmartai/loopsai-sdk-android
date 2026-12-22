package com.loopsai.chat

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

enum class LoopsProductQuestionSource(internal val raw: String) {
    PRESET("preset"),
    CUSTOM("custom")
}

data class LoopsProductQuestion(
    val question: String,
    val product: Map<String, String>,
    val source: LoopsProductQuestionSource = LoopsProductQuestionSource.PRESET
) {
    internal fun bridgePayload(intentId: String): JSONObject? {
        val clippedQuestion = question.trim().take(1000)
        if (clippedQuestion.isEmpty() || intentId.isEmpty()) return null
        val normalizedProduct = normalizeProduct(product) ?: return null
        return JSONObject()
            .put("intentId", intentId)
            .put("question", clippedQuestion)
            .put("product", JSONObject(normalizedProduct))
            .put("questionSource", source.raw)
    }

    private fun normalizeProduct(raw: Map<String, String>): Map<String, String>? {
        fun clean(key: String, max: Int): String = raw[key].orEmpty().trim().take(max)
        val code = clean("code", 256).ifEmpty { clean("productCode", 256) }
        if (code.isEmpty()) return null

        val product = linkedMapOf(
            "id" to clean("id", 256).ifEmpty { code },
            "code" to code,
            "name" to clean("name", 500).ifEmpty { code }
        )
        val image = clean("image", 2048).ifEmpty { clean("imageUrl", 2048) }
        if (image.isNotEmpty()) product["image"] = image
        for ((key, max) in listOf("category" to 500, "brand" to 500, "productUrl" to 2048, "description" to 5000)) {
            val value = clean(key, max)
            if (value.isNotEmpty()) product[key] = value
        }
        return product
    }
}

data class LoopsProductQuestionsResult(
    val questions: List<String>,
    val product: Map<String, String>?
)

internal object LoopsProductQuestionsEndpoint {
    const val REQUEST_TIMEOUT_MS = 15_000

    fun buildUrl(
        agentId: String,
        productCode: String?,
        productUrl: String?,
        locale: String?,
        environment: LoopsEnvironment
    ): String? {
        val code = productCode?.trim().orEmpty()
        val rawUrl = productUrl?.trim().orEmpty()
        if (code.isEmpty() && rawUrl.isEmpty()) return null

        val query = buildList {
            add("generate" to "false")
            if (rawUrl.isNotEmpty()) add("url" to rawUrl)
            if (code.isNotEmpty()) {
                add("code" to code)
                add("pid" to code)
            }
            normalizedLanguage(locale)?.let { add("lang" to it) }
        }.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

        return "${environment.baseUrl.trimEnd('/')}/api/agents/${encode(agentId)}/product-page-quick-questions?$query"
    }

    fun parse(status: Int, body: String?): LoopsProductQuestionsResult {
        val empty = LoopsProductQuestionsResult(emptyList(), null)
        if (status != 200 || body == null) return empty
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return empty
        }
        return LoopsProductQuestionsResult(
            questions = normalizeQuestions(json.optJSONArray("quickQuestions")),
            product = normalizeProduct(json.optJSONObject("product"))
        )
    }

    private fun normalizeQuestions(array: JSONArray?): List<String> {
        array ?: return emptyList()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val trimmed = (array.opt(i) as? String)?.trim() ?: continue
            if (trimmed.isNotEmpty() && seen.add(trimmed)) out.add(trimmed)
        }
        return out
    }

    private fun normalizeProduct(raw: JSONObject?): Map<String, String>? {
        raw ?: return null
        val code = (raw.opt("code") as? String)?.trim() ?: return null
        if (code.isEmpty()) return null
        val product = linkedMapOf("code" to code, "productCode" to code)
        for (key in listOf("id", "name", "image", "category", "brand", "productUrl", "description")) {
            val value = (raw.opt(key) as? String)?.trim() ?: continue
            if (value.isNotEmpty()) product[key] = value
        }
        product["image"]?.let { product["imageUrl"] = it }
        return product
    }

    private fun normalizedLanguage(locale: String?): String? {
        val raw = locale?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val base = raw.split('-', '_').first()
        return base.ifEmpty { null }?.lowercase()
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
