package com.shixu.minibrowser

import com.shixu.minibrowser.web.WebAuthorization
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAuthorizationTest {
    private val authorization = "https://discord.com/oauth2/authorize?client_id=123&state=original" +
        "&redirect_uri=https%3A%2F%2Fsite.example%2Fauth%2Freturn%3Fsource%3Dmal"

    @Test
    fun acceptsOnlyTheRegisteredCallbackAndItsAuthorizationState() {
        val target = checkNotNull(WebAuthorization.returnTarget(authorization))
        assertTrue(target.matches("https://site.example/auth/return?source=mal&state=original&code=sample"))
        assertTrue(target.matches("https://site.example/auth/return?source=mal&state=original&error=access_denied"))
        assertFalse(target.matches("https://site.example/auth/return?source=mal&state=wrong&code=sample"))
        assertFalse(target.matches("https://site.example/auth/return?source=mal&state=wrong&code=sample#state=original"))
        assertTrue(target.matches("https://site.example/auth/return?source=mal#state=original&access_token=sample"))
        assertFalse(target.matches("https://site.example/auth/return?source=mal&state=original"))
        assertFalse(target.matches("https://site.example/auth/return?source=other&state=original&code=sample"))
        assertFalse(target.matches("https://other.example/auth/return?source=mal&state=original&code=sample"))
        assertFalse(target.matches("https://site.example/auth/other?source=mal&state=original&code=sample"))
        assertFalse(target.matches("https://site.example:8443/auth/return?source=mal&state=original&code=sample"))
    }

    @Test
    fun identifiesOnlyOfficialDiscordAuthorizationLinks() {
        assertTrue(WebAuthorization.isDiscordAuthorization(authorization))
        assertTrue(WebAuthorization.isDiscordAuthorization("https://discord.com/api/oauth2/authorize"))
        assertFalse(WebAuthorization.isDiscordAuthorization("https://discord.com.evil.example/oauth2/authorize"))
        assertFalse(WebAuthorization.isDiscordAuthorization("https://discord.com:8443/oauth2/authorize"))
        assertFalse(WebAuthorization.isDiscordAuthorization("https://other@discord.com/oauth2/authorize"))
        assertFalse(WebAuthorization.isDiscordAuthorization("https://discord.com/oops"))
    }

    @Test
    fun leavesNativeAppCallbacksToTheAppThatOwnsTheScheme() {
        assertNotNull(WebAuthorization.returnTarget(authorization))
        assertNull(WebAuthorization.returnTarget(
            "https://discord.com/oauth2/authorize?client_id=123&redirect_uri=discord-123%3A%2Fauthorize%2Fcallback"
        ))
        assertTrue(WebAuthorization.isOAuthResponse("https://site.example/callback?code=a&state=b"))
        assertFalse(WebAuthorization.isOAuthResponse("https://site.example/view?code=category"))
    }
}
