package ai.codecraft.redis;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class RedisPubSubConfig {
    private static final Logger LOG = LoggerFactory.getLogger(RedisPubSubConfig.class);
    static final int LISTENER_THREADS = 2;
    static final int LISTENER_QUEUE_CAPACITY = 1024;

    @Bean
    public ThreadPoolTaskExecutor redisPubSubExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(LISTENER_THREADS);
        executor.setMaxPoolSize(LISTENER_THREADS);
        executor.setQueueCapacity(LISTENER_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("redis-pubsub-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        // Bounded queue plus abort: a saturated listener drops the dispatch instead of growing
        // memory without limit. SSE clients reconcile from the authoritative snapshot on reconnect.
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        return executor;
    }

    @Bean
    public RedisMessageListenerContainer redisListenerContainer(
        RedisConnectionFactory factory,
        SseHub sseHub,
        ControlBus controlBus,
        ThreadPoolTaskExecutor redisPubSubExecutor
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.setTaskExecutor(redisPubSubExecutor);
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
