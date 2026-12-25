package com.loopsai.analytics

import android.content.Context

/**
 * Widget-identity read-through bridge — the native analogue of the web's
 * `loopsai_session_<agentId>` localStorage contract.
 *
 * `LoopsSessionStore` writes `anonUserId` + `conversationId_<agentId>` into
 * `com.loopsai.chat.session` SharedPreferences; this reads them lazily — the
 * chat bootstrap may run after analytics is already emitting. Keyed on
 * [KeyValueStore] so unit tests can run without an Android Context.
 *
 * `anon_user_id` is never minted here — the chat session owns it.
 */
internal class IdentityBridge(private val kv: KeyValueStore) {

    constructor(context: Context) : this(
        SharedPrefsStore.named(context, "com.loopsai.chat.session"))

    private val lock = Any()
    private var manualOverride: WidgetIdentity? = null
    private val activeChatByAgent = mutableMapOf<String, WidgetIdentity>()

    fun currentIdentity(agentId: String): WidgetIdentity? = synchronized(lock) {
        manualOverride?.let { return it }
        if (!Sanitizer.isSafeId(agentId)) return null
        val storedUid = kv.getString("anonUserId")
        val active = activeChatByAgent[agentId]
        val uid = active?.anonUserId?.takeIf { Sanitizer.isSafeId(it) }
            ?: storedUid?.takeIf { Sanitizer.isSafeId(it) }
            ?: return null
        val cidRaw = active?.conversationId
            ?: (if (active != null) kv.getString("conversationId_$agentId") else null)
        val cid = cidRaw?.takeIf { Sanitizer.isSafeId(it) }
        WidgetIdentity(anonUserId = uid, conversationId = cid)
    }

    fun markChatSessionActive(agentId: String, anonUserId: String?, conversationId: String?) {
        synchronized(lock) {
            if (!Sanitizer.isSafeId(agentId)) return
            val prev = activeChatByAgent[agentId]
            val uid = anonUserId?.takeIf { Sanitizer.isSafeId(it) }
                ?: prev?.anonUserId?.takeIf { Sanitizer.isSafeId(it) }
            val cid = conversationId?.takeIf { Sanitizer.isSafeId(it) }
                ?: prev?.conversationId?.takeIf { Sanitizer.isSafeId(it) }
            // The null/null signal still means "a live conversation exists
            // for this agent" — record the presence so the persisted
            // conversationId fallback in currentIdentity can run.
            activeChatByAgent[agentId] = WidgetIdentity(anonUserId = uid, conversationId = cid)
        }
    }

    /** New-conversation start: drop the in-memory entry so a stale
     * conversationId stops attaching until the next live signal. */
    fun invalidateActive(agentId: String) {
        synchronized(lock) {
            activeChatByAgent.remove(agentId)
        }
    }

    fun setWidgetIdentity(anonUserId: String, conversationId: String?) {
        synchronized(lock) {
            if (!Sanitizer.isSafeId(anonUserId)) return
            manualOverride = WidgetIdentity(
                anonUserId = anonUserId,
                conversationId = conversationId?.takeIf { Sanitizer.isSafeId(it) })
        }
    }

    fun clearOverride() {
        synchronized(lock) {
            manualOverride = null
            activeChatByAgent.clear()
        }
    }

    data class WidgetIdentity(val anonUserId: String?, val conversationId: String?)
}
