package ai.codecraft.redis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Cross-instance control bus (STOP / STEER / APPROVE / REJECT) backed by Redis Pub/Sub. */
@Component
public class ControlBus {
    private static final Logger LOG = LoggerFactory.getLogger(ControlBus.class);

    private final RedisStateService redis;
    private final ObjectMapper mapper;
    private final List<BiConsumer<UUID, JsonNode>> listeners = new CopyOnWriteArrayList<>();

    public ControlBus(RedisStateService redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public void addListener(BiConsumer<UUID, JsonNode> listener) {
        listeners.add(listener);
    }

    public void send(UUID exerciseId, String action, Map<String, Object> body) {
        try {
            var payload = new java.util.HashMap<String, Object>(body);
            payload.put("action", action);
            redis.publishCommand(exerciseId, mapper.writeValueAsString(payload));
        } catch (Exception ex) {
            LOG.warn("Failed to publish command {} for {}: {}", action, exerciseId, ex.getMessage());
        }
    }

    public void deliverLocal(UUID exerciseId, String json) {
        try {
            JsonNode node = mapper.readTree(json);
            for (var listener : listeners) {
                listener.accept(exerciseId, node);
            }
        } catch (Exception ex) {
            LOG.warn("Invalid control command payload for {}: {}", exerciseId, ex.getMessage());
        }
    }
}
