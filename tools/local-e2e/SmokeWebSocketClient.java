package com.fireprogram.speakloop.locale2e;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Dependency-free JDK 17 client used only by scripts/local-e2e.ps1. */
public final class SmokeWebSocketClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    public static void main(String[] args) throws Exception {
        String base = required("LOCAL_E2E_BASE_URL");
        String token = required("LOCAL_E2E_TOKEN");
        String sessionId = required("LOCAL_E2E_SESSION_ID");
        String wsPath = required("LOCAL_E2E_WS_PATH");
        byte[] sentinel = Base64.getDecoder().decode(required("LOCAL_E2E_PCM_BASE64"));
        if (sentinel.length != 3200) throw new IllegalArgumentException("Smoke PCM must be exactly 3200 bytes");

        URI uri = URI.create(base.replaceFirst("^http", "ws") + wsPath);
        QueueListener listener = new QueueListener();
        WebSocket socket = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()
            .newWebSocketBuilder().connectTimeout(TIMEOUT)
            .header("Authorization", "Bearer " + token).buildAsync(uri, listener).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        expect(listener, "session.ready", null);
        sendText(socket, "{\"type\":\"client.hello\",\"sessionId\":\"" + json(sessionId) + "\",\"lastAckedSequence\":0}");
        expect(listener, "turn.result.replay.completed", null);

        String sha = hex(MessageDigest.getInstance("SHA-256").digest(sentinel));
        String conversationTurnId = "smoke-audio-turn";
        long conversationSeq = completeTurn(socket, listener, sentinel, sha, conversationTurnId,
            "{\"type\":\"audio.turn.start\",\"turnId\":\"" + conversationTurnId + "\",\"kind\":\"CONVERSATION\",\"codec\":\"PCM_S16LE\",\"sampleRateHz\":16000,\"channels\":1,\"captureGeneration\":1}", true);
        if (conversationSeq != 1) throw new IllegalStateException("conversation turn sequence was not exactly 1");
        String conversationResult = lastResult;
        requireContains(conversationResult, "\"turnId\":\"" + conversationTurnId + "\"", "conversation turn id");
        requireContains(conversationResult, "I enjoy visiting the park", "conversation scripted reference");
        requireContains(conversationResult, "\"cardId\":\"" + conversationTurnId + "\"", "conversation scripted card id");
        sendText(socket, "{\"type\":\"turn.ack\",\"upToSequence\":" + conversationSeq + "}");
        assertAcknowledgedSequence(expect(listener, "turn.result.acknowledged", null), 1);

        String scriptedTurnId = "smoke-scripted-turn";
        long scriptedSeq = completeTurn(socket, listener, sentinel, sha, scriptedTurnId,
            "{\"type\":\"audio.turn.start\",\"turnId\":\"" + scriptedTurnId + "\",\"kind\":\"SCRIPTED\",\"referenceText\":\"I enjoy visiting the park\",\"scriptedRetry\":{\"cardId\":\"" + conversationTurnId + "\"},\"codec\":\"PCM_S16LE\",\"sampleRateHz\":16000,\"channels\":1,\"captureGeneration\":1}", false);
        String scriptedResult = lastResult;
        requireContains(scriptedResult, "\"turnId\":\"" + scriptedTurnId + "\"", "scripted turn id");
        requireContains(scriptedResult, "\"cardId\":\"" + conversationTurnId + "\"", "scripted source card id");
        if (longField(scriptedResult, "attemptNumber") != 1 || longField(scriptedResult, "used") != 1) {
            throw new IllegalStateException("scripted retry policy did not record first attempt");
        }
        if (scriptedSeq != 2) throw new IllegalStateException("scripted turn sequence was not exactly 2");
        sendText(socket, "{\"type\":\"turn.ack\",\"upToSequence\":" + scriptedSeq + "}");
        assertAcknowledgedSequence(expect(listener, "turn.result.acknowledged", null), 2);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "smoke complete").get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        System.out.println("WS_SMOKE_PASS conversationSequence=" + conversationSeq + " scriptedSequence=" + scriptedSeq);
    }

    private static String lastResult;

    private static long completeTurn(WebSocket socket, QueueListener listener, byte[] pcm, String sha, String turnId, String start, boolean expectAssistant) throws Exception {
        sendText(socket, start);
        String ready = expect(listener, "audio.turn.ready", null);
        requireContains(ready, "\"turnId\":\"" + turnId + "\"", "ready turn id");
        if (longField(ready, "captureGeneration") != 1) throw new IllegalStateException("ready generation mismatch");
        long lease = longField(ready, "captureLeaseMs");
        if (lease < 1 || lease > 20_000) throw new IllegalStateException("ready capture lease out of range");
        socket.sendBinary(ByteBuffer.wrap(pcm), true).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        sendText(socket, "{\"type\":\"audio.turn.commit\",\"turnId\":\"" + turnId + "\",\"sha256\":\"" + sha + "\",\"durationMs\":100}");
        if (expectAssistant) {
            expect(listener, "asr.final", null);
            expect(listener, "assistant.text.delta", null);
            expect(listener, "assistant.audio.chunk", null);
        }
        lastResult = expect(listener, "turn.result", "ABSTAINED");
        long sequence = longField(lastResult, "seq");
        if (sequence <= 0) throw new IllegalStateException("turn.result sequence was not positive");
        return sequence;
    }

    private static void sendText(WebSocket socket, String value) throws Exception {
        socket.sendText(value, true).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private static String expect(QueueListener listener, String type, String requiredText) throws Exception {
        String message = listener.messages.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        if (message == null) throw new IllegalStateException("Timed out waiting for " + type);
        if (message.contains("\"type\":\"server.error\"")) throw new IllegalStateException("Server returned server.error");
        if (!message.contains("\"type\":\"" + type + "\"")) throw new IllegalStateException("Expected " + type + " but received a different message type");
        if (requiredText != null && !message.contains(requiredText)) throw new IllegalStateException(type + " lacked expected evidence");
        return message;
    }

    private static long longField(String json, String field) {
        Matcher match = Pattern.compile("\\\"" + Pattern.quote(field) + "\\\"\\s*:\\s*(\\d+)").matcher(json);
        if (!match.find()) throw new IllegalStateException("Missing numeric " + field);
        return Long.parseLong(match.group(1));
    }

    private static void requireContains(String json, String expected, String evidence) {
        if (!json.contains(expected)) throw new IllegalStateException("turn.result lacked " + evidence);
    }

    private static void assertAcknowledgedSequence(String json, long expected) {
        if (longField(json, "upToSequence") != expected) {
            throw new IllegalStateException("turn.result.acknowledged did not echo upToSequence=" + expected);
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + key);
        return value;
    }

    private static String json(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\""); }
    private static String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) builder.append(String.format("%02x", value));
        return builder.toString();
    }

    private static final class QueueListener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder text = new StringBuilder();
        @Override public void onOpen(WebSocket socket) { socket.request(1); }
        @Override public CompletableFuture<?> onText(WebSocket socket, CharSequence data, boolean last) {
            text.append(data);
            if (last) { messages.add(text.toString()); text.setLength(0); }
            socket.request(1);
            return CompletableFuture.completedFuture(null);
        }
        @Override public void onError(WebSocket socket, Throwable error) { messages.add("{\"type\":\"server.error\"}"); }
    }
}
