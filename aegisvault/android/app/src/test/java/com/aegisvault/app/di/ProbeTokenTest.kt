package com.aegisvault.app.di

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the fresh-install credential choice behind the connection probe and
 * the existing-vault setup guard.
 *
 * The bug: both keyed off the legacy shared secret alone. A fresh install
 * that had just signed in with Google held a valid backend session but no
 * secret yet, so the probe reported "No secret saved yet" / "Secret
 * rejected" and the setup guard returned UNKNOWN — silently allowing setup
 * to mint a replacement master key over the existing vault. The session
 * token must win whenever one is stored; the secret is only the fallback.
 */
class ProbeTokenTest {

    @Test
    fun `session token is used on a fresh install with no secret yet`() {
        assertEquals("session-token", probeToken("session-token", ""))
    }

    @Test
    fun `session token wins over a saved secret, like vaultBearer`() {
        assertEquals("session-token", probeToken("session-token", "legacy-secret-value"))
    }

    @Test
    fun `secret is the fallback when there is no session`() {
        assertEquals("legacy-secret-value", probeToken(null, "legacy-secret-value"))
    }

    @Test
    fun `blank session token falls back to the secret`() {
        assertEquals("legacy-secret-value", probeToken("  ", "legacy-secret-value"))
    }

    @Test
    fun `no credential at all yields null, never a blank bearer`() {
        assertNull(probeToken(null, ""))
        assertNull(probeToken(null, "   "))
        assertNull(probeToken("", ""))
    }
}
