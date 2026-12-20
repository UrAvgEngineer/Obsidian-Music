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
import kotlinx.coroutines.withContext

/**
 * One-tap wipe for all user sessions, tokens, cookies, WebView storage, and DNS cache.
 */
object PrivacySessionCleaner {

    private const val TAG = "PrivacySessionCleaner"

    suspend fun clearAllSessionsAndTokens(
        context: Context,
        userAccountManager: UserAccountManager,
        userPreferencesManager: UserPreferencesManager,
    ) = withContext(Dispatchers.Main) {
        runCatching { userAccountManager.signOut() }
        runCatching { userPreferencesManager.spotifySpdcToken = "" }
        runCatching { SpotifyToken.invalidate() }
        runCatching { userPreferencesManager.clearMonochromeSession() }
        runCatching { SecureCredentialStore.clearAll(context) }
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
        withContext(Dispatchers.IO) {
            runCatching { ObsidianDns.clearCache() }
        }
        ObsidianLog.i(TAG, "Cleared all sessions, tokens, WebView storage, and DNS cache")
    }
}
