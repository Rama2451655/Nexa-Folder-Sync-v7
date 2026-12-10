package com.triovision.foldersync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Keeps sign-in tokens and Zero-Login Tenant Service credentials encrypted on the device (Android Keystore). */
class TokenStore(context: Context) {

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "secure_auth",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var accessToken: String?
        get() = prefs.getString("at", null)
        set(v) { prefs.edit().putString("at", v).apply() }

    var refreshToken: String?
        get() = prefs.getString("rt", null)
        set(v) { prefs.edit().putString("rt", v).apply() }

    var expiresAt: Long
        get() = prefs.getLong("exp", 0L)
        set(v) { prefs.edit().putLong("exp", v).apply() }

    var userName: String?
        get() = prefs.getString("user", null)
        set(v) { prefs.edit().putString("user", v).apply() }

    var pkceVerifier: String?
        get() = prefs.getString("pv", null)
        set(v) { prefs.edit().putString("pv", v).apply() }

    var pkceState: String?
        get() = prefs.getString("ps", null)
        set(v) { prefs.edit().putString("ps", v).apply() }

    // ---- Zero-Login Tenant Service Mode (OAuth 2.0 Client Credentials) ----

    var serviceModeEnabled: Boolean
        get() = prefs.getBoolean("svc_mode", BuildConfig.CLIENT_SECRET.isNotEmpty())
        set(v) { prefs.edit().putBoolean("svc_mode", v).apply() }

    var serviceTenantId: String
        get() = prefs.getString("svc_tenant", BuildConfig.TENANT).orEmpty().trim()
        set(v) { prefs.edit().putString("svc_tenant", v.trim()).apply() }

    var serviceClientId: String
        get() = prefs.getString("svc_client_id", BuildConfig.CLIENT_ID).orEmpty().trim()
        set(v) { prefs.edit().putString("svc_client_id", v.trim()).apply() }

    var serviceClientSecret: String
        get() = prefs.getString("svc_client_secret", BuildConfig.CLIENT_SECRET).orEmpty().trim()
        set(v) { prefs.edit().putString("svc_client_secret", v.trim()).apply() }

    var serviceTargetUpn: String
        get() = prefs.getString("svc_target_upn", "").orEmpty().trim()
        set(v) { prefs.edit().putString("svc_target_upn", v.trim()).apply() }

    fun hasServiceCredentials(): Boolean =
        serviceTenantId.isNotEmpty() && serviceTenantId != "common" &&
            serviceClientId.isNotEmpty() && serviceClientSecret.isNotEmpty()

    fun clearUserSession() {
        prefs.edit()
            .remove("at")
            .remove("rt")
            .remove("exp")
            .remove("user")
            .remove("pv")
            .remove("ps")
            .apply()
    }

    fun clearAll() { prefs.edit().clear().apply() }
}
