@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class FirestoreRelayException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class FirestoreEmailDocument(
    val documentName: String,
    val docId: String,
    val gmailAccount: String,
    val messageId: String,
    val gmailThreadId: String? = null,
    val sender: String = "",
    val recipient: String? = null,
    val subject: String = "",
    val receivedAt: String = "",
    val rawPlainBody: String = "",
    val rawHtmlBody: String? = null,
    val bodyTruncated: Boolean = false,
    val isMalformed: Boolean = gmailAccount.isBlank() || messageId.isBlank(),
) {
    fun toRawEmail(): RawEmail = RawEmail(
        gmailAccount = gmailAccount,
        gmailMessageId = messageId,
        gmailThreadId = gmailThreadId,
        relayDocId = docId,
        sender = sender,
        recipient = recipient,
        subject = subject,
        receivedAt = receivedAt,
        rawPlainBody = rawPlainBody,
        rawHtmlBody = rawHtmlBody ?: "",
        bodyTruncated = bodyTruncated,
    )
}

fun StoredCandidate.toRawEmail(): RawEmail = RawEmail(
    gmailAccount = gmailAccount,
    gmailMessageId = gmailMessageId,
    gmailThreadId = gmailThreadId,
    relayDocId = relayDocId,
    sender = sender,
    recipient = recipient,
    subject = subject,
    receivedAt = receivedAt,
    rawPlainBody = rawPlainBody,
    rawHtmlBody = rawHtmlBody,
    bodyTruncated = bodyTruncated,
)

interface FirestoreRelayClient {
    suspend fun listIncomingEmails(): List<FirestoreEmailDocument>
    suspend fun deleteDocument(documentName: String)
}

@Serializable
private data class FirestoreListResponseDto(
    val documents: List<FirestoreDocumentDto>? = null,
    val nextPageToken: String? = null,
)

@Serializable
private data class FirestoreDocumentDto(
    val name: String,
    val fields: Map<String, FirestoreValueDto>? = null,
)

@Serializable
private data class FirestoreValueDto(
    val stringValue: String? = null,
    val booleanValue: Boolean? = null,
    val integerValue: String? = null,
    val nullValue: String? = null,
)

class HttpFirestoreRelayClient(
    private val config: FirebaseConfig,
    private val tokenProvider: TokenProvider,
    private val httpClient: HttpClient = HttpClient.newHttpClient(),
    private val baseUrlOverride: String? = null,
    private val httpHandler: ((HttpRequest) -> HttpResponse<String>)? = null,
) : FirestoreRelayClient {

    private val json = Json { ignoreUnknownKeys = true }

    private val baseUrl: String
        get() = baseUrlOverride
            ?: "https://firestore.googleapis.com/v1/projects/${config.projectId}/databases/${config.databaseId}/documents"

    override suspend fun listIncomingEmails(): List<FirestoreEmailDocument> {
        val results = mutableListOf<FirestoreEmailDocument>()
        var pageToken: String? = null
        var retried401 = false

        while (true) {
            val urlBuilder = StringBuilder("$baseUrl/${config.collection}?pageSize=100")
            if (!pageToken.isNullOrBlank()) {
                val encodedToken = URLEncoder.encode(pageToken, StandardCharsets.UTF_8)
                urlBuilder.append("&pageToken=$encodedToken")
            }

            val token = tokenProvider.getToken()
            val request = HttpRequest.newBuilder()
                .uri(URI.create(urlBuilder.toString()))
                .header("Authorization", "Bearer $token")
                .GET()
                .build()

            val response = sendRequest(request)

            if (response.statusCode() == 401 && !retried401) {
                retried401 = true
                tokenProvider.forceRefresh()
                continue
            }

            if (response.statusCode() != 200) {
                throw FirestoreRelayException(
                    "Firestore list returned HTTP ${response.statusCode()}: ${response.body()}",
                )
            }

            val page = json.decodeFromString(FirestoreListResponseDto.serializer(), response.body())
            page.documents?.forEach { doc ->
                results.add(mapDocument(doc))
            }

            pageToken = page.nextPageToken
            if (pageToken.isNullOrBlank()) {
                break
            }
        }

        return results
    }

    override suspend fun deleteDocument(documentName: String) {
        val cleanPath = documentName.removePrefix("/")
        val deleteUrl = when {
            documentName.startsWith("http://") || documentName.startsWith("https://") -> documentName
            baseUrlOverride != null -> "$baseUrlOverride/$cleanPath"
            documentName.startsWith("projects/") -> "https://firestore.googleapis.com/v1/$cleanPath"
            else -> "$baseUrl/$cleanPath"
        }

        var retried401 = false
        while (true) {
            val token = tokenProvider.getToken()
            val request = HttpRequest.newBuilder()
                .uri(URI.create(deleteUrl))
                .header("Authorization", "Bearer $token")
                .DELETE()
                .build()

            val response = sendRequest(request)

            if (response.statusCode() == 401 && !retried401) {
                retried401 = true
                tokenProvider.forceRefresh()
                continue
            }

            val status = response.statusCode()
            if (status == 200 || status == 204 || status == 404) {
                return
            }

            throw FirestoreRelayException(
                "Firestore delete returned HTTP ${response.statusCode()}: ${response.body()}",
            )
        }
    }

    private fun sendRequest(request: HttpRequest): HttpResponse<String> {
        return if (httpHandler != null) {
            httpHandler.invoke(request)
        } else {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        }
    }

    private fun mapDocument(doc: FirestoreDocumentDto): FirestoreEmailDocument {
        val fields = doc.fields ?: emptyMap()

        val gmailAccount = fields["gmailAccount"]?.stringValue ?: ""
        val messageId = fields["messageId"]?.stringValue ?: ""
        val gmailThreadId = fields["threadId"]?.stringValue
        val sender = fields["from"]?.stringValue ?: ""
        val recipient = fields["to"]?.stringValue
        val subject = fields["subject"]?.stringValue ?: ""
        val receivedAt = fields["receivedAt"]?.stringValue ?: ""
        val rawPlainBody = fields["plainBody"]?.stringValue ?: ""
        val rawHtmlBody = fields["htmlBody"]?.stringValue
        val bodyTruncated = fields["bodyTruncated"]?.booleanValue ?: false

        val isMalformed = gmailAccount.isBlank() || messageId.isBlank()
        val docId = doc.name.substringAfterLast('/')

        return FirestoreEmailDocument(
            documentName = doc.name,
            docId = docId,
            gmailAccount = gmailAccount,
            messageId = messageId,
            gmailThreadId = gmailThreadId,
            sender = sender,
            recipient = recipient,
            subject = subject,
            receivedAt = receivedAt,
            rawPlainBody = rawPlainBody,
            rawHtmlBody = rawHtmlBody,
            bodyTruncated = bodyTruncated,
            isMalformed = isMalformed,
        )
    }
}
