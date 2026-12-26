package com.example.dalyoko.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderProfileAndKeyTest {
    @Test
    fun httpsUrlsNormalizeWithTrailingSlash() {
        assertEquals("https://api.anthropic.com/", ProviderBaseUrlValidator.normalize("https://api.anthropic.com"))
        assertEquals("https://relay.example/v1/", ProviderBaseUrlValidator.normalize("https://relay.example/v1/"))
        assertEquals("https://relay.example/v1/", ProviderBaseUrlValidator.normalize("  https://relay.example/v1  "))
    }

    @Test
    fun unsafeUrlsAreRejected() {
        listOf(
            "http://api.openai.com/v1",
            "ftp://api.openai.com/v1",
            "https://user:pass@relay.example/v1",
            "https://relay.example/v1?key=abc",
            "https://relay.example/v1#frag",
            "not a url",
            "",
        ).forEach { raw ->
            assertThrows(IllegalArgumentException::class.java) {
                ProviderBaseUrlValidator.normalize(raw)
            }
        }
    }

    @Test
    fun endpointUrlDeduplicatesV1AndKeepsBasePrefix() {
        val root = "https://api.anthropic.com/".toHttpUrl()
        val v1 = "https://api.anthropic.com/v1/".toHttpUrl()
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            ProviderBaseUrlValidator.endpointUrl(root, "v1/messages").toString(),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            ProviderBaseUrlValidator.endpointUrl(v1, "v1/messages").toString(),
        )
        assertEquals(
            "https://api.anthropic.com/v1/models",
            ProviderBaseUrlValidator.endpointUrl(v1, "v1/models").toString(),
        )
        assertEquals(
            "https://relay.example/v1/chat/completions",
            ProviderBaseUrlValidator.endpointUrl("https://relay.example/v1/".toHttpUrl(), "chat/completions").toString(),
        )
        assertEquals(
            "https://api.anthropic.com/chat/completions",
            ProviderBaseUrlValidator.endpointUrl("https://api.anthropic.com/".toHttpUrl(), "chat/completions").toString(),
        )
    }
}
