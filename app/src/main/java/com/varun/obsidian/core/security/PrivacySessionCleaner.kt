package com.varun.obsidian.core.security

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.varun.obsidian.core.data.canvas.SpotifyToken
import com.varun.obsidian.core.data.local.UserAccountManager
import com.varun.obsidian.core.data.local.UserPreferencesManager
import com.varun.obsidian.core.network.ObsidianDns
import com.varun.obsidian.core.utils.ObsidianLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * One-tap wipe for all user sessions, tokens, cookies, WebView storage, and DNS cache.
 */
object PrivacySessionCleaner {

    private const val TAG = "PrivacySessionCleaner"

    suspend fun clearAllSessionsAndTokens(
        context: Context,
        userAccountManager: UserAccountManager,
        userPreferencesManager: UserPreferencesManager,
    ): List<String> = withContext(Dispatchers.Main) {
        val failures = mutableListOf<String>()

        fun runStep(name: String, block: () -> Unit) {
            runCatching(block).onFailure { e ->
                failures += name
                ObsidianLog.w(TAG, "Cleanup step '$name' failed: ${e.javaClass.simpleName}")
            }
        }

        runStep("account_sign_out") { userAccountManager.signOut() }
        runStep("spotify_token") { userPreferencesManager.spotifySpdcToken = "" }
        runStep("spotify_cache") { SpotifyToken.invalidate() }
        runStep("monochrome_session") { userPreferencesManager.clearMonochromeSession() }
        runStep("secure_credentials") { SecureCredentialStore.clearAll(context) }

        runCatching {
            val cookieManager = CookieManager.getInstance()
            suspendCancellableCoroutine { cont ->
                cookieManager.removeAllCookies {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            cookieManager.flush()
        }.onFailure { e ->
            failures += "webview_cookies"
            ObsidianLog.w(TAG, "Cleanup step 'webview_cookies' failed: ${e.javaClass.simpleName}")
        }

        runStep("webview_storage") {
            WebStorage.getInstance().deleteAllData()
        }

        withContext(Dispatchers.IO) {
            runStep("dns_cache") { ObsidianDns.clearCache() }
        }

        if (failures.isEmpty()) {
            ObsidianLog.i(TAG, "Cleared all sessions, tokens, WebView storage, and DNS cache")
        } else {
            ObsidianLog.w(TAG, "Session cleanup finished with failures: ${failures.joinToString()}")
        }
        failures
    }
}
