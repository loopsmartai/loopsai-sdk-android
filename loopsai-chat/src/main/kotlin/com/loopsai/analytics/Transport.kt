package com.loopsai.analytics

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

internal interface Transporting {
    fun post(event: JSONObject)
    fun flush() {}
    fun setHeld(held: Boolean) {}
    fun cancelAll()
    fun clearPersistedQueue() {}
}

internal class Transport(
    apiBaseUrl: String,
    private val isRevoked: () -> Boolean,
    private val diskQueue: DiskQueue,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val retryDelaysMs: LongArray = RETRY_DELAYS_MS,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : Transporting {

    companion object {
        const val EVENTS_PATH = "/v1/z/m"
        const val TIMEOUT_MS = 5_000
        const val MAX_EVENT_BYTES = 24 * 1024
        const val MAX_BATCH_SIZE = 20
        const val MAX_BATCH_BYTES = 64 * 1024
        const val DEFAULT_FLUSH_INTERVAL_MS = 10_000L
        val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000, 10_000, 30_000)
        val IMMEDIATE_FLUSH_EVENTS = setOf("purchase_completed", "begin_checkout")
        private const val SHUTDOWN_WAIT_MS = 1_000L
    }

    // Remote config must not be able to downgrade ingest to cleartext; loopback stays http for local dev.
    private val endpoint: URL = run {
        val raw = URL(apiBaseUrl.trimEnd('/') + EVENTS_PATH)
        val host = raw.host.orEmpty()
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1" ||
            host.endsWith(".localhost") || host == "10.0.2.2"
        if (raw.protocol == "http" && !loopback) {
            URL("https", host, raw.port, raw.file)
        } else raw
    }
    @Volatile private var stateThread: Thread? = null
    private val stateExecutor = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
        Thread(r, "loops-analytics-transport").apply { isDaemon = true }.also { stateThread = it }
    }).apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    private val networkExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "loops-analytics-network").apply { isDaemon = true }
    }
    @Volatile private var cancelled = false
    private val activeConnections = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Boolean>()
    )

    // Confined to `stateExecutor`.
    private var held = false
    private var isDraining = false
    private var retryAttempt = 0
    private var flushTimer: ScheduledFuture<*>? = null
    private var retryTimer: ScheduledFuture<*>? = null

    fun fitEvent(event: JSONObject): JSONObject {
        if (Sanitizer.jsonByteSize(event) <= MAX_EVENT_BYTES) return event
        val fitted = JSONObject(event.toString())
        val props = fitted.optJSONObject("properties") ?: JSONObject()
        props.remove("items")
        props.optJSONObject("page_context")?.remove("items")
        props.optJSONObject("screen_context")?.remove("items")
        props.put("truncated", true)
        fitted.put("properties", props)
        if (Sanitizer.jsonByteSize(fitted) <= MAX_EVENT_BYTES) return fitted
        fitted.put("properties", JSONObject().put("truncated", true))
        return fitted
    }

    override fun post(event: JSONObject) {
        if (isRevoked() || cancelled) return
        onState {
            if (isRevoked() || cancelled) return@onState
            val bytes = fitEvent(event).toString().toByteArray(Charsets.UTF_8)
            val name = event.optString("name")
            diskQueue.enqueue(bytes, name)
            if (retryTimer == null &&
                (name in IMMEDIATE_FLUSH_EVENTS || diskQueue.count >= MAX_BATCH_SIZE)
            ) {
                cancelTimers()
                drain()
            } else {
                scheduleFlush()
            }
        }
    }

    override fun flush() {
        onState {
            cancelTimers()
            retryAttempt = 0
            drain()
        }
    }

    // While held, events are persisted but nothing is sent.
    override fun setHeld(held: Boolean) = onState { this.held = held }

    // Waits for queued posts so a replacement transport never races this one on the queue file.
    override fun cancelAll() {
        if (Thread.currentThread() === stateThread) {
            cancelled = true
        } else {
            runCatching {
                stateExecutor.submit { cancelled = true }.get(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS)
            }
            cancelled = true
        }
        stateExecutor.shutdown()
        networkExecutor.shutdownNow()
        // Blocking socket I/O ignores interrupts — it needs an explicit disconnect.
        activeConnections.forEach { runCatching { it.disconnect() } }
    }

    override fun clearPersistedQueue() = diskQueue.clear()

    private fun onState(block: () -> Unit) {
        try {
            stateExecutor.execute { runCatching(block) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun cancelTimers() {
        flushTimer?.cancel(false)
        flushTimer = null
        retryTimer?.cancel(false)
        retryTimer = null
    }

    private fun scheduleFlush() {
        if (flushTimer != null || retryTimer != null) return
        flushTimer = schedule(flushIntervalMs) {
            flushTimer = null
            drain()
        }
    }

    private fun schedule(delayMs: Long, block: () -> Unit): ScheduledFuture<*>? =
        try {
            stateExecutor.schedule({ runCatching(block) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            null
        }

    private fun drain() {
        if (isRevoked() || cancelled || held || isDraining) return
        val batch = diskQueue.peekBatch(MAX_BATCH_SIZE, MAX_BATCH_BYTES)
        if (batch.isEmpty()) return
        isDraining = true
        try {
            networkExecutor.execute {
                val status = send(wireBody(batch))
                onState { complete(batch, status) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            isDraining = false
        }
    }

    private fun wireBody(batch: List<ByteArray>): ByteArray {
        if (batch.size == 1) return batch[0]
        val body = ByteArrayOutputStream()
        batch.forEachIndexed { index, event ->
            body.write(if (index == 0) '['.code else ','.code)
            body.write(event)
        }
        body.write(']'.code)
        return body.toByteArray()
    }

    private fun send(body: ByteArray): Int? {
        if (isRevoked() || cancelled) return null
        return try {
            val conn = openConnection(endpoint)
            try {
                activeConnections.add(conn)
                if (cancelled) return null
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
                conn.responseCode
            } finally {
                conn.disconnect()
                activeConnections.remove(conn)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun complete(batch: List<ByteArray>, status: Int?) {
        isDraining = false
        if (isRevoked() || cancelled) return
        val delivered = status != null && status in 200..299
        val rejected = status != null && status in 400..499 && status != 429
        if (delivered || rejected) {
            diskQueue.remove(batch)
            retryAttempt = 0
            drain()
            return
        }
        retryAttempt++
        cancelTimers()
        if (retryAttempt > retryDelaysMs.size) {
            retryAttempt = 0
            return
        }
        retryTimer = schedule(retryDelaysMs[retryAttempt - 1]) {
            retryTimer = null
            drain()
        }
    }
}
