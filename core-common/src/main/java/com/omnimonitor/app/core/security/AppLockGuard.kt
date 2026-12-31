package com.omnimonitor.app.core.security

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.view.WindowManager

object AppLockGuard {
    private const val PREFS = "omni_app_lock"
    private const val KEY_APP_LOCK = "app_lock_enabled"
    private const val KEY_FLAG_SECURE = "flag_secure_enabled"

    @Volatile
    var appLockEnabled: Boolean = false
        private set

    @Volatile
    var flagSecureEnabled: Boolean = false
        private set

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        appLockEnabled = prefs.getBoolean(KEY_APP_LOCK, false)
        flagSecureEnabled = prefs.getBoolean(KEY_FLAG_SECURE, false)
    }

    fun setAppLockEnabled(context: Context, enabled: Boolean) {
        appLockEnabled = enabled
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APP_LOCK, enabled).apply()
    }

    fun setFlagSecureEnabled(context: Context, activity: Activity?, enabled: Boolean) {
        flagSecureEnabled = enabled
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FLAG_SECURE, enabled).apply()
        applyFlagSecure(activity, enabled)
    }

    fun applyFlagSecure(activity: Activity?, enabled: Boolean) {
        val window = activity?.window ?: return
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun isDeviceSecure(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isDeviceSecure
    }

    fun canAuthenticateStrong(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val bm = context.getSystemService(Context.BIOMETRIC_SERVICE) as? BiometricManager ?: return false
        return isBiometricReady { bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) }
    }

    /**
     * The framework call throws SecurityException when USE_BIOMETRIC is missing, and some OEM builds throw
     * from their biometric service. The lock screen calls this while composing, so it must never throw.
     */
    internal fun isBiometricReady(canAuthenticate: () -> Int): Boolean =
        runCatching(canAuthenticate).getOrNull() == BiometricManager.BIOMETRIC_SUCCESS

    private const val OWNER_BIO_KEY_ALIAS = "omni_owner_biometric_v1"

    /**
     * Deletes the owner biometric key if a new fingerprint enrolment invalidated it, so the next prompt can
     * create a fresh one. Call this only after a PIN, TOTP or recovery code was accepted: that proof is what
     * makes it safe to trust the fingerprints enrolled now.
     */
    fun resetOwnerBiometricKeyIfInvalidated(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            deleteKeyIfInvalidated(
                probe = {
                    (ks.getKey(OWNER_BIO_KEY_ALIAS, null) as? javax.crypto.SecretKey)?.let { key ->
                        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                            .init(javax.crypto.Cipher.ENCRYPT_MODE, key)
                    }
                },
                delete = { ks.deleteEntry(OWNER_BIO_KEY_ALIAS) }
            )
        }.getOrDefault(false)
    }

    internal fun deleteKeyIfInvalidated(probe: () -> Unit, delete: () -> Unit): Boolean = try {
        probe()
        false
    } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
        delete()
        true
    } catch (_: java.security.UnrecoverableKeyException) {
        // Some keystores report an invalidated key while loading it instead of on first use.
        delete()
        true
    }

    private fun buildOwnerCryptoObject(): BiometricPrompt.CryptoObject? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        var key = ks.getKey(OWNER_BIO_KEY_ALIAS, null) as? javax.crypto.SecretKey
        if (key == null) {
            val gen = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )
            gen.init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    OWNER_BIO_KEY_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                        android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(true)
                    .setInvalidatedByBiometricEnrollment(true)
                    .build()
            )
            key = gen.generateKey()
        }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        return BiometricPrompt.CryptoObject(cipher)
    }

    fun promptBiometricOwnerOnly(
        activity: Activity,
        onUnlocked: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!canAuthenticateStrong(activity)) {
            onError("Strong hardware biometric not enrolled")
            return
        }
        runCatching {
            val crypto = try {
                buildOwnerCryptoObject()
            } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
                onError("Biometric enrollment changed — unlock with Quick PIN / Parent TOTP.")
                return
            }
            val builder = BiometricPrompt.Builder(activity)
                .setTitle("Phone Owner Unlock")
                .setSubtitle("Verify with hardware fingerprint")
                .setNegativeButton("Cancel", activity.mainExecutor) { _, _ ->
                    onError("Canceled")
                }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            }
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    onUnlocked()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    onError(errString?.toString() ?: "Biometric failed")
                }
            }
            val prompt = builder.build()
            if (crypto != null) {
                prompt.authenticate(crypto, CancellationSignal(), activity.mainExecutor, callback)
            } else {
                prompt.authenticate(CancellationSignal(), activity.mainExecutor, callback)
            }
        }.onFailure { err ->
            onError(err.message ?: "Biometric prompt unavailable")
        }
    }

    fun promptUnlock(
        activity: Activity,
        onUnlocked: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isDeviceSecure(activity)) {
            onUnlocked()
            return
        }
        runCatching {
            val builder = BiometricPrompt.Builder(activity)
                .setTitle("Unlock OmniMonitor")
                .setSubtitle("Verify with biometrics or device PIN")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }

            val prompt = builder.build()
            prompt.authenticate(
                CancellationSignal(),
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onUnlocked()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        onError(errString?.toString() ?: "Authentication canceled")
                    }
                }
            )
        }.onFailure { err ->
            onError(err.message ?: "Biometric prompt unavailable")
        }
    }
}
