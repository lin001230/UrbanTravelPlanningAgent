package cn.szu.urbantravelplanningagent.configuration;

import cn.szu.urbantravelplanningagent.websocket.SpeechWebSocketHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class SpeechWebSocketConfig implements WebSocketConfigurer {

    public static final String ENDPOINT = "/speech/stream";

    private final SpeechWebSocketHandler speechWebSocketHandler;
    private final String[] allowedOrigins;

    public SpeechWebSocketConfig(SpeechWebSocketHandler speechWebSocketHandler,
                                 @Value("${app.speech.allowed-origins:}") String[] allowedOrigins) {
        this.speechWebSocketHandler = speechWebSocketHandler;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(speechWebSocketHandler, ENDPOINT).setAllowedOrigins(allowedOrigins);
    }
}
