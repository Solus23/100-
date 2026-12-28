package com.aegisvault.app.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aegisvault.app.core.crypto.VaultCryptoEngine
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists the *wrapped* vault key (never the key itself) in
 * EncryptedSharedPreferences, whose master key lives in the Android Keystore.
 *
 * Stored fields:
 *  - `salt_b64`         PBKDF2 salt for the PIN
 *  - `wrapped_key_b64`  AES-GCM vault key, encrypted with the PIN-derived key
 *  - `iterations`       PBKDF2 iteration count (allows future upgrades)
 */
class VaultKeyStore(context: Context) {

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .setUserAuthenticationRequired(false)
            .build()

        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse { error ->
        Log.e(TAG, "EncryptedSharedPreferences unavailable; refusing to fall back", error)
        throw IllegalStateException("Cannot initialise secure storage", error)
    }

    val isInitialised: Boolean
        get() = prefs.contains(KEY_WRAPPED) && prefs.contains(KEY_SALT)

    /** Result of a definitive vault-presence read (see [vaultPresence]). */
    enum class VaultPresence { PRESENT, ABSENT, UNKNOWN }

    /**
     * Definitive presence read for auth-state resolution. ABSENT means the
     * store was read successfully and holds no vault; UNKNOWN covers both
     * read failures and a half-written vault (wrapped key without its salt,
     * or vice versa), which must never be mistaken for a fresh install.
     */
    fun vaultPresence(): VaultPresence = try {
        val wrapped = prefs.contains(KEY_WRAPPED)
        val salt = prefs.contains(KEY_SALT)
        when {
            wrapped && salt -> VaultPresence.PRESENT
            !wrapped && !salt -> VaultPresence.ABSENT
            else -> VaultPresence.UNKNOWN
        }
    } catch (e: Exception) {
        Log.w(TAG, "vault presence read failed", e)
        VaultPresence.UNKNOWN
    }

    fun saveVault(pin: CharArray, vaultKey: ByteArray) {
        val salt = VaultCryptoEngine.newSalt()
        val wrapped = VaultCryptoEngine.wrapVaultKey(pin, salt, vaultKey)
        // commit(), not apply(): the wrapped key must survive process death
        // the moment setup completes. An async apply() lost to a kill in that
        // window made a just-created vault vanish on the next cold start.
        val saved = prefs.edit()
            .putString(KEY_SALT, encode(salt))
            .putString(KEY_WRAPPED, encode(wrapped))
            .putInt(KEY_ITERATIONS, VaultCryptoEngine.PBKDF2_ITERATIONS)
            .commit()
        check(saved) { "Secure storage refused the wrapped vault key" }
    }

    /** Re-wraps the existing vault key under a new PIN. */
    fun changePin(oldPin: CharArray, newPin: CharArray): Boolean {
        val vaultKey = unlock(oldPin) ?: return false
        return try {
            saveVault(newPin, vaultKey)
            true
        } finally {
            vaultKey.fill(0)
        }
    }

    /** Returns the raw vault key, or null when the PIN is wrong. */
    fun unlock(pin: CharArray): ByteArray? {
        val salt = prefs.getString(KEY_SALT, null)?.let(::decode) ?: return null
        val wrapped = prefs.getString(KEY_WRAPPED, null)?.let(::decode) ?: return null
        return runCatching { VaultCryptoEngine.unwrapVaultKey(pin, salt, wrapped) }
            .onFailure { Log.w(TAG, "PIN rejected") }
            .getOrNull()
    }

    /**
     * Biometric unlock — hardware-backed wrapping (replaces the previous
     * design, which cached the RAW vault key in prefs behind a UI-level
     * prompt success: anyone who lifted the prefs file owned the vault).
     *
     * The vault key is wrapped by an AndroidKeyStore AES-256-GCM key that
     * requires fresh user authentication for EVERY use
     * (`setUserAuthenticationRequired(true)`) and is invalidated when a new
     * biometric is enrolled. Only the wrapped blob (IV + ciphertext) is
     * stored here; unwrapping is impossible without the biometric prompt
     * completing against the CryptoObject cipher, and no biometric data
     * ever touches this store.
     */
    fun saveBiometricWrapped(iv: ByteArray, ciphertext: ByteArray) {
        prefs.edit()
            .putString(KEY_BIOMETRIC_IV, encode(iv))
            .putString(KEY_BIOMETRIC_WRAPPED, encode(ciphertext))
            .commit()
    }

    /** Stored (IV, ciphertext) of the biometric-wrapped vault key, or null. */
    fun biometricWrapped(): Pair<ByteArray, ByteArray>? {
        val iv = prefs.getString(KEY_BIOMETRIC_IV, null)?.let(::decode) ?: return null
        val ct = prefs.getString(KEY_BIOMETRIC_WRAPPED, null)?.let(::decode) ?: return null
        return iv to ct
    }

    fun hasBiometricWrapped(): Boolean =
        prefs.contains(KEY_BIOMETRIC_IV) && prefs.contains(KEY_BIOMETRIC_WRAPPED)

    /**
     * Removes the biometric wrap AND any legacy raw-key cache left by older
     * versions. The legacy entry is deleted unconditionally here: the raw
     * key it held must not survive the migration, and biometric unlock from
     * then on requires the new wrapped form (explicit re-enrollment after
     * a PIN unlock).
     */
    fun clearBiometricWrapped() {
        prefs.edit()
            .remove(KEY_BIOMETRIC_IV)
            .remove(KEY_BIOMETRIC_WRAPPED)
            .remove(KEY_BIOMETRIC_CACHE)
            .apply()
    }

    /** One-time migration: delete the legacy raw vault-key cache, if present. */
    fun deleteLegacyBiometricCache() {
        if (prefs.contains(KEY_BIOMETRIC_CACHE)) {
            prefs.edit().remove(KEY_BIOMETRIC_CACHE).apply()
        }
    }

    /**
     * A fresh encrypt cipher under the auth-bound Keystore key, for the
     * enrollment BiometricPrompt (CryptoObject). Throws
     * [KeyPermanentlyInvalidatedException] if enrollment state changed and
     * the key must be regenerated (callers clear the wrap and retry).
     */
    fun newBiometricEncryptCipher(): Cipher {
        val key = biometricKey()
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    /** A decrypt cipher for [iv], for the unlock BiometricPrompt. */
    fun biometricDecryptCipher(iv: ByteArray): Cipher {
        val key = biometricKey()
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
    }

    private fun biometricKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_NAME).apply { load(null) }
        (keyStore.getKey(BIOMETRIC_KEY_ALIAS, null) as? SecretKey)?.let { existing ->
            return try {
                // Probe: a key invalidated by a new biometric enrollment
                // throws on use, not on retrieval; check here so callers
                // fail fast before showing a prompt.
                Cipher.getInstance(TRANSFORMATION).init(Cipher.ENCRYPT_MODE, existing)
                existing
            } catch (e: KeyPermanentlyInvalidatedException) {
                keyStore.deleteEntry(BIOMETRIC_KEY_ALIAS)
                throw e
            } catch (e: UserNotAuthenticatedException) {
                // Expected pre-auth state for an auth-required key: the
                // CryptoObject prompt is what authorizes use, not this probe.
                existing
            }
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_NAME)
        generator.init(
            KeyGenParameterSpec.Builder(
                BIOMETRIC_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
                .build(),
        )
        return generator.generateKey()
    }

    /**
     * Fingerprint (`MasterKeyBackup.keyId`) of the master key whose remote
     * backup was last uploaded successfully, or null when this install has
     * never confirmed one. Non-secret; used to make the first-unlock-after-
     * update migration idempotent. Cleared by [wipe] with everything else.
     */
    fun backedUpKeyId(): String? = prefs.getString(KEY_KEY_BACKUP_ID, null)

    fun markKeyBackedUp(keyId: String) {
        prefs.edit().putString(KEY_KEY_BACKUP_ID, keyId).apply()
    }

    /** Destroys the vault (wipes wrapped key + salt). Files become unreadable. */
    fun wipe() {
        runCatching { prefs.edit().clear().commit() }
            .onFailure { Log.w(TAG, "vault wipe not persisted synchronously", it) }
        runCatching {
            KeyStore.getInstance(KEYSTORE_NAME).apply {
                load(null)
                if (containsAlias(BIOMETRIC_KEY_ALIAS)) deleteEntry(BIOMETRIC_KEY_ALIAS)
            }
        }.onFailure { Log.w(TAG, "biometric key delete failed", it) }
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)

    private companion object {
        const val TAG = "VaultKeyStore"
        const val PREFS_NAME = "aegisvault_secure_prefs"
        const val KEY_SALT = "salt_b64"
        const val KEY_WRAPPED = "wrapped_key_b64"
        const val KEY_ITERATIONS = "iterations"
        const val KEY_BIOMETRIC_CACHE = "biometric_key_b64"
        const val KEY_BIOMETRIC_IV = "biometric_iv_b64"
        const val KEY_BIOMETRIC_WRAPPED = "biometric_wrapped_b64"
        const val KEYSTORE_NAME = "AndroidKeyStore"
        const val BIOMETRIC_KEY_ALIAS = "televault_biometric_wrap_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val KEY_KEY_BACKUP_ID = "key_backup_key_id"
    }
}
