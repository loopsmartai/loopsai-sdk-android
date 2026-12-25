package com.loopsai.analytics

import java.util.UUID

/**
 * Session lifecycle — the native analogue of web `touchSession`.
 *
 * Rules (web parity):
 * - Session = `{id, last_activity_at}`, rotated when the gap since
 *   `last_activity_at` exceeds the idle timeout (default 30 min).
 * - Every emit touches the session first; a rotation returns `true` so the
 *   caller emits `app_session_start` before the triggering event
 *   (`app_session_start` → triggering event, like web's
 *   `site_session_start` → `page_view` → event).
 * - `isNew` marks a session that hasn't produced its session_start yet —
 *   mirrors web `sessionIsNew` so the caller knows to emit the pair.
 */
internal class SessionManager(
    private val store: IdentityStore,
    private val idleTimeoutMs: Long = 30L * 60 * 1000,
) {
    private val lock = Any()
    private var sessionId = ""
    private var sessionIsNew = true
    private var pendingSessionStart = false

    /** Injectable clock for tests — epoch millis. */
    var now: () -> Long = { System.currentTimeMillis() }

    /** Carries an unemitted `app_session_start` across same-agent reconfiguration
     * where the outgoing core already wrote the new session to disk before
     * draining its pending buffer. */
    fun preservePendingSessionStart() = synchronized(lock) {
        pendingSessionStart = true
    }

    /** Init-time restore — mirrors web `initIdentity`: reuse a live stored
     * session or rotate a stale one; `isNew` reflects whether this session
     * still owes its `app_session_start`. */
    fun restore() = synchronized(lock) {
        val stored = store.session()
        sessionIsNew = pendingSessionStart || stored == null || now() - stored.lastActivityAt > idleTimeoutMs
        pendingSessionStart = false
        touchUnlocked()
    }

    /** Call before every emit (and on foreground). Rotates the session when
     * stale; returns `true` on rotation so the caller emits
     * `app_session_start` first. */
    fun touch(): Boolean = synchronized(lock) { touchUnlocked() }

    private fun touchUnlocked(): Boolean {
        val t = now()
        val stored = store.session()
        // Visitor↔session 1:1 — if the visitor changed (a different id read
        // after self-heal) the session rotates too.
        val visitor = store.visitorId(t, idleTimeoutMs)
        if (stored == null || t - stored.lastActivityAt > idleTimeoutMs || stored.visitorId != visitor) {
            sessionId = UUID.randomUUID().toString().lowercase()
            sessionIsNew = true
            store.writeSession(IdentityStore.StoredSession(sessionId, t, visitor))
            return true
        }
        if (stored.id != sessionId) sessionId = stored.id
        store.writeSession(IdentityStore.StoredSession(sessionId, t, visitor))
        return false
    }

    val isNew: Boolean get() = synchronized(lock) { sessionIsNew }
    fun markNotNew() = synchronized(lock) { sessionIsNew = false }

    val currentSessionId: String get() = synchronized(lock) { sessionId }

    fun peekActiveSessionId(visitorId: String?): String? = synchronized(lock) {
        val stored = store.session() ?: return null
        val sv = stored.visitorId
        if (sv != null && Sanitizer.isUuid(sv) &&
            visitorId != null && Sanitizer.isUuid(visitorId) && sv != visitorId) {
            return null
        }
        if (now() - stored.lastActivityAt > idleTimeoutMs) return null
        stored.id
    }

    fun reset() = synchronized(lock) {
        sessionId = ""
        sessionIsNew = true
    }
}
