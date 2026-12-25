package com.loopsai.analytics

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal class DiskQueue(
    private val file: File,
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
    private val maxTotalBytes: Int = DEFAULT_MAX_TOTAL_BYTES,
) {

    constructor(context: Context, agentId: String, endpoint: String) : this(
        File(directory(context.noBackupFilesDir), fileName(agentId, endpoint)))

    companion object {
        const val DEFAULT_MAX_EVENTS = 200
        const val DEFAULT_MAX_TOTAL_BYTES = 1_024 * 1_024
        private val COMMERCE_EVENTS = setOf("purchase_completed", "begin_checkout", "add_to_cart")
        private val SCHEME_AND_HOST = Regex("^[^/]+//[^/?#]+")
        private val UNSAFE_CHARS = Regex("[^A-Za-z0-9_-]")

        fun removeAllPersisted(context: Context) = removeAllIn(directory(context.noBackupFilesDir))

        fun removePersisted(context: Context, agentId: String) =
            removeAllIn(directory(context.noBackupFilesDir), filePrefix(agentId))

        fun removeAllIn(directory: File, prefix: String = "queue_") {
            directory.listFiles()
                ?.filter { it.name.startsWith(prefix) }
                ?.forEach { it.delete() }
        }

        // Partitioned by agent and ingest endpoint so events never replay to another receiver.
        fun fileName(agentId: String, endpoint: String): String {
            val destination = endpoint.trimEnd('/').replace(SCHEME_AND_HOST) { it.value.lowercase(Locale.ROOT) }
            val digest = MessageDigest.getInstance("SHA-256").digest(destination.toByteArray(Charsets.UTF_8))
            return filePrefix(agentId) + digest.take(8).joinToString("") { "%02x".format(Locale.ROOT, it) } + ".jsonl"
        }

        fun filePrefix(agentId: String) = "queue_${agentId.replace(UNSAFE_CHARS, "_")}."

        private fun directory(root: File) = File(root, "loopsai-analytics")
    }

    private class Entry(val bytes: ByteArray, eventName: String?) {
        val isCommerce = eventName in COMMERCE_EVENTS
    }

    private val lock = Any()
    private val entries = ArrayList<Entry>()

    init {
        synchronized(lock) {
            load()
            if (enforceBudget()) persist()
        }
    }

    val count: Int get() = synchronized(lock) { entries.size }

    val isEmpty: Boolean get() = count == 0

    fun enqueue(eventBytes: ByteArray, eventName: String?) {
        synchronized(lock) {
            entries.add(Entry(eventBytes, eventName))
            enforceBudget()
            persist()
        }
    }

    fun peekBatch(maxCount: Int, maxBytes: Int): List<ByteArray> = synchronized(lock) {
        val batch = ArrayList<ByteArray>()
        var bytes = 0
        for (entry in entries.take(maxCount)) {
            bytes += entry.bytes.size
            // Two or more events travel as a JSON array: brackets plus separating commas.
            val wireBytes = if (batch.isEmpty()) bytes else bytes + batch.size + 2
            if (wireBytes > maxBytes) break
            batch.add(entry.bytes)
        }
        batch
    }

    // By content, not position: eviction may shift the head while a batch is in flight.
    fun remove(batch: List<ByteArray>) {
        synchronized(lock) {
            for (sent in batch) {
                val index = entries.indexOfFirst { it.bytes.contentEquals(sent) }
                if (index >= 0) entries.removeAt(index)
            }
            persist()
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            persist()
        }
    }

    private fun load() {
        val contents = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        for (line in contents.split('\n')) {
            // JSONObject ignores trailing garbage, so the closing brace is checked separately.
            if (!line.startsWith("{") || !line.endsWith("}")) continue
            val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
            entries.add(Entry(line.toByteArray(Charsets.UTF_8), event.optString("name")))
        }
    }

    private fun enforceBudget(): Boolean {
        var totalBytes = entries.sumOf { it.bytes.size + 1 }
        var trimmed = false
        while (entries.isNotEmpty() && (entries.size > maxEvents || totalBytes > maxTotalBytes)) {
            val index = entries.indexOfFirst { !it.isCommerce }.coerceAtLeast(0)
            totalBytes -= entries.removeAt(index).bytes.size + 1
            trimmed = true
        }
        return trimmed
    }

    private fun persist() {
        runCatching {
            if (entries.isEmpty()) {
                file.delete()
                return
            }
            val contents = ByteArrayOutputStream()
            for (entry in entries) {
                contents.write(entry.bytes)
                contents.write('\n'.code)
            }
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeBytes(contents.toByteArray())
            if (!temp.renameTo(file)) {
                file.writeBytes(contents.toByteArray())
                temp.delete()
            }
        }
    }
}
