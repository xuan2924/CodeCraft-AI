package ai.codecraft.exercise;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final TerminalWsHandler terminalWsHandler;

    public WebSocketConfig(TerminalWsHandler terminalWsHandler) {
        this.terminalWsHandler = terminalWsHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(terminalWsHandler, "/api/exercises/{id}/terminal")
            .setAllowedOriginPatterns("http://localhost:*", "http://127.0.0.1:*", "https://*");
    }
}
