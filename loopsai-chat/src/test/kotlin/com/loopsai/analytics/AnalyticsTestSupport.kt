package com.loopsai.analytics

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** In-memory store — the test stand-in for SharedPreferences. */
internal class MapStore : KeyValueStore {
    private val strings = mutableMapOf<String, String>()
    private val longs = mutableMapOf<String, Long>()
    private val maps = mutableMapOf<String, Map<String, Long>>()

    override fun getString(key: String): String? = strings[key]
    override fun putString(key: String, value: String) { strings[key] = value }
    override fun getLong(key: String): Long? = longs[key]
    override fun putLong(key: String, value: Long) { longs[key] = value }
    override fun getStringMap(key: String): Map<String, Long> = maps[key] ?: emptyMap()
    override fun putStringMap(key: String, value: Map<String, Long>) { maps[key] = value }
    override fun remove(key: String) {
        strings.remove(key); longs.remove(key); maps.remove(key)
    }
}

/** Thread-safe recorder used as the `Transporting` stand-in. */
internal class FakeTransport : Transporting {
    private val events = CopyOnWriteArrayList<JSONObject>()
    @Volatile var cancelCount = 0
        private set

    override fun post(event: JSONObject) { events.add(event) }
    override fun cancelAll() { cancelCount++ }

    val all: List<JSONObject> get() = events.toList()
    val names: List<String> get() = all.map { it.optString("name") }
    val count: Int get() = events.size
}

/** Shared mutable clock for session manager + emitter — epoch millis. */
internal class MutableClock(@Volatile var now: Long = 1_700_000_000_000L) {
    fun advance(ms: Long) { now += ms }
}

/** Builds a fully wired emitter pipeline with fakes — mirrors `Core`. */
internal class EmitterFixture(
    idleTimeoutMs: Long = 30L * 60 * 1000,
    agentId: String = "agent-1",
) {
    val mapStore = MapStore()
    val chatStore = MapStore()
    val clock = MutableClock()
    val store = IdentityStore(mapStore) { clock.now }
    val sessionManager = SessionManager(store, idleTimeoutMs)
    val bridge = IdentityBridge(chatStore)
    val transport = FakeTransport()
    val consent = Consent()
    val config = LoopsAIAnalyticsConfig(
        agentId = agentId,
        endpoint = "http://localhost:3100",
        consentGiven = true,
    )
    val context = AnalyticsContext(
        appVersion = "1.0",
        device = "Pixel 8",
        osVersion = "15",
        locale = "tr-TR",
    )
    val emitter: Emitter

    init {
        sessionManager.now = { clock.now }
        emitter = Emitter(
            config = config,
            store = store,
            sessionManager = sessionManager,
            identityBridge = bridge,
            transport = transport,
            consent = consent,
            context = context,
        )
        emitter.now = { clock.now }
    }

    /** A `Core` over the same fakes (app = null — no lifecycle install). */
    fun makeCore(): LoopsAIAnalytics.Core = LoopsAIAnalytics.Core(
        app = null,
        config = config,
        store = store,
        sessionManager = sessionManager,
        identityBridge = bridge,
        transport = transport,
        consent = consent,
        context = context,
        emitter = emitter,
        lifecycle = null,
    )

    /** Drain the emitter's executor so posts are visible. */
    fun flush() = emitter.flushSync()
}
