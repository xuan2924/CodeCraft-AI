package ai.codecraft.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.ThreadPoolExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class RedisPubSubConfigTest {
    @Test
    void listenerContainerUsesAnExplicitBoundedExecutorWithAbortPolicy() {
        ThreadPoolTaskExecutor executor = new RedisPubSubConfig().redisPubSubExecutor();
        executor.initialize();
        try {
            ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
            assertThat(pool.getCorePoolSize()).isEqualTo(RedisPubSubConfig.LISTENER_THREADS);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(RedisPubSubConfig.LISTENER_THREADS);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(RedisPubSubConfig.LISTENER_QUEUE_CAPACITY);
            assertThat(pool.getRejectedExecutionHandler())
                .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            executor.shutdown();
        }
    }
}
