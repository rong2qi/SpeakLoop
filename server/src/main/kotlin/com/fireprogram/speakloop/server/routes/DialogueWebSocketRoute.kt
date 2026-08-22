package com.fireprogram.speakloop.server.routes

import com.fireprogram.speakloop.contract.v1.API_VERSION
import com.fireprogram.speakloop.contract.v1.AckTurnResults
import com.fireprogram.speakloop.contract.v1.ApiPaths
import com.fireprogram.speakloop.contract.v1.AsrFinal
import com.fireprogram.speakloop.contract.v1.AssistantAudioChunk
import com.fireprogram.speakloop.contract.v1.AssistantTextDelta
import com.fireprogram.speakloop.contract.v1.ClientDialogueMessage
import com.fireprogram.speakloop.contract.v1.ClientHello
import com.fireprogram.speakloop.contract.v1.DialogueError
import com.fireprogram.speakloop.contract.v1.DialogueSessionReady
import com.fireprogram.speakloop.contract.v1.InterruptTurn
import com.fireprogram.speakloop.contract.v1.PracticeEnvelopeV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceV1
import com.fireprogram.speakloop.contract.v1.ReplayTurnResults
import com.fireprogram.speakloop.contract.v1.ResumeUnavailable
import com.fireprogram.speakloop.contract.v1.ServerDialogueMessage
import com.fireprogram.speakloop.contract.v1.TurnFeedbackV1
import com.fireprogram.speakloop.contract.v1.TurnInterrupted
import com.fireprogram.speakloop.contract.v1.TurnResult
import com.fireprogram.speakloop.contract.v1.TurnResultReplayCompleted
import com.fireprogram.speakloop.contract.v1.TurnResultsAcknowledged
import com.fireprogram.speakloop.contract.v1.UserTextTurn
import com.fireprogram.speakloop.contract.v1.AudioTurnStart
import com.fireprogram.speakloop.contract.v1.AudioTurnCommit
import com.fireprogram.speakloop.contract.v1.CancelAudioTurn
import com.fireprogram.speakloop.contract.v1.SessionPurpose
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentEvaluation
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentStatus
import com.fireprogram.speakloop.contract.v1.WeeklyChunkAccepted
import com.fireprogram.speakloop.contract.v1.CompleteWeeklyAssessment
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentResult
import com.fireprogram.speakloop.contract.v1.ScriptedPracticeV1
import com.fireprogram.speakloop.server.AppDependencies
import com.fireprogram.speakloop.server.ContractJson
import com.fireprogram.speakloop.server.provider.ProviderTurnRequest
import com.fireprogram.speakloop.server.provider.ProviderOperation
import com.fireprogram.speakloop.server.provider.ProviderPreDispatchException
import com.fireprogram.speakloop.server.provider.StreamingAssessmentOpen
import com.fireprogram.speakloop.server.provider.StreamingAssessmentProvider
import com.fireprogram.speakloop.server.session.ReplayOutcome
import com.fireprogram.speakloop.server.session.TurnClaim
import com.fireprogram.speakloop.server.session.ProviderDispatchClaim
import com.fireprogram.speakloop.server.session.AudioTurnBuffer
import com.fireprogram.speakloop.server.session.WeeklyProtocolState
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

fun Route.dialogueWebSocketRoute(dependencies: AppDependencies) {
    webSocket("${ApiPaths.DIALOGUE_WS}/{sessionId}") {
        val deviceId = call.principal<UserIdPrincipal>()!!.name
        val sessionId = requireNotNull(call.parameters["sessionId"]) { "sessionId is required" }
        val session = dependencies.sessions.requireOwned(sessionId, deviceId)
        if (session.purpose == SessionPurpose.WEEKLY && session.weeklyProtocol?.attach() != true) return@webSocket
        sendMessage(DialogueSessionReady(sessionId = sessionId, providerId = session.provider.providerId, dialogueProviderId = session.provider.providerId, assessmentProviderId = session.assessmentProvider.providerId))
        val audio = AudioTurnBuffer(dependencies.clock)
        var readyTurnId: String? = null
        var streaming: ActiveStreamingAssessment? = null
        suspend fun <T> beforeAudioDeadline(completed: AudioTurnBuffer.Completed, block: suspend () -> T): T =
            dispatchBeforeAudioDeadline(completed.expiresAtEpochMs, dependencies.clock.nowEpochMs(), block)
        fun frozenPracticeTopic() = synchronized(session) {
            require(session.purpose == SessionPurpose.PRACTICE) { "Weekly sessions have no practice topic" }
            requireNotNull(session.practiceTopic) { "Practice topic is no longer available" }
        }
        // Deliberately session-memory-only: reference text is never a persistence or log field.
        // Reconnect/restart fails closed rather than accepting a client-supplied replacement.
        val offeredScriptedReferences = mutableMapOf<String, String>()
        fun invalidateWeeklyAndClear(): Boolean = (session.purpose == SessionPurpose.WEEKLY).also { weekly ->
            if (weekly) { session.weeklyProtocol?.invalidate(); audio.clear() }
        }
        suspend fun abandonStreaming(markUncertain: Boolean = true) {
            val active = streaming ?: return
            streaming = null
            if (markUncertain) {
                dependencies.providerDispatches.markLiabilityUncertain(
                    sessionId, active.turnId, session.assessmentProvider.providerId, active.operation,
                )
            }
            // Persist the conservative financial state before an unreliable
            // provider abort/close can suspend or fail.
            active.abortQuietly()
        }
        suspend fun protocolError(code: String, message: String) {
            // Any protocol violation after an upload has opened is terminal; the
            // supplier might already have received PCM, so it is never retryable.
            if (session.purpose == SessionPurpose.WEEKLY) abandonStreaming()
            if (invalidateWeeklyAndClear()) sendMessage(DialogueError(code = "WEEKLY_INVALID", message = "Weekly run must restart"))
            else sendMessage(DialogueError(code = code, message = message))
        }

        try { for (frame in incoming) {
            if (frame is Frame.Binary) {
                val active = streaming
                if (!audio.hasActiveTurn() && active == null) {
                    frame.data.fill(0); audio.clear(); protocolError("AUDIO_TURN_MISSING", "Start an audio turn first")
                } else if (readyTurnId == null) {
                    frame.data.fill(0); audio.clear(); protocolError("AUDIO_TURN_NOT_READY", "Wait for audio readiness")
                } else if (frame.data.size > MAX_BINARY_FRAME_BYTES) {
                    frame.data.fill(0); audio.clear(); protocolError("AUDIO_FRAME_TOO_LARGE", "Audio frame exceeds 32768 bytes")
                } else if (frame.data.size != AudioTurnBuffer.FRAME_BYTES) {
                    frame.data.fill(0); audio.clear(); protocolError("AUDIO_FRAME_SIZE", "Audio frames must be exactly 3200 bytes")
                } else try {
                    if (active != null) {
                            val owned = frame.data.copyOf()
                            val written = try {
                                active.capture.append(frame.data)
                                val remaining = active.deadlineEpochMs - dependencies.clock.nowEpochMs()
                                remaining > 0L && withTimeoutOrNull(remaining) { active.upload.writePcm(owned); true } == true
                            } finally { owned.fill(0); frame.data.fill(0) }
                            if (!written) {
                                abandonStreaming(); audio.clear(); invalidateWeeklyAndClear()
                                sendMessage(DialogueError(code = "WEEKLY_INVALID", message = "Weekly run must restart"))
                            }
                    } else try { audio.append(frame.data) } finally { frame.data.fill(0) }
                } catch (cancelled: CancellationException) {
                    abandonStreaming(); audio.clear(); invalidateWeeklyAndClear(); throw cancelled
                } catch (e: IllegalArgumentException) {
                    protocolError("AUDIO_TURN_TOO_LARGE", "Audio turn exceeds limit")
                } catch (_: Throwable) {
                    abandonStreaming(); audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart")
                }
                continue
            }
            if (frame !is Frame.Text) {
                protocolError("TEXT_FRAME_REQUIRED", "Only JSON text frames are accepted")
                continue
            }
            val message = try {
                ContractJson.decodeFromString<ClientDialogueMessage>(frame.readText())
            } catch (_: Exception) {
                protocolError("INVALID_MESSAGE", "The WebSocket message is invalid JSON")
                continue
            }
            if (message.apiVersion != API_VERSION) {
                protocolError("UNSUPPORTED_API_VERSION", "Expected API version $API_VERSION")
                continue
            }

            when (message) {
                is ClientHello -> {
                    if (message.sessionId != sessionId) {
                        protocolError("SESSION_MISMATCH", "The hello session does not match the path")
                    } else {
                        replay(dependencies, sessionId, message.lastAckedSequence)
                    }
                }

                is UserTextTurn -> {
                    if (session.purpose == SessionPurpose.WEEKLY) {
                        protocolError("WEEKLY_AUDIO_REQUIRED", "Weekly assessment only accepts ordered audio chunks")
                        continue
                    }
                    when (val claim = dependencies.turnResults.claim(sessionId, message.turnId)) {
                        is TurnClaim.Existing -> {
                            runCatching { dependencies.turnResults.await(claim) }.onSuccess { sendMessage(it) }
                                .onFailure { sendMessage(duplicateUnavailable(message.turnId)) }
                            continue
                        }
                        is TurnClaim.Owner -> Unit
                    }
                    when (val claim = dependencies.providerDispatches.claim(sessionId, message.turnId)) {
                        ProviderDispatchClaim.Owner -> Unit
                        is ProviderDispatchClaim.Rejected -> {
                            dependencies.turnResults.fail(sessionId, message.turnId, IllegalStateException("Scripted policy rejected text turn"))
                            sendMessage(DialogueError(code = claim.code, message = "Scripted attempt conflicts with an existing turn.", scriptedRetryPolicy = claim.policy, turnId = message.turnId)); continue
                        }
                        ProviderDispatchClaim.InFlight, ProviderDispatchClaim.ResultUnavailable -> {
                            dependencies.turnResults.fail(sessionId, message.turnId, IllegalStateException("Result unavailable"))
                            sendMessage(duplicateUnavailable(message.turnId))
                            continue
                        }
                    }
                    val turnCost = try {
                        dependencies.providerPricing.fixedCostFen(session.provider.providerId, ProviderOperation.DIALOGUE, session.provider.capability())
                    } catch (throwable: Throwable) {
                        dependencies.providerDispatches.markRetryableFailure(sessionId, message.turnId)
                        dependencies.turnResults.fail(sessionId, message.turnId, throwable)
                        sendMessage(DialogueError(code = "PROVIDER_COST_POLICY_UNAVAILABLE", message = "The provider is not approved for this operation.", turnId = message.turnId))
                        continue
                    }
                    val topic = try { frozenPracticeTopic() } catch (t: Throwable) {
                        dependencies.providerDispatches.markRetryableFailure(sessionId, message.turnId); dependencies.turnResults.fail(sessionId, message.turnId, t)
                        sendMessage(DialogueError(code = "LOCAL_VALIDATION_FAILED", message = "The practice topic is unavailable.", turnId = message.turnId)); continue
                    }
                    val response = try {
                        if (!dependencies.providerDispatches.beginLiability(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE, turnCost)) {
                            dependencies.turnResults.fail(sessionId, message.turnId, IllegalStateException("DUPLICATE_LIABILITY")); sendMessage(duplicateUnavailable(message.turnId)); continue
                        }
                        session.provider.respond(
                            ProviderTurnRequest(
                                sessionId = sessionId,
                                turnId = message.turnId,
                                text = message.text,
                                practiceTopic = topic,
                            ),
                        )
                    } catch (throwable: Throwable) {
                        // The same turnId is the provider request/idempotency key; a known
                        // provider failure is explicitly retryable and never remains CLAIMED.
                        if (throwable is CancellationException) {
                            dependencies.providerDispatches.markRetryableFailure(sessionId, message.turnId)
                            dependencies.providerDispatches.markLiabilityUncertain(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                            throw throwable
                        }
                        val retryable = throwable is ProviderPreDispatchException
                        dependencies.providerDispatches.markRetryableFailure(sessionId, message.turnId)
                        if (retryable) dependencies.providerDispatches.releaseLiability(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE) else dependencies.providerDispatches.markLiabilityUncertain(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                        dependencies.turnResults.fail(sessionId, message.turnId, throwable)
                        sendMessage(DialogueError(code = "PROVIDER_TURN_FAILED", message = if (retryable) "The provider turn failed before dispatch; retry the same turn." else "The provider turn result is unavailable.", turnId = message.turnId))
                        continue
                    }
                    dependencies.providerDispatches.markResponded(sessionId, message.turnId)
                    dependencies.providerDispatches.markLiabilityResponded(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                    try {
                        dependencies.chargeTurn(session, message.turnId, turnCost)
                    } catch (throwable: Throwable) {
                        dependencies.turnResults.fail(sessionId, message.turnId, throwable)
                        sendMessage(DialogueError(code = "TURN_CHARGE_FAILED", message = "The turn result is unavailable.", turnId = message.turnId))
                        continue
                    }
                    dependencies.providerDispatches.markCharged(sessionId, message.turnId)
                    dependencies.providerDispatches.settleLiability(sessionId, message.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                    sendMessage(AsrFinal(turnId = message.turnId, transcript = response.transcript))
                    sendMessage(AssistantTextDelta(turnId = message.turnId, delta = response.assistantText, final = true))
                    sendMessage(
                        AssistantAudioChunk(
                            turnId = message.turnId,
                            pcmBase64 = Base64.getEncoder().encodeToString(response.pcmBytes),
                            sampleRateHz = response.sampleRateHz,
                            final = true,
                        ),
                    )
                    val result = dependencies.turnResults.complete(sessionId, message.turnId) { sequence ->
                        TurnResult(
                            envelope = PracticeEnvelopeV1(
                                type = "turn.result",
                                sessionId = sessionId,
                                turnId = message.turnId,
                                seq = sequence,
                                occurredAtEpochMs = dependencies.clock.nowEpochMs(),
                                payload = buildJsonObject { put("transcript", response.transcript) },
                            ),
                            feedback = TurnFeedbackV1(
                                assistantReplyEn = response.assistantText,
                                pronunciationEvidence = PronunciationEvidenceV1(
                                    status = PronunciationEvidenceStatus.ABSTAINED,
                                    providerId = session.provider.providerId,
                                    abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT",
                                ),
                                abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT",
                                providerId = session.provider.providerId,
                                modelVersion = "deterministic-v1",
                                costFen = turnCost,
                            ),
                        )
                    }
                    sendMessage(result)
                }

                is AudioTurnStart -> {
                    if (session.purpose == SessionPurpose.WEEKLY) {
                        val context = message.weekly
                        val start = context?.let { session.weeklyProtocol?.start(message.turnId, message.kind, message.referenceText, it) }
                        when (start) {
                            is WeeklyProtocolState.Start.Replay -> { sendMessage(start.accepted); continue }
                            WeeklyProtocolState.Start.Accept -> Unit
                            else -> { protocolError("WEEKLY_CONTEXT_INVALID", "Weekly chunks must be ordered and session-scoped"); continue }
                        }
                    } else if (message.weekly != null || message.kind == AudioTurnKind.WEEKLY_READING || message.kind == AudioTurnKind.WEEKLY_FREE_SPEECH) {
                        sendMessage(DialogueError(code = "WEEKLY_CONTEXT_INVALID", message = "Weekly chunks are only valid in a weekly session")); continue
                    }
                    try {
                        val provider = session.assessmentProvider as? StreamingAssessmentProvider
                        if (session.purpose == SessionPurpose.WEEKLY && provider != null) {
                            if (streaming != null || audio.hasActiveTurn()) throw IllegalStateException("AUDIO_TURN_ACTIVE")
                            val captureDeadline = dependencies.clock.nowEpochMs() + 20_000L
                            val operation = when (message.kind) {
                                AudioTurnKind.WEEKLY_READING -> ProviderOperation.WEEKLY_READING
                                AudioTurnKind.WEEKLY_FREE_SPEECH -> ProviderOperation.WEEKLY_FREE_SPEECH
                                else -> error("weekly kind already validated")
                            }
                            val cost = try { dependencies.providerPricing.fixedCostFen(provider.providerId, operation, provider.capability()) }
                            catch (_: Throwable) { audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                            if (!dependencies.providerDispatches.beginLiability(sessionId, message.turnId, provider.providerId, operation, cost)) {
                                audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            }
                            val upload = try {
                                withTimeoutOrNull(2_000L) {
                                    provider.open(StreamingAssessmentOpen(sessionId, message.turnId, message.referenceText, message.kind))
                                } ?: throw IllegalStateException("stream open timeout")
                            } catch (cancelled: CancellationException) {
                                dependencies.providerDispatches.markLiabilityUncertain(sessionId, message.turnId, provider.providerId, operation)
                                audio.clear(); invalidateWeeklyAndClear(); throw cancelled
                            } catch (pre: ProviderPreDispatchException) {
                                dependencies.providerDispatches.releaseLiability(sessionId, message.turnId, provider.providerId, operation)
                                audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            } catch (_: Throwable) {
                                dependencies.providerDispatches.markLiabilityUncertain(sessionId, message.turnId, provider.providerId, operation)
                                audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            }
                            val captureLeaseMs = captureDeadline - dependencies.clock.nowEpochMs()
                            if (captureLeaseMs <= 0L) {
                                runCatching { upload.abort() }; runCatching { upload.close() }
                                dependencies.providerDispatches.markLiabilityUncertain(sessionId, message.turnId, provider.providerId, operation)
                                audio.clear(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            }
                            streaming = ActiveStreamingAssessment(message.turnId, message.captureGeneration, captureDeadline, message.kind, operation, cost, upload, StreamingCapture(message.turnId, message.captureGeneration, captureDeadline), requireNotNull(message.weekly))
                            readyTurnId = message.turnId
                            sendMessage(com.fireprogram.speakloop.contract.v1.AudioTurnReady(turnId = message.turnId, captureGeneration = message.captureGeneration, captureDeadlineEpochMs = captureDeadline, captureLeaseMs = captureLeaseMs.coerceAtMost(AudioTurnBuffer.TTL_MS)))
                        } else {
                            val captureDeadline = audio.start(message.turnId, message.kind, message.referenceText, message.weekly, message.scriptedRetry)
                            val captureLeaseMs = captureDeadline - dependencies.clock.nowEpochMs()
                            if (captureLeaseMs <= 0L) { audio.clear(); protocolError("AUDIO_TURN_EXPIRED", "Audio turn expired"); continue }
                            readyTurnId = message.turnId
                            sendMessage(com.fireprogram.speakloop.contract.v1.AudioTurnReady(turnId = message.turnId, captureGeneration = message.captureGeneration, captureDeadlineEpochMs = captureDeadline, captureLeaseMs = captureLeaseMs.coerceAtMost(AudioTurnBuffer.TTL_MS)))
                        }
                    } catch (_: IllegalStateException) { protocolError("AUDIO_TURN_ACTIVE", "Only one audio turn may be active") }
                }

                is CancelAudioTurn -> {
                    try {
                        val active = streaming
                        if (active != null) require(active.turnId == message.turnId) else audio.cancel(message.turnId)
                        readyTurnId = null; abandonStreaming(); if (invalidateWeeklyAndClear()) sendMessage(DialogueError(code="WEEKLY_INVALID",message="Weekly run must restart")) else sendMessage(TurnInterrupted(turnId = message.turnId))
                    }
                    catch (e: IllegalArgumentException) { protocolError("AUDIO_TURN_MISMATCH", "Cancel turn does not match active audio") }
                    catch (e: IllegalStateException) { protocolError("AUDIO_TURN_EXPIRED", "Audio turn expired") }
                }

                is AudioTurnCommit -> {
                    val streamAtCommit = streaming
                    if (streamAtCommit != null && session.purpose == SessionPurpose.WEEKLY) {
                        streaming = null; readyTurnId = null
                        try {
                            streamAtCommit.capture.commit(message.turnId, message.sha256, message.durationMs)
                            if (streamAtCommit.deadlineEpochMs <= dependencies.clock.nowEpochMs()) throw IllegalStateException("expired")
                        } catch (_: Throwable) {
                            streamAtCommit.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, streamAtCommit.turnId, session.assessmentProvider.providerId, streamAtCommit.operation)
                            protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                        }
                        val protocol = session.weeklyProtocol ?: run { streamAtCommit.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, streamAtCommit.turnId, session.assessmentProvider.providerId, streamAtCommit.operation); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        val assessed = try {
                            val finishLeaseMs = minOf(3_000L, streamAtCommit.deadlineEpochMs - dependencies.clock.nowEpochMs())
                            if (finishLeaseMs <= 0L) throw IllegalStateException("stream finish deadline expired")
                            withTimeoutOrNull(finishLeaseMs) { streamAtCommit.upload.finish() } ?: throw IllegalStateException("stream finish timeout")
                        } catch (cancelled: CancellationException) {
                            streamAtCommit.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, streamAtCommit.turnId, session.assessmentProvider.providerId, streamAtCommit.operation); protocol.invalidate(); throw cancelled
                        } catch (_: Throwable) {
                            streamAtCommit.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, streamAtCommit.turnId, session.assessmentProvider.providerId, streamAtCommit.operation); protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                        } finally { runCatching { streamAtCommit.upload.close() } }
                        dependencies.providerDispatches.markLiabilityResponded(sessionId, message.turnId, session.assessmentProvider.providerId, streamAtCommit.operation)
                        try { dependencies.chargeTurn(session, message.turnId, streamAtCommit.costFen) }
                        catch (_: Throwable) { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        dependencies.providerDispatches.settleLiability(sessionId, message.turnId, session.assessmentProvider.providerId, streamAtCommit.operation)
                        val accepted = protocol.commitAssessed(message.turnId, streamAtCommit.weekly, message.durationMs, message.sha256.lowercase(), assessed.evidence, session.assessmentProvider.providerId, assessed.modelVersion, assessed.freeSpeechFluency, assessed.validSpeechMs)
                        if (accepted == null) { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        sendMessage(accepted); continue
                    }
                    val completed = try { audio.commit(message.turnId, message.sha256, message.durationMs).also { readyTurnId = null } }
                    catch (_: IllegalArgumentException) { abandonStreaming(); protocolError("AUDIO_COMMIT_INVALID", "Audio commit does not match received frames"); continue }
                    catch (_: IllegalStateException) { abandonStreaming(); protocolError("AUDIO_TURN_MISSING", "No matching audio turn"); continue }
                    try {
                    if (session.purpose == SessionPurpose.WEEKLY) {
                        val context=completed.weekly
                        val protocol = session.weeklyProtocol
                        if (context == null || protocol == null) { protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        val active = streaming
                        if (active != null) {
                            streaming = null
                            if (active.turnId != completed.turnId || active.kind != completed.kind || completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs() || active.deadlineEpochMs <= dependencies.clock.nowEpochMs()) {
                                active.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, active.turnId, session.assessmentProvider.providerId, active.operation)
                                protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            }
                            val assessed = try {
                                val remaining = minOf(3_000L, active.deadlineEpochMs - dependencies.clock.nowEpochMs())
                                withTimeoutOrNull(remaining.coerceAtLeast(1L)) { active.upload.finish() }
                                    ?: throw IllegalStateException("stream finish timeout")
                            } catch (cancelled: CancellationException) {
                                active.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, active.turnId, session.assessmentProvider.providerId, active.operation); protocol.invalidate(); throw cancelled
                            } catch (_: Throwable) {
                                active.abortQuietly(); dependencies.providerDispatches.markLiabilityUncertain(sessionId, active.turnId, session.assessmentProvider.providerId, active.operation)
                                protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue
                            } finally { runCatching { active.upload.close() } }
                            dependencies.providerDispatches.markLiabilityResponded(sessionId, completed.turnId, session.assessmentProvider.providerId, active.operation)
                            try { dependencies.chargeTurn(session, completed.turnId, active.costFen) }
                            catch (_: Throwable) { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                            dependencies.providerDispatches.settleLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, active.operation)
                            val accepted = protocol.commitAssessed(completed.turnId, context, message.durationMs, message.sha256.lowercase(), assessed.evidence, session.assessmentProvider.providerId, assessed.modelVersion, assessed.freeSpeechFluency, assessed.validSpeechMs)
                            if (accepted == null) { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                            sendMessage(accepted); continue
                        }
                        val operation = when (completed.kind) {
                            AudioTurnKind.WEEKLY_READING -> ProviderOperation.WEEKLY_READING
                            AudioTurnKind.WEEKLY_FREE_SPEECH -> ProviderOperation.WEEKLY_FREE_SPEECH
                            else -> { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        }
                        val turnCost = try {
                            dependencies.providerPricing.fixedCostFen(session.assessmentProvider.providerId, operation, session.assessmentProvider.capability())
                        } catch (_: Throwable) {
                            protocol.invalidate(); sendMessage(DialogueError(code="WEEKLY_INVALID", message="SL-E019: Weekly run must restart", turnId=completed.turnId)); continue
                        }
                        if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                            protocol.invalidate(); sendMessage(DialogueError(code="WEEKLY_INVALID", message="SL-E019: Weekly run must restart", turnId=completed.turnId)); continue
                        }
                        if (!dependencies.providerDispatches.beginLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, operation, turnCost)) { protocol.invalidate(); sendMessage(duplicateUnavailable(completed.turnId)); continue }
                        // The first check is intentionally before the financial fence; this
                        // second check closes the clock TOCTOU between it and transport.
                        if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                            dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                            protocol.invalidate(); sendMessage(DialogueError(code="WEEKLY_INVALID", message="SL-E019: Weekly run must restart", turnId=completed.turnId)); continue
                        }
                        var assessment: com.fireprogram.speakloop.server.provider.AssessmentResponse? = null
                        var preDispatchRetryAvailable = true
                        repeat(2) {
                            if (assessment == null && preDispatchRetryAvailable) {
                                val remainingMs = completed.expiresAtEpochMs - dependencies.clock.nowEpochMs()
                                if (remainingMs <= 0L) return@repeat
                                var assessmentBlockEntered = false
                                var knownPreDispatch = false
                                assessment = try {
                                    withTimeoutOrNull(remainingMs) {
                                        assessmentBlockEntered = true
                                        session.assessmentProvider.assess(com.fireprogram.speakloop.server.provider.AssessmentTurnRequest(sessionId, completed.turnId, completed.referenceText, completed.bytes, completed.kind))
                                    }
                                } catch (cancelled: CancellationException) {
                                    dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                                    protocol.invalidate()
                                    throw cancelled
                                } catch (_: ProviderPreDispatchException) {
                                    knownPreDispatch = true
                                    null
                                } catch (_: Throwable) { preDispatchRetryAvailable = false; null
                                }
                                // Only an explicit zero-outbound signal may consume the one retry.
                                if (assessment == null && assessmentBlockEntered && !knownPreDispatch) preDispatchRetryAvailable = false
                            }
                        }
                        val assessed = assessment
                        if (assessed == null) {
                            if (preDispatchRetryAvailable) dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                            else dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                            protocol.invalidate(); sendMessage(DialogueError(code="WEEKLY_INVALID", message="SL-E019: Weekly run must restart", turnId=completed.turnId)); continue
                        }
                        dependencies.providerDispatches.markLiabilityResponded(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                        try { dependencies.chargeTurn(session, completed.turnId, turnCost) }
                        catch (_: Throwable) { protocol.invalidate(); sendMessage(DialogueError(code="WEEKLY_INVALID", message="SL-E019: Weekly run must restart", turnId=completed.turnId)); continue }
                        dependencies.providerDispatches.settleLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, operation)
                        val accepted=protocol.commitAssessed(completed.turnId,context,message.durationMs,message.sha256.lowercase(),assessed.evidence,session.assessmentProvider.providerId,assessed.modelVersion,assessed.freeSpeechFluency,assessed.validSpeechMs)
                        if(accepted == null) { protocol.invalidate(); protocolError("WEEKLY_INVALID", "Weekly run must restart"); continue }
                        sendMessage(accepted)
                        continue
                    }
                    when (val memoryClaim = dependencies.turnResults.claim(sessionId, completed.turnId)) {
                        is TurnClaim.Owner -> Unit
                        is TurnClaim.Existing -> {
                            runCatching { dependencies.turnResults.await(memoryClaim) }.onSuccess { sendMessage(it) }
                                .onFailure { sendMessage(duplicateUnavailable(completed.turnId)) }
                            continue
                        }
                    }
                    if (completed.kind == AudioTurnKind.SCRIPTED &&
                        offeredScriptedReferences[requireNotNull(completed.scriptedRetry).cardId] != completed.referenceText
                    ) {
                        dependencies.turnResults.fail(sessionId, completed.turnId, IllegalStateException("SCRIPTED_CARD_INVALID"))
                        sendMessage(DialogueError(code = "SCRIPTED_CARD_INVALID", message = "The scripted card is no longer available.", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId = completed.turnId))
                        continue
                    }
                    when (val dispatchClaim = dependencies.providerDispatches.claim(sessionId, completed.turnId, completed.kind, completed.scriptedRetry?.cardId)) {
                        ProviderDispatchClaim.Owner -> Unit
                        is ProviderDispatchClaim.Rejected -> { dependencies.turnResults.fail(sessionId, completed.turnId, IllegalStateException(dispatchClaim.code)); sendMessage(DialogueError(code = dispatchClaim.code, message = "Scripted retry is unavailable.", scriptedRetryPolicy = dispatchClaim.policy, turnId = completed.turnId)); continue }
                        else -> { dependencies.turnResults.fail(sessionId, completed.turnId, IllegalStateException("Result unavailable")); sendMessage(duplicateUnavailable(completed.turnId)); continue }
                    }
                    if (completed.kind == AudioTurnKind.SCRIPTED) {
                        val turnCost = try {
                            dependencies.providerPricing.fixedCostFen(session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT, session.assessmentProvider.capability())
                        } catch (t: Throwable) {
                            dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, t)
                            sendMessage(DialogueError(code="PROVIDER_COST_POLICY_UNAVAILABLE", message="The provider is not approved for this operation.", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId=completed.turnId)); continue
                        }
                        if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                            dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, AudioTurnDeadlineExceeded())
                            sendMessage(DialogueError(code="AUDIO_TURN_EXPIRED", message="Audio turn expired", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId=completed.turnId)); continue
                        }
                        if (!dependencies.providerDispatches.beginLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT, turnCost)) { dependencies.turnResults.fail(sessionId, completed.turnId, IllegalStateException("DUPLICATE_LIABILITY")); sendMessage(duplicateUnavailable(completed.turnId)); continue }
                        if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                            dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT)
                            dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, AudioTurnDeadlineExceeded())
                            sendMessage(DialogueError(code="AUDIO_TURN_EXPIRED", message="Audio turn expired", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId=completed.turnId)); continue
                        }
                        val assessment = try { beforeAudioDeadline(completed) { session.assessmentProvider.assess(com.fireprogram.speakloop.server.provider.AssessmentTurnRequest(sessionId, completed.turnId, completed.referenceText, completed.bytes, completed.kind)) } } catch (t: Throwable) {
                            if (t is CancellationException) { dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT); throw t }
                            val retryable = t is ProviderPreDispatchException || (t is AudioTurnDeadlineExceeded && !t.dispatchStarted)
                            dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); if (retryable) dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT) else dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT); dependencies.turnResults.fail(sessionId, completed.turnId, t)
                            sendMessage(DialogueError(code=if(t is AudioTurnDeadlineExceeded) "AUDIO_TURN_EXPIRED" else "ASSESSMENT_FAILED", message=if (retryable) "Assessment failed before dispatch; retry the same turn." else "Assessment result is unavailable.", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId=completed.turnId)); continue
                        }
                        dependencies.providerDispatches.markResponded(sessionId, completed.turnId)
                        dependencies.providerDispatches.markLiabilityResponded(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT)
                        try { dependencies.chargeTurn(session, completed.turnId, turnCost) } catch (t: Throwable) { dependencies.turnResults.fail(sessionId, completed.turnId, t); sendMessage(DialogueError(code="TURN_CHARGE_FAILED",message="The turn result is unavailable.", scriptedRetryPolicy = dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId), turnId=completed.turnId)); continue }
                        dependencies.providerDispatches.markCharged(sessionId, completed.turnId)
                        dependencies.providerDispatches.settleLiability(sessionId, completed.turnId, session.assessmentProvider.providerId, ProviderOperation.SCRIPTED_ASSESSMENT)
                        assessment.transcript?.let { sendMessage(AsrFinal(turnId=completed.turnId,transcript=it)) }
                        val result=dependencies.turnResults.complete(sessionId,completed.turnId){ sequence -> TurnResult(envelope=PracticeEnvelopeV1(type="turn.result",sessionId=sessionId,turnId=completed.turnId,seq=sequence,occurredAtEpochMs=dependencies.clock.nowEpochMs()),feedback=TurnFeedbackV1(assistantReplyEn="",pronunciationEvidence=assessment.evidence,abstainReason=assessment.evidence.abstainReason,providerId=session.assessmentProvider.providerId,modelVersion=assessment.modelVersion,costFen=turnCost),scriptedRetryPolicy=dependencies.providerDispatches.policyForCard(sessionId,requireNotNull(completed.scriptedRetry).cardId,completed.turnId)) }
                        sendMessage(result); continue
                    }
                    val turnCost = try {
                        dependencies.providerPricing.fixedCostFen(session.provider.providerId, ProviderOperation.DIALOGUE, session.provider.capability())
                    } catch (t: Throwable) {
                        dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, t)
                        sendMessage(DialogueError(code = "PROVIDER_COST_POLICY_UNAVAILABLE", message = "The provider is not approved for this operation.", turnId = completed.turnId)); continue
                    }
                    val topic = try { frozenPracticeTopic() } catch (t: Throwable) {
                        dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, t)
                        sendMessage(DialogueError(code = "LOCAL_VALIDATION_FAILED", message = "The practice topic is unavailable.", turnId = completed.turnId)); continue
                    }
                    // A deadline that has already expired is pure local validation: do not
                    // create a liability because no provider invocation can begin.
                    if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                        dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, AudioTurnDeadlineExceeded())
                        sendMessage(DialogueError(code = "AUDIO_TURN_EXPIRED", message = "Audio turn expired", turnId = completed.turnId)); continue
                    }
                    val response = try {
                        if (!dependencies.providerDispatches.beginLiability(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE, turnCost)) { dependencies.turnResults.fail(sessionId, completed.turnId, IllegalStateException("DUPLICATE_LIABILITY")); sendMessage(duplicateUnavailable(completed.turnId)); continue }
                        if (completed.expiresAtEpochMs <= dependencies.clock.nowEpochMs()) {
                            dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                            dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.turnResults.fail(sessionId, completed.turnId, AudioTurnDeadlineExceeded())
                            sendMessage(DialogueError(code = "AUDIO_TURN_EXPIRED", message = "Audio turn expired", turnId = completed.turnId)); continue
                        }
                        beforeAudioDeadline(completed) { session.provider.respond(
                            ProviderTurnRequest(
                                sessionId = sessionId,
                                turnId = completed.turnId,
                                text = "",
                                audioPcm16 = completed.bytes,
                                audioKind = completed.kind,
                                referenceText = completed.referenceText,
                                practiceTopic = topic,
                            )
                        ) }
                    } catch (t: Throwable) {
                        if (t is CancellationException) { dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE); throw t }
                        val retryable = t is ProviderPreDispatchException || (t is AudioTurnDeadlineExceeded && !t.dispatchStarted)
                        dependencies.providerDispatches.markRetryableFailure(sessionId, completed.turnId); if (retryable) dependencies.providerDispatches.releaseLiability(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE) else dependencies.providerDispatches.markLiabilityUncertain(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                        dependencies.turnResults.fail(sessionId, completed.turnId, t)
                        sendMessage(DialogueError(code = "PROVIDER_TURN_FAILED", message = if (retryable) "The provider turn failed before dispatch; retry the same turn." else "The provider turn result is unavailable.", scriptedRetryPolicy = if(completed.kind==AudioTurnKind.SCRIPTED) dependencies.providerDispatches.policyForCard(sessionId,requireNotNull(completed.scriptedRetry).cardId,completed.turnId) else null, turnId = completed.turnId)); continue
                    }
                    dependencies.providerDispatches.markResponded(sessionId, completed.turnId)
                    dependencies.providerDispatches.markLiabilityResponded(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                    try { dependencies.chargeTurn(session, completed.turnId, turnCost) }
                    catch (t: Throwable) { dependencies.turnResults.fail(sessionId, completed.turnId, t); sendMessage(DialogueError(code = "TURN_CHARGE_FAILED", message = "The turn result is unavailable.", scriptedRetryPolicy = if(completed.kind==AudioTurnKind.SCRIPTED) dependencies.providerDispatches.policyForCard(sessionId,requireNotNull(completed.scriptedRetry).cardId,completed.turnId) else null, turnId = completed.turnId)); continue }
                    dependencies.providerDispatches.markCharged(sessionId, completed.turnId)
                    dependencies.providerDispatches.settleLiability(sessionId, completed.turnId, session.provider.providerId, ProviderOperation.DIALOGUE)
                    sendMessage(AsrFinal(turnId = completed.turnId, transcript = response.transcript))
                    // Audio and text turns have the same reply stream.  Fake PCM is silence
                    // and is deliberately never presented as a pronunciation exemplar.
                    sendMessage(AssistantTextDelta(turnId = completed.turnId, delta = response.assistantText, final = true))
                    sendMessage(AssistantAudioChunk(turnId = completed.turnId,
                        pcmBase64 = Base64.getEncoder().encodeToString(response.pcmBytes),
                        sampleRateHz = response.sampleRateHz, final = true))
                    val retryPolicy = when (completed.kind) {
                        AudioTurnKind.CONVERSATION -> dependencies.providerDispatches.policyForChargedCard(sessionId, completed.turnId)
                        AudioTurnKind.SCRIPTED -> dependencies.providerDispatches.policyForCard(sessionId, requireNotNull(completed.scriptedRetry).cardId, completed.turnId)
                        else -> null
                    }
                    val result = dependencies.turnResults.complete(sessionId, completed.turnId) { sequence ->
                        TurnResult(envelope = PracticeEnvelopeV1(type = "turn.result", sessionId = sessionId, turnId = completed.turnId, seq = sequence, occurredAtEpochMs = dependencies.clock.nowEpochMs()),
                            feedback = TurnFeedbackV1(assistantReplyEn = response.assistantText,
                                pronunciationEvidence = PronunciationEvidenceV1(status = PronunciationEvidenceStatus.ABSTAINED, providerId = session.provider.providerId, abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT"),
                                abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT", providerId = session.provider.providerId, modelVersion = "deterministic-v1", costFen = turnCost,
                                suggestedPractice = if (completed.kind == AudioTurnKind.CONVERSATION) ScriptedPracticeV1("I enjoy visiting the park", instructionZh = "跟读这一句，注意美式重音。") else null),
                            weeklyAssessment = null, scriptedRetryPolicy = retryPolicy)
                    }
                    if (completed.kind == AudioTurnKind.CONVERSATION) {
                        result.feedback.suggestedPractice?.referenceText?.let { offeredScriptedReferences[completed.turnId] = it }
                    }
                    sendMessage(result)
                    } finally { completed.close() }
                }

                is AckTurnResults -> {
                    dependencies.turnResults.acknowledge(sessionId, message.upToSequence)
                    sendMessage(TurnResultsAcknowledged(upToSequence = message.upToSequence))
                }

                is ReplayTurnResults -> replay(dependencies, sessionId, message.afterSequence)
                is InterruptTurn -> { abandonStreaming(); if (invalidateWeeklyAndClear()) sendMessage(DialogueError(code="WEEKLY_INVALID",message="Weekly run must restart")) else { audio.clear(); sendMessage(TurnInterrupted(turnId = message.turnId)) } }
                is CompleteWeeklyAssessment -> {
                    val evaluation = session.weeklyProtocol?.evaluation() ?: WeeklyAssessmentEvaluation(status=WeeklyAssessmentStatus.ABSTAINED)
                    val completion = if (session.purpose == SessionPurpose.WEEKLY) session.weeklyProtocol?.complete(message.runId, evaluation) else null
                    when (completion) {
                        is WeeklyProtocolState.Completion.First, is WeeklyProtocolState.Completion.Replay -> sendMessage(WeeklyAssessmentResult(runId=message.runId,evaluation=when(completion) { is WeeklyProtocolState.Completion.First -> completion.evaluation; is WeeklyProtocolState.Completion.Replay -> completion.evaluation }))
                        else -> protocolError("WEEKLY_INCOMPLETE", "Weekly run must restart")
                    }
                }
            }
        } } finally { abandonStreaming(); audio.clear(); session.weeklyProtocol?.detach() }
    }
}

private const val MAX_BINARY_FRAME_BYTES = 32 * 1024

/** Shared by both dialogue and assessment dispatch: cancellation is terminal, never retryable. */
internal suspend fun <T> dispatchBeforeAudioDeadline(expiresAtEpochMs: Long, nowEpochMs: Long, block: suspend () -> T): T {
    val remainingMs = expiresAtEpochMs - nowEpochMs
    if (remainingMs <= 0L) throw AudioTurnDeadlineExceeded(dispatchStarted = false)
    // withTimeoutOrNull only converts this child deadline to a value; cancellation of
    // the parent websocket coroutine still propagates unchanged and cannot be retried.
    var dispatchStarted = false
    return withTimeoutOrNull(remainingMs) { dispatchStarted = true; block() }
        ?: throw AudioTurnDeadlineExceeded(dispatchStarted)
}
internal class AudioTurnDeadlineExceeded(val dispatchStarted: Boolean = false) : RuntimeException("audio turn deadline exceeded")

private fun duplicateUnavailable(turnId: String) = DialogueError(
    code = "DUPLICATE_RESULT_UNAVAILABLE",
    message = "A prior result for this turn is no longer recoverable.",
    turnId = turnId,
)

private suspend fun DefaultWebSocketServerSession.replay(
    dependencies: AppDependencies,
    sessionId: String,
    afterSequence: Long,
) {
    when (val outcome = dependencies.turnResults.replay(sessionId, afterSequence)) {
        is ReplayOutcome.Available -> {
            outcome.results.forEach { sendMessage(it) }
            sendMessage(TurnResultReplayCompleted(afterSequence = afterSequence, count = outcome.results.size))
        }
        is ReplayOutcome.Unavailable -> sendMessage(ResumeUnavailable(reason = outcome.reason, lastAckedSequence = outcome.lastAckedSequence))
    }
}

private suspend fun DefaultWebSocketServerSession.sendMessage(message: ServerDialogueMessage) {
    send(Frame.Text(ContractJson.encodeToString<ServerDialogueMessage>(message)))
}
