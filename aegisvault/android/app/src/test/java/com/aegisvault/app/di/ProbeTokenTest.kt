package com.aegisvault.app.di

import com.aegisvault.app.auth.ProviderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/**
 * Manual "Test connection" diagnostic selection.
 *
 * Production bug: pasting a token and tapping Test connection reported
 * "Your sign-in couldn't be refreshed. Sign in again, then tap Retry."
 * whenever a Firebase identity existed on the phone — the probe routed
 * into account-session renewal and NEVER presented the pasted value.
 * An explicit typed value must be tested as-is, in isolation: no
 * Firebase renewal, no substitution by a stored session. Blank field
 * means the automatic account-first probe (null).
 */
class ExplicitTestTokenTest {

    @Test
    fun `typed value is the manual diagnostic credential`() {
        assertEquals("legacy-secret-value", explicitTestToken("legacy-secret-value"))
        assertEquals("legacy-secret-value", explicitTestToken("  legacy-secret-value  "))
    }

    @Test
    fun `blank field means automatic account-first probe`() {
        assertNull(explicitTestToken(""))
        assertNull(explicitTestToken("   "))
    }

    @Test
    fun `pasted Bearer scheme is stripped before presenting`() {
        // Regression: pasting the whole "Bearer <value>" header made the
        // app send "Bearer Bearer <value>", which the bridge compared
        // against VAULT_API_SECRET verbatim and rejected with 401 — even
        // though the credential itself was correct.
        assertEquals("legacy-secret-value", explicitTestToken("Bearer legacy-secret-value"))
        assertEquals("legacy-secret-value", explicitTestToken("bearer  legacy-secret-value"))
        assertEquals("legacy-secret-value", explicitTestToken("BEARER legacy-secret-value"))
        assertEquals(
            "legacy-secret-value",
            explicitTestToken("Authorization: Bearer legacy-secret-value"),
        )
        assertEquals(
            "legacy-secret-value",
            explicitTestToken("Bearer Bearer legacy-secret-value"),
        )
    }

    @Test
    fun `scheme-like secret without following whitespace is untouched`() {
        assertEquals("BearerXlegacy-secret", explicitTestToken("BearerXlegacy-secret"))
        // A bare scheme word (no value after it) is not a prefix to strip;
        // it passes through unchanged and the UI's minimum-length check
        // rejects it with a clear message before anything is presented.
        assertEquals("Bearer", explicitTestToken("Bearer"))
        assertEquals("Bearer", explicitTestToken("Bearer "))
    }

    @Test
    fun `manual value never becomes the vault bearer for a verified user`() {
        // The diagnostic isolation must not weaken vault selection: a
        // verified Firebase user presents their account session (or an
        // empty header driving renewal), never a pasted legacy value —
        // even when that value was just saved via Test connection.
        assertEquals(
            "",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = null,
                legacySecret = explicitTestToken("pasted-manual-value")!!,
            ),
        )
        assertEquals(
            "Bearer session-token",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = "session-token",
                legacySecret = explicitTestToken("pasted-manual-value")!!,
            ),
        )
    }
}

/**
 * Regression pin for the fresh-install "Bearer secret rejected" failure:
 * after uninstall + reinstall the phone holds NO stored backend session.
 * A verified Firebase user must never be sent down the legacy-secret path
 * (blank on a fresh install, or stale/wrong if one was typed in) — the
 * empty header drives the OkHttp authenticator's exchange/refresh + one
 * retry with a real session token instead.
 */
class VaultBearerSelectionTest {

    @Test
    fun `fresh install verified user with no stored session never falls back to legacy secret`() {
        assertEquals(
            "",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = null,
                legacySecret = "stale-typed-secret-value",
            ),
        )
        assertEquals(
            "",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = null,
                legacySecret = "",
            ),
        )
    }

    @Test
    fun `verified user with stored session token presents it even if just expired`() {
        // Expiry is handled by the authenticator renewal + retry, not by
        // swapping in the legacy secret (the pre-ac98918 bug).
        assertEquals(
            "Bearer session-token",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = "session-token",
                legacySecret = "legacy-secret-value",
            ),
        )
    }

    @Test
    fun `blank stored session token counts as no session for a verified user`() {
        assertEquals(
            "",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = "uid-1",
                sessionTokenForVerifiedUser = "  ",
                legacySecret = "legacy-secret-value",
            ),
        )
    }

    @Test
    fun `no verified Firebase identity keeps the legacy secret path`() {
        // Secret-only / unverified installs (transitional mode) are
        // unchanged: the secret is the only credential they have.
        assertEquals(
            "Bearer legacy-secret-value",
            selectVaultBearer(
                providerKind = ProviderKind.FIREBASE,
                verifiedUid = null,
                sessionTokenForVerifiedUser = null,
                legacySecret = "legacy-secret-value",
            ),
        )
        assertEquals(
            "Bearer legacy-secret-value",
            selectVaultBearer(
                providerKind = ProviderKind.MOCK,
                verifiedUid = null,
                sessionTokenForVerifiedUser = null,
                legacySecret = "legacy-secret-value",
            ),
        )
    }
}

/**
 * Manual-diagnostic rejection wording. The bridge distinguishes a wrong
 * legacy secret from account-only mode by stable error codes; the app
 * must surface the right one (and the server's sanitized message)
 * instead of a single generic 401 explanation.
 */
class ManualRejectionMessageTest {

    @Test
    fun `wrong legacy secret names the mismatch and quotes the server`() {
        val text = manualRejectionMessage(401, "INVALID_VAULT_SECRET", "Invalid vault API secret")
        assertTrue(text.contains("HTTP 401"))
        assertTrue(text.contains("Invalid vault API secret"))
        assertTrue(text.contains("doesn't match the bridge's VAULT_API_SECRET"))
        assertTrue(text.contains("Google sign-in is unaffected"))
    }

    @Test
    fun `account-only mode is explained as by-design, not a typo`() {
        val text = manualRejectionMessage(401, "INVALID_SESSION_TOKEN", "Invalid or expired session token")
        assertTrue(text.contains("account-only mode"))
        assertTrue(text.contains("does not accept the pasted secret"))
        val required = manualRejectionMessage(401, "SESSION_TOKEN_REQUIRED", null)
        assertTrue(required.contains("account-only mode"))
    }

    @Test
    fun `unknown code falls back to generic guidance with server detail`() {
        val text = manualRejectionMessage(403, null, "Forbidden")
        assertTrue(text.contains("HTTP 403"))
        assertTrue(text.contains("Server says: Forbidden"))
        assertTrue(text.contains("VAULT_API_SECRET exactly"))
    }
}
