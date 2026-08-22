package com.fireprogram.speakloop.server.routes

import com.fireprogram.speakloop.contract.v1.ApiPaths
import com.fireprogram.speakloop.contract.v1.CapabilitiesResponse
import com.fireprogram.speakloop.contract.v1.CreateSessionRequest
import com.fireprogram.speakloop.contract.v1.HealthResponse
import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.ServiceStatus
import com.fireprogram.speakloop.server.AppDependencies
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post

fun Route.apiRoutes(dependencies: AppDependencies) {
    get(ApiPaths.HEALTH) {
        val databaseReady = dependencies.database.isReady()
        val providerReady = dependencies.providers.selectedCapability()?.availability == ProviderAvailability.AVAILABLE &&
            dependencies.assessmentProviders.selectedCapability()?.availability == ProviderAvailability.AVAILABLE
        val ready = databaseReady && providerReady
        call.respond(
            HealthResponse(
                status = if (ready) ServiceStatus.UP else ServiceStatus.DEGRADED,
                ready = ready,
                databaseReady = databaseReady,
                selectedProviderReady = providerReady,
                serverTimeEpochMs = dependencies.clock.nowEpochMs(),
            ),
        )
    }

    get(ApiPaths.CAPABILITIES) {
        call.respond(
            CapabilitiesResponse(
                selectedProviderId = dependencies.providers.selectedProviderId,
                providers = (dependencies.providers.capabilities() + dependencies.assessmentProviders.capabilities()).sortedBy { it.providerId },
                monthlyBudgetLimitFen = dependencies.config.monthlyBudgetLimitFen,
                turnResultReplayIsDurable = false,
            ),
        )
    }

    post(ApiPaths.PAIR) {
        call.respond(HttpStatusCode.Created, dependencies.auth.pair(call.receive<PairRequest>()))
    }

    authenticate("device-bearer") {
        get(ApiPaths.BUDGET) {
            call.respond(dependencies.budget.snapshot())
        }
        post(ApiPaths.SESSION) {
            val deviceId = call.principal<UserIdPrincipal>()!!.name
            call.respond(HttpStatusCode.Created, dependencies.sessions.create(deviceId, call.receive<CreateSessionRequest>()))
        }
        delete("${ApiPaths.SESSION}/{sessionId}") {
            val deviceId = call.principal<UserIdPrincipal>()!!.name
            val sessionId = requireNotNull(call.parameters["sessionId"]) { "sessionId is required" }
            call.respond(dependencies.sessions.close(sessionId, deviceId))
        }
        dialogueWebSocketRoute(dependencies)
    }
}
