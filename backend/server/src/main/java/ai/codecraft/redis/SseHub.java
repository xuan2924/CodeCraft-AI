package ai.codecraft.redis;

import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Local SSE connection registry fed by Redis Pub/Sub so Java instances stay stateless.
 *
 * <p>Connections are capped per exercise and globally, and all socket writes run on a single
 * bounded writer thread. Redis listener threads therefore never block on a slow browser; when the
 * write queue saturates, the affected emitter is closed and removed instead of growing memory.
 */
@Component
public class SseHub {
    private static final Logger LOG = LoggerFactory.getLogger(SseHub.class);
    private static final long SSE_TIMEOUT_MS = 30L * 60 * 1000;
    static final int DEFAULT_MAX_EMITTERS_PER_EXERCISE = 8;
    static final int DEFAULT_MAX_EMITTERS_TOTAL = 2000;
    static final int DEFAULT_WRITE_QUEUE_CAPACITY = 2048;

    private final ConcurrentHashMap<UUID, Set<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final AtomicInteger totalEmitters = new AtomicInteger();
    private final ThreadPoolExecutor writeExecutor;
    private final int maxEmittersPerExercise;
    private final int maxEmittersTotal;
    private final RedisStateService redis;
    private final ObjectMapper mapper;

    public SseHub(RedisStateService redis, ObjectMapper mapper) {
        this(redis, mapper,
            DEFAULT_MAX_EMITTERS_PER_EXERCISE, DEFAULT_MAX_EMITTERS_TOTAL, DEFAULT_WRITE_QUEUE_CAPACITY);
    }

    SseHub(
        RedisStateService redis,
        ObjectMapper mapper,
        int maxEmittersPerExercise,
        int maxEmittersTotal,
        int writeQueueCapacity
    ) {
        if (maxEmittersPerExercise <= 0 || maxEmittersTotal <= 0 || writeQueueCapacity <= 0) {
            throw new IllegalArgumentException("SSE hub limits must be positive");
        }
        this.redis = redis;
        this.mapper = mapper;
        this.maxEmittersPerExercise = maxEmittersPerExercise;
        this.maxEmittersTotal = maxEmittersTotal;
        this.writeExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(writeQueueCapacity),
            runnable -> {
                Thread thread = new Thread(runnable, "sse-writer");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    }

    public SseEmitter register(UUID exerciseId) {
        SseEmitter emitter = newEmitter();
        reserveGlobalSlot();
        AtomicBoolean admitted = new AtomicBoolean();
        try {
            emitters.compute(exerciseId, (id, current) -> {
                Set<SseEmitter> set = current == null ? new CopyOnWriteArraySet<>() : current;
                if (set.size() >= maxEmittersPerExercise) {
                    return current;
                }
                set.add(emitter);
                admitted.set(true);
                return set;
            });
        } catch (RuntimeException ex) {
            totalEmitters.decrementAndGet();
            throw ex;
        }
        if (!admitted.get()) {
            totalEmitters.decrementAndGet();
            throw new BusinessException(ErrorCode.RATE_LIMITED, "Too many SSE connections for this exercise");
        }
        Runnable cleanup = () -> remove(exerciseId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        submitWrite(exerciseId, emitter, "connected", "{\"ok\":true}");
        return emitter;
    }

    /** Publishes an event cluster-wide through Redis Pub/Sub. */
    public void broadcast(UUID exerciseId, String eventType, Object payload) {
        try {
            String envelope = mapper.writeValueAsString(Map.of("type", eventType, "data", payload));
            redis.publishSse(exerciseId, envelope);
        } catch (Exception ex) {
            LOG.warn("Failed to publish SSE event {} for {}: {}", eventType, exerciseId, ex.getMessage());
        }
    }

    /** Delivers an event received from Redis Pub/Sub to local connected browsers without blocking the caller. */
    public void deliverLocal(UUID exerciseId, String envelopeJson) {
        Set<SseEmitter> set = emitters.get(exerciseId);
        if (set == null || set.isEmpty()) {
            return;
        }
        String type = "message";
        String data = envelopeJson;
        try {
            var node = mapper.readTree(envelopeJson);
            if (node.has("type") && node.has("data")) {
                type = node.get("type").asText("message");
                data = mapper.writeValueAsString(node.get("data"));
            }
        } catch (Exception ignored) {
            // deliver raw
        }
        for (SseEmitter emitter : set) {
            submitWrite(exerciseId, emitter, type, data);
        }
    }

    /** Creates the emitter; overridable for tests that need to simulate a stalled socket. */
    protected SseEmitter newEmitter() {
        return new SseEmitter(SSE_TIMEOUT_MS);
    }

    private void reserveGlobalSlot() {
        if (totalEmitters.incrementAndGet() > maxEmittersTotal) {
            totalEmitters.decrementAndGet();
            throw new BusinessException(ErrorCode.RATE_LIMITED, "Too many SSE connections");
        }
    }

    private void submitWrite(UUID exerciseId, SseEmitter emitter, String type, String data) {
        try {
            writeExecutor.execute(() -> write(exerciseId, emitter, type, data));
        } catch (RejectedExecutionException ex) {
            LOG.debug("Dropping slow SSE client for {} after write queue saturation", exerciseId);
            close(exerciseId, emitter);
        }
    }

    private void write(UUID exerciseId, SseEmitter emitter, String type, String data) {
        try {
            emitter.send(SseEmitter.event().name(type).data(data));
        } catch (Exception ex) {
            close(exerciseId, emitter);
        }
    }

    private void close(UUID exerciseId, SseEmitter emitter) {
        remove(exerciseId, emitter);
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // already closed
        }
    }

    private void remove(UUID exerciseId, SseEmitter emitter) {
        AtomicBoolean removed = new AtomicBoolean();
        emitters.computeIfPresent(exerciseId, (id, set) -> {
            removed.set(set.remove(emitter));
            return set.isEmpty() ? null : set;
        });
        if (removed.get()) {
            totalEmitters.decrementAndGet();
        }
    }

    @PreDestroy
    public void shutdown() {
        writeExecutor.shutdownNow();
        emitters.forEach((exerciseId, set) -> {
            for (SseEmitter emitter : set) {
                try {
                    emitter.send(SseEmitter.event().name("server_restarting").data("{\"restarting\":true}"));
                } catch (Exception ignored) {
                    // ignore during shutdown
                }
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // ignore during shutdown
                }
            }
        });
        emitters.clear();
        totalEmitters.set(0);
    }
}
