package ai.codecraft.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Verifies the local SSE hub bounds, the atomic register/remove bookkeeping and the
 * bounded write path that keeps Redis Pub/Sub listener threads away from slow browsers.
 */
class SseHubBoundsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration AWAIT = Duration.ofSeconds(3);

    @Test
    void rejectsRegistrationsBeyondThePerExerciseCap() {
        SseHub hub = new SseHub(mock(RedisStateService.class), MAPPER, 2, 10, 16);
        try {
            UUID exerciseId = UUID.randomUUID();
            hub.register(exerciseId);
            hub.register(exerciseId);

            assertThatThrownBy(() -> hub.register(exerciseId))
                .isInstanceOfSatisfying(BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        } finally {
            hub.shutdown();
        }
    }

    @Test
    void rejectsRegistrationsBeyondTheGlobalCapAcrossExercises() {
        SseHub hub = new SseHub(mock(RedisStateService.class), MAPPER, 2, 3, 16);
        try {
            hub.register(UUID.randomUUID());
            hub.register(UUID.randomUUID());
            hub.register(UUID.randomUUID());

            assertThatThrownBy(() -> hub.register(UUID.randomUUID()))
                .isInstanceOfSatisfying(BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        } finally {
            hub.shutdown();
        }
    }

    @Test
    void concurrentRegistrationsForOneExerciseNeverExceedTheCap() throws Exception {
        SseHub hub = new SseHub(mock(RedisStateService.class), MAPPER, 2, 100, 64);
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            UUID exerciseId = UUID.randomUUID();
            CountDownLatch ready = new CountDownLatch(8);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(3, TimeUnit.SECONDS);
                    try {
                        hub.register(exerciseId);
                        return "OK";
                    } catch (BusinessException ex) {
                        return ex.errorCode().code();
                    }
                }));
            }
            assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int accepted = 0;
            int rejected = 0;
            for (Future<String> result : results) {
                String outcome = result.get(5, TimeUnit.SECONDS);
                if ("OK".equals(outcome)) {
                    accepted++;
                } else if ("RATE_LIMITED".equals(outcome)) {
                    rejected++;
                }
            }
            assertThat(accepted).isEqualTo(2);
            assertThat(rejected).isEqualTo(6);
        } finally {
            callers.shutdownNow();
            hub.shutdown();
        }
    }

    @Test
    void concurrentRegistrationsAcrossExercisesNeverExceedTheGlobalCap() throws Exception {
        SseHub hub = new SseHub(mock(RedisStateService.class), MAPPER, 10, 5, 64);
        ExecutorService callers = Executors.newFixedThreadPool(20);
        try {
            CountDownLatch ready = new CountDownLatch(20);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                results.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(3, TimeUnit.SECONDS);
                    try {
                        hub.register(UUID.randomUUID());
                        return "OK";
                    } catch (BusinessException ex) {
                        return ex.errorCode().code();
                    }
                }));
            }
            assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int accepted = 0;
            int rejected = 0;
            for (Future<String> result : results) {
                String outcome = result.get(5, TimeUnit.SECONDS);
                if ("OK".equals(outcome)) {
                    accepted++;
                } else if ("RATE_LIMITED".equals(outcome)) {
                    rejected++;
                }
            }
            assertThat(accepted).isEqualTo(5);
            assertThat(rejected).isEqualTo(15);
        } finally {
            callers.shutdownNow();
            hub.shutdown();
        }
    }

    @Test
    void aFailedWriteReclaimsTheConnectionSlot() throws Exception {
        LatchedEmitter emitter = new LatchedEmitter();
        SseHub hub = new TestHub(() -> emitter, 1, 1, 16);
        try {
            UUID exerciseId = UUID.randomUUID();
            hub.register(exerciseId);
            assertThat(emitter.firstSend.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> hub.register(exerciseId)).isInstanceOf(BusinessException.class);

            // The queued write to the completed emitter fails and must release the slot.
            emitter.complete();
            hub.deliverLocal(exerciseId, "{\"type\":\"ping\",\"data\":{}}");
            await(() -> {
                try {
                    hub.register(exerciseId);
                    return true;
                } catch (BusinessException ex) {
                    return false;
                }
            });
        } finally {
            hub.shutdown();
        }
    }

    @Test
    void deliverLocalDoesNotBlockOnASlowClientWrite() throws Exception {
        BlockingEmitter emitter = new BlockingEmitter();
        SseHub hub = new TestHub(() -> emitter, 10, 10, 4);
        try {
            hub.register(emitter.exerciseId);
            assertThat(emitter.sendStarted.await(3, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            hub.deliverLocal(emitter.exerciseId, "{\"type\":\"delta\",\"data\":{\"delta\":\"x\"}}");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(elapsedMs).isLessThan(500);
            assertThat(emitter.release.getCount()).isEqualTo(1);
        } finally {
            emitter.release.countDown();
            hub.shutdown();
        }
    }

    @Test
    void saturatingTheWriteQueueClosesTheSlowClientInsteadOfBlockingThePublisher() throws Exception {
        BlockingEmitter emitter = new BlockingEmitter();
        SseHub hub = new TestHub(() -> emitter, 10, 10, 1);
        try {
            hub.register(emitter.exerciseId);
            assertThat(emitter.sendStarted.await(3, TimeUnit.SECONDS)).isTrue();

            // The writer thread is blocked; one queued event fills the single queue slot.
            hub.deliverLocal(emitter.exerciseId, "{\"type\":\"delta\",\"data\":{\"delta\":\"1\"}}");
            long start = System.nanoTime();
            hub.deliverLocal(emitter.exerciseId, "{\"type\":\"delta\",\"data\":{\"delta\":\"2\"}}");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(elapsedMs).isLessThan(500);
            assertThat(emitter.completed).isTrue();
        } finally {
            emitter.release.countDown();
            hub.shutdown();
        }
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + AWAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while awaiting SSE hub state", ex);
            }
        }
        throw new AssertionError("Condition not met within " + AWAIT);
    }

    private static final class LatchedEmitter extends SseEmitter {
        final CountDownLatch firstSend = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            firstSend.countDown();
            super.send(builder);
        }
    }

    private static final class BlockingEmitter extends SseEmitter {
        final UUID exerciseId = UUID.randomUUID();
        final CountDownLatch sendStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean completed;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendStarted.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("test emitter was never released");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while blocking", ex);
            }
            super.send(builder);
        }

        @Override
        public void complete() {
            completed = true;
            super.complete();
        }
    }

    private static final class TestHub extends SseHub {
        private final java.util.function.Supplier<SseEmitter> factory;

        TestHub(
            java.util.function.Supplier<SseEmitter> factory,
            int maxEmittersPerExercise,
            int maxEmittersTotal,
            int writeQueueCapacity
        ) {
            super(mock(RedisStateService.class), MAPPER,
                maxEmittersPerExercise, maxEmittersTotal, writeQueueCapacity);
            this.factory = factory;
        }

        @Override
        protected SseEmitter newEmitter() {
            return factory.get();
        }
    }
}
