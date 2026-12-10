package com.triovision.foldersync

import android.util.Base64

/** Replace characters OneDrive does not allow in file/folder names. */
fun sanitizeName(name: String): String {
    val s = name.replace(Regex("[\"*:<>?/\\\\|]"), "_").trim().trimEnd('.')
    return if (s.isEmpty()) "_" else s
}

/** True when [raw] is a OneDrive or SharePoint sharing link (`https://...`). */
fun isSharingUrl(raw: String): Boolean {
    val t = raw.trim()
    return t.startsWith("https://", ignoreCase = true) || t.startsWith("http://", ignoreCase = true)
}

/** Encodes a sharing URL into Microsoft Graph's `u!<base64url>` shareId format. */
fun encodeSharingUrl(url: String): String {
    val b64 = Base64.encodeToString(url.trim().toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    return "u!$b64"
}

/**
 * Normalizes a OneDrive destination path or preserves a sharing URL (`https://...`).
 * Strips leading drive letters (e.g. `D:/`, `D_`) and leading local OneDrive folder prefixes
 * (`OneDrive`, `OneDrive - ...`) so pasting a Windows OneDrive path like
 * `D:\OneDrive - TrioVisoin Compoiste Technologies Pvt LTd\Desktop\images`
 * resolves cleanly to `Desktop/images`.
 */
fun normalizeRemotePath(raw: String): String {
    val trimmed = raw.trim()
    if (isSharingUrl(trimmed)) return trimmed

    var parts = trimmed
        .replace('\\', '/')
        .split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "." }

    while (parts.isNotEmpty() && parts.first().matches(Regex("^[A-Za-z][:_]?$"))) {
        parts = parts.drop(1)
    }
    while (parts.isNotEmpty() && parts.first().startsWith("OneDrive", ignoreCase = true)) {
        parts = parts.drop(1)
    }

    return parts.joinToString("/") { sanitizeName(it) }
}

/** Join two remote path parts ("" + "a" -> "a", "a" + "b" -> "a/b"). */
fun joinPath(a: String, b: String): String = if (a.isEmpty()) b else "$a/$b"

/** 75.0 -> "1:15", 3700.0 -> "1:01:40". */
fun formatTime(seconds: Double): String {
    val s = seconds.toLong().coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}
