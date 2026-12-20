package com.varun.obsidian.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.varun.obsidian.core.utils.ObsidianLog
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed AES-256-GCM secret storage for session cookies and tokens.
 *
 * Seamlessly migrates existing plaintext entries from legacy SharedPreferences on first read
 * and deletes the plaintext copy immediately.
 */
object SecureCredentialStore {

    private const val TAG = "SecureCredentialStore"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "obsidian_credential_master_key_v1"
    private const val PREFS_NAME = "obsidian_secure_credentials"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val PREFIX = "enc:v1:"

    private fun prefs(context: Context): SharedPreferences {
        val appContext = runCatching { context.applicationContext }.getOrNull() ?: context
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun getOrCreateKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGenerator.init(spec)
            keyGenerator.generateKey()
        } catch (e: Throwable) {
            ObsidianLog.w(TAG, "Android Keystore unavailable: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun encrypt(plaintext: String): String? {
        val key = getOrCreateKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "$PREFIX$ivB64:$ctB64"
        } catch (e: Throwable) {
            ObsidianLog.w(TAG, "Encryption failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun decrypt(encoded: String): String? {
        if (!encoded.startsWith(PREFIX)) return null
        val key = getOrCreateKey() ?: return null
        return try {
            val payload = encoded.removePrefix(PREFIX)
            val parts = payload.split(':', limit = 2)
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Throwable) {
            ObsidianLog.w(TAG, "Decryption failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Reads a secret by [key]. If missing, attempts one-time migration from [legacyPrefs]
     * using [legacyKey] and removes the plaintext value from [legacyPrefs].
     */
    fun getSecret(
        context: Context,
        key: String,
        legacyPrefs: SharedPreferences? = null,
        legacyKey: String = key,
    ): String? {
        val store = prefs(context)
        val stored = store.getString(key, null)
        if (!stored.isNullOrBlank()) {
            return decrypt(stored) ?: if (!stored.startsWith(PREFIX)) stored else null
        }

        // One-time migration from plaintext SharedPreferences
        val legacyValue = legacyPrefs?.getString(legacyKey, null)?.takeIf { it.isNotBlank() }
        if (legacyValue != null) {
            putSecret(context, key, legacyValue)
            legacyPrefs.edit().remove(legacyKey)?.apply()
            return legacyValue
        }
        return null
    }

    fun putSecret(context: Context, key: String, value: String?, legacyPrefs: SharedPreferences? = null, legacyKey: String = key) {
        val store = prefs(context)
        val clean = value?.takeIf { it.isNotEmpty() }
        if (clean == null) {
            store.edit().remove(key)?.apply()
            legacyPrefs?.edit()?.remove(legacyKey)?.apply()
            return
        }
        val encrypted = encrypt(clean)
        if (encrypted != null) {
            store.edit().putString(key, encrypted)?.apply()
            // Ensure legacy plaintext copy is scrubbed
            legacyPrefs?.edit()?.remove(legacyKey)?.apply()
        } else {
            // JVM unit-test / broken-keystore fallback: do not crash caller, store under dedicated excluded prefs
            store.edit().putString(key, clean)?.apply()
            if (legacyPrefs !== store) {
                legacyPrefs?.edit()?.remove(legacyKey)?.apply()
            }
        }
    }

    fun removeSecret(context: Context, key: String, legacyPrefs: SharedPreferences? = null, legacyKey: String = key) {
        prefs(context).edit().remove(key)?.apply()
        legacyPrefs?.edit()?.remove(legacyKey)?.apply()
    }

    fun clearAll(context: Context) {
        prefs(context).edit().clear()?.apply()
    }
}
