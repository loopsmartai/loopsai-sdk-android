package com.loopsai.analytics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Scripted ingest server — a `null` status is a network failure and the last
 * reply repeats once the script is exhausted. */
private class StubServer {
    private val replies = ArrayDeque<Int?>()
    val bodies = CopyOnWriteArrayList<String>()
    @Volatile var gate: CountDownLatch? = null

    fun script(vararg statuses: Int?) {
        synchronized(replies) {
            replies.clear()
            statuses.forEach { replies.addLast(it) }
            bodies.clear()
        }
    }

    fun open(url: URL): HttpURLConnection = object : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getOutputStream(): OutputStream = body
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getResponseCode(): Int {
            val status = synchronized(replies) {
                bodies.add(body.toString("UTF-8"))
                when {
                    replies.size > 1 -> replies.removeFirst()
                    replies.isEmpty() -> 200
                    else -> replies.first()
                }
            }
            gate?.await(3, TimeUnit.SECONDS)
            return status ?: throw IOException("offline")
        }
    }
}

class TransportAndDiskQueueTest {

    @get:Rule val folder = TemporaryFolder()

    private val server = StubServer()
    private val transports = mutableListOf<Transport>()
    private val file: File by lazy { File(folder.root, "loopsai-analytics/queue_agent.jsonl") }

    @After fun tearDown() {
        transports.forEach { it.cancelAll() }
    }

    private fun transport(
        queue: DiskQueue = DiskQueue(file),
        retryDelaysMs: LongArray = longArrayOf(60_000),
        flushIntervalMs: Long = 60_000,
    ) = Transport(
        "https://ingest.test",
        isRevoked = { false },
        diskQueue = queue,
        flushIntervalMs = flushIntervalMs,
        retryDelaysMs = retryDelaysMs,
        openConnection = server::open,
    ).also { transports.add(it) }

    private fun event(name: String, id: String = "id", padding: Int = 0): JSONObject =
        JSONObject().put("name", name).put("event_id", id).put("pad", "x".repeat(padding))

    private fun bytes(name: String, id: String = "id", padding: Int = 0): ByteArray =
        event(name, id, padding).toString().toByteArray(Charsets.UTF_8)

    private fun DiskQueue.add(name: String, id: String = "id", padding: Int = 0) =
        enqueue(bytes(name, id, padding), name)

    private fun ids(body: String): List<String> =
        if (body.startsWith("[")) {
            val array = JSONArray(body)
            (0 until array.length()).map { array.getJSONObject(it).getString("event_id") }
        } else listOf(JSONObject(body).getString("event_id"))

    private fun DiskQueue.ids(): List<String> =
        peekBatch(500, Int.MAX_VALUE).map { JSONObject(String(it, Charsets.UTF_8)).getString("event_id") }

    private fun storedCount() = DiskQueue(file).count

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("condition not met", condition())
    }

    private fun settle() = Thread.sleep(200)

    // Batching

    @Test fun `single event is sent as an object`() {
        val transport = transport()
        transport.post(event("screen_view", "a"))
        transport.flush()

        waitUntil { server.bodies.size == 1 && storedCount() == 0 }
        assertTrue(server.bodies[0].startsWith("{"))
        assertEquals(listOf("a"), ids(server.bodies[0]))
    }

    @Test fun `backlog is sent as ordered arrays of at most twenty`() {
        val queue = DiskQueue(file)
        repeat(45) { queue.add("screen_view", "$it") }
        transport(queue).flush()

        waitUntil { server.bodies.size == 3 && queue.isEmpty }
        assertEquals(listOf(20, 20, 5), server.bodies.map { ids(it).size })
        assertEquals((0 until 45).map { "$it" }, server.bodies.flatMap { ids(it) })
    }

    @Test fun `batches split at the byte cap`() {
        val queue = DiskQueue(file)
        repeat(5) { queue.add("screen_view", "$it", padding = 20_000) }
        transport(queue).flush()

        waitUntil { queue.isEmpty }
        assertEquals(listOf(3, 2), server.bodies.map { ids(it).size })
        assertTrue(server.bodies.all { it.toByteArray().size <= Transport.MAX_BATCH_BYTES })
    }

    @Test fun `byte cap counts brackets and commas`() {
        val queue = DiskQueue(file)
        val line = bytes("screen_view")
        repeat(2) { queue.enqueue(line, "screen_view") }

        assertEquals(2, queue.peekBatch(20, line.size * 2 + 3).size)
        assertEquals(1, queue.peekBatch(20, line.size * 2 + 2).size)
    }

    @Test fun `twentieth event triggers a send`() {
        val transport = transport()
        repeat(19) { transport.post(event("screen_view", "$it")) }
        settle()
        assertTrue(server.bodies.isEmpty())

        transport.post(event("screen_view", "19"))
        waitUntil { server.bodies.size == 1 }
        assertEquals(20, ids(server.bodies[0]).size)
    }

    @Test fun `flush interval sends pending events`() {
        transport(flushIntervalMs = 20).post(event("screen_view"))
        waitUntil { server.bodies.size == 1 && storedCount() == 0 }
    }

    @Test fun `purchase and checkout flush immediately`() {
        val transport = transport()
        transport.post(event("screen_view", "view"))
        settle()
        assertTrue(server.bodies.isEmpty())

        transport.post(event("purchase_completed", "purchase"))
        waitUntil { server.bodies.size == 1 && storedCount() == 0 }
        assertEquals(listOf("view", "purchase"), ids(server.bodies[0]))

        transport.post(event("begin_checkout", "checkout"))
        waitUntil { server.bodies.size == 2 }
        assertEquals(listOf("checkout"), ids(server.bodies[1]))
    }

    @Test fun `new events reach disk while a request is in flight`() {
        val gate = CountDownLatch(1)
        server.gate = gate
        val transport = transport()
        transport.post(event("purchase_completed", "first"))
        waitUntil { server.bodies.size == 1 }

        transport.post(event("screen_view", "second"))
        waitUntil { storedCount() == 2 }
        gate.countDown()
        waitUntil { server.bodies.size == 2 && storedCount() == 0 }
        assertEquals(listOf("second"), ids(server.bodies[1]))
    }

    // Persistence

    @Test fun `unsent events replay after restart`() {
        server.script(null)
        val first = transport()
        first.post(event("purchase_completed", "order"))
        waitUntil { server.bodies.size == 1 }
        first.cancelAll()
        assertEquals(1, storedCount())

        server.script(200)
        transport().flush()
        waitUntil { server.bodies.size == 1 && storedCount() == 0 }
        assertEquals(listOf("order"), ids(server.bodies[0]))
        assertFalse(file.exists())
    }

    @Test fun `cancel persists posts still queued`() {
        val transport = transport()
        repeat(10) { transport.post(event("screen_view", "$it")) }
        transport.cancelAll()

        assertEquals(10, storedCount())
    }

    @Test fun `malformed lines are skipped`() {
        file.parentFile!!.mkdirs()
        file.writeText(
            """
            {"name":"screen_view","event_id":"a"}

            not json
            [1,2]
            {"name":
            {"name":"x","event_id":"joined"}{"na
            {"name":"purchase_completed","event_id":"b"}
            """.trimIndent())

        assertEquals(listOf("a", "b"), DiskQueue(file).ids())
    }

    @Test fun `event cap drops oldest non-commerce first`() {
        val queue = DiskQueue(file, maxEvents = 3)
        queue.add("purchase_completed", "p")
        queue.add("screen_view", "v1")
        queue.add("add_to_cart", "c")
        queue.add("screen_view", "v2")
        queue.add("begin_checkout", "b")
        assertEquals(listOf("p", "c", "b"), queue.ids())

        queue.add("add_to_cart", "c2")
        assertEquals(listOf("c", "b", "c2"), DiskQueue(file, maxEvents = 3).ids())
    }

    @Test fun `byte cap drops non-commerce before purchase`() {
        val queue = DiskQueue(file, maxTotalBytes = 2_500)
        queue.add("purchase_completed", "p", padding = 1_000)
        queue.add("screen_view", "v1", padding = 1_000)
        queue.add("screen_view", "v2", padding = 1_000)

        assertEquals(listOf("p", "v2"), queue.ids())
    }

    @Test fun `loading over budget trims the file`() {
        val queue = DiskQueue(file)
        repeat(5) { queue.add("screen_view", "$it") }

        DiskQueue(file, maxEvents = 2)
        assertEquals(listOf("3", "4"), DiskQueue(file).ids())
    }

    @Test fun `remove deletes one entry per sent payload`() {
        val queue = DiskQueue(file)
        val line = bytes("screen_view", "dup")
        repeat(2) { queue.enqueue(line, "screen_view") }
        queue.remove(listOf(line))

        assertEquals(1, queue.count)
        assertArrayEquals(line, queue.peekBatch(20, 4_096).single())
    }

    @Test fun `remove after eviction keeps unsent events`() {
        val queue = DiskQueue(file, maxEvents = 2)
        queue.add("screen_view", "a")
        queue.add("screen_view", "b")
        val inFlight = queue.peekBatch(20, 4_096)
        queue.add("screen_view", "c")
        queue.remove(inFlight)

        assertEquals(listOf("c"), queue.ids())
    }

    // Responses

    @Test fun `client error drops the batch`() {
        server.script(400)
        transport(retryDelaysMs = longArrayOf(10)).post(event("purchase_completed"))

        waitUntil { server.bodies.size == 1 && storedCount() == 0 }
        settle()
        assertEquals(1, server.bodies.size)
    }

    @Test fun `transient failures keep events and retry the same event`() {
        for (failure in listOf(429, 500, null)) {
            server.script(failure, 200)
            val transport = transport(retryDelaysMs = longArrayOf(300))
            transport.post(event("purchase_completed", "order"))

            waitUntil { server.bodies.size == 1 }
            assertEquals(1, storedCount())
            waitUntil { server.bodies.size == 2 && storedCount() == 0 }
            assertEquals(listOf("order", "order"), server.bodies.flatMap { ids(it) })
            transport.cancelAll()
        }
    }

    @Test fun `retries stop after the last delay until the next flush`() {
        server.script(503)
        val transport = transport(retryDelaysMs = longArrayOf(10, 10))
        transport.post(event("purchase_completed"))

        waitUntil { server.bodies.size == 3 }
        settle()
        assertEquals(3, server.bodies.size)
        assertEquals(1, storedCount())

        server.script(200)
        transport.flush()
        waitUntil { storedCount() == 0 }
    }

    // Consent and teardown

    @Test fun `cancel keeps the queue and clear wipes it`() {
        val transport = transport()
        transport.post(event("screen_view"))
        transport.cancelAll()
        assertEquals(1, storedCount())

        transport.clearPersistedQueue()
        assertFalse(file.exists())
    }

    private fun core(transport: Transporting): LoopsAIAnalytics.Core {
        val f = EmitterFixture()
        val emitter = Emitter(
            f.config, f.store, f.sessionManager, f.bridge, transport, f.consent, f.context)
        return LoopsAIAnalytics.Core(
            app = null,
            config = f.config,
            store = f.store,
            sessionManager = f.sessionManager,
            identityBridge = f.bridge,
            transport = transport,
            consent = f.consent,
            context = f.context,
            emitter = emitter,
            lifecycle = null,
        )
    }

    @Test fun `core start replays persisted events`() {
        DiskQueue(file).add("purchase_completed", "order")
        val core = core(transport())
        core.start()

        waitUntil { server.bodies.any { "order" in ids(it) } }
        core.shutdown()
    }

    @Test fun `core shutdown preserves the queue and stop wipes it`() {
        server.script(null)
        val shutdownCore = core(transport())
        shutdownCore.start()
        shutdownCore.transport.post(event("screen_view"))
        shutdownCore.shutdown()
        assertEquals(1, storedCount())

        val stoppedCore = core(transport())
        stoppedCore.start()
        stoppedCore.stop()
        assertFalse(file.exists())
    }

    @Test fun `removing persisted queues deletes every agent file`() {
        val other = File(file.parentFile, "queue_other.jsonl")
        DiskQueue(file).add("screen_view")
        DiskQueue(other).add("screen_view")

        DiskQueue.removeAllIn(file.parentFile!!)

        assertFalse(file.exists())
        assertFalse(other.exists())
    }

    @Test fun `queue files are partitioned by agent and endpoint`() {
        val name = DiskQueue.fileName("shop", "https://ingest.test")

        assertEquals(name, DiskQueue.fileName("shop", "HTTPS://Ingest.test/"))
        assertFalse(
            DiskQueue.fileName("shop", "https://ingest.test/Live") ==
                DiskQueue.fileName("shop", "https://ingest.test/live"))
        assertFalse(name == DiskQueue.fileName("shop", "https://other.test"))
        assertFalse(name == DiskQueue.fileName("shop_b", "https://ingest.test"))
    }

    @Test fun `removing one agent keeps other agents queues`() {
        val directory = folder.root
        val files = listOf(
            "shop" to "https://ingest.test",
            "shop" to "https://other.test",
            "shop_b" to "https://ingest.test",
        ).map { (agent, endpoint) -> File(directory, DiskQueue.fileName(agent, endpoint)) }
        files.forEach { DiskQueue(it).add("purchase_completed") }

        DiskQueue.removeAllIn(directory, DiskQueue.filePrefix("shop"))

        assertEquals(listOf(false, false, true), files.map { it.exists() })
    }

    // Backoff

    @Test fun `purchase during backoff waits for the scheduled retry`() {
        server.script(429, 200)
        val transport = transport(retryDelaysMs = longArrayOf(600))
        transport.post(event("begin_checkout", "checkout"))
        waitUntil { server.bodies.size == 1 }
        Thread.sleep(100)

        transport.post(event("purchase_completed", "purchase"))
        settle()
        assertEquals(1, server.bodies.size)
        assertEquals(2, storedCount())

        waitUntil { server.bodies.size == 2 && storedCount() == 0 }
        assertEquals(listOf("checkout", "purchase"), ids(server.bodies[1]))
    }

    @Test fun `timed flush after exhaustion gets fresh retries`() {
        server.script(503)
        val transport = transport(retryDelaysMs = longArrayOf(10), flushIntervalMs = 50)
        transport.post(event("purchase_completed"))
        waitUntil { server.bodies.size == 2 }
        settle()
        assertEquals(2, server.bodies.size)

        server.script(503, 200)
        transport.post(event("screen_view"))
        waitUntil { server.bodies.size == 2 && storedCount() == 0 }
    }

    // Remote enablement

    @Test fun `pending remote decision holds replay until enabled`() {
        DiskQueue(file).add("purchase_completed", "order")
        val core = core(transport())
        core.emitter.beginRemoteDecision()
        core.start()
        core.transport.flush()
        settle()
        assertTrue(server.bodies.isEmpty())

        core.emitter.resolveRemoteConfig(true)
        waitUntil { server.bodies.any { "order" in ids(it) } }
        core.shutdown()
    }

    @Test fun `disabled remote decision never sends the backlog`() {
        DiskQueue(file).add("purchase_completed", "order")
        val core = core(transport())
        core.emitter.beginRemoteDecision()
        core.start()
        core.emitter.resolveRemoteConfig(false)
        core.shutdown()
        settle()

        assertTrue(server.bodies.isEmpty())
        assertEquals(1, storedCount())
    }

    @Test fun `enablement without consent does not send the backlog`() {
        DiskQueue(file).add("purchase_completed")
        val core = core(transport())
        core.emitter.beginRemoteDecision()
        core.emitter.resolveRemoteConfig(true)
        settle()

        assertTrue(server.bodies.isEmpty())
        core.shutdown()
    }

    @Test fun `disabling a running collector persists a queued checkout without sending`() {
        val core = core(transport())
        core.start()
        settle()
        val gate = CountDownLatch(1)
        core.emitter.performOrdered { gate.await(3, TimeUnit.SECONDS) }
        core.emitter.track("begin_checkout", "/", emptyMap())
        Thread { Thread.sleep(100); gate.countDown() }.start()
        core.shutdown()
        settle()

        assertTrue(server.bodies.isEmpty())
        assertTrue("begin_checkout" in file.readText())
    }

    @Test fun `revoke waits for a remote disable teardown`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val slow = object : Transporting {
            override fun post(event: JSONObject) {}
            override fun cancelAll() {
                entered.countDown()
                gate.await(3, TimeUnit.SECONDS)
            }
        }
        LoopsAIAnalytics.reset()
        LoopsAIAnalytics.core = core(slow)
        try {
            val disable = Thread { LoopsAIAnalytics.resolveRemoteConfig(false) }.apply { start() }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val revoke = Thread { LoopsAIAnalytics.setConsent(false) }.apply { start() }
            revoke.join(200)
            assertTrue(revoke.isAlive)

            gate.countDown()
            revoke.join(3_000)
            disable.join(3_000)
            assertFalse(revoke.isAlive)
        } finally {
            gate.countDown()
            LoopsAIAnalytics.reset()
        }
    }
}
