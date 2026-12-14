package cn.szu.urbantravelplanningagent.websocket;

import cn.szu.urbantravelplanningagent.service.JwtService;
import cn.szu.urbantravelplanningagent.service.SpeechTranscriptionService;
import cn.szu.urbantravelplanningagent.service.SpeechTranscriptionService.AudioFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.IOException;

@Component
@Slf4j
public class SpeechWebSocketHandler extends AbstractWebSocketHandler {

    private static final String CONNECTION_ATTRIBUTE = SpeechWebSocketHandler.class.getName();
    private static final int MAX_TEXT_BYTES = 8 * 1024;
    private static final int MAX_FRAME_BYTES = 16 * 1024;
    private static final int MAX_AUDIO_BYTES = 65 * SpeechTranscriptionService.PCM_16K_MONO.sampleRate() * Short.BYTES;
    private static final long IDLE_TIMEOUT_MILLIS = 15_000;

    private final JwtService jwtService;
    private final SpeechTranscriptionService transcriptionService;
    private final ObjectMapper objectMapper;

    public SpeechWebSocketHandler(JwtService jwtService, SpeechTranscriptionService transcriptionService,
                                  ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.transcriptionService = transcriptionService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(MAX_TEXT_BYTES);
        session.setBinaryMessageSizeLimit(MAX_FRAME_BYTES);
        if (session instanceof NativeWebSocketSession nativeSession) {
            jakarta.websocket.Session containerSession = nativeSession.getNativeSession(jakarta.websocket.Session.class);
            if (containerSession != null) {
                containerSession.setMaxIdleTimeout(IDLE_TIMEOUT_MILLIS);
            }
        }
        session.getAttributes().put(CONNECTION_ATTRIBUTE, new Connection(session));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        connection(session).handleCommand(message.getPayload());
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        connection(session).handleAudio(message);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable error) throws IOException {
        var connection = connection(session);
        if (connection != null) {
            connection.end(CloseStatus.SERVER_ERROR, null, null);
        } else if (session.isOpen()) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        var connection = connection(session);
        if (connection != null) {
            connection.closeUpstream();
        }
    }

    private Connection connection(WebSocketSession session) {
        return (Connection) session.getAttributes().get(CONNECTION_ATTRIBUTE);
    }

    private enum Phase { AWAITING_START, CONNECTING, RECORDING, FINISHING, CLOSED }

    /** 一条连接对应一段录音。同一连接的浏览器指令、上游回调和下行发送串行处理。 */
    private final class Connection implements SpeechTranscriptionService.Listener {
        private final WebSocketSession browser;
        private Phase phase = Phase.AWAITING_START;
        private SpeechTranscriptionService.Session upstream;
        private int audioBytes;

        private Connection(WebSocketSession browser) {
            this.browser = browser;
        }

        private synchronized void handleCommand(String body) {
            if (phase == Phase.CLOSED) {
                return;
            }
            JsonNode command;
            try {
                command = objectMapper.readTree(body);
            } catch (IOException error) {
                reject("INVALID_COMMAND");
                return;
            }
            if (command == null || !command.isObject()) {
                reject("INVALID_COMMAND");
                return;
            }
            switch (command.path("type").asText()) {
                case "start" -> start(command);
                case "stop" -> finish();
                default -> reject("INVALID_COMMAND");
            }
        }

        private void start(JsonNode command) {
            if (phase != Phase.AWAITING_START) {
                reject("INVALID_COMMAND");
                return;
            }
            if (jwtService.parseToken(command.path("token").asText()) == null) {
                reject("UNAUTHORIZED");
                return;
            }
            var format = new AudioFormat(command.path("encoding").asText(), command.path("sampleRate").asInt(),
                    command.path("channels").asInt());
            if (!SpeechTranscriptionService.PCM_16K_MONO.equals(format)) {
                reject("UNSUPPORTED_AUDIO_FORMAT");
                return;
            }
            phase = Phase.CONNECTING;
            try {
                var opened = transcriptionService.open(format, this);
                if (phase == Phase.CLOSED) {
                    opened.close();
                } else {
                    upstream = opened;
                }
            } catch (RuntimeException error) {
                onError(error);
            }
        }

        private synchronized void handleAudio(BinaryMessage message) {
            if (phase == Phase.CLOSED) {
                return;
            }
            int length = message.getPayloadLength();
            if (phase != Phase.RECORDING || length == 0 || length % Short.BYTES != 0) {
                reject("INVALID_AUDIO_FRAME");
                return;
            }
            if (audioBytes + length > MAX_AUDIO_BYTES) {
                reject("AUDIO_LIMIT_EXCEEDED");
                return;
            }
            audioBytes += length;
            try {
                upstream.acceptAudio(message.getPayload());
            } catch (RuntimeException error) {
                onError(error);
            }
        }

        private void finish() {
            if (phase != Phase.RECORDING) {
                reject("INVALID_COMMAND");
                return;
            }
            phase = Phase.FINISHING;
            try {
                upstream.finish();
            } catch (RuntimeException error) {
                onError(error);
            }
        }

        @Override
        public synchronized void onReady() {
            if (phase == Phase.CONNECTING) {
                phase = Phase.RECORDING;
                publish("ready", null);
            }
        }

        @Override
        public synchronized void onPartial(String text) {
            if (phase == Phase.RECORDING || phase == Phase.FINISHING) {
                publish("partial", text);
            }
        }

        @Override
        public synchronized void onFinal(String text) {
            if (phase == Phase.RECORDING || phase == Phase.FINISHING) {
                publish("final", text);
            }
        }

        @Override
        public synchronized void onDone() {
            if (phase == Phase.FINISHING) {
                end(CloseStatus.NORMAL, "done", null);
            } else if (phase != Phase.CLOSED) {
                end(CloseStatus.SERVER_ERROR, "error", "SPEECH_UNAVAILABLE");
            }
        }

        @Override
        public synchronized void onError(Throwable error) {
            if (phase != Phase.CLOSED) {
                log.debug("语音转写会话结束，异常类型={}", error.getClass().getSimpleName());
                end(CloseStatus.SERVER_ERROR, "error", "SPEECH_UNAVAILABLE");
            }
        }

        private void reject(String code) {
            end(CloseStatus.POLICY_VIOLATION, "error", code);
        }

        private void publish(String type, String text) {
            try {
                send(type, text, null);
            } catch (IOException error) {
                end(CloseStatus.SERVER_ERROR, null, null);
            }
        }

        private void send(String type, String text, String code) throws IOException {
            var event = objectMapper.createObjectNode().put("type", type);
            if (text != null) {
                event.put("text", text);
            }
            if (code != null) {
                event.put("code", code);
            }
            browser.sendMessage(new TextMessage(objectMapper.writeValueAsString(event)));
        }

        private synchronized void end(CloseStatus status, String event, String code) {
            if (phase == Phase.CLOSED) {
                return;
            }
            closeUpstream();
            try {
                if (browser.isOpen()) {
                    try {
                        if (event != null) {
                            send(event, null, code);
                        }
                    } finally {
                        browser.close(status);
                    }
                }
            } catch (IOException error) {
                log.debug("关闭语音 WebSocket 连接时发生 I/O 异常");
            }
        }

        private synchronized void closeUpstream() {
            phase = Phase.CLOSED;
            if (upstream != null) {
                upstream.close();
                upstream = null;
            }
        }
    }
}
