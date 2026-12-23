@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

interface TokenProvider {
    suspend fun getToken(): String
    fun forceRefresh()
}

@Serializable
data class ServiceAccountKey(
    @SerialName("client_email")
    val clientEmail: String,
    @SerialName("private_key")
    val privateKeyPem: String,
    @SerialName("project_id")
    val projectId: String? = null,
)

@Serializable
private data class OAuthTokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    @SerialName("expires_in")
    val expiresIn: Long = 3600,
)

private data class CachedToken(
    val token: String,
    val expiresAtEpochSec: Long,
)

class GoogleServiceAccountTokenProvider(
    private val keySupplier: () -> ServiceAccountKey,
    private val tokenUrl: String = "https://oauth2.googleapis.com/token",
    private val httpClient: HttpClient = HttpClient.newHttpClient(),
    private val httpHandler: ((HttpRequest) -> HttpResponse<String>)? = null,
    private val clock: () -> Instant = { Instant.now() },
) : TokenProvider {

    constructor(
        keyFilePath: String,
        tokenUrl: String = "https://oauth2.googleapis.com/token",
        httpClient: HttpClient = HttpClient.newHttpClient(),
        httpHandler: ((HttpRequest) -> HttpResponse<String>)? = null,
        clock: () -> Instant = { Instant.now() },
    ) : this(
        keySupplier = { loadKeyFromFile(keyFilePath) },
        tokenUrl = tokenUrl,
        httpClient = httpClient,
        httpHandler = httpHandler,
        clock = clock,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val cachedTokenRef = AtomicReference<CachedToken?>(null)

    override suspend fun getToken(): String = mutex.withLock {
        val now = clock().epochSecond
        val current = cachedTokenRef.get()
        if (current != null && (current.expiresAtEpochSec - now) > 300) {
            return current.token
        }

        val key = keySupplier()
        val privateKey = parsePrivateKey(key.privateKeyPem)
        val jwt = buildJwt(key.clientEmail, privateKey, now)
        val response = fetchToken(jwt)

        val newToken = CachedToken(
            token = response.accessToken,
            expiresAtEpochSec = now + response.expiresIn,
        )
        cachedTokenRef.set(newToken)
        return response.accessToken
    }

    override fun forceRefresh() {
        cachedTokenRef.set(null)
    }

    private fun buildJwt(
        clientEmail: String,
        privateKey: RSAPrivateKey,
        nowEpochSec: Long,
    ): String {
        val expEpochSec = nowEpochSec + 3600
        val headerJson = """{"alg":"RS256","typ":"JWT"}"""
        val claimsJson = """{"iss":"$clientEmail","scope":"https://www.googleapis.com/auth/datastore","aud":"$tokenUrl","iat":$nowEpochSec,"exp":$expEpochSec}"""

        val encoder = Base64.getUrlEncoder().withoutPadding()
        val headerB64 = encoder.encodeToString(headerJson.toByteArray(Charsets.UTF_8))
        val claimsB64 = encoder.encodeToString(claimsJson.toByteArray(Charsets.UTF_8))
        val signInput = "$headerB64.$claimsB64"

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(signInput.toByteArray(Charsets.UTF_8))
        val sigBytes = signer.sign()
        val sigB64 = encoder.encodeToString(sigBytes)

        return "$signInput.$sigB64"
    }

    private fun fetchToken(jwt: String): OAuthTokenResponse {
        val requestBody = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=$jwt"
        val request = HttpRequest.newBuilder()
            .uri(URI.create(tokenUrl))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build()

        val response = if (httpHandler != null) {
            httpHandler.invoke(request)
        } else {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        }

        if (response.statusCode() != 200) {
            val body = response.body()
            error("OAuth2 token request failed with HTTP ${response.statusCode()}: $body")
        }

        return json.decodeFromString(OAuthTokenResponse.serializer(), response.body())
    }

    companion object {
        private val staticJson = Json { ignoreUnknownKeys = true }

        fun loadKeyFromFile(filePath: String): ServiceAccountKey {
            val file = File(filePath)
            require(file.exists()) { "Service account key file not found: $filePath" }
            val jsonStr = file.readText()
            return staticJson.decodeFromString(ServiceAccountKey.serializer(), jsonStr)
        }

        fun parsePrivateKey(pem: String): RSAPrivateKey {
            val cleanPem = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("\\s+".toRegex(), "")
            val decoded = Base64.getDecoder().decode(cleanPem)
            val spec = PKCS8EncodedKeySpec(decoded)
            val factory = KeyFactory.getInstance("RSA")
            return factory.generatePrivate(spec) as RSAPrivateKey
        }
    }
}
