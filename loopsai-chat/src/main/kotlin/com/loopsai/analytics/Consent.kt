package com.loopsai.analytics

/**
 * Consent gate — the native analogue of `zest:consent-granted` /
 * `zest:consent-revoked` and `core/consent.ts`.
 *
 * - `consentGiven: false` at configure → nothing initializes until grant.
 * - `setConsent(false)` → mark revoked: in-flight sends cancelled, retry
 *   timers dropped, listeners removed, identities wiped.
 * - `setConsent(true)` → re-init is allowed: revocation is one-way, a later
 *   grant rebuilds the pipeline instead of resetting this flag.
 */
internal class Consent {
    @Volatile
    var isRevoked: Boolean = false
        private set

    fun markRevoked() {
        isRevoked = true
    }
}
