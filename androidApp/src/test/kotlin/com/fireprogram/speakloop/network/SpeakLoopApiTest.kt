package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.contract.v1.ApiError
import com.fireprogram.speakloop.contract.v1.BudgetSnapshotV1
import com.fireprogram.speakloop.contract.v1.BudgetWarningLevel
import com.fireprogram.speakloop.contract.v1.CreateSessionRequest
import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.PairResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakLoopApiTest {
    @Test fun `pair budget and session attach bearer correctly`() = runTest {
        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(MockEngine { request ->
            requests += request
            when (request.url.encodedPath) {
                "/api/v1/pair" -> respond(networkJson.encodeToString(PairResponse(accessToken = "secret", expiresAtEpochMs = 5, deviceId = "d")), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                "/api/v1/budget" -> respond(networkJson.encodeToString(BudgetSnapshotV1(month = "2026-08", limitFen = 20_000, fixedFen = 0, committedFen = 0, reservedFen = 0, projectedFen = 0, availableFen = 20_000, warningLevel = BudgetWarningLevel.NORMAL, newCloudSessionsAllowed = true)), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond(networkJson.encodeToString(ApiError(code = "ignored", message = "ignored")), HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }) { install(ContentNegotiation) { json(networkJson) }; expectSuccess = false }
        val api = SpeakLoopApi(client, "http://127.0.0.1:8080", true)
        api.pair(PairRequest(deviceId = "d", displayName = "phone", pairingCode = "123"))
        api.budget("secret")
        assertEquals("POST", requests[0].method.value)
        assertEquals("GET", requests[1].method.value)
        assertEquals("Bearer secret", requests[1].headers[HttpHeaders.Authorization])
    }

    @Test fun `recognized errors fail closed without body`() = runTest {
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Conflict, HttpStatusCode.ServiceUnavailable)) {
            val client = HttpClient(MockEngine { respond(networkJson.encodeToString(ApiError(code = "NOPE", message = "sensitive detail")), status, headersOf(HttpHeaders.ContentType, "application/json")) }) { install(ContentNegotiation) { json(networkJson) }; expectSuccess = false }
            val api = SpeakLoopApi(client, "http://127.0.0.1:8080", true)
            val failure = runCatching { api.createSession("secret", CreateSessionRequest()) }.exceptionOrNull() as ApiFailure
            assertEquals(status.value, failure.status); assertEquals("NOPE", failure.code)
            assertTrue(!failure.message.orEmpty().contains("sensitive detail"))
        }
    }
}
