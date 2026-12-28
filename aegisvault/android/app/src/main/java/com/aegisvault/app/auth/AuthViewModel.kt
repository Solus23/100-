package com.aegisvault.app.auth

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * State machine for the liquid sign-in flow.
 *
 * Authentication is a gate in FRONT of the existing vault unlock, never a
 * replacement for it: reaching `authenticated = true` here only swaps the
 * sign-in screens for the PIN unlock that releases the master key. This
 * class therefore never touches keys, Room, or the repository.
 *
 * Session restoration: a still-valid stored session (or a live provider
 * session whose token can be refreshed) skips sign-in entirely — no
 * "Remember me" checkbox, restoration is the default, sign-out is explicit.
 */
class AuthViewModel(
    private val provider: AuthProvider,
    private val sessions: AuthSessionStore,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /**
     * Firebase → bridge session exchange (Batch 3). Null in demo/mock wiring
     * and JVM tests that don't exercise the backend; when present it is
     * only ever called for the real Firebase provider — the mock provider's
     * local sessions never leave the device.
     */
    private val backend: BackendSessionClient? = null,
    private val deviceLabel: String? = null,
    /** Backoff between restore-time renewal retries; tests inject zero. */
    private val renewalRetryDelayMs: (Int) -> Long = { attempt -> 1_000L shl attempt },
    /** Clock for the renewal backoff gate; tests inject a controllable one. */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * Outcome of one renewal attempt. The Transient/Invalid split is the
     * heart of the session-expiry fix: connectivity and bridge-availability
     * failures are Transient and must never be shown as "session expired"
     * or cause a sign-out; only a definitive server rejection is Invalid.
     */
    private sealed interface RenewalOutcome {
        data class Fresh(val session: BackendSession) : RenewalOutcome
        data class Transient(val error: BackendAuthException) : RenewalOutcome
        data class Invalid(val error: BackendAuthException?) : RenewalOutcome

        /**
         * The bridge answered 501 AUTH_NOT_CONFIGURED: it has no Firebase
         * project configured, so NO exchange can ever succeed until the
         * server owner finishes setup. Distinct from Transient (retrying
         * immediately is pointless) and from Invalid (the user's identity
         * was never even evaluated — this is never an "expired session").
         */
        data class NotConfigured(val error: BackendAuthException) : RenewalOutcome

        /**
         * The bridge refused the identity because its email is unverified
         * (403 EMAIL_NOT_VERIFIED). Distinct from Invalid: the fix is
         * verifying the email, not signing in again blindly.
         */
        data class EmailVerificationRequired(val error: BackendAuthException) : RenewalOutcome

        /**
         * The bridge's account database is unavailable (503
         * DB_UNAVAILABLE). Transient for the user (retry later), but
         * reported distinctly so a down database is never mistaken for a
         * rejected sign-in.
         */
        data class DatabaseUnavailable(val error: BackendAuthException) : RenewalOutcome

        /**
         * The exchanged Firebase token was already expired server-side
         * (401 TOKEN_EXPIRED) — even after the one forced-refresh retry.
         * Distinct from a generic rejection so the user is told to sign
         * in again rather than that their sign-in was refused.
         */
        data class TokenExpired(val error: BackendAuthException) : RenewalOutcome

        /**
         * Private deployment: this verified identity has no account yet and
         * the bridge requires an invitation code (403 INVITE_REQUIRED).
         * The gate must NOT lift — there is intentionally no soft landing,
         * because vault access ahead would be unauthorized. The fix is
         * entering a code via [submitInviteCode].
         */
        data class InviteRequired(val error: BackendAuthException) : RenewalOutcome

        /** The presented invitation code was invalid/used/expired (403 INVITE_INVALID). */
        data class InviteInvalid(val error: BackendAuthException) : RenewalOutcome

        /** The deployment already holds its maximum number of accounts (403). */
        data class AccountLimitReached(val error: BackendAuthException) : RenewalOutcome

        /**
         * The bridge's /auth rate limiter answered 429. Retrying right
         * away only extends the lockout (every probe/sync/authenticator
         * call re-enters renewal), so this outcome engages the renewal
         * backoff gate: subsequent renewals return this outcome WITHOUT
         * touching the network until the cooldown elapses. The user is
         * already signed in — re-signing-in cannot help; waiting can.
         */
        data class RateLimited(val error: BackendAuthException) : RenewalOutcome

        /**
         * The bridge cannot verify sign-ins right now (503
         * AUTH_CERTS_UNAVAILABLE: its signing-certificate fetch failed).
         * A server-side condition that retrying within seconds cannot
         * change — same backoff gate as [RateLimited], distinct message.
         */
        data class AuthUnavailable(val error: BackendAuthException) : RenewalOutcome
    }

    // Renewal backoff gate (RateLimited / AuthUnavailable only). Generic
    // transient failures are deliberately NOT gated: a sleeping bridge is
    // awake on the next attempt, and restore already spaces its retries.
    // The gate exists so probes/sync/authenticator calls cannot sustain a
    // 429 lockout against the bridge's 30/min /auth limiter — the failure
    // mode behind "sign in again, then tap Retry" loops that never clear.
    private val renewalGateUntilMs = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var gatedOutcome: RenewalOutcome? = null

    private fun engageRenewalGate(outcome: RenewalOutcome) {
        gatedOutcome = outcome
        renewalGateUntilMs.set(nowMs() + RENEWAL_GATE_MS)
    }

    private fun clearRenewalGate() {
        gatedOutcome = null
        renewalGateUntilMs.set(0L)
    }

    private fun gatedOutcomeIfActive(): RenewalOutcome? =
        if (nowMs() < renewalGateUntilMs.get()) gatedOutcome else null

    private enum class RestoreBackendOutcome {
        READY, TRANSIENT, DEAD, NOT_CONFIGURED, EMAIL_UNVERIFIED, DATABASE_UNAVAILABLE,
        INVITE_REQUIRED, ACCOUNT_LIMIT_REACHED
    }

    // Single-flight renewal: concurrent token requests (UI calls, workers,
    // the OkHttp authenticator) share one refresh rotation instead of
    // racing the server-side single-use token. The generation counter
    // invalidates a renewal that completes after an explicit sign-out, so
    // a late response can never resurrect a cleared session.
    private val refreshMutex = Mutex()
    private val refreshGeneration = AtomicInteger(0)
    enum class Screen { WELCOME, LOGIN, CREATE_ACCOUNT, FORGOT_PASSWORD, VERIFY_EMAIL }

    data class UiState(
        val screen: Screen = Screen.WELCOME,
        val email: String = "",
        val password: String = "",
        val confirmPassword: String = "",
        val busy: Boolean = false,
        val error: String? = null,
        val notice: String? = null,
        val user: AuthUser? = null,
        /** Sign-in succeeded; the auth gate lifts (vault unlock follows). */
        val authenticated: Boolean = false,
        /** Brief success animation before the gate lifts. */
        val showSuccess: Boolean = false,
        val isConfigured: Boolean = true,
        val isMock: Boolean = false,
        /** Invitation code typed after the bridge answered INVITE_REQUIRED. */
        val inviteCode: String = "",
        /** True while the sign-in screen should collect an invitation code. */
        val inviteRequired: Boolean = false,
        // --- Permanent account deletion -----------------------------------
        /** Typed confirmation text (must be exactly DELETE to proceed). */
        val deletionConfirm: String = "",
        /** Password retyped for fresh reauthentication (password accounts). */
        val deletionPassword: String = "",
        /** Deletion machine is actively talking to the bridge/Firebase. */
        val deletionBusy: Boolean = false,
        /** Server job status while deletion is in flight (pending-deletion set). */
        val deletionStatus: AccountDeletionStatus? = null,
        /** Human-readable progress line for the deletion dialog. */
        val deletionNotice: String? = null,
        /** Deletion could not start or finish; the account is still intact. */
        val deletionError: String? = null,
        /** Deletion completed everywhere: local session is being torn down. */
        val deletionComplete: Boolean = false,
    )

    private val _state = MutableStateFlow(
        UiState(isConfigured = provider.isConfigured, isMock = provider.kind == ProviderKind.MOCK),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        restoreSession()
    }

    // --- field edits -------------------------------------------------------

    fun onEmailChange(value: String) = _state.update { it.copy(email = value, error = null) }
    fun onPasswordChange(value: String) = _state.update { it.copy(password = value, error = null) }
    fun onConfirmPasswordChange(value: String) =
        _state.update { it.copy(confirmPassword = value, error = null) }

    fun onInviteCodeChange(value: String) =
        _state.update { it.copy(inviteCode = value, error = null) }

    fun onDeletionConfirmChange(value: String) =
        _state.update { it.copy(deletionConfirm = value, deletionError = null) }

    fun onDeletionPasswordChange(value: String) =
        _state.update { it.copy(deletionPassword = value, deletionError = null) }

    fun resetDeletionDialog() {
        _state.update {
            it.copy(
                deletionConfirm = "", deletionPassword = "", deletionBusy = false,
                deletionStatus = null, deletionNotice = null, deletionError = null,
                deletionComplete = false,
            )
        }
    }

    fun navigate(screen: Screen) =
        _state.update {
            it.copy(
                screen = screen, error = null, notice = null, password = "", confirmPassword = "",
                inviteCode = "", inviteRequired = false,
            )
        }

    fun dismissError() = _state.update { it.copy(error = null) }

    /**
     * Syncs [UiState.user] after a profile operation performed elsewhere
     * (display-name edit, password change) so every observer — the Home
     * header avatar included — sees the same identity.
     */
    fun syncCurrentUser(user: AuthUser) = _state.update { it.copy(user = user) }

    /** Current valid backend access token for account-scoped calls, if any. */
    fun currentAccessToken(): String? = sessions.validAccessToken()

    /**
     * Typed result of obtaining a fresh backend access token. The probe
     * uses this to tell the user *which* failure happened instead of one
     * vague "couldn't be refreshed" for every cause (notably: a bridge
     * with no Firebase project configured can never exchange — retrying
     * or re-signing-in loops forever until the server is set up).
     */
    sealed interface FreshTokenResult {
        data class Token(val accessToken: String) : FreshTokenResult
        data object NotConfigured : FreshTokenResult
        data object EmailVerificationRequired : FreshTokenResult
        data object DatabaseUnavailable : FreshTokenResult
        data object TokenExpired : FreshTokenResult
        data object Rejected : FreshTokenResult
        data object Unavailable : FreshTokenResult
        /** Bridge rate limiter (429): wait out the window, then retry. */
        data object RateLimited : FreshTokenResult
        /** Bridge cannot verify sign-ins right now (503 certs): retry later. */
        data object AuthUnavailable : FreshTokenResult
    }

    /**
     * A backend access token that is fresh beyond [ACCESS_SKEW_MS], renewing
     * single-flight (refresh rotation, else a fresh exchange) when it is
     * not. This is the entry point the request path uses, so an access
     * token expiring mid-session renews transparently instead of silently
     * degrading. Renewal failures never sign the user out: Transient
     * returns any still-valid stored token (or null); Invalid also returns
     * null here — sign-out routing happens only during restore, where the
     * user is present to act on it.
     */
    suspend fun freshAccessToken(): String? =
        (freshTokenResult() as? FreshTokenResult.Token)?.accessToken

    /** Typed variant of [freshAccessToken] for diagnostic surfaces (connection probe). */
    suspend fun freshTokenResult(): FreshTokenResult {
        fun storedOrUnavailable(): FreshTokenResult =
            sessions.validAccessToken()?.let { FreshTokenResult.Token(it) }
                ?: FreshTokenResult.Unavailable
        if (provider.kind != ProviderKind.FIREBASE || backend == null) {
            return storedOrUnavailable()
        }
        val user = _state.value.user ?: provider.currentUser() ?: return storedOrUnavailable()
        if (!user.emailVerified) return storedOrUnavailable()
        sessions.freshAccessTokenValue(user.uid, ACCESS_SKEW_MS)?.let {
            return FreshTokenResult.Token(it)
        }
        val outcome = try {
            renewSingleFlight(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return when (outcome) {
            is RenewalOutcome.Fresh -> FreshTokenResult.Token(outcome.session.accessToken)
            // A still-valid stored token (inside the skew window) beats any
            // renewal failure kind — same fallback freshAccessToken had.
            is RenewalOutcome.NotConfigured -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.NotConfigured
            is RenewalOutcome.EmailVerificationRequired -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.EmailVerificationRequired
            is RenewalOutcome.DatabaseUnavailable -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.DatabaseUnavailable
            is RenewalOutcome.TokenExpired -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.TokenExpired
            is RenewalOutcome.Invalid -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.Rejected
            is RenewalOutcome.RateLimited -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.RateLimited
            is RenewalOutcome.AuthUnavailable -> sessions.validAccessToken()
                ?.let { FreshTokenResult.Token(it) } ?: FreshTokenResult.AuthUnavailable
            else -> storedOrUnavailable()
        }
    }

    /** Authenticator-facing alias of [freshAccessToken]. */
    suspend fun refreshAccessToken(): String? = freshAccessToken()

    /**
     * One renewal attempt: refresh-token rotation when a usable refresh
     * token is stored, otherwise (or when the server definitively rejects
     * it) a fresh exchange with a new Firebase ID token. Caller holds
     * [refreshMutex] and owns storing the result.
     */
    private suspend fun attemptRenewal(user: AuthUser): RenewalOutcome {
        val client = backend ?: return RenewalOutcome.Invalid(null)
        sessions.validRefreshTokenFor(user.uid)?.let { refreshToken ->
            try {
                return RenewalOutcome.Fresh(client.refresh(refreshToken))
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                // A down account database is retryable, not a rejection —
                // and a fresh exchange would hit the same database.
                if (e.isDatabaseUnavailable) return RenewalOutcome.DatabaseUnavailable(e)
                // Rate-limited / unverifiable: a fresh exchange would hit
                // the same limiter / verifier seconds later — report the
                // class (the gate then spaces any further attempts).
                if (e.isRateLimited) return RenewalOutcome.RateLimited(e)
                if (e.isAuthUnavailable) return RenewalOutcome.AuthUnavailable(e)
                if (e.isTransient) return RenewalOutcome.Transient(e)
                // Definitively rejected: fall through to a fresh exchange.
            } catch (e: Exception) {
                return RenewalOutcome.Transient(
                    BackendAuthException(null, null, "Backend unreachable", e),
                )
            }
        }
        // One exchange attempt; a TOKEN_EXPIRED verdict earns exactly one
        // retry with a force-refreshed ID token (a skewed device clock can
        // make the SDK's cached token stale server-side while it still
        // looks fresh locally). Every other failure classifies at once.
        var forcedRetry = false
        var timeoutRetried = false
        while (true) {
            val idToken = try {
                provider.accessToken(forceRefresh = forcedRetry)?.value
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return RenewalOutcome.Transient(
                    BackendAuthException(null, null, "Identity token unavailable", e),
                )
            } ?: return RenewalOutcome.Invalid(
                BackendAuthException(401, null, "No identity token available"),
            )
            try {
                return RenewalOutcome.Fresh(client.exchange(idToken, deviceLabel))
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                if (e.isTokenExpired && !forcedRetry) {
                    forcedRetry = true
                    continue
                }
                // Cold-start tolerance: a free-tier bridge waking up eats
                // the first call's whole read budget. By the retry the
                // instance is awake, so one immediate re-attempt (after a
                // short pause) converts the common case instead of
                // surfacing a failure the user must manually retry.
                if (e.isTimeout && !timeoutRetried) {
                    timeoutRetried = true
                    delay(renewalRetryDelayMs(0))
                    continue
                }
                return classifyExchangeFailure(e)
            } catch (e: Exception) {
                return RenewalOutcome.Transient(
                    BackendAuthException(null, null, "Backend unreachable", e),
                )
            }
        }
    }

    /**
     * Maps an exchange failure to its outcome. Order matters: 501 and the
     * coded 503s also match isTransient (>= 500), so the specific codes are
     * checked first — a setup gap, a down database, or an unverified email
     * must never be misreported as a flaky network or a rejection.
     */
    private fun classifyExchangeFailure(e: BackendAuthException): RenewalOutcome = when {
        e.isNotConfigured -> RenewalOutcome.NotConfigured(e)
        e.isEmailNotVerified -> RenewalOutcome.EmailVerificationRequired(e)
        e.isInviteRequired -> RenewalOutcome.InviteRequired(e)
        e.isInviteInvalid -> RenewalOutcome.InviteInvalid(e)
        e.isAccountLimitReached -> RenewalOutcome.AccountLimitReached(e)
        e.isDatabaseUnavailable -> RenewalOutcome.DatabaseUnavailable(e)
        e.isRateLimited -> RenewalOutcome.RateLimited(e)
        e.isAuthUnavailable -> RenewalOutcome.AuthUnavailable(e)
        e.isTransient -> RenewalOutcome.Transient(e)
        e.isTokenExpired -> RenewalOutcome.TokenExpired(e)
        else -> RenewalOutcome.Invalid(e)
    }

    /**
     * Single-flight wrapper around [attemptRenewal]: waiters re-check
     * freshness after acquiring the lock (another caller may just have
     * renewed), and a Fresh result is stored only if no sign-out happened
     * while the network call was in flight.
     */
    private suspend fun renewSingleFlight(user: AuthUser): RenewalOutcome {
        refreshMutex.withLock {
            sessions.freshAccessTokenValue(user.uid, ACCESS_SKEW_MS)?.let {
                sessions.current()?.let { stored ->
                    return RenewalOutcome.Fresh(stored.toBackendSession())
                }
            }
            // Backoff gate: a recent 429 / certs outage already told us
            // retrying now cannot succeed. Return the typed outcome
            // without touching the network so probes, sync and the
            // authenticator cannot sustain the lockout. (Explicit
            // sign-in does not pass through here — establishBackendSession
            // calls the backend directly and clears the gate on success.)
            gatedOutcomeIfActive()?.let { return it }
            val generation = refreshGeneration.get()
            val outcome = attemptRenewal(user)
            when (outcome) {
                is RenewalOutcome.RateLimited, is RenewalOutcome.AuthUnavailable ->
                    engageRenewalGate(outcome)
                is RenewalOutcome.Fresh -> clearRenewalGate()
                else -> Unit
            }
            if (refreshGeneration.get() != generation) {
                // Signed out mid-flight: discard whatever came back.
                return RenewalOutcome.Invalid(null)
            }
            if (outcome is RenewalOutcome.Fresh) {
                sessions.issueBackend(
                    user.uid,
                    AccessToken(outcome.session.accessToken, outcome.session.accessExpiresAtMs),
                    outcome.session.refreshToken,
                    outcome.session.refreshExpiresAtMs,
                )
            }
            return outcome
        }
    }

    private fun AuthSessionStore.Session.toBackendSession() = BackendSession(
        accessToken = token.value,
        accessExpiresAtMs = token.expiresAtMs,
        refreshToken = refreshToken,
        refreshExpiresAtMs = refreshExpiresAtMs,
    )

    // --- session restoration -------------------------------------------------

    private fun restoreSession() {
        val user = provider.currentUser() ?: return
        // An unverified email identity must NEVER skip the gate on restore
        // (closing the app between registration and verification used to
        // land here authenticated). Route it back to the verify screen.
        if (!user.emailVerified) {
            _state.update {
                it.copy(
                    user = user, screen = Screen.VERIFY_EMAIL,
                    notice = "One more step: verify your email to continue.",
                )
            }
            return
        }
        scope.launch {
            if (provider.kind == ProviderKind.FIREBASE && backend != null) {
                when (restoreBackendSession(user)) {
                    RestoreBackendOutcome.READY -> {
                        _state.update { it.copy(user = user, authenticated = true) }
                    }
                    RestoreBackendOutcome.TRANSIENT -> {
                        // The bridge could not be reached (asleep, offline,
                        // timing out) — that says nothing about the
                        // session, which stays stored untouched. Firebase
                        // identity is verified, so the gate lifts; the
                        // first token-needing call renews automatically.
                        // This path used to be reported as an expired
                        // session and forced a manual sign-in on every
                        // cold bridge start.
                        _state.update {
                            it.copy(
                                user = user, authenticated = true,
                                notice = "Can't reach the server right now — your session is saved and renews automatically.",
                            )
                        }
                    }
                    RestoreBackendOutcome.NOT_CONFIGURED -> {
                        // The bridge has no Firebase project configured, so
                        // no exchange can succeed yet. The user's Firebase
                        // identity is verified and nothing is cleared: the
                        // gate lifts (vault calls will surface the precise
                        // setup message via the probe) and the next launch
                        // after the server is configured exchanges normally.
                        _state.update {
                            it.copy(
                                user = user, authenticated = true,
                                notice = "Signed in, but this server isn't set up for sign-in yet. " +
                                    "Once the server setup is finished, sign in again to finish connecting.",
                            )
                        }
                    }
                    RestoreBackendOutcome.EMAIL_UNVERIFIED -> {
                        // The bridge insists this identity's email is not
                        // verified (the local flag disagreed). Route to the
                        // verify screen like every other unverified restore;
                        // nothing is cleared — verifying re-enables exchange.
                        _state.update {
                            it.copy(
                                user = user, screen = Screen.VERIFY_EMAIL,
                                notice = "One more step: verify your email to continue.",
                            )
                        }
                    }
                    RestoreBackendOutcome.INVITE_REQUIRED -> {
                        // New identity on an invite-only deployment: gate
                        // stays down until a valid code is entered on the
                        // sign-in screen (submitInviteCode). The Firebase
                        // user object is kept so the code can be redeemed
                        // against this exact identity without retyping
                        // credentials.
                        _state.update {
                            it.copy(
                                user = user, screen = Screen.LOGIN, inviteRequired = true,
                                notice = "This vault is invite-only. Enter the invitation code you were given.",
                            )
                        }
                    }
                    RestoreBackendOutcome.ACCOUNT_LIMIT_REACHED -> {
                        _state.update {
                            it.copy(
                                user = user, screen = Screen.LOGIN, inviteRequired = false,
                                error = "This private vault already has its maximum number of accounts.",
                            )
                        }
                    }
                    RestoreBackendOutcome.DATABASE_UNAVAILABLE -> {
                        // Identity verified, but the bridge's account
                        // database is down. The gate lifts (this says
                        // nothing about the user), nothing is cleared, and
                        // the next launch or token-needing call reconnects.
                        _state.update {
                            it.copy(
                                user = user, authenticated = true,
                                notice = "Signed in, but the server's database is unavailable right now. " +
                                    "Your session is saved and connects automatically once it's back.",
                            )
                        }
                    }
                    RestoreBackendOutcome.DEAD -> {
                        // The server definitively rejected the refresh
                        // token AND a fresh exchange: the session really
                        // is over. Clear the dead record and ask for a
                        // fresh sign-in. No vault data is touched either way.
                        sessions.clear()
                        _state.update {
                            it.copy(
                                user = user, screen = Screen.LOGIN,
                                notice = "Your session expired — sign in again to continue.",
                            )
                        }
                    }
                }
            } else {
                val token = provider.accessToken()
                if (token != null) {
                    sessions.issue(user.uid, token)
                    _state.update { it.copy(user = user, authenticated = sessions.isValidFor(user.uid)) }
                } else if (sessions.isValidFor(user.uid)) {
                    _state.update { it.copy(user = user, authenticated = true) }
                }
            }
        }
    }

    /**
     * Tries to restore/establish a bridge session for a verified Firebase
     * user, in order: still-valid stored access token → single-flight
     * renewal (refresh rotation, else fresh exchange). Connectivity and
     * bridge-availability failures are retried with backoff and reported
     * as [RestoreBackendOutcome.TRANSIENT] — never as expiry; only a
     * definitive server rejection of both paths is
     * [RestoreBackendOutcome.DEAD].
     */
    private suspend fun restoreBackendSession(user: AuthUser): RestoreBackendOutcome {
        if (sessions.isValidFor(user.uid)) return RestoreBackendOutcome.READY
        var lastWasDatabase = false
        for (attempt in 0 until RESTORE_RENEW_ATTEMPTS) {
            when (renewSingleFlight(user)) {
                is RenewalOutcome.Fresh -> return RestoreBackendOutcome.READY
                is RenewalOutcome.Invalid -> return RestoreBackendOutcome.DEAD
                // An expired-token verdict survived the forced-refresh
                // retry inside the renewal: the session really is over.
                is RenewalOutcome.TokenExpired -> return RestoreBackendOutcome.DEAD
                // Retrying a setup gap is pointless — surface it immediately.
                is RenewalOutcome.NotConfigured -> return RestoreBackendOutcome.NOT_CONFIGURED
                // The bridge insists the email is unverified: retrying the
                // exchange cannot change that — route to verification now.
                is RenewalOutcome.EmailVerificationRequired ->
                    return RestoreBackendOutcome.EMAIL_UNVERIFIED
                // Invitation outcomes are terminal for this attempt: retrying
                // the same exchange cannot invent a code or free a slot.
                is RenewalOutcome.InviteRequired,
                is RenewalOutcome.InviteInvalid,
                -> return RestoreBackendOutcome.INVITE_REQUIRED
                // Rate-limited / bridge-side verification outage: the
                // renewal gate now spaces further attempts, so spinning
                // the restore loop against it is pointless — land
                // TRANSIENT (gate lifts, session untouched) and let the
                // first token-needing call retry after the cooldown.
                is RenewalOutcome.RateLimited,
                is RenewalOutcome.AuthUnavailable,
                -> return RestoreBackendOutcome.TRANSIENT
                is RenewalOutcome.AccountLimitReached ->
                    return RestoreBackendOutcome.ACCOUNT_LIMIT_REACHED
                is RenewalOutcome.DatabaseUnavailable -> {
                    lastWasDatabase = true
                    if (attempt < RESTORE_RENEW_ATTEMPTS - 1) {
                        delay(renewalRetryDelayMs(attempt))
                    }
                }
                is RenewalOutcome.Transient -> {
                    lastWasDatabase = false
                    if (attempt < RESTORE_RENEW_ATTEMPTS - 1) {
                        delay(renewalRetryDelayMs(attempt))
                    }
                }
            }
        }
        return if (lastWasDatabase) {
            RestoreBackendOutcome.DATABASE_UNAVAILABLE
        } else {
            RestoreBackendOutcome.TRANSIENT
        }
    }

    /**
     * Exchanges a fresh Firebase ID token for a backend session pair and
     * stores it. Returns null on success, or the failure for routing
     * (`EMAIL_NOT_VERIFIED` → verify screen; everything else is handled by
     * the caller as a soft legacy-secret fallback while the bridge runs
     * with `AUTH_REQUIRED=false`).
     */
    private suspend fun establishBackendSession(
        user: AuthUser,
        inviteCode: String? = null,
    ): BackendAuthException? {
        val backendClient = backend ?: return null
        val idToken = provider.accessToken(forceRefresh = inviteCode != null)?.value
            ?: return BackendAuthException(null, null, "No identity token available")
        return try {
            val session = if (inviteCode != null) {
                backendClient.exchangeWithInvite(idToken, deviceLabel, inviteCode)
            } else {
                backendClient.exchange(idToken, deviceLabel)
            }
            sessions.issueBackend(
                user.uid,
                AccessToken(session.accessToken, session.accessExpiresAtMs),
                session.refreshToken,
                session.refreshExpiresAtMs,
            )
            // Explicit sign-in is the user's escape hatch from the renewal
            // gate: a completed exchange proves the bridge answers again.
            clearRenewalGate()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendAuthException) {
            e
        } catch (e: Exception) {
            BackendAuthException(null, null, "Backend session exchange failed", e)
        }
    }

    // --- actions -------------------------------------------------------------

    fun submitSignIn() {
        val s = _state.value
        if (!validateEmail(s.email) || s.password.isEmpty()) return
        setBusy(true)
        scope.launch {
            handleResult(
                provider.signInWithEmail(s.email, s.password),
                onSuccess = { user -> afterIdentity(user) },
            )
        }
    }

    fun submitCreateAccount() {
        val s = _state.value
        if (!validateEmail(s.email)) return
        if (s.password.length < MIN_PASSWORD_LENGTH) {
            _state.update {
                it.copy(error = "Password is too short — use at least $MIN_PASSWORD_LENGTH characters.")
            }
            return
        }
        if (s.password != s.confirmPassword) {
            _state.update { it.copy(error = "Passwords don't match.") }
            return
        }
        setBusy(true)
        scope.launch {
            handleResult(
                provider.createAccount(s.email, s.password),
                onSuccess = { user ->
                    // New accounts must verify their email before the gate
                    // lifts. (Google accounts arrive verified.)
                    provider.sendVerificationEmail()
                    _state.update {
                        it.copy(
                            busy = false, password = "", confirmPassword = "",
                            user = user, screen = Screen.VERIFY_EMAIL,
                            notice = "We sent a verification link to ${user.email ?: s.email}. " +
                                "Open it, then tap Continue below.",
                        )
                    }
                },
            )
        }
    }

    fun signInWithGoogle(context: Context) {
        setBusy(true)
        scope.launch {
            handleResult(
                provider.signInWithGoogle(context),
                onSuccess = { user -> afterIdentity(user) },
            )
        }
    }

    fun submitForgotPassword() {
        val s = _state.value
        if (!validateEmail(s.email)) return
        setBusy(true)
        scope.launch {
            // The reset provider answers success-shaped results regardless of
            // whether the account exists; the copy matches that behaviour.
            provider.sendPasswordReset(s.email)
            _state.update {
                it.copy(
                    busy = false, password = "",
                    notice = "If an account exists for that email, a password reset link is on its way.",
                )
            }
        }
    }

    fun resendVerification() {
        setBusy(true)
        scope.launch {
            when (val result = provider.sendVerificationEmail()) {
                is AuthResult.Success -> _state.update {
                    it.copy(busy = false, notice = "Verification email sent again.")
                }
                else -> _state.update { it.copy(busy = false, error = messageOf(result)) }
            }
        }
    }

    /** "I've verified — continue": reloads the user and checks the flag. */
    fun iHaveVerified() {
        setBusy(true)
        scope.launch {
            when (val result = provider.reloadCurrentUser()) {
                is AuthResult.Success -> {
                    val user = result.user
                    if (user.emailVerified) {
                        afterIdentity(user)
                    } else {
                        _state.update {
                            it.copy(
                                busy = false,
                                error = "Not verified yet — open the link in your email, then try again.",
                            )
                        }
                    }
                }
                else -> _state.update { it.copy(busy = false, error = messageOf(result)) }
            }
        }
    }

    /**
     * Explicit sign-out: provider session + stored backend session both go,
     * and the bridge session is revoked server-side (best-effort, async —
     * local state resets immediately so a sleeping bridge can never strand
     * the user signed in). Vault keys/files are untouched: sign-out only
     * affects identity, never the PIN-wrapped master key.
     */
    /**
     * Redeems an invitation code for the currently verified identity:
     * exchanges a force-refreshed Firebase ID token plus the code, stores
     * the issued session, and only then lifts the gate. Invalid codes and
     * the account cap are reported distinctly; neither clears the
     * identity, so correcting the code retries against the same user.
     */
    fun submitInviteCode() {
        val code = _state.value.inviteCode.trim()
        if (code.isEmpty()) {
            _state.update { it.copy(error = "Enter your invitation code.") }
            return
        }
        val user = _state.value.user ?: provider.currentUser() ?: run {
            _state.update { it.copy(error = "Sign in again to finish connecting.") }
            return
        }
        if (_state.value.busy) return
        setBusy(true)
        scope.launch {
            val failure = establishBackendSession(user, inviteCode = code)
            when {
                failure == null -> {
                    _state.update {
                        it.copy(
                            busy = false, password = "", inviteCode = "", inviteRequired = false,
                            error = null, notice = null, user = user, showSuccess = true,
                        )
                    }
                    delay(SUCCESS_DELAY_MS)
                    _state.update { it.copy(showSuccess = false, authenticated = true) }
                }
                failure.isInviteInvalid -> _state.update {
                    it.copy(busy = false, error = "That invitation code is invalid or has expired.")
                }
                failure.isAccountLimitReached -> _state.update {
                    it.copy(
                        busy = false, inviteRequired = false,
                        error = "This private vault already has its maximum number of accounts.",
                    )
                }
                failure.isInviteRequired -> _state.update {
                    it.copy(busy = false, error = "Enter your invitation code to continue.")
                }
                failure.isTransient -> _state.update {
                    it.copy(busy = false, error = "Couldn't reach the server. Check your connection and try again.")
                }
                else -> _state.update {
                    it.copy(busy = false, error = "Couldn't finish connecting. Try again.")
                }
            }
        }
    }

    // --- Permanent account deletion ---------------------------------------
    //
    // Order is security-load-bearing:
    //   1. fresh reauthentication (password or Google picker) — refreshes
    //      Firebase auth_time so the bridge's recency check passes;
    //   2. beginDeletion on the bridge (typed DELETE + fresh ID token):
    //      the server verifies, seals the account pending-deletion, and
    //      durably deletes vault-side data (items, Telegram messages,
    //      key-backup copies, spool);
    //   3. poll until the job completes — NEVER report success early;
    //   4a. server configured with a service account: the bridge deletes
    //       the Firebase user itself and the job completes (ends 3);
    //   4b. no service account: the job parks at vault-deleted; the CLIENT
    //       deletes its own Firebase user, then calls finalize. A 409
    //       there means cleanup is still running — poll begin's status
    //       again before retrying finalize.
    //   5. only after completion: tear down the local session (mirror of
    //      signOut; the account row is already gone server-side).

    /** Entry point from the profile danger zone. No-op when backend/auth is mock/unconfigured. */
    fun beginAccountDeletion(context: Context) {
        val backendClient = backend ?: run {
            _state.update { it.copy(deletionError = "Account sign-in isn't connected on this device.") }
            return
        }
        if (_state.value.deletionBusy) return
        if (_state.value.deletionConfirm.trim() != "DELETE") {
            _state.update { it.copy(deletionError = "Type DELETE to confirm permanent deletion.") }
            return
        }
        val access = sessions.validAccessToken() ?: sessions.storedBackendAccessToken()
        if (access == null) {
            _state.update { it.copy(deletionError = "Your session has expired. Please sign in again.") }
            return
        }
        _state.update {
            it.copy(
                deletionBusy = true, deletionError = null,
                deletionNotice = "Confirming it's you…",
            )
        }
        scope.launch {
            // 1) Fresh reauthentication establishes a recent auth_time.
            val reauthResult = provider.reauthenticate(context, _state.value.deletionPassword)
            when (reauthResult) {
                is AuthResult.Success -> Unit
                is AuthResult.Cancelled -> {
                    _state.update {
                        it.copy(deletionBusy = false, deletionNotice = null,
                            deletionError = "Deletion cancelled — nothing was deleted.")
                    }
                    return@launch
                }
                is AuthResult.Error -> {
                    _state.update {
                        it.copy(deletionBusy = false, deletionNotice = null,
                            deletionError = reauthResult.message)
                    }
                    return@launch
                }
                else -> {
                    _state.update {
                        it.copy(deletionBusy = false, deletionNotice = null,
                            deletionError = "Couldn't confirm your sign-in. Try again.")
                    }
                    return@launch
                }
            }
            // 2) Bridge: typed confirmation + fresh ID token.
            val freshToken = provider.accessToken(forceRefresh = true)?.value
            if (freshToken.isNullOrBlank()) {
                _state.update {
                    it.copy(deletionBusy = false, deletionNotice = null,
                        deletionError = "Couldn't refresh your sign-in. Try again.")
                }
                return@launch
            }
            val begin = runCatching {
                backendClient.beginDeletion(
                    access,
                    _state.value.deletionConfirm.trim(),
                    freshToken,
                )
            }
            val job = begin.getOrNull()
            if (job == null) {
                val err = begin.exceptionOrNull() as? BackendAuthException
                _state.update {
                    it.copy(
                        deletionBusy = false, deletionNotice = null,
                        deletionError = when {
                            err?.isReauthRequired == true ->
                                "Please confirm your sign-in again, then retry deletion."
                            err?.isTransient == true ->
                                "Couldn't reach the server. Nothing was deleted — check your connection and retry."
                            else -> "Deletion couldn't start. Nothing was deleted — try again."
                        },
                    )
                }
                return@launch
            }
            _state.update { it.copy(deletionStatus = job, deletionNotice = "Deleting your account…") }
            pollDeletionToCompletion(backendClient, access, job)
        }
    }

    /**
     * Polls the deletion job to completion (or the client-Firebase step),
     * then finishes per bridge configuration. Polls are spaced to respect
     * the bridge's /auth rate limit; a transient poll failure retries
     * rather than aborting — the job is durable server-side.
     */
    private suspend fun pollDeletionToCompletion(
        backendClient: BackendSessionClient,
        accessToken: String,
        initial: AccountDeletionStatus,
    ) {
        var current = initial
        var waitedMs = 0L
        while (true) {
            _state.update { it.copy(deletionStatus = current) }
            when {
                current.isCompleted -> {
                    finishDeletionLocally()
                    return
                }
                current.isAwaitingFirebase -> {
                    _state.update {
                        it.copy(deletionNotice = "Vault data removed. Deleting your sign-in account…")
                    }
                    when (val del = provider.deleteCurrentUser()) {
                        is AuthResult.Success -> {
                            finalizeAfterFirebaseDeletion(backendClient, accessToken)
                            return
                        }
                        else -> {
                            _state.update {
                                it.copy(
                                    deletionBusy = false,
                                    deletionNotice = null,
                                    deletionError = "Your vault data is removed, but deleting your sign-in account failed. " +
                                        "Sign in again and retry — the remaining step is only the sign-in account.",
                                )
                            }
                            return
                        }
                    }
                }
                current.status == "failed" -> {
                    _state.update {
                        it.copy(
                            deletionBusy = false, deletionNotice = null,
                            deletionError = "Deletion paused on the server (${current.lastError ?: "retry pending"}). " +
                                "Your account stays sealed until cleanup completes — retry in a moment.",
                        )
                    }
                    return
                }
                else -> {
                    if (waitedMs >= DELETION_POLL_BUDGET_MS) {
                        _state.update {
                            it.copy(
                                deletionBusy = false, deletionNotice = null,
                                deletionError = "Deletion is taking longer than usual and continues on the server. " +
                                    "Reopen this dialog to check again.",
                            )
                        }
                        return
                    }
                    delay(DELETION_POLL_INTERVAL_MS)
                    waitedMs += DELETION_POLL_INTERVAL_MS
                    current = runCatching { backendClient.deletionStatus(accessToken) }
                        .getOrNull() ?: current
                }
            }
        }
    }

    /**
     * Client-Firebase path: after the user deleted their Firebase account,
     * ask the bridge to finish. 409 (cleanup still running) loops back to
     * status polling; a bounded number of attempts keeps the dialog sane.
     */
    private suspend fun finalizeAfterFirebaseDeletion(
        backendClient: BackendSessionClient,
        accessToken: String,
    ) {
        var attempts = 0
        while (attempts < DELETION_FINALIZE_ATTEMPTS) {
            attempts++
            val result = runCatching { backendClient.finalizeDeletion(accessToken) }
            val job = result.getOrNull()
            if (job != null && job.isCompleted) {
                finishDeletionLocally()
                return
            }
            val err = result.exceptionOrNull() as? BackendAuthException
            if (err?.code == "DELETION_NOT_READY" || err?.isTransient == true) {
                delay(DELETION_POLL_INTERVAL_MS)
                continue
            }
            break
        }
        _state.update {
            it.copy(
                deletionBusy = false, deletionNotice = null,
                deletionError = "Your sign-in account is deleted and vault data is removed. " +
                    "The server finishes its bookkeeping shortly — you can close the app safely.",
            )
        }
    }

    /** Mirrors signOut's teardown plus the deletion fields; only called post-completion. */
    private fun finishDeletionLocally() {
        scope.launch {
            val user = provider.currentUser()
            if (user != null) provider.signOut()
            sessions.clear()
            _state.update {
                it.copy(
                    deletionBusy = false, deletionComplete = true, deletionNotice = null,
                    user = null, authenticated = false, showSuccess = false,
                    deletionConfirm = "", deletionPassword = "",
                )
            }
        }
    }

    fun signOut() {
        // Invalidate any in-flight renewal first: its result must not be
        // stored after the clear below resurrects the session.
        refreshGeneration.incrementAndGet()
        clearRenewalGate()
        val accessToken = sessions.current()?.token?.value
        val backendClient = backend
        if (backendClient != null && provider.kind == ProviderKind.FIREBASE && accessToken != null) {
            scope.launch { runCatching { backendClient.logout(accessToken) } }
        }
        provider.signOut()
        sessions.clear()
        _state.value = UiState(
            isConfigured = provider.isConfigured,
            isMock = provider.kind == ProviderKind.MOCK,
        )
    }

    // --- internals -------------------------------------------------------------

    private fun afterIdentity(user: AuthUser) {
        if (!user.emailVerified) {
            _state.update {
                it.copy(
                    busy = false, password = "", user = user,
                    screen = Screen.VERIFY_EMAIL,
                    notice = "One more step: verify your email to continue.",
                )
            }
            return
        }
        scope.launch {
            if (provider.kind == ProviderKind.FIREBASE && backend != null) {
                val failure = establishBackendSession(user)
                if (failure?.isEmailNotVerified == true) {
                    // The bridge refused an unverified identity even though
                    // the local flag said otherwise (defense in depth):
                    // send the user to verification, do not lift the gate.
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user,
                            screen = Screen.VERIFY_EMAIL,
                            notice = "One more step: verify your email to continue.",
                        )
                    }
                    return@launch
                }
                // Invite-only deployment: a NEW account without a valid
                // code gets NO soft landing — lifting the gate would be
                // unauthorized vault access the moment AUTH_REQUIRED is
                // on. Keep the verified user, show the code field, and
                // let submitInviteCode finish the exchange.
                if (failure?.isInviteRequired == true || failure?.isInviteInvalid == true) {
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user, inviteRequired = true,
                            error = if (failure?.isInviteInvalid == true) {
                                "That invitation code is invalid or has expired. Check it and try again."
                            } else {
                                null
                            },
                            notice = if (failure?.isInviteInvalid == true) null else
                                "This vault is invite-only. Enter the invitation code you were given.",
                        )
                    }
                    return@launch
                }
                if (failure?.isAccountLimitReached == true) {
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user, inviteRequired = false,
                            error = "This private vault already has its maximum number of accounts.",
                        )
                    }
                    return@launch
                }
                // Any other exchange failure (bridge not configured yet,
                // Render asleep, offline) must not lock the owner out of
                // their own vault: Firebase identity is already verified,
                // and while the bridge runs with AUTH_REQUIRED=false vault
                // calls still authorize with the legacy secret. The next
                // app launch retries establishment via restoreSession().
                // A not-configured bridge gets a precise notice instead of
                // failing silently into the probe's generic retry loop.
                if (failure?.isNotConfigured == true) {
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user, showSuccess = true,
                            notice = "Signed in. This server isn't set up for sign-in yet — " +
                                "finish the server setup, then sign in again to finish connecting.",
                        )
                    }
                    delay(SUCCESS_DELAY_MS)
                    _state.update { it.copy(showSuccess = false, authenticated = true) }
                    return@launch
                }
                // Same soft landing for a down account database or an
                // already-expired sign-in token: Firebase identity is
                // verified, the gate still lifts (legacy-secret vault
                // access while AUTH_REQUIRED=false), and the next launch
                // retries establishment via restoreSession(). The user is
                // told which server-side problem remains instead of a
                // silent failure surfacing later as a generic rejection.
                if (failure?.isDatabaseUnavailable == true) {
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user, showSuccess = true,
                            notice = "Signed in. The server's database is unavailable right now — " +
                                "your sign-in is saved and finishes connecting automatically once it's back.",
                        )
                    }
                    delay(SUCCESS_DELAY_MS)
                    _state.update { it.copy(showSuccess = false, authenticated = true) }
                    return@launch
                }
                if (failure?.isTokenExpired == true) {
                    _state.update {
                        it.copy(
                            busy = false, password = "", user = user, showSuccess = true,
                            notice = "Signed in, but your sign-in token had already expired. " +
                                "If vault calls fail, sign in once more.",
                        )
                    }
                    delay(SUCCESS_DELAY_MS)
                    _state.update { it.copy(showSuccess = false, authenticated = true) }
                    return@launch
                }
            } else {
                provider.accessToken()?.let { token -> sessions.issue(user.uid, token) }
            }
            _state.update { it.copy(busy = false, password = "", user = user, showSuccess = true) }
            delay(SUCCESS_DELAY_MS)
            _state.update { it.copy(showSuccess = false, authenticated = true) }
        }
    }

    private suspend fun handleResult(result: AuthResult, onSuccess: suspend (AuthUser) -> Unit) {
        when (result) {
            is AuthResult.Success -> onSuccess(result.user)
            is AuthResult.Error -> _state.update { it.copy(busy = false, error = result.message) }
            AuthResult.NotConfigured -> _state.update {
                it.copy(
                    busy = false,
                    error = "Sign-in isn't configured in this build yet.",
                )
            }
            AuthResult.Cancelled -> _state.update { it.copy(busy = false) }
        }
    }

    private fun messageOf(result: AuthResult): String = when (result) {
        is AuthResult.Error -> result.message
        AuthResult.NotConfigured -> "Sign-in isn't configured in this build yet."
        AuthResult.Cancelled -> "Cancelled."
        is AuthResult.Success -> "Done."
    }

    private fun validateEmail(email: String): Boolean {
        val trimmed = email.trim()
        return if (trimmed.contains("@") && trimmed.contains(".")) {
            true
        } else {
            _state.update { it.copy(error = "Enter a valid email address.") }
            false
        }
    }

    private fun setBusy(busy: Boolean) = _state.update { it.copy(busy = busy, error = null) }

    internal companion object {
        const val MIN_PASSWORD_LENGTH = 6
        const val SUCCESS_DELAY_MS = 900L
        /** Backoff-gate cooldown for 429 / certs outcomes (limiter window). */
        const val RENEWAL_GATE_MS = 60_000L
        /** Status poll spacing: stays well under the bridge /auth limiter. */
        private const val DELETION_POLL_INTERVAL_MS = 2_500L
        /** Overall polling budget before the dialog hands control back. */
        private const val DELETION_POLL_BUDGET_MS = 180_000L
        /** Bounded finalize attempts after client-side Firebase deletion. */
        private const val DELETION_FINALIZE_ATTEMPTS = 6

        /** Renew this long before the stored access token actually expires. */
        const val ACCESS_SKEW_MS = 60_000L

        /** Restore-time renewal attempts before declaring Transient. */
        const val RESTORE_RENEW_ATTEMPTS = 3
    }
}
