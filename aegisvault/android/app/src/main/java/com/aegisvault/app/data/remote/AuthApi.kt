package com.aegisvault.app.data.remote

import com.aegisvault.app.data.remote.dto.BackendSessionResponse
import com.aegisvault.app.data.remote.dto.ExchangeSessionRequest
import com.aegisvault.app.data.remote.dto.RefreshSessionRequest
import com.aegisvault.app.data.remote.dto.DeviceListResponse
import com.aegisvault.app.data.remote.dto.MeResponse
import com.aegisvault.app.data.remote.dto.RevokeDeviceResponse
import com.aegisvault.app.data.remote.dto.RevokeOthersResponse
import com.aegisvault.app.data.remote.dto.AvatarRequest
import com.aegisvault.app.data.remote.dto.AvatarResponse
import com.aegisvault.app.data.remote.dto.AvatarUniverseRequest
import com.aegisvault.app.data.remote.dto.AvatarUniverseResponse
import com.aegisvault.app.data.remote.dto.BeginDeletionRequest
import com.aegisvault.app.data.remote.dto.DeletionResponse
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.GET
import retrofit2.http.DELETE
import retrofit2.http.Path
import retrofit2.http.PUT

/**
 * Retrofit contract for the bridge's account-auth routes (`/auth/...`).
 *
 * Deliberately separate from [VaultApi]: these routes authenticate with a
 * Firebase ID token (exchange) or a TELEVAULT session token
 * (logout), never with the legacy vault secret, and they must stay usable
 * while vault routes still run on the legacy secret
 * (`AUTH_REQUIRED=false`, pre-migration).
 */
interface AuthApi {

    /** Exchange a verified Firebase ID token for a bridge session pair. */
    @POST("auth/session")
    suspend fun exchangeSession(@Body body: ExchangeSessionRequest): Response<BackendSessionResponse>

    /** Rotate a single-use refresh token into a fresh session pair. */
    @POST("auth/refresh")
    suspend fun refreshSession(@Body body: RefreshSessionRequest): Response<BackendSessionResponse>

    /** Revoke the session identified by its access token. 204 on success. */
    @POST("auth/logout")
    suspend fun logout(@Header("Authorization") bearer: String): Response<ResponseBody>

    /** Bridge-side account metadata for the profile dashboard. */
    @GET("auth/me")
    suspend fun me(@Header("Authorization") bearer: String): Response<MeResponse>

    /** This account's live sessions (devices). No token material. */
    @GET("auth/devices")
    suspend fun devices(@Header("Authorization") bearer: String): Response<DeviceListResponse>

    /** Revoke one other device session. */
    @DELETE("auth/devices/{id}")
    suspend fun revokeDevice(
        @Header("Authorization") bearer: String,
        @Path("id") id: String,
    ): Response<RevokeDeviceResponse>

    /** This account's generated-avatar configuration (compact indices). */
    @GET("auth/avatar")
    suspend fun avatar(@Header("Authorization") bearer: String): Response<AvatarResponse>

    /** Persist this account's avatar configuration. */
    @PUT("auth/avatar")
    suspend fun saveAvatar(
        @Header("Authorization") bearer: String,
        @Body body: AvatarRequest,
    ): Response<AvatarResponse>

    /** Raw avatar object (either schema; see AvatarUniverseConfig). */
    @GET("auth/avatar")
    suspend fun avatarUniverse(
        @Header("Authorization") bearer: String,
    ): Response<AvatarUniverseResponse>

    /** Persist an Avatar Universe (v2) configuration object. */
    @PUT("auth/avatar")
    suspend fun saveAvatarUniverse(
        @Header("Authorization") bearer: String,
        @Body body: AvatarUniverseRequest,
    ): Response<AvatarUniverseResponse>

    /** Revoke every session except the requesting one. */
    @POST("auth/devices/revoke-others")
    suspend fun revokeOtherDevices(
        @Header("Authorization") bearer: String,
    ): Response<RevokeOthersResponse>

    /**
     * Starts permanent account deletion. The bridge verifies the typed
     * DELETE confirmation and a FRESH Firebase ID token (recent
     * reauthentication), then runs the durable owner-scoped cleanup job.
     */
    @POST("auth/delete-account")
    suspend fun beginDeletion(
        @Header("Authorization") bearer: String,
        @Body body: BeginDeletionRequest,
    ): Response<DeletionResponse>

    /** Polls the caller's deletion job (works while pending-deletion). */
    @GET("auth/delete-account/status")
    suspend fun deletionStatus(
        @Header("Authorization") bearer: String,
    ): Response<DeletionResponse>

    /**
     * Completes deletion after the client deleted its own Firebase user
     * (the no-service-account path). 409 while vault-side cleanup runs.
     */
    @POST("auth/delete-account/finalize")
    suspend fun finalizeDeletion(
        @Header("Authorization") bearer: String,
    ): Response<DeletionResponse>
}
