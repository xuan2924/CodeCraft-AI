package ai.codecraft.exercise;

import ai.codecraft.common.OriginPolicy;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final TerminalWsHandler terminalWsHandler;
    private final TerminalHandshakeInterceptor handshakeInterceptor;
    private final OriginPolicy originPolicy;

    public WebSocketConfig(
        TerminalWsHandler terminalWsHandler,
        TerminalHandshakeInterceptor handshakeInterceptor,
        OriginPolicy originPolicy
    ) {
        this.terminalWsHandler = terminalWsHandler;
        this.handshakeInterceptor = handshakeInterceptor;
        this.originPolicy = originPolicy;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(terminalWsHandler, "/api/exercises/{id}/terminal")
            .addInterceptors(handshakeInterceptor)
            .setAllowedOrigins(originPolicy.allowedOrigins().toArray(String[]::new));
    }
}
