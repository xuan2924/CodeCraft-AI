package ai.codecraft.redis;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class RedisPubSubConfig {
    private static final Logger LOG = LoggerFactory.getLogger(RedisPubSubConfig.class);

    @Bean
    public RedisMessageListenerContainer redisListenerContainer(
        RedisConnectionFactory factory,
        SseHub sseHub,
        ControlBus controlBus
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(
            (Message msg, byte[] pattern) -> route(msg, sseHub, controlBus),
            java.util.List.of(
                new PatternTopic(RedisStateService.SSE_CHANNEL_PREFIX + "*"),
                new PatternTopic(RedisStateService.CMD_CHANNEL_PREFIX + "*")
            )
        );
        return container;
    }

    private void route(Message msg, SseHub sseHub, ControlBus controlBus) {
        String channel = new String(msg.getChannel(), StandardCharsets.UTF_8);
        String body = new String(msg.getBody(), StandardCharsets.UTF_8);
        try {
            if (channel.startsWith(RedisStateService.SSE_CHANNEL_PREFIX)) {
                UUID id = UUID.fromString(channel.substring(RedisStateService.SSE_CHANNEL_PREFIX.length()));
                sseHub.deliverLocal(id, body);
            } else if (channel.startsWith(RedisStateService.CMD_CHANNEL_PREFIX)) {
                UUID id = UUID.fromString(channel.substring(RedisStateService.CMD_CHANNEL_PREFIX.length()));
                controlBus.deliverLocal(id, body);
            }
        } catch (Exception ex) {
            LOG.debug("Ignoring malformed pubsub channel {}: {}", channel, ex.getMessage());
        }
    }
}
