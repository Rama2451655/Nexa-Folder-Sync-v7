package com.triovision.foldersync

import android.app.Activity
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

class AuthException(val code: String, message: String) : IOException(message)
class NotSignedInException : IOException("Configure Tenant Service Mode or sign in to OneDrive first.")

/**
 * Supports:
 * 1. Zero-Login Tenant Service Mode (OAuth 2.0 Client Credentials flow for Work/School/SharePoint).
 * 2. Interactive User Sign-In (OAuth 2.0 Authorization Code + PKCE).
 */
class AuthManager(private val store: TokenStore, private val http: OkHttpClient) {

    companion object {
        private val USER_AUTHORITY = "https://login.microsoftonline.com/${BuildConfig.TENANT}/oauth2/v2.0"
        const val USER_SCOPES = "Files.ReadWrite offline_access User.Read"
        const val APP_SCOPE = "https://graph.microsoft.com/.default"
    }

    private val mutex = Mutex()

    @Volatile private var memToken: String? = null
    @Volatile private var memExpiresAt = 0L

    fun isServiceModeActive(): Boolean =
        store.serviceModeEnabled && store.hasServiceCredentials()

    fun isSignedIn(): Boolean =
        isServiceModeActive() || store.refreshToken != null

    fun hasPendingSignIn(): Boolean = store.pkceState != null

    fun invalidateMemoryCache() {
        memToken = null
        memExpiresAt = 0L
    }

    fun signOut() {
        store.clearUserSession()
        store.serviceModeEnabled = false
        memToken = null
        memExpiresAt = 0L
    }

    // ---- Interactive User Sign-In (Step 1) ----
    fun signIn(activity: Activity) {
        val verifier = randomUrlSafe(64)
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val state = randomUrlSafe(16)
        store.pkceVerifier = verifier
        store.pkceState = state

        val uri = Uri.parse("$USER_AUTHORITY/authorize").buildUpon()
            .appendQueryParameter("client_id", BuildConfig.CLIENT_ID)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", BuildConfig.REDIRECT_URI)
            .appendQueryParameter("response_mode", "query")
            .appendQueryParameter("scope", USER_SCOPES)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("prompt", "select_account")
            .build()
        CustomTabsIntent.Builder().build().launchUrl(activity, uri)
    }

    // ---- Interactive User Sign-In (Step 2) ----
    suspend fun handleRedirect(uri: Uri) {
        val error = uri.getQueryParameter("error")
        if (error != null) {
            clearPending()
            throw AuthException(error, uri.getQueryParameter("error_description") ?: error)
        }
        val code = uri.getQueryParameter("code") ?: throw IOException("No authorization code returned.")
        if (uri.getQueryParameter("state") != store.pkceState) {
            clearPending()
            throw IOException("Sign-in response did not match the request. Please try again.")
        }
        val verifier = store.pkceVerifier ?: throw IOException("Sign-in session expired. Please try again.")
        try {
            val json = tokenRequest(
                url = "$USER_AUTHORITY/token",
                form = mapOf(
                    "client_id" to BuildConfig.CLIENT_ID,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to BuildConfig.REDIRECT_URI,
                    "code_verifier" to verifier,
                    "scope" to USER_SCOPES
                )
            )
            saveTokens(json)
        } finally {
            clearPending()
        }
    }

    // ---- Tokens (App-Only Client Credentials OR Delegated User Token) ----
    suspend fun accessToken(): String {
        memToken?.let { if (System.currentTimeMillis() < memExpiresAt - 120_000) return it }
        mutex.withLock {
            val now = System.currentTimeMillis()
            memToken?.let { if (now < memExpiresAt - 120_000) return it }
            if (isServiceModeActive()) {
                return acquireClientCredentialsLocked()
            }
            val t = store.accessToken
            if (t != null && now < store.expiresAt - 120_000) {
                memToken = t
                memExpiresAt = store.expiresAt
                return t
            }
            return refreshUserTokenLocked()
        }
    }

    /** [stale] = the token that just got a 401; if someone already refreshed it, do nothing. */
    suspend fun forceRefresh(stale: String? = null) {
        mutex.withLock {
            if (stale != null && memToken != null && memToken != stale) return
            if (isServiceModeActive()) {
                acquireClientCredentialsLocked()
            } else {
                refreshUserTokenLocked()
            }
        }
    }

    private suspend fun acquireClientCredentialsLocked(): String {
        val tenant = store.serviceTenantId
        val clientId = store.serviceClientId
        val secret = store.serviceClientSecret
        if (tenant.isEmpty() || tenant == "common" || clientId.isEmpty() || secret.isEmpty()) {
            throw NotSignedInException()
        }
        val tokenUrl = "https://login.microsoftonline.com/$tenant/oauth2/v2.0/token"
        val json = tokenRequest(
            url = tokenUrl,
            form = mapOf(
                "client_id" to clientId,
                "client_secret" to secret,
                "grant_type" to "client_credentials",
                "scope" to APP_SCOPE
            )
        )
        saveTokens(json)
        return memToken ?: throw NotSignedInException()
    }

    private suspend fun refreshUserTokenLocked(): String {
        val rt = store.refreshToken ?: throw NotSignedInException()
        try {
            val json = tokenRequest(
                url = "$USER_AUTHORITY/token",
                form = mapOf(
                    "client_id" to BuildConfig.CLIENT_ID,
                    "grant_type" to "refresh_token",
                    "refresh_token" to rt,
                    "scope" to USER_SCOPES
                )
            )
            saveTokens(json)
        } catch (e: AuthException) {
            if (e.code == "invalid_grant" || e.code == "interaction_required") {
                store.clearUserSession()
                memToken = null
                memExpiresAt = 0L
                throw NotSignedInException()
            }
            throw e
        }
        return store.accessToken ?: throw NotSignedInException()
    }

    private fun saveTokens(j: JSONObject) {
        val at = j.getString("access_token")
        store.accessToken = at
        val rt = j.optString("refresh_token")
        if (rt.isNotEmpty()) store.refreshToken = rt
        store.expiresAt = System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000
        memToken = at
        memExpiresAt = store.expiresAt
    }

    private fun clearPending() {
        store.pkceVerifier = null
        store.pkceState = null
    }

    private suspend fun tokenRequest(url: String, form: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder().url(url).post(body).build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (!r.isSuccessful) {
                throw AuthException(json.optString("error"), json.optString("error_description", "HTTP ${r.code}"))
            }
            json
        }
    }

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return base64Url(b)
    }

    private fun base64Url(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
