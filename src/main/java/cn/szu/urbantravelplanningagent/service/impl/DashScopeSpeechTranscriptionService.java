package cn.szu.urbantravelplanningagent.service.impl;

import cn.szu.urbantravelplanningagent.service.SpeechTranscriptionService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

@Service
@Slf4j
public class DashScopeSpeechTranscriptionService implements SpeechTranscriptionService {

    private static final String MODEL = "qwen-audio-3.1-asr-flash-message";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_QUEUED_AUDIO_BYTES = 256 * 1024;
    private static final int MAX_EVENT_CHARS = 128 * 1024;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String websocketUrl;

    public DashScopeSpeechTranscriptionService(ObjectMapper objectMapper,
                                               @Value("${app.speech.dashscope-api-key:}") String apiKey,
                                               @Value("${app.speech.dashscope-websocket-url:}") String websocketUrl) {
        this.objectMapper = objectMapper;
        this.apiKey = apiKey.trim();
        this.websocketUrl = websocketUrl.trim();
    }

    @Override
    public Session open(AudioFormat format, Listener listener) {
        if (apiKey.isEmpty() || websocketUrl.isEmpty()) {
            throw new IllegalStateException("DashScope 语音识别尚未配置");
        }
        if (!PCM_16K_MONO.equals(format)) {
            throw new IllegalArgumentException("仅支持 16 kHz 单声道 PCM");
        }

        var session = new DashScopeSession(format, listener);
        client.newWebSocketBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .buildAsync(URI.create(websocketUrl), session)
                .whenComplete((socket, error) -> {
                    if (error != null) {
                        session.fail(error);
                    }
                });
        return session;
    }

    @PreDestroy
    void shutdown() {
        client.shutdownNow();
    }

    private final class DashScopeSession implements Session, WebSocket.Listener {
        private final String taskId = UUID.randomUUID().toString();
        private final AudioFormat format;
        private final Listener listener;
        private final AtomicBoolean ended = new AtomicBoolean();
        private final Object writeLock = new Object();
        private final StringBuilder incoming = new StringBuilder();
        private volatile WebSocket socket;
        private CompletableFuture<WebSocket> pendingWrite;
        private int queuedAudioBytes;
        private boolean started;
        private int lastFinalSentence;

        private DashScopeSession(AudioFormat format, Listener listener) {
            this.format = format;
            this.listener = listener;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            if (ended.get()) {
                webSocket.abort();
                return;
            }
            synchronized (writeLock) {
                pendingWrite = CompletableFuture.completedFuture(webSocket);
            }
            try {
                String runTask = taskMessage("run-task", Map.of(
                        "task_group", "audio",
                        "task", "asr",
                        "function", "recognition",
                        "model", MODEL,
                        "parameters", Map.of("format", "pcm", "sample_rate", format.sampleRate(),
                                "intermediate_result_enabled", true, "vad_model", "near_meeting_16k"),
                        "input", Map.of()));
                send(ws -> ws.sendText(runTask, true), 0);
                webSocket.request(1);
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        @Override
        public void acceptAudio(ByteBuffer pcm) {
            // WebSocket 发送是异步的，复制当前帧以免后续读取已被容器复用的缓冲区。
            ByteBuffer audio = ByteBuffer.allocate(pcm.remaining()).put(pcm.duplicate()).flip();
            send(ws -> ws.sendBinary(audio, true), audio.remaining());
        }

        @Override
        public void finish() {
            String finishTask = taskMessage("finish-task", Map.of("input", Map.of()));
            send(ws -> ws.sendText(finishTask, true), 0);
        }

        private String taskMessage(String action, Map<String, Object> payload) {
            try {
                return objectMapper.writeValueAsString(Map.of(
                        "header", Map.of("action", action, "task_id", taskId, "streaming", "duplex"),
                        "payload", payload));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("无法生成千问语音任务消息", error);
            }
        }

        private void send(Function<WebSocket, CompletableFuture<WebSocket>> action, int audioBytes) {
            CompletableFuture<WebSocket> write;
            synchronized (writeLock) {
                if (ended.get()) {
                    return;
                }
                if (queuedAudioBytes + audioBytes > MAX_QUEUED_AUDIO_BYTES) {
                    throw new IllegalStateException("语音发送队列已满");
                }
                queuedAudioBytes += audioBytes;
                // JDK WebSocket 只允许一个未完成的文本或二进制发送。
                write = pendingWrite.thenCompose(ws -> ended.get()
                        ? CompletableFuture.failedFuture(new IOException("语音会话已关闭")) : action.apply(ws));
                pendingWrite = write;
            }
            write.whenComplete((ws, error) -> {
                synchronized (writeLock) {
                    queuedAudioBytes -= audioBytes;
                }
                if (error != null) {
                    fail(error);
                }
            });
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            try {
                if (!ended.get()) {
                    if (incoming.length() + data.length() > MAX_EVENT_CHARS) {
                        throw new IOException("千问语音事件过长");
                    }
                    incoming.append(data);
                    if (last) {
                        JsonNode event = objectMapper.readTree(incoming.toString());
                        incoming.setLength(0);
                        handleEvent(event);
                    }
                }
            } catch (IOException | RuntimeException error) {
                fail(error);
            }
            if (!webSocket.isInputClosed()) {
                webSocket.request(1);
            }
            return null;
        }

        private void handleEvent(JsonNode event) throws IOException {
            JsonNode header = event.path("header");
            if (!taskId.equals(header.path("task_id").asText())) {
                throw new IOException("千问语音事件的任务 ID 不匹配");
            }
            switch (header.path("event").asText()) {
                case "task-started" -> {
                    if (!started) {
                        started = true;
                        listener.onReady();
                    }
                }
                case "result-generated" -> handleSentence(event.path("payload").path("output").path("sentence"));
                case "task-finished" -> complete();
                case "task-failed" -> {
                    log.warn("千问语音识别任务失败，任务 ID={}，错误码={}", taskId, header.path("error_code").asText());
                    fail(new IOException("千问语音识别任务失败"));
                }
                default -> {
                    // 其他事件不改变转写状态。
                }
            }
        }

        private void handleSentence(JsonNode sentence) {
            int sentenceId = sentence.path("sentence_id").asInt();
            if (sentence.path("heartbeat").asBoolean() || sentenceId <= lastFinalSentence) {
                return;
            }
            String text = sentence.path("text").asText("");
            if (sentence.path("sentence_end").asBoolean()) {
                lastFinalSentence = sentenceId;
                listener.onFinal(text);
            } else {
                listener.onPartial(text);
            }
        }

        private void complete() {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "")
                    .orTimeout(2, TimeUnit.SECONDS)
                    .exceptionally(error -> {
                        socket.abort();
                        return null;
                    });
            listener.onDone();
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            fail(new IOException("千问语音连接已关闭，状态码 " + statusCode));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            fail(error);
        }

        private void fail(Throwable error) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            abortSocket();
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            if (cause instanceof WebSocketHandshakeException handshakeError) {
                log.warn("千问语音连接握手失败，HTTP 状态码={}", handshakeError.getResponse().statusCode());
            } else {
                log.debug("千问语音连接异常，任务 ID={}，异常类型={}", taskId, cause.getClass().getSimpleName());
            }
            listener.onError(error);
        }

        @Override
        public void close() {
            if (ended.compareAndSet(false, true)) {
                abortSocket();
            }
        }

        private void abortSocket() {
            WebSocket current = socket;
            if (current != null) {
                current.abort();
            }
        }
    }
}
