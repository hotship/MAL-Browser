package com.shixu.minibrowser.web

import android.content.Intent
import android.net.Uri
import java.util.Locale

internal data class ExternalAppLink(val address: Uri, val packageName: String?, val browserFallback: String?) {
    fun viewIntent(discordPackage: String): Intent =
        Intent(Intent.ACTION_VIEW, address).addCategory(Intent.CATEGORY_BROWSABLE).apply {
            setPackage(if (address.scheme.equals("discord", true)) discordPackage else packageName)
        }

    companion object {
        private val blockedSchemes = setOf("about", "blob", "content", "data", "file", "intent", "javascript")

        fun parse(url: String): ExternalAppLink? = runCatching {
            val encodedIntent = if (url.startsWith("intent:", true)) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            } else null
            if (encodedIntent != null && encodedIntent.action != Intent.ACTION_VIEW) return null
            val address = if (encodedIntent == null) Uri.parse(url) else encodedIntent.data ?: return null
            val scheme = address.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme in blockedSchemes || address.userInfo != null) return null
            if ((scheme == "http" || scheme == "https") && address.host.isNullOrBlank()) return null
            val fallback = encodedIntent?.getStringExtra("browser_fallback_url")?.takeIf {
                UrlTools.isHttpOrHttps(it) && !Uri.parse(it).host.isNullOrBlank() && Uri.parse(it).userInfo == null
            }
            ExternalAppLink(address, encodedIntent?.`package`, fallback)
        }.getOrNull()
    }
}
