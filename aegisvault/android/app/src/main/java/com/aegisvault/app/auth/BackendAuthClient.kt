package com.aegisvault.app.auth

import com.aegisvault.app.data.remote.AuthApi
import com.aegisvault.app.data.remote.dto.BackendSessionResponse
import com.aegisvault.app.data.remote.dto.BeginDeletionRequest
import com.aegisvault.app.data.remote.dto.DeletionJobDto
import com.aegisvault.app.data.remote.dto.ExchangeSessionRequest
import com.aegisvault.app.data.remote.dto.RefreshSessionRequest
import com.aegisvault.app.data.remote.dto.RevokeOthersResponse
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException

/**
 * Client half of the Firebase → TELEVAULT-backend session exchange
 * (Batch 3).
 *
 * Flow: Firebase proves identity (email/password or Google) → this client
 * presents the Firebase ID token to `POST /auth/session` → the bridge
 * verifies it server-side (RS256 + issuer/audience/expiry) and returns an
 * opaque, revocable session pair. The pair is what [AuthSessionStore]
 * persists and what vault calls present; `AppContainer.vaultBearer`
 * prefers it whenever stored and the OkHttp authenticator renews it
 * single-flight on a 401, so access-token expiry mid-session is invisible.
 *
 * Failures are typed ([BackendAuthException]) so the ViewModel can route
 * `EMAIL_NOT_VERIFIED` back to the verify screen and treat
 * `AUTH_NOT_CONFIGURED` (bridge has no `FIREBASE_PROJECT_ID` yet) as a
 * soft, legacy-secret fallback rather than a sign-in blocker.
 */
data class BackendSession(
    val accessToken: String,
    val accessExpiresAtMs: Long,
    val refreshToken: String,
    val refreshExpiresAtMs: Long,
)

/** One live bridge session as the profile dashboard shows it. */
data class BackendDevice(
    val id: String,
    val deviceLabel: String?,
    val createdAtMs: Long,
    val lastUsedAtMs: Long,
    val current: Boolean,
)

/** Snapshot of the account-deletion job (status step attempts; no secrets). */
data class AccountDeletionStatus(
    val id: String,
    /** pending | running | failed | vault-deleted | completed */
    val status: String,
    val step: String?,
    val attempts: Int,
    val lastError: String?,
) {
    val isCompleted: Boolean get() = status == "completed"
    /** Vault-side data is gone; only the Firebase user remains (client path). */
    val isAwaitingFirebase: Boolean get() = status == "vault-deleted"
}

/** Bridge account metadata for the profile header (no secrets, ever). */
data class BackendAccountProfile(
    val status: String?,
    val quotaBytes: Long?,
    val createdAtMs: Long?,
    val lastLoginAtMs: Long?,
)

class BackendAuthException(
    /** HTTP status from the bridge, or null when no response was received. */
    val httpStatus: Int?,
    /** Stable machine code from the bridge error body, when present. */
    val code: String?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val isNotConfigured: Boolean get() = httpStatus == 501 || code == "AUTH_NOT_CONFIGURED"
    val isEmailNotVerified: Boolean get() = code == "EMAIL_NOT_VERIFIED"

    /** The exchanged Firebase token was already expired server-side (401). */
    val isTokenExpired: Boolean get() = code == "TOKEN_EXPIRED"

    /** The bridge's account database is unavailable (503): retryable, never a rejection. */
    val isDatabaseUnavailable: Boolean get() = code == "DB_UNAVAILABLE"

    /** Sign-in verification itself is temporarily down (503, e.g. certs fetch). */
    val isAuthUnavailable: Boolean get() = code == "AUTH_CERTS_UNAVAILABLE"

    /** Private deployment: a NEW account needs an invitation code (403). */
    val isInviteRequired: Boolean get() = code == "INVITE_REQUIRED"

    /** The presented invitation code is unknown, used, revoked or expired (403). */
    val isInviteInvalid: Boolean get() = code == "INVITE_INVALID"

    /** The private deployment already has its maximum number of accounts (403). */
    val isAccountLimitReached: Boolean get() = code == "ACCOUNT_LIMIT_REACHED"

    /** This account is being deleted; vault access is locked (403). */
    val isPendingDeletion: Boolean get() = code == "ACCOUNT_PENDING_DELETION"

    /** Deletion needs a fresher reauthentication than was presented (401). */
    val isReauthRequired: Boolean get() = code == "REAUTH_REQUIRED"

    /**
     * True when the failure says nothing about the session's validity:
     * no response at all (offline, timeout, bridge asleep), rate limited,
     * or a server/platform error. Transient failures must NEVER be
     * presented to the user as an expired session or trigger sign-out.
     */
    val isTransient: Boolean
        get() = httpStatus == null || httpStatus == 429 || httpStatus >= 500

    /**
     * The bridge's /auth rate limiter answered 429: retrying immediately
     * (probes, sync, user retry taps) only extends the lockout, so the
     * renewal layer backs off instead of hammering. Distinct from other
     * transient failures, where an immediate retry is often exactly right
     * (e.g. a cold-starting bridge that is awake on the retry).
     */
    val isRateLimited: Boolean get() = httpStatus == 429 || code == "RATE_LIMITED"

    /**
     * No response was received because the call timed out (connect/read) —
     * the classic signature of a free-tier bridge still waking up. The
     * cause chain is preserved by the client wrappers for exactly this
     * discrimination; a null-status failure WITHOUT a timeout cause is a
     * different beast (DNS, connection refused) and is not retried here.
     */
    val isTimeout: Boolean
        get() {
            var cursor: Throwable? = cause
            repeat(4) {
                // OkHttp surfaces connect/read timeouts as
                // SocketTimeoutException. java.net.http.HttpTimeoutException
                // does not exist on Android — never reference it here.
                if (cursor is java.net.SocketTimeoutException) return true
                cursor = cursor?.cause
            }
            return false
        }
}

interface BackendSessionClient {
    /** Exchange a Firebase ID token for a fresh backend session pair. */
    suspend fun exchange(idToken: String, deviceLabel: String?): BackendSession

    /**
     * Exchange for a NEW account on an invite-only deployment, presenting
     * the single-use invitation code. Default delegates to [exchange] so
     * existing implementations/fakes keep compiling.
     */
    suspend fun exchangeWithInvite(
        idToken: String,
        deviceLabel: String?,
        inviteCode: String,
    ): BackendSession = exchange(idToken, deviceLabel)

    /** Starts permanent account deletion (typed DELETE + fresh ID token). */
    suspend fun beginDeletion(
        accessToken: String,
        confirm: String,
        freshIdToken: String,
    ): AccountDeletionStatus =
        throw BackendAuthException(null, "UNSUPPORTED", "Account deletion is not available")

    /** Current deletion-job snapshot for the caller, or null when none exists. */
    suspend fun deletionStatus(accessToken: String): AccountDeletionStatus? =
        throw BackendAuthException(null, "UNSUPPORTED", "Deletion status is not available")

    /** Finalizes deletion after the client deleted its own Firebase user. */
    suspend fun finalizeDeletion(accessToken: String): AccountDeletionStatus =
        throw BackendAuthException(null, "UNSUPPORTED", "Deletion finalize is not available")

    /** Rotate a still-valid refresh token into a fresh pair. */
    suspend fun refresh(refreshToken: String): BackendSession

    /** Best-effort server-side revocation of the given access token's session. */
    suspend fun logout(accessToken: String)

    /** Account metadata (status/quota/dates) for the profile dashboard. */
    suspend fun me(accessToken: String): BackendAccountProfile =
        throw BackendAuthException(null, "UNSUPPORTED", "Account lookup is not available")

    /** This account's live sessions, current one flagged. */
    suspend fun devices(accessToken: String): List<BackendDevice> =
        throw BackendAuthException(null, "UNSUPPORTED", "Device list is not available")

    /** Revoke one device session by id. */
    suspend fun revokeDevice(accessToken: String, deviceId: String): Unit =
        throw BackendAuthException(null, "UNSUPPORTED", "Device revocation is not available")

    /** This account's generated-avatar config, or null when never set. */
    suspend fun avatarConfig(accessToken: String): com.aegisvault.app.ui.avatar.AvatarConfig? =
        throw BackendAuthException(null, "UNSUPPORTED", "Avatar sync is not available")

    /** Persist this account's avatar config (best-effort sync). */
    suspend fun saveAvatarConfig(
        accessToken: String,
        config: com.aegisvault.app.ui.avatar.AvatarConfig,
    ): Unit =
        throw BackendAuthException(null, "UNSUPPORTED", "Avatar sync is not available")

    /** This account's Avatar Universe config, or null when unset/legacy-shaped. */
    suspend fun universeConfig(accessToken: String): com.aegisvault.app.ui.avatar.AvatarUniverseConfig? =
        throw BackendAuthException(null, "UNSUPPORTED", "Avatar sync is not available")

    /** Persist this account's Avatar Universe config (best-effort sync). */
    suspend fun saveUniverseConfig(
        accessToken: String,
        config: com.aegisvault.app.ui.avatar.AvatarUniverseConfig,
    ): Unit =
        throw BackendAuthException(null, "UNSUPPORTED", "Avatar sync is not available")

    /** Revoke every session except the caller's. Returns the count. */
    suspend fun revokeOtherDevices(accessToken: String): Int =
        throw BackendAuthException(null, "UNSUPPORTED", "Device revocation is not available")
}

/** [BackendSessionClient] over the Retrofit [AuthApi]. */
class RetrofitBackendSessionClient(
    private val api: AuthApi,
    private val defaultDeviceLabel: String? = null,
) : BackendSessionClient {

    override suspend fun exchange(idToken: String, deviceLabel: String?): BackendSession {
        val response = call {
            api.exchangeSession(ExchangeSessionRequest(idToken, deviceLabel ?: defaultDeviceLabel))
        }
        return response.toSession()
    }

    override suspend fun exchangeWithInvite(
        idToken: String,
        deviceLabel: String?,
        inviteCode: String,
    ): BackendSession {
        val response = call {
            api.exchangeSession(
                ExchangeSessionRequest(
                    idToken = idToken,
                    deviceLabel = deviceLabel ?: defaultDeviceLabel,
                    inviteCode = inviteCode,
                ),
            )
        }
        return response.toSession()
    }

    override suspend fun beginDeletion(
        accessToken: String,
        confirm: String,
        freshIdToken: String,
    ): AccountDeletionStatus =
        request { api.beginDeletion("Bearer $accessToken", BeginDeletionRequest(confirm, freshIdToken)) }
            .deletion.toStatus()
            ?: throw BackendAuthException(null, "EMPTY_RESPONSE", "Server returned no deletion job")

    override suspend fun deletionStatus(accessToken: String): AccountDeletionStatus? =
        request { api.deletionStatus("Bearer $accessToken") }.deletion.toStatus()

    override suspend fun finalizeDeletion(accessToken: String): AccountDeletionStatus =
        request { api.finalizeDeletion("Bearer $accessToken") }.deletion.toStatus()
            ?: throw BackendAuthException(null, "EMPTY_RESPONSE", "Server returned no deletion job")

    private fun DeletionJobDto?.toStatus(): AccountDeletionStatus? =
        this?.let {
            AccountDeletionStatus(
                id = it.id,
                status = it.status,
                step = it.step,
                attempts = it.attempts,
                lastError = it.lastError,
            )
        }

    override suspend fun refresh(refreshToken: String): BackendSession {
        val response = call { api.refreshSession(RefreshSessionRequest(refreshToken)) }
        return response.toSession()
    }

    override suspend fun me(accessToken: String): BackendAccountProfile {
        val account = request { api.me("Bearer $accessToken") }.account
        fun ms(iso: String?): Long? = iso?.let { parseIsoMs(it).takeIf { v -> v > 0 } }
        return BackendAccountProfile(
            status = account?.status,
            quotaBytes = account?.quotaBytes,
            createdAtMs = ms(account?.createdAt),
            lastLoginAtMs = ms(account?.lastLoginAt),
        )
    }

    override suspend fun devices(accessToken: String): List<BackendDevice> =
        request { api.devices("Bearer $accessToken") }.devices.map { d ->
            BackendDevice(
                id = d.id,
                deviceLabel = d.deviceLabel,
                createdAtMs = parseIsoMs(d.createdAt),
                lastUsedAtMs = parseIsoMs(d.lastUsedAt),
                current = d.current,
            )
        }

    override suspend fun revokeDevice(accessToken: String, deviceId: String) {
        request { api.revokeDevice("Bearer $accessToken", deviceId) }
    }

    override suspend fun revokeOtherDevices(accessToken: String): Int =
        request { api.revokeOtherDevices("Bearer $accessToken") }.revoked

    override suspend fun avatarConfig(
        accessToken: String,
    ): com.aegisvault.app.ui.avatar.AvatarConfig? =
        // A v2 (Universe) object on the server fails the Map<String, Int>
        // parse — that is expected, not an error: legacy pull is a no-op
        // then, and universeConfig() owns the v2 shape.
        runCatching {
            com.aegisvault.app.ui.avatar.AvatarConfig.fromWireMap(
                request { api.avatar("Bearer $accessToken") }.avatar,
            )
        }.getOrNull()

    override suspend fun universeConfig(
        accessToken: String,
    ): com.aegisvault.app.ui.avatar.AvatarUniverseConfig? {
        val raw = request { api.avatarUniverse("Bearer $accessToken") }.avatar ?: return null
        return com.aegisvault.app.ui.avatar.AvatarUniverseConfig.fromJson(raw.toString())
    }

    override suspend fun saveUniverseConfig(
        accessToken: String,
        config: com.aegisvault.app.ui.avatar.AvatarUniverseConfig,
    ) {
        val json = com.google.gson.JsonParser.parseString(config.toJson()).asJsonObject
        request {
            api.saveAvatarUniverse(
                "Bearer $accessToken",
                com.aegisvault.app.data.remote.dto.AvatarUniverseRequest(json),
            )
        }
    }

    override suspend fun saveAvatarConfig(
        accessToken: String,
        config: com.aegisvault.app.ui.avatar.AvatarConfig,
    ) {
        request {
            api.saveAvatar(
                "Bearer $accessToken",
                com.aegisvault.app.data.remote.dto.AvatarRequest(
                    com.aegisvault.app.ui.avatar.AvatarConfig.toWireMap(config),
                ),
            )
        }
    }

    private suspend fun <T> request(
        block: suspend () -> retrofit2.Response<T>,
    ): T {
        val response = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw BackendAuthException(
                httpStatus = null,
                code = null,
                message = "Backend unreachable",
                cause = e,
            )
        }
        val body = response.body()
        if (response.isSuccessful && body != null) return body
        val errorBody = runCatching { response.errorBody()?.string() }.getOrNull().orEmpty()
        throw BackendAuthException(
            httpStatus = response.code(),
            code = extractErrorCode(errorBody),
            message = "Backend session request failed (${response.code()})",
        )
    }

    override suspend fun logout(accessToken: String) {
        // Fire-and-forget revocation: the caller has already decided to sign
        // out locally, and a sleeping Render instance must not strand the
        // user on the sign-in screen. The tokens expire regardless.
        runCatching { api.logout("Bearer $accessToken") }
    }

    private suspend fun call(block: suspend () -> retrofit2.Response<BackendSessionResponse>): BackendSessionResponse {
        val response = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw BackendAuthException(
                httpStatus = null,
                code = null,
                message = "Backend unreachable",
                cause = e,
            )
        }
        val body = response.body()
        if (response.isSuccessful && body != null && body.accessToken.isNotBlank()) return body
        val errorBody = runCatching { response.errorBody()?.string() }.getOrNull().orEmpty()
        throw BackendAuthException(
            httpStatus = response.code(),
            code = extractErrorCode(errorBody),
            message = "Backend session request failed (${response.code()})",
        )
    }

    private fun BackendSessionResponse.toSession(): BackendSession = BackendSession(
        accessToken = accessToken,
        accessExpiresAtMs = parseIsoMs(accessExpiresAt),
        refreshToken = refreshToken,
        refreshExpiresAtMs = parseIsoMs(refreshExpiresAt),
    )

    private fun parseIsoMs(value: String?): Long =
        if (value.isNullOrBlank()) 0L
        else runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)

    private fun extractErrorCode(errorBody: String): String? =
        Regex("\"code\"\\s*:\\s*\"([^\"]+)\"").find(errorBody)?.groupValues?.getOrNull(1)
}
