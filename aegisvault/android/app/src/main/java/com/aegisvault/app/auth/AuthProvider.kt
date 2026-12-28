package com.aegisvault.app.auth

import android.content.Context

/**
 * Minimal string key/value storage the auth layer persists through.
 *
 * In the app this is backed by SecureSettings (EncryptedSharedPreferences,
 * i.e. Android Keystore-protected at rest). In JVM tests it is an in-memory
 * map, which keeps provider/session logic unit-testable without a device.
 */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** KeyValueStore over SecureSettings' encrypted prefs. */
class SecureKeyValueStore(
    private val putValue: (String, String) -> Unit,
    private val getValue: (String) -> String?,
    private val removeValue: (String) -> Unit,
) : KeyValueStore {
    constructor(settings: com.aegisvault.app.data.prefs.SecureSettings) : this(
        settings::putStringValue,
        settings::getStringValue,
        settings::removeValue,
    )

    override fun get(key: String): String? = getValue(key)
    override fun put(key: String, value: String) = putValue(key, value)
    override fun remove(key: String) = removeValue(key)
}

/**
 * Identity operations, deliberately ignorant of vault encryption.
 *
 * Two implementations exist:
 *  - [FirebaseAuthProvider]: real Firebase Auth + Credential Manager.
 *    Active only when the owner has configured Firebase
 *    (google-services.json present — see FIREBASE_SETUP.md).
 *  - [MockAuthProvider]: local-only demo implementation with identical
 *    semantics (including enumeration-safe errors), so the liquid sign-in
 *    UI can be exercised before any Firebase project exists.
 *
 * Error messages returned to the UI are always safe to show verbatim:
 * unknown-account and wrong-password failures share one message.
 */
interface AuthProvider {
    val kind: ProviderKind

    /** True when this provider can really authenticate users. */
    val isConfigured: Boolean

    suspend fun createAccount(email: String, password: String): AuthResult
    suspend fun signInWithEmail(email: String, password: String): AuthResult

    /** Google Sign-In via Android Credential Manager. [context] should be an Activity. */
    suspend fun signInWithGoogle(context: Context): AuthResult

    suspend fun sendVerificationEmail(): AuthResult
    suspend fun sendPasswordReset(email: String): AuthResult

    /** Re-reads the current user (email verification status may have changed). */
    suspend fun reloadCurrentUser(): AuthResult

    /**
     * A fresh short-lived backend access token for the current user, if any.
     * [forceRefresh] bypasses the SDK's cached token — used once when the
     * bridge reports the exchanged token as expired, since a skewed device
     * clock can make the SDK hand out a token the server sees as stale
     * while it still looks fresh locally.
     */
    suspend fun accessToken(forceRefresh: Boolean = false): AccessToken?

    fun currentUser(): AuthUser?
    fun signOut()

    /**
     * Sets or updates the account display name. Default: unsupported with
     * safe copy — providers that can really do it (Firebase) override.
     */
    suspend fun updateDisplayName(displayName: String): AuthResult =
        AuthResult.Error("Updating your profile name isn't available right now.")

    /**
     * Changes the password after verifying the current one (Firebase
     * requires recent authentication). Default: unsupported with safe copy.
     */
    suspend fun changePassword(currentPassword: String, newPassword: String): AuthResult =
        AuthResult.Error("Password change isn't available right now.")

    /**
     * Recent-login reauthentication for sensitive operations (permanent
     * account deletion). [password] is required by password providers and
     * ignored by Google (which shows its own account picker; [context]
     * must be an Activity then). Default: unsupported with safe copy.
     */
    suspend fun reauthenticate(context: Context, password: String?): AuthResult =
        AuthResult.Error("Reauthentication isn't available right now.")

    /**
     * Permanently deletes the Firebase user. Only called from the account
     * deletion flow after a fresh reauthentication, once the bridge has
     * confirmed the vault-side data is gone (or will finish without it).
     * Default: unsupported with safe copy.
     */
    suspend fun deleteCurrentUser(): AuthResult =
        AuthResult.Error("Account deletion isn't available right now.")
}
