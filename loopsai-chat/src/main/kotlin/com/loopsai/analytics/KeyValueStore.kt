package com.loopsai.analytics

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject

/**
 * Minimal key/value abstraction over [SharedPreferences] — keeps the
 * collector's persistence logic unit-testable on plain JVM (the android.jar
 * stub is "not mocked"), the same reason `:loopsai-chat` tests stay JVM-only.
 */
internal interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getLong(key: String): Long?
    fun putLong(key: String, value: Long)
    fun getStringMap(key: String): Map<String, Long>
    fun putStringMap(key: String, value: Map<String, Long>)
    fun remove(key: String)
}

/**
 * SharedPreferences-backed store. String maps are persisted as a JSON object —
 * SharedPreferences has no map primitive and merchant transaction ids may
 * contain any character, so a delimiter-based encoding is unsafe.
 */
internal class SharedPrefsStore(private val prefs: SharedPreferences) : KeyValueStore {

    companion object {
        fun named(context: Context, name: String): SharedPrefsStore =
            SharedPrefsStore(context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE))
    }

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getLong(key: String): Long? =
        if (prefs.contains(key)) prefs.getLong(key, 0L) else null

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun getStringMap(key: String): Map<String, Long> {
        val raw = prefs.getString(key, null)?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        val out = LinkedHashMap<String, Long>()
        try {
            val obj = JSONObject(raw)
            for (k in obj.keys()) out[k] = obj.getLong(k)
        } catch (_: JSONException) {
            return emptyMap()
        }
        return out
    }

    override fun putStringMap(key: String, value: Map<String, Long>) {
        val obj = JSONObject()
        value.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(key, obj.toString()).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}
