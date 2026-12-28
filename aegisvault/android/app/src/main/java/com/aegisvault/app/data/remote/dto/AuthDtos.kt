package com.aegisvault.app.data.remote.dto

import com.google.gson.annotations.SerializedName

/**
 * Bridge account-auth DTOs (`/auth/...`, Batch 2 server / Batch 3 client).
 *
 * The account object is the bridge's own account (keyed by verified
 * Firebase UID server-side), never a client-supplied identity. The client
 * only ever sends a Firebase ID token in and receives opaque session
 * tokens out — see `auth/BackendAuthClient.kt`.
 */

data class AuthAccountDto(
    @SerializedName("id") val id: String = "",
    @SerializedName("email") val email: String? = null,
    @SerializedName("emailVerified") val emailVerified: Boolean = false,
    @SerializedName("providers") val providers: List<String> = emptyList(),
    @SerializedName("status") val status: String? = null,
    @SerializedName("quotaBytes") val quotaBytes: Long? = null,
    @SerializedName("createdAt") val createdAt: String? = null,
    @SerializedName("lastLoginAt") val lastLoginAt: String? = null,
)

/** GET /auth/me payload: { account } and nothing else. */
data class AvatarResponse(
    @SerializedName("avatar") val avatar: Map<String, Int>? = null,
)

data class AvatarRequest(
    @SerializedName("config") val config: Map<String, Int>,
)

/**
 * Avatar Universe (v2) raw-object forms. The bridge stores the avatar
 * object opaquely, so v2 (string IDs) and v1 (int indices) share the
 * endpoint; JsonObject keeps Gson from choking on either shape.
 */
data class AvatarUniverseResponse(
    @SerializedName("avatar") val avatar: com.google.gson.JsonObject? = null,
)

data class AvatarUniverseRequest(
    @SerializedName("config") val config: com.google.gson.JsonObject,
)

data class MeResponse(
    @SerializedName("account") val account: AuthAccountDto? = null,
)

/** One bridge session from GET /auth/devices. NEVER carries tokens. */
data class BackendDeviceResponse(
    @SerializedName("id") val id: String = "",
    @SerializedName("deviceLabel") val deviceLabel: String? = null,
    @SerializedName("createdAt") val createdAt: String? = null,
    @SerializedName("lastUsedAt") val lastUsedAt: String? = null,
    @SerializedName("current") val current: Boolean = false,
)

data class DeviceListResponse(
    @SerializedName("devices") val devices: List<BackendDeviceResponse> = emptyList(),
)

data class RevokeDeviceResponse(
    @SerializedName("revoked") val revoked: Boolean = false,
)

data class RevokeOthersResponse(
    @SerializedName("revoked") val revoked: Int = 0,
)

data class BackendSessionResponse(
    @SerializedName("account") val account: AuthAccountDto? = null,
    @SerializedName("accessToken") val accessToken: String = "",
    @SerializedName("refreshToken") val refreshToken: String = "",
    /** ISO-8601 instants from the bridge; parsed to epoch ms by the client. */
    @SerializedName("accessExpiresAt") val accessExpiresAt: String? = null,
    @SerializedName("refreshExpiresAt") val refreshExpiresAt: String? = null,
)

data class ExchangeSessionRequest(
    /** Verified Firebase ID token — the ONLY credential the bridge accepts here. */
    @SerializedName("idToken") val idToken: String,
    @SerializedName("deviceLabel") val deviceLabel: String? = null,
    /**
     * Single-use invitation code (private five-user deployment). Sent only
     * when the bridge answered INVITE_REQUIRED for this new account; the
     * bridge hashes and consumes it server-side. Never persisted here.
     */
    @SerializedName("inviteCode") val inviteCode: String? = null,
)

/** `POST /auth/delete-account` body: typed confirmation + fresh Firebase ID token. */
data class BeginDeletionRequest(
    @SerializedName("confirm") val confirm: String,
    @SerializedName("idToken") val idToken: String,
)

/** One deletion-job snapshot as the bridge reports it (no secrets, ever). */
data class DeletionJobDto(
    @SerializedName("id") val id: String = "",
    @SerializedName("status") val status: String = "",
    @SerializedName("step") val step: String? = null,
    @SerializedName("attempts") val attempts: Int = 0,
    @SerializedName("lastError") val lastError: String? = null,
    @SerializedName("createdAt") val createdAt: String? = null,
    @SerializedName("updatedAt") val updatedAt: String? = null,
    @SerializedName("completedAt") val completedAt: String? = null,
)

/** Deletion endpoint payload: { deletion } (job may be null when none exists). */
data class DeletionResponse(
    @SerializedName("deletion") val deletion: DeletionJobDto? = null,
)

data class RefreshSessionRequest(
    @SerializedName("refreshToken") val refreshToken: String,
)
