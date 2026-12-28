package com.aegisvault.app.core.security

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher

/**
 * Thin wrapper around [BiometricPrompt] with a coroutine-friendly callback.
 *
 * Class 3 (BIOMETRIC_STRONG) is required: Class 2 lets an attacker unlock with
 * a photo of the owner, which is not acceptable for a vault.
 */
class BiometricGate(private val activity: FragmentActivity) {

    sealed interface Result {
        data object Success : Result
        data object Cancelled : Result
        data object Unavailable : Result
        data class Failed(val code: Int, val message: String) : Result
    }

    fun canAuthenticate(): Boolean {
        val manager = BiometricManager.from(activity)
        return manager.canAuthenticate(ALLOWED_AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun authenticate(
        title: String,
        subtitle: String,
        onResult: (Result) -> Unit,
    ) {
        if (!canAuthenticate()) {
            onResult(Result.Unavailable)
            return
        }

        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onResult(Result.Success)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED,
                        -> onResult(Result.Cancelled)
                        else -> onResult(Result.Failed(errorCode, errString.toString()))
                    }
                }

                override fun onAuthenticationFailed() {
                    // A single failed attempt (e.g. wet finger); the dialog stays up.
                }
            },
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
            .setConfirmationRequired(false)
            .build()

        prompt.authenticate(info)
    }

    /**
     * Authenticates against a [BiometricPrompt.CryptoObject] cipher. Success
     * hands back the AUTHENTICATED cipher (the only one the Keystore will
     * let perform the cryptographic operation) — the prompt is part of the
     * security boundary, not a UI decoration: without it the cipher throws
     * `UserNotAuthenticatedException` on use.
     *
     * BIOMETRIC_STRONG only: device-credential fallback stays available as
     * the vault PIN field beside this prompt, and a CryptoObject key must
     * not be satisfiable by the weaker lock-screen credential alone.
     */
    fun authenticateWithCrypto(
        cipher: Cipher,
        title: String,
        subtitle: String,
        onSuccess: (Cipher) -> Unit,
        onError: (Result) -> Unit,
    ) {
        val manager = BiometricManager.from(activity)
        if (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) !=
            BiometricManager.BIOMETRIC_SUCCESS
        ) {
            onError(Result.Unavailable)
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authenticated = result.cryptoObject?.cipher
                    if (authenticated != null) {
                        onSuccess(authenticated)
                    } else {
                        onError(Result.Failed(-1, "Biometric confirmation failed"))
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED,
                        -> onError(Result.Cancelled)
                        else -> onError(Result.Failed(errorCode, errString.toString()))
                    }
                }

                override fun onAuthenticationFailed() {
                    // Single failed attempt; the dialog stays up.
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setConfirmationRequired(false)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    companion object {
        // Device credential fallback keeps lock-screen PIN/biometric usable.
        private const val ALLOWED_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        fun isSupported(context: Context): Boolean =
            BiometricManager.from(context)
                .canAuthenticate(ALLOWED_AUTHENTICATORS) != BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
    }
}
