package com.ramitsuri.gnucashreports.intake

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64
import java.util.Optional
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest

class GoogleServiceAccountTokenProviderTest {

    private fun generatePrivateKeyPem(): String {
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(2048)
        val keyPair = keyPairGen.generateKeyPair()
        val base64Key = Base64.getMimeEncoder().encodeToString(keyPair.private.encoded)
        return "-----BEGIN PRIVATE KEY-----\n$base64Key\n-----END PRIVATE KEY-----"
    }

    private class TestHttpResponse(
        private val status: Int,
        private val bodyText: String,
    ) : HttpResponse<String> {
        override fun statusCode(): Int = status
        override fun body(): String = bodyText
        override fun request(): HttpRequest = error("Not implemented")
        override fun previousResponse(): Optional<HttpResponse<String>> = Optional.empty()
        override fun headers(): HttpHeaders = HttpHeaders.of(
            mapOf("Content-Type" to listOf("application/json")),
        ) { _, _ -> true }
        override fun sslSession(): Optional<SSLSession> = Optional.empty()
        override fun uri(): URI = URI.create("http://localhost")
        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }

    @Test
    fun `getToken exchanges valid RS256 JWT for bearer token and caches it`() = runTest {
        val pem = generatePrivateKeyPem()
        val saKey = ServiceAccountKey(
            clientEmail = "test-sa@project.iam.gserviceaccount.com",
            privateKeyPem = pem,
            projectId = "test-project",
        )

        var requestCount = 0
        var now = Instant.ofEpochSecond(1700000000)

        val provider = GoogleServiceAccountTokenProvider(
            keySupplier = { saKey },
            tokenUrl = "https://oauth2.googleapis.com/token",
            httpHandler = { req ->
                requestCount++
                assertEquals(
                    "application/x-www-form-urlencoded",
                    req.headers().firstValue("Content-Type").orElse(""),
                )
                val body = """{"access_token":"ya29.test-token-123","expires_in":3600}"""
                TestHttpResponse(200, body)
            },
            clock = { now },
        )

        val token1 = provider.getToken()
        assertEquals("ya29.test-token-123", token1)
        assertEquals(1, requestCount)

        // Second call within 5 minutes should use cached token
        now = now.plusSeconds(1000)
        val token2 = provider.getToken()
        assertEquals("ya29.test-token-123", token2)
        assertEquals(1, requestCount)
    }

    @Test
    fun `getToken refreshes token when close to expiry or forceRefreshed`() = runTest {
        val pem = generatePrivateKeyPem()
        val saKey = ServiceAccountKey(
            clientEmail = "test-sa@project.iam.gserviceaccount.com",
            privateKeyPem = pem,
        )

        var requestCount = 0
        var now = Instant.ofEpochSecond(1700000000)

        val provider = GoogleServiceAccountTokenProvider(
            keySupplier = { saKey },
            httpHandler = {
                requestCount++
                if (requestCount == 1) {
                    TestHttpResponse(200, """{"access_token":"token-1","expires_in":3600}""")
                } else {
                    TestHttpResponse(200, """{"access_token":"token-2","expires_in":3600}""")
                }
            },
            clock = { now },
        )

        assertEquals("token-1", provider.getToken())
        assertEquals(1, requestCount)

        // Advance clock by 3400s -> less than 300s remaining -> should refresh
        now = now.plusSeconds(3400)
        assertEquals("token-2", provider.getToken())
        assertEquals(2, requestCount)

        // Force refresh
        provider.forceRefresh()
        provider.getToken()
        assertEquals(3, requestCount)
    }

    @Test
    fun `getToken throws exception on HTTP error`() = runTest {
        val pem = generatePrivateKeyPem()
        val saKey = ServiceAccountKey(
            clientEmail = "test-sa@project.iam.gserviceaccount.com",
            privateKeyPem = pem,
        )

        val provider = GoogleServiceAccountTokenProvider(
            keySupplier = { saKey },
            httpHandler = { TestHttpResponse(400, """{"error":"invalid_grant"}""") },
        )

        assertFailsWith<IllegalStateException> {
            provider.getToken()
        }
    }
}
