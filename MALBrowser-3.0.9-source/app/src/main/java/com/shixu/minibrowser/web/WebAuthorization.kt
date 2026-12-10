package com.shixu.minibrowser.web

import java.net.URI
import java.net.URLDecoder

internal object WebAuthorization {
    data class ReturnTarget(val redirect: URI, val state: String?) {
        fun matches(url: String): Boolean {
            val incoming = parse(url) ?: return false
            if (!sameEndpoint(redirect, incoming)) return false
            val expectedQuery = parameters(redirect.rawQuery)
            val actualQuery = parameters(incoming.rawQuery)
            if (expectedQuery.any { (key, value) -> actualQuery[key] != value }) return false
            val fragment = parameters(incoming.rawFragment)
            return listOf(actualQuery, fragment).any { response ->
                response.keys.any(responseKeys::contains) && (state == null || response["state"] == state)
            }
        }
    }

    private val responseKeys = setOf("code", "error", "access_token", "id_token")

    fun returnTarget(url: String): ReturnTarget? {
        val link = parse(url) ?: return null
        val query = parameters(link.rawQuery)
        if (query["client_id"].isNullOrBlank()) return null
        val redirect = query["redirect_uri"]?.let(::parse) ?: return null
        if (!redirect.scheme.equals("https", true) && !redirect.scheme.equals("http", true)) return null
        if (redirect.host.isNullOrBlank() || redirect.userInfo != null) return null
        return ReturnTarget(redirect, query["state"]?.takeIf(String::isNotBlank))
    }

    fun isDiscordAuthorization(url: String): Boolean {
        val link = parse(url) ?: return false
        return link.scheme.equals("https", true) && link.userInfo == null && (link.port == -1 || link.port == 443) &&
            (link.host.equals("discord.com", true) || link.host.equals("discordapp.com", true)) &&
            link.path.trimEnd('/') in setOf("/oauth2/authorize", "/api/oauth2/authorize")
    }

    fun isOAuthResponse(url: String): Boolean {
        val link = parse(url) ?: return false
        val response = parameters(link.rawQuery) + parameters(link.rawFragment)
        return response.containsKey("state") && response.keys.any(responseKeys::contains) ||
            response.containsKey("access_token") || response.containsKey("id_token")
    }

    private fun sameEndpoint(expected: URI, actual: URI): Boolean =
        expected.scheme.equals(actual.scheme, true) && expected.host.equals(actual.host, true) &&
            actual.userInfo == null && effectivePort(expected) == effectivePort(actual) &&
            expected.rawPath.orEmpty().ifEmpty { "/" } == actual.rawPath.orEmpty().ifEmpty { "/" }

    private fun effectivePort(uri: URI): Int = if (uri.port != -1) uri.port else if (uri.scheme.equals("https", true)) 443 else 80

    private fun parse(url: String): URI? = runCatching { URI(url) }.getOrNull()

    private fun parameters(encoded: String?): Map<String, String> =
        encoded.orEmpty().split('&').filter { '=' in it }.mapNotNull { pair ->
            runCatching {
                URLDecoder.decode(pair.substringBefore('='), "UTF-8") to
                    URLDecoder.decode(pair.substringAfter('='), "UTF-8")
            }.getOrNull()
        }.toMap()
}
