package com.loopsai.analytics

import android.net.Uri

/**
 * Deep-link UTM attribution — iOS `SessionAttribution` port.
 *
 * `AutoTracker` (`activity.intent?.data`) or host `captureDeepLink` feeds it;
 * the next `app_session_start` carries the captured `utm_*` / `click_id_type`
 * / `referrer_type` values.
 */
internal object SessionAttribution {

    private val UTM_KEYS = setOf("utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content")
    private val CLICK_ID_KEYS = setOf("gclid", "fbclid", "ttclid", "msclkid")

    private var params: MutableMap<String, String> = mutableMapOf()

    /** Last deep-link URL — feeds `url_query_param`/`url_path_prefix` rules
     * even when it carried no UTM keys. */
    @Volatile
    var lastDeepLinkURL: String? = null
        private set

    @Synchronized
    fun captureDeepLink(uri: Uri) {
        if (!uri.isHierarchical) return
        lastDeepLinkURL = uri.toString()
        val found = mutableMapOf<String, String>()
        for (name in uri.queryParameterNames.orEmpty()) {
            val key = name.lowercase()
            val value = uri.getQueryParameter(name)?.takeIf { it.isNotEmpty() } ?: continue
            if (UTM_KEYS.contains(key)) {
                Sanitizer.safeCode(value, 100)?.let { found[key] = it }
            } else if (CLICK_ID_KEYS.contains(key)) {
                found["click_id_type"] = key
            }
        }
        if (found.isNotEmpty()) params.putAll(found)
    }

    /** Consume-on-read: a deep link attributes the session it opened, not
     * every later `app_session_start` in the process lifetime. */
    @Synchronized
    fun consume(): Map<String, String> {
        val snapshot = params.toMap()
        params.clear()
        return snapshot
    }

    @Synchronized
    fun setReferrerType(type: String) {
        params["referrer_type"] = Sanitizer.safeCode(type, 60) ?: "unknown"
    }

    @Synchronized
    fun clear() {
        params.clear()
        lastDeepLinkURL = null
    }
}
