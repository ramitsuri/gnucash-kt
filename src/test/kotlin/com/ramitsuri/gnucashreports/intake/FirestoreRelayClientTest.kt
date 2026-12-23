package com.ramitsuri.gnucashreports.intake

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class FirestoreRelayClientTest {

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

    private class StubTokenProvider(var token: String = "token-1") : TokenProvider {
        var refreshCount = 0
        override suspend fun getToken(): String = token
        override fun forceRefresh() {
            refreshCount++
            token = "token-refreshed-$refreshCount"
        }
    }

    @Test
    fun `listIncomingEmails parses documents and paginates nextPageToken`() = runTest {
        val config = FirebaseConfig(projectId = "p", collection = "incoming_emails")
        val tokenProvider = StubTokenProvider()

        val page1Json = """
            {
              "documents": [
                {
                  "name": "projects/p/databases/(default)/documents/incoming_emails/doc1",
                  "fields": {
                    "gmailAccount": {"stringValue": "acc1@gmail.com"},
                    "messageId": {"stringValue": "msg1"},
                    "from": {"stringValue": "alerts@bank.com"},
                    "subject": {"stringValue": "Alert 1"},
                    "receivedAt": {"stringValue": "2026-12-21T16:00:00Z"},
                    "plainBody": {"stringValue": "body 1"},
                    "bodyTruncated": {"booleanValue": false}
                  }
                }
              ],
              "nextPageToken": "token-page-2"
            }
        """.trimIndent()

        val page2Json = """
            {
              "documents": [
                {
                  "name": "projects/p/databases/(default)/documents/incoming_emails/doc2",
                  "fields": {
                    "gmailAccount": {"stringValue": "acc1@gmail.com"},
                    "messageId": {"stringValue": "msg2"},
                    "from": {"stringValue": "alerts@bank.com"},
                    "subject": {"stringValue": "Alert 2"},
                    "receivedAt": {"stringValue": "2026-12-21T16:05:00Z"},
                    "plainBody": {"stringValue": "body 2"}
                  }
                }
              ]
            }
        """.trimIndent()

        val requestedUrls = mutableListOf<String>()

        val client = HttpFirestoreRelayClient(
            config = config,
            tokenProvider = tokenProvider,
            baseUrlOverride = "http://localhost/firestore",
            httpHandler = { req ->
                requestedUrls.add(req.uri().toString())
                if (req.uri().toString().contains("pageToken=token-page-2")) {
                    TestHttpResponse(200, page2Json)
                } else {
                    TestHttpResponse(200, page1Json)
                }
            },
        )

        val docs = client.listIncomingEmails()
        assertEquals(2, docs.size)

        assertEquals("doc1", docs[0].docId)
        assertEquals("acc1@gmail.com", docs[0].gmailAccount)
        assertEquals("msg1", docs[0].messageId)
        assertFalse(docs[0].isMalformed)

        assertEquals("doc2", docs[1].docId)
        assertEquals("msg2", docs[1].messageId)
        assertFalse(docs[1].isMalformed)

        assertEquals(2, requestedUrls.size)
        assertTrue(requestedUrls[1].contains("pageToken=token-page-2"))
    }

    @Test
    fun `listIncomingEmails identifies malformed documents`() = runTest {
        val config = FirebaseConfig(projectId = "p", collection = "incoming_emails")
        val tokenProvider = StubTokenProvider()

        val pageJson = """
            {
              "documents": [
                {
                  "name": "projects/p/databases/(default)/documents/incoming_emails/doc1",
                  "fields": {
                    "from": {"stringValue": "alerts@bank.com"},
                    "subject": {"stringValue": "Missing gmailAccount and messageId"}
                  }
                }
              ]
            }
        """.trimIndent()

        val client = HttpFirestoreRelayClient(
            config = config,
            tokenProvider = tokenProvider,
            baseUrlOverride = "http://localhost/firestore",
            httpHandler = { TestHttpResponse(200, pageJson) },
        )

        val docs = client.listIncomingEmails()
        assertEquals(1, docs.size)
        assertTrue(docs[0].isMalformed)
    }

    @Test
    fun `listIncomingEmails retries once on 401 response`() = runTest {
        val config = FirebaseConfig(projectId = "p", collection = "incoming_emails")
        val tokenProvider = StubTokenProvider("old-token")

        var attempt = 0
        val client = HttpFirestoreRelayClient(
            config = config,
            tokenProvider = tokenProvider,
            baseUrlOverride = "http://localhost/firestore",
            httpHandler = { req ->
                attempt++
                if (attempt == 1) {
                    val authHeader = req.headers().firstValue("Authorization").orElse("")
                    assertEquals("Bearer old-token", authHeader)
                    TestHttpResponse(401, """{"error":"unauthorized"}""")
                } else {
                    val authHeader = req.headers().firstValue("Authorization").orElse("")
                    assertEquals("Bearer token-refreshed-1", authHeader)
                    TestHttpResponse(200, """{"documents":[]}""")
                }
            },
        )

        val docs = client.listIncomingEmails()
        assertEquals(0, docs.size)
        assertEquals(2, attempt)
        assertEquals(1, tokenProvider.refreshCount)
    }

    @Test
    fun `deleteDocument handles 200, 204, and 404 as success`() = runTest {
        val config = FirebaseConfig(projectId = "p")
        val tokenProvider = StubTokenProvider()

        val deletedUrls = mutableListOf<String>()

        val client = HttpFirestoreRelayClient(
            config = config,
            tokenProvider = tokenProvider,
            baseUrlOverride = "http://localhost/firestore",
            httpHandler = { req ->
                deletedUrls.add(req.uri().toString())
                val url = req.uri().toString()
                when {
                    url.endsWith("doc200") -> TestHttpResponse(200, "")
                    url.endsWith("doc204") -> TestHttpResponse(204, "")
                    url.endsWith("doc404") -> TestHttpResponse(404, "")
                    else -> TestHttpResponse(500, "Error")
                }
            },
        )

        client.deleteDocument("doc200")
        client.deleteDocument("doc204")
        client.deleteDocument("doc404")

        assertEquals(3, deletedUrls.size)

        assertFailsWith<FirestoreRelayException> {
            client.deleteDocument("doc500")
        }
    }
}
