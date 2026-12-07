package ru.zetchat.app

import android.net.Uri

object Site {
    const val origin = "https://zetchat.ru"
    const val home = "$origin/"

    fun trusted(uri: Uri): Boolean =
        uri.isHierarchical && uri.scheme.equals("https", true) &&
            (uri.encodedAuthority.equals("zetchat.ru", true) ||
                uri.encodedAuthority.equals("zetchat.ru:443", true)) && uri.userInfo == null

    fun url(raw: String?): Uri? {
        val link = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (link.any { it == '\\' || it.code < 32 }) return null
        val normalized = if (link.startsWith("/") && !link.startsWith("//")) origin + link else link
        return Uri.parse(normalized).takeIf(::trusted)
    }
}
