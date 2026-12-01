package ai.codecraft.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Local SSE connection registry fed by Redis Pub/Sub so Java instances stay stateless. */
@Component
public class SseHub {
    private static final Logger LOG = LoggerFactory.getLogger(SseHub.class);
    private static final long SSE_TIMEOUT_MS = 30L * 60 * 1000;

    private final ConcurrentHashMap<UUID, Set<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final RedisStateService redis;
    private final ObjectMapper mapper;

    public SseHub(RedisStateService redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public SseEmitter register(UUID exerciseId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitters.computeIfAbsent(exerciseId, ignored -> new CopyOnWriteArraySet<>()).add(emitter);
        Runnable cleanup = () -> remove(exerciseId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        try {
            emitter.send(SseEmitter.event().name("connected").data("{\"ok\":true}"));
        } catch (IOException ex) {
            cleanup.run();
        }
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

    /** Delivers an event received from Redis Pub/Sub to local connected browsers. */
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
            try {
                emitter.send(SseEmitter.event().name(type).data(data));
            } catch (Exception ex) {
                remove(exerciseId, emitter);
            }
        }
    }

    private void remove(UUID exerciseId, SseEmitter emitter) {
        Set<SseEmitter> set = emitters.get(exerciseId);
        if (set != null) {
            set.remove(emitter);
            if (set.isEmpty()) {
                emitters.remove(exerciseId, set);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        emitters.forEach((exerciseId, set) -> {
            for (SseEmitter emitter : set) {
                try {
                    emitter.send(SseEmitter.event().name("server_restarting").data("{\"restarting\":true}"));
                    emitter.complete();
                } catch (Exception ignored) {
                    // ignore during shutdown
                }
            }
        });
        emitters.clear();
    }
}
