package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.BuildConfig
import com.fireprogram.speakloop.contract.v1.ApiError
import com.fireprogram.speakloop.contract.v1.ApiPaths
import com.fireprogram.speakloop.contract.v1.BudgetResponse
import com.fireprogram.speakloop.contract.v1.CloseSessionResponse
import com.fireprogram.speakloop.contract.v1.CreateSessionRequest
import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.PairResponse
import com.fireprogram.speakloop.contract.v1.SessionResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import java.net.URI

/** A fail-closed HTTP boundary. It never logs or returns a bearer token. */
class SpeakLoopApi(
    private val client: HttpClient,
    baseUrl: String = BuildConfig.API_BASE_URL,
    localQa: Boolean = BuildConfig.IS_LOCAL_QA,
) {
    private val origin = NetworkUrlPolicy.httpOrigin(baseUrl, localQa)
    val serverOrigin: String get() = origin

    suspend fun pair(request: PairRequest): PairResponse = request(ApiPaths.PAIR) {
        contentType(ContentType.Application.Json)
        setBody(request)
    }

    suspend fun budget(accessToken: String): BudgetResponse = authenticatedGet(accessToken, ApiPaths.BUDGET) { }

    suspend fun createSession(accessToken: String, request: CreateSessionRequest): SessionResponse =
        authenticatedPost(accessToken, ApiPaths.SESSION) {
            contentType(ContentType.Application.Json)
            setBody(request)
        }

    suspend fun closeSession(accessToken: String, sessionId: String): CloseSessionResponse =
        authenticatedDelete(accessToken, "${ApiPaths.SESSION}/$sessionId")

    fun webSocketEndpoint(path: String): WebSocketEndpoint = NetworkUrlPolicy.webSocketEndpoint(origin, path)

    private suspend inline fun <reified T> request(path: String, crossinline block: io.ktor.client.request.HttpRequestBuilder.() -> Unit): T {
        val response = client.post(origin + path, block)
        return response.requireSuccess()
    }

    private suspend inline fun <reified T> authenticatedGet(
        accessToken: String,
        path: String,
        crossinline block: io.ktor.client.request.HttpRequestBuilder.() -> Unit,
    ): T {
        val response = client.get(origin + path) {
            header(HttpHeaders.Authorization, bearer(accessToken))
            block()
        }
        return response.requireSuccess()
    }

    private suspend inline fun <reified T> authenticatedPost(
        accessToken: String,
        path: String,
        crossinline block: io.ktor.client.request.HttpRequestBuilder.() -> Unit,
    ): T {
        val response = client.post(origin + path) {
            header(HttpHeaders.Authorization, bearer(accessToken))
            block()
        }
        return response.requireSuccess()
    }

    private suspend inline fun <reified T> authenticatedDelete(accessToken: String, path: String): T {
        val response = client.delete(origin + path) { header(HttpHeaders.Authorization, bearer(accessToken)) }
        return response.requireSuccess()
    }

    private fun bearer(token: String): String {
        require(token.isNotBlank()) { "Authentication is required" }
        return "Bearer $token"
    }
}

/** Deliberately excludes Ktor's logging plugin so credentials and conversation data cannot be emitted. */
fun speakLoopHttpClient(): HttpClient = HttpClient(OkHttp) {
    install(ContentNegotiation) { json(networkJson) }
    install(WebSockets)
    expectSuccess = false
}

class ApiFailure(val status: Int, val code: String, val retryable: Boolean) : IllegalStateException("Request rejected: $code")

private suspend inline fun <reified T> io.ktor.client.statement.HttpResponse.requireSuccess(): T {
    if (status.value in 200..299) return body()
    val apiError = runCatching { body<ApiError>() }.getOrNull()
    throw ApiFailure(status.value, apiError?.code ?: "HTTP_${status.value}", apiError?.retryable ?: false)
}

object NetworkUrlPolicy {
    private const val LocalQaOrigin = "http://127.0.0.1:8080"

    fun httpOrigin(baseUrl: String, localQa: Boolean): String {
        val parsed = URI(baseUrl)
        require(parsed.userInfo == null && !parsed.host.isNullOrBlank() && parsed.port in -1..65535) { "Base URL must have a host and no user info" }
        require(parsed.query == null && parsed.fragment == null && parsed.path in listOf("", "/")) { "Base URL must be an origin" }
        val normalized = "${parsed.scheme}://${parsed.authority}"
        if (localQa) require(normalized == LocalQaOrigin) { "localQa only permits $LocalQaOrigin" }
        else require(parsed.scheme == "https") { "Production requires HTTPS" }
        return normalized
    }

    fun webSocketEndpoint(origin: String, path: String): WebSocketEndpoint {
        require(path.startsWith("/") && !path.startsWith("//") && '\\' !in path && '\r' !in path && '\n' !in path) { "WebSocket path must be an absolute path" }
        require(!path.contains('?') && !path.contains('#') && !path.contains("%0d", true) && !path.contains("%0a", true)) { "WebSocket path cannot inject a query or control characters" }
        val uri = URI(origin)
        require(uri.userInfo == null && !uri.host.isNullOrBlank()) { "Invalid WebSocket origin" }
        val scheme = when (uri.scheme) { "http" -> "ws"; "https" -> "wss"; else -> error("Unsupported origin") }
        return WebSocketEndpoint.create("$scheme://${uri.authority}$path")
    }
}

/** An endpoint can only be created from a verified HTTP(S) origin and an absolute server path. */
class WebSocketEndpoint private constructor(internal val url: String) {
    internal companion object { fun create(url: String) = WebSocketEndpoint(url) }
}
