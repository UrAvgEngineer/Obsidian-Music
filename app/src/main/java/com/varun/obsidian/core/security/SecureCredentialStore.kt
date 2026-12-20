package com.varun.obsidian.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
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
    private const val PREFIX_V1 = "enc:v1:"
    private const val PREFIX_V2 = "enc:v2:"

    @VisibleForTesting
    @Volatile
    internal var testStoreOverride: MutableMap<String, String>? = null

    private fun prefs(context: Context): SharedPreferences {
        val appContext = runCatching { context.applicationContext }.getOrNull() ?: context
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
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
        } catch (e: Exception) {
            ObsidianLog.w(TAG, "Android Keystore unavailable: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun encrypt(keyName: String, plaintext: String): String? {
        val key = getOrCreateKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(keyName.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "$PREFIX_V2$ivB64:$ctB64"
        } catch (e: Exception) {
            ObsidianLog.w(TAG, "Encryption failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun decrypt(keyName: String, encoded: String): String? {
        val useAad = when {
            encoded.startsWith(PREFIX_V2) -> true
            encoded.startsWith(PREFIX_V1) -> false
            else -> return null
        }
        val prefix = if (useAad) PREFIX_V2 else PREFIX_V1
        val key = getOrCreateKey() ?: return null
        return try {
            val payload = encoded.removePrefix(prefix)
            val parts = payload.split(':', limit = 2)
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            if (useAad) {
                cipher.updateAAD(keyName.toByteArray(Charsets.UTF_8))
            }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            ObsidianLog.w(TAG, "Decryption failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Reads a secret by [key]. If missing, attempts one-time migration from [legacyPrefs]
     * using [legacyKey] and removes the plaintext value from [legacyPrefs].
     * Fails closed if encrypted storage is unavailable (never returns or stores plaintext on disk).
     */
    fun getSecret(
        context: Context,
        key: String,
        legacyPrefs: SharedPreferences? = null,
        legacyKey: String = key,
    ): String? {
        testStoreOverride?.let { return it[key] }

        val store = prefs(context)
        val stored = store.getString(key, null)
        if (!stored.isNullOrBlank()) {
            val decrypted = decrypt(key, stored) ?: return null
            // Transparently upgrade legacy enc:v1: entries to enc:v2: (with key-bound AAD)
            if (stored.startsWith(PREFIX_V1)) {
                encrypt(key, decrypted)?.let { reEncrypted ->
                    store.edit().putString(key, reEncrypted)?.apply()
                }
            }
            return decrypted
        }

        // One-time migration from plaintext SharedPreferences
        val legacyValue = legacyPrefs?.getString(legacyKey, null)?.takeIf { it.isNotBlank() }
        if (legacyValue != null) {
            val saved = putSecret(context, key, legacyValue, legacyPrefs, legacyKey)
            return if (saved) legacyValue else null
        }
        return null
    }

    /**
     * Stores [value] encrypted with Android Keystore AES-256-GCM (AAD-bound to [key]).
     * Returns true if stored (or removed), false if encryption failed (fail-closed: never writes plaintext).
     */
    fun putSecret(
        context: Context,
        key: String,
        value: String?,
        legacyPrefs: SharedPreferences? = null,
        legacyKey: String = key
    ): Boolean {
        val clean = value?.takeIf { it.isNotEmpty() }
        testStoreOverride?.let { override ->
            if (clean == null) override.remove(key) else override[key] = clean
            legacyPrefs?.edit()?.remove(legacyKey)?.apply()
            return true
        }

        val store = prefs(context)
        if (clean == null) {
            store.edit().remove(key)?.commit()
            legacyPrefs?.edit()?.remove(legacyKey)?.commit()
            return true
        }
        val encrypted = encrypt(key, clean)
        return if (encrypted != null) {
            store.edit().putString(key, encrypted)?.commit()
            legacyPrefs?.edit()?.remove(legacyKey)?.commit()
            true
        } else {
            ObsidianLog.w(TAG, "Refusing to persist plaintext credential for key: $key")
            false
        }
    }

    fun removeSecret(context: Context, key: String, legacyPrefs: SharedPreferences? = null, legacyKey: String = key) {
        testStoreOverride?.remove(key)
        prefs(context).edit().remove(key)?.commit()
        legacyPrefs?.edit()?.remove(legacyKey)?.commit()
    }

    fun clearAll(context: Context) {
        testStoreOverride?.clear()
        prefs(context).edit().clear()?.commit()
    }
}
