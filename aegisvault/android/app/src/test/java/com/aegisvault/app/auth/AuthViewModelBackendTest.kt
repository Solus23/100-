package com.aegisvault.app.auth

import android.content.Context
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** In-memory KeyValueStore (the one in MockAuthProviderTest is file-private). */
private class BackendMemoryStore : KeyValueStore {
    val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

/** Scriptable Firebase-shaped provider: no Android framework types touched. */
private class FakeFirebaseProvider(
    initialUser: AuthUser? = null,
    private val signedInUser: AuthUser? = null,
) : AuthProvider {
    override val kind: ProviderKind = ProviderKind.FIREBASE
    override val isConfigured: Boolean = true

    private var user: AuthUser? = initialUser
    var signedOut: Boolean = false

    override suspend fun createAccount(email: String, password: String): AuthResult =
        signInWithEmail(email, password)

    override suspend fun signInWithEmail(email: String, password: String): AuthResult {
        val user = signedInUser ?: AuthUser("uid-1", email, emailVerified = true)
        this.user = user
        return AuthResult.Success(user)
    }

    override suspend fun signInWithGoogle(context: Context): AuthResult = signInWithEmail("", "")

    override suspend fun sendVerificationEmail(): AuthResult =
        AuthResult.Success(user ?: AuthUser("", null, emailVerified = false))

    override suspend fun sendPasswordReset(email: String): AuthResult =
        AuthResult.Success(AuthUser("", email, emailVerified = false))

    override suspend fun reloadCurrentUser(): AuthResult =
        user?.let { AuthResult.Success(it) }
            ?: AuthResult.Error("Your session has expired. Please sign in again.")

    val forceRefreshCalls = AtomicInteger(0)

    override suspend fun accessToken(forceRefresh: Boolean): AccessToken? {
        if (forceRefresh) forceRefreshCalls.incrementAndGet()
        return if (user == null) null else AccessToken("firebase-id-token", expiresAtMs = 9_999_999_999L)
    }

    override fun currentUser(): AuthUser? = user

    override fun signOut() {
        signedOut = true
        user = null
    }
}

/** Records exchange/refresh/logout and rotates tokens like the bridge. */
private class FakeBackend(
    var exchangeError: BackendAuthException? = null,
) : BackendSessionClient {
    val exchangeCalls = AtomicInteger(0)
    val refreshCalls = AtomicInteger(0)
    val logoutTokens = CopyOnWriteArrayList<String>()

    /** Errors thrown by successive refresh calls before it starts succeeding. */
    val refreshFailures = ConcurrentLinkedQueue<BackendAuthException>()

    /** Errors thrown by successive exchange calls before [exchangeError]/success. */
    val exchangeFailures = ConcurrentLinkedQueue<BackendAuthException>()

    /** When set, refresh blocks until released (concurrency/sign-out tests). */
    @Volatile var refreshGate: CountDownLatch? = null

    override suspend fun exchange(idToken: String, deviceLabel: String?): BackendSession {
        exchangeCalls.incrementAndGet()
        exchangeFailures.poll()?.let { throw it }
        exchangeError?.let { throw it }
        check(idToken == "firebase-id-token") { "must exchange the Firebase ID token, got: $idToken" }
        return BackendSession(
            accessToken = "backend-access-1",
            accessExpiresAtMs = 9_999_999_999L,
            refreshToken = "backend-refresh-1",
            refreshExpiresAtMs = 9_999_999_999L,
        )
    }

    override suspend fun refresh(refreshToken: String): BackendSession {
        refreshCalls.incrementAndGet()
        refreshGate?.await(10, TimeUnit.SECONDS)
        refreshFailures.poll()?.let { throw it }
        check(
            refreshToken == "backend-refresh-1" ||
                refreshToken == "backend-refresh-2" ||
                refreshToken == "old-refresh"
        ) {
            "unexpected refresh token: $refreshToken"
        }
        return BackendSession(
            accessToken = "backend-access-2",
            accessExpiresAtMs = 9_999_999_999L,
            refreshToken = "backend-refresh-2",
            refreshExpiresAtMs = 9_999_999_999L,
        )
    }

    override suspend fun logout(accessToken: String) {
        logoutTokens.add(accessToken)
    }
}

/**
 * Batch 3 wiring: Firebase identity → bridge session exchange, refresh on
 * restore, verification gate on restore, and revoking logout — all against
 * fakes, so the state machine is proven without a device or a server.
 */
class AuthViewModelBackendTest {

    private fun awaitCondition(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) fail("condition not met within ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private fun viewModel(
        provider: FakeFirebaseProvider,
        backend: FakeBackend,
        sessions: AuthSessionStore,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ) = AuthViewModel(
        provider = provider,
        sessions = sessions,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        backend = backend,
        deviceLabel = "Test Phone",
        renewalRetryDelayMs = { 0L },
        nowMs = nowMs,
    )

    private fun transient(message: String = "Backend unreachable") =
        BackendAuthException(null, null, message)

    private fun seedExpiredSession(sessions: AuthSessionStore) {
        sessions.issueBackend(
            uid = "uid-1",
            access = AccessToken("old-access", expiresAtMs = 5_000L),
            refreshToken = "old-refresh",
            refreshExpiresAtMs = 50_000L,
        )
    }

    private fun verifiedProvider() = FakeFirebaseProvider(
        initialUser = AuthUser("uid-1", "ada@example.com", emailVerified = true),
    )

    private fun signIn(vm: AuthViewModel) {
        vm.onEmailChange("ada@example.com")
        vm.onPasswordChange("password1")
        vm.submitSignIn()
    }

    @Test
    fun verifiedSignInExchangesIdTokenAndStoresBackendSession() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val provider = FakeFirebaseProvider()
        val backend = FakeBackend()
        val vm = viewModel(provider, backend, sessions)

        signIn(vm)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, backend.exchangeCalls.get())
        assertEquals(0, backend.refreshCalls.get())
        val stored = sessions.current()
        assertEquals("backend-access-1", stored?.token?.value)
        assertEquals("backend-refresh-1", stored?.refreshToken)
        assertEquals("uid-1", vm.state.value.user?.uid)
    }

    @Test
    fun freshInstallRestoreWithoutStoredSessionExchangesIdToken() {
        // Reinstall: a verified Firebase identity is present again but the
        // wiped local store holds NO backend session. Restore must
        // exchange the Firebase ID token for a fresh backend session —
        // never fall back to any legacy credential. (The vault-bearer
        // half of this regression — empty header, authenticator retry —
        // is pinned in VaultBearerSelectionTest.)
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend()
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, backend.exchangeCalls.get())
        assertEquals(0, backend.refreshCalls.get())
        assertEquals("backend-access-1", sessions.storedBackendAccessTokenFor("uid-1"))
        assertEquals("backend-refresh-1", sessions.current()?.refreshToken)
    }

    @Test
    fun exchangeFailureStillLiftsGateWhileBackendUnconfigured() {
        // AUTH_NOT_CONFIGURED (bridge has no FIREBASE_PROJECT_ID yet) or a
        // sleeping Render instance must not lock the owner out: Firebase
        // identity is verified and vault calls fall back to the legacy
        // secret while AUTH_REQUIRED=false. Next launch retries exchange.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val provider = FakeFirebaseProvider()
        val backend = FakeBackend(
            exchangeError = BackendAuthException(501, "AUTH_NOT_CONFIGURED", "not configured"),
        )
        val vm = viewModel(provider, backend, sessions)

        signIn(vm)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, backend.exchangeCalls.get())
        assertNull(sessions.current())
    }

    @Test
    fun restoreWithExpiredAccessRotatesViaStoredRefreshToken() {
        var now = 10_000L
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { now })
        sessions.issueBackend(
            uid = "uid-1",
            access = AccessToken("old-access", expiresAtMs = 5_000L),
            refreshToken = "old-refresh",
            refreshExpiresAtMs = 50_000L,
        )
        val provider = FakeFirebaseProvider(
            initialUser = AuthUser("uid-1", "ada@example.com", emailVerified = true),
        )
        val backend = FakeBackend()
        val vm = viewModel(provider, backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, backend.refreshCalls.get())
        assertEquals(0, backend.exchangeCalls.get())
        assertEquals("backend-access-2", sessions.current()?.token?.value)
        assertEquals("backend-refresh-2", sessions.current()?.refreshToken)
        now = 20_000L // silence unused warnings; clock stays injectable
    }

    @Test
    fun restoreWithUnverifiedUserRoutesToVerifyAndDoesNotAuthenticate() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val provider = FakeFirebaseProvider(
            initialUser = AuthUser("uid-9", "new@example.com", emailVerified = false),
        )
        val backend = FakeBackend()
        val vm = viewModel(provider, backend, sessions)

        // Restore runs synchronously up to the verify routing.
        assertFalse(vm.state.value.authenticated)
        assertEquals(AuthViewModel.Screen.VERIFY_EMAIL, vm.state.value.screen)
        assertEquals(0, backend.exchangeCalls.get())
    }

    @Test
    fun signOutRevokesBackendSessionAndClearsLocalState() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val provider = FakeFirebaseProvider()
        val backend = FakeBackend()
        val vm = viewModel(provider, backend, sessions)

        signIn(vm)
        awaitCondition { vm.state.value.authenticated }

        vm.signOut()

        awaitCondition { backend.logoutTokens.isNotEmpty() }
        assertEquals(listOf("backend-access-1"), backend.logoutTokens.toList())
        assertTrue(provider.signedOut)
        assertNull(sessions.current())
        assertFalse(vm.state.value.authenticated)
        assertNull(vm.state.value.user)
    }

    // --- session renewal hardening ----------------------------------------
    // Transient bridge failures (asleep/offline/timing out) must never be
    // reported as an expired session; only definitive server rejection is.

    @Test
    fun restoreRetriesTransientRefreshFailuresThenSucceeds() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        seedExpiredSession(sessions)
        val backend = FakeBackend()
        backend.refreshFailures += transient()
        backend.refreshFailures += transient()
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(3, backend.refreshCalls.get())
        assertEquals(0, backend.exchangeCalls.get())
        assertEquals("backend-access-2", sessions.current()?.token?.value)
    }

    @Test
    fun restoreStaysSignedInAndKeepsStoredSessionWhenBridgeUnreachable() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        seedExpiredSession(sessions)
        val backend = FakeBackend()
        repeat(10) { backend.refreshFailures += transient() }
        val vm = viewModel(verifiedProvider(), backend, sessions)

        // Firebase identity is verified, so the gate lifts even though no
        // backend renewal succeeded yet; the stored session is untouched
        // and the next token-needing call retries the renewal.
        awaitCondition { vm.state.value.authenticated }
        assertEquals("old-refresh", sessions.current()?.refreshToken)
        assertFalse(vm.state.value.notice?.contains("expired") == true)
        assertEquals(AuthViewModel.Screen.WELCOME, vm.state.value.screen)
        assertTrue(backend.refreshCalls.get() >= 3)
        assertEquals(0, backend.exchangeCalls.get())
    }

    @Test
    fun restoreDeclaresExpiryOnlyWhenServerDefinitivelyRejects() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        seedExpiredSession(sessions)
        val backend = FakeBackend(
            exchangeError = BackendAuthException(401, null, "Invalid or expired sign-in token"),
        )
        backend.refreshFailures += BackendAuthException(401, null, "Invalid refresh token")
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.screen == AuthViewModel.Screen.LOGIN }
        assertFalse(vm.state.value.authenticated)
        assertNull(sessions.current())
        assertTrue(vm.state.value.notice?.contains("expired") == true)
    }

    @Test
    fun concurrentFreshAccessTokenCallsShareOneRefresh() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        seedExpiredSession(sessions)
        val backend = FakeBackend()
        backend.refreshGate = CountDownLatch(1)
        val vm = viewModel(verifiedProvider(), backend, sessions)

        // Restore's renewal is blocked inside refresh; pile ten more
        // token requests onto the same single flight.
        runBlocking {
            val calls = (1..10).map { async(Dispatchers.Default) { vm.freshAccessToken() } }
            Thread.sleep(300)
            backend.refreshGate?.countDown()
            val results = calls.map { it.await() }
            assertEquals(1, backend.refreshCalls.get())
            assertTrue(results.all { it == "backend-access-2" })
        }
    }

    @Test
    fun signOutDuringInFlightRefreshDoesNotResurrectSession() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        seedExpiredSession(sessions)
        val backend = FakeBackend()
        backend.refreshGate = CountDownLatch(1)
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { backend.refreshCalls.get() >= 1 }
        vm.signOut()
        backend.refreshGate?.countDown()

        // The late refresh response must be discarded, not stored.
        Thread.sleep(300)
        assertNull(sessions.current())
        assertFalse(vm.state.value.authenticated)
        assertTrue(backend.refreshCalls.get() == 1)
    }

    @Test
    fun freshAccessTokenRenewsInsideSkewWindow() {
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 10_000L })
        // Access token still valid, but for only 30s more — inside the
        // 60s renewal skew, so token-needing calls renew proactively.
        sessions.issueBackend(
            uid = "uid-1",
            access = AccessToken("old-access", expiresAtMs = 40_000L),
            refreshToken = "old-refresh",
            refreshExpiresAtMs = 50_000L,
        )
        val backend = FakeBackend()
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(0, backend.refreshCalls.get()) // restore needed no renewal

        val token = runBlocking { vm.freshAccessToken() }
        assertEquals("backend-access-2", token)
        assertEquals(1, backend.refreshCalls.get())
    }

    @Test
    fun exchangeNotConfiguredSurfacesDistinctlyAndNeverClearsSession() {
        // Regression for the fresh-install "Your sign-in couldn't be
        // refreshed" loop: a bridge with no Firebase project configured
        // answers 501 AUTH_NOT_CONFIGURED. That is neither a transient
        // network failure nor an expired session — the probe must be able
        // to say so, restore must not retry-loop or clear anything, and
        // the user must not be signed out.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(
                501, "AUTH_NOT_CONFIGURED", "Firebase auth is not configured on this bridge",
            ),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertTrue(vm.state.value.notice?.contains("isn't set up") == true)
        // No retry loop against a deterministic setup gap.
        assertEquals(1, backend.exchangeCalls.get())
        assertEquals(AuthViewModel.Screen.WELCOME, vm.state.value.screen)

        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.NotConfigured, result)
        assertNull(runBlocking { vm.freshAccessToken() })
    }

    @Test
    fun exchangeRejectedSurfacesAsRejectedNotUnavailable() {
        // A definitive 401 from the exchange (verifier rejected the ID
        // token) must surface as Rejected, distinct from both a sleeping
        // bridge (Unavailable) and a setup gap (NotConfigured).
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(401, null, "Invalid or expired sign-in token"),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        // Restore goes DEAD on a definitive rejection (existing policy);
        // the token result still distinguishes Rejected for the probe.
        awaitCondition { vm.state.value.screen == AuthViewModel.Screen.LOGIN }
        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.Rejected, result)
    }

    @Test
    fun exchangeUnavailableSurfacesAsUnavailable() {
        // Bridge asleep / 5xx: Unavailable — session state untouched,
        // restore lifts the gate (TRANSIENT policy), probe retries later.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(503, null, "Server unavailable"),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.Unavailable, result)
    }

    @Test
    fun exchangeEmailNotVerifiedSurfacesDistinctlyAndRoutesToVerify() {
        // 403 EMAIL_NOT_VERIFIED: the fix is verifying the email, not
        // signing in again. Restore must land on the verify screen (not
        // DEAD/sign-out), the token result must say so distinctly, the
        // exchange must not be retried pointlessly, and nothing is cleared.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(
                403, "EMAIL_NOT_VERIFIED", "Please verify your email before signing in",
            ),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.screen == AuthViewModel.Screen.VERIFY_EMAIL }
        assertEquals(1, backend.exchangeCalls.get())
        assertTrue(vm.state.value.notice?.contains("verify your email") == true)
        assertNull(sessions.current())

        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.EmailVerificationRequired, result)
    }

    @Test
    fun exchangeDatabaseUnavailableSurfacesDistinctlyAndRetriesRestore() {
        // 503 DB_UNAVAILABLE: a retryable server problem. Restore retries
        // with backoff (RESTORE_RENEW_ATTEMPTS), then lifts the gate with
        // a precise notice — never DEAD, never cleared, never "rejected".
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(
                503, "DB_UNAVAILABLE", "Account database is unavailable",
            ),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertTrue(vm.state.value.notice?.contains("database is unavailable") == true)
        assertEquals(3, backend.exchangeCalls.get())

        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.DatabaseUnavailable, result)
    }

    @Test
    fun expiredTokenRetriesOnceWithForcedRefreshThenSucceeds() {
        // 401 TOKEN_EXPIRED on the cached SDK token (device-clock skew):
        // exactly one retry with a force-refreshed ID token, then the
        // exchange succeeds and is stored — no user-visible failure.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend()
        backend.exchangeFailures.add(
            BackendAuthException(401, "TOKEN_EXPIRED", "Invalid or expired sign-in token"),
        )
        val provider = verifiedProvider()
        val vm = viewModel(provider, backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, provider.forceRefreshCalls.get())
        assertEquals(2, backend.exchangeCalls.get())
        assertEquals("backend-access-1", runBlocking { vm.freshAccessToken() })
    }

    @Test
    fun expiredTokenTwiceSurfacesTokenExpired() {
        // Both the cached and the force-refreshed token come back
        // TOKEN_EXPIRED: surface TokenExpired distinctly (sign in again)
        // instead of the generic Rejected, with at most the one forced
        // retry per renewal — never a retry loop.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(
                401, "TOKEN_EXPIRED", "Invalid or expired sign-in token",
            ),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        // Restore treats a persistent TOKEN_EXPIRED as DEAD (definitive).
        awaitCondition { vm.state.value.screen == AuthViewModel.Screen.LOGIN }
        val callsAfterRestore = backend.exchangeCalls.get()
        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.TokenExpired, result)
        assertEquals(callsAfterRestore + 2, backend.exchangeCalls.get())
    }

    @Test
    fun exchangeRateLimitedSurfacesAsRateLimitedAndGatesRetries() {
        // 429 from the bridge limiter must surface as its own class (the
        // user is signed in; waiting helps, re-signing-in does not) and
        // must engage the renewal gate: probes during the cooldown
        // return the typed outcome WITHOUT touching the network, so the
        // client cannot sustain the very lockout it is suffering from.
        var now = 1_000_000L
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(429, "RATE_LIMITED", "Too many requests"),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions, nowMs = { now })

        // Restore lands TRANSIENT (gate lifts, session untouched).
        awaitCondition { vm.state.value.authenticated }
        val callsAfterRestore = backend.exchangeCalls.get()
        assertTrue(callsAfterRestore >= 1)

        val first = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.RateLimited, first)
        val second = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.RateLimited, second)
        assertEquals(
            "gated probes must not reach the network",
            callsAfterRestore,
            backend.exchangeCalls.get(),
        )

        // After the cooldown the next probe really retries.
        now += AuthViewModel.RENEWAL_GATE_MS + 1
        val third = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.RateLimited, third)
        assertEquals(callsAfterRestore + 1, backend.exchangeCalls.get())
    }

    @Test
    fun certsUnavailableSurfacesAsAuthUnavailable() {
        // 503 AUTH_CERTS_UNAVAILABLE (bridge cannot fetch signing certs):
        // distinct from a generic outage and from Rejected — the fix is
        // time + retry, not sign-in again.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend(
            exchangeError = BackendAuthException(
                503, "AUTH_CERTS_UNAVAILABLE", "Sign-in verification is temporarily unavailable",
            ),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.AuthUnavailable, result)
    }

    @Test
    fun exchangeTimeoutRetriesOnceAndSucceeds() {
        // Cold-start signature: the first exchange times out with no
        // response (bridge waking). Renewal must retry once on its own —
        // by then the bridge is up — instead of surfacing a failure.
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend()
        backend.exchangeFailures += BackendAuthException(
            null, null, "Backend unreachable", java.net.SocketTimeoutException("timed out"),
        )
        val vm = viewModel(verifiedProvider(), backend, sessions)

        awaitCondition { vm.state.value.authenticated }
        assertEquals(2, backend.exchangeCalls.get())
        val result = runBlocking { vm.freshTokenResult() }
        assertEquals(AuthViewModel.FreshTokenResult.Token("backend-access-1"), result)
    }

    @Test
    fun explicitSignInBypassesRenewalGate() {
        // The gate spaces AUTOMATIC renewals; an explicit sign-in is the
        // user's escape hatch and must reach the bridge immediately
        // (and clear the gate on success).
        var now = 1_000_000L
        val kv = BackendMemoryStore()
        val sessions = AuthSessionStore(kv, clock = { 1_000L })
        val backend = FakeBackend()
        backend.exchangeFailures += BackendAuthException(429, "RATE_LIMITED", "Too many requests")
        val vm = viewModel(verifiedProvider(), backend, sessions, nowMs = { now })

        // Restore burns the queued 429 and engages the gate.
        awaitCondition { vm.state.value.authenticated }
        assertEquals(1, backend.exchangeCalls.get())

        signIn(vm)

        awaitCondition { sessions.current() != null }
        assertEquals(2, backend.exchangeCalls.get())
        assertEquals("backend-access-1", sessions.storedBackendAccessTokenFor("uid-1"))
    }
}
