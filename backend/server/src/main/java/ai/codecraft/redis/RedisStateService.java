package ai.codecraft.redis;

import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.Secrets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Single always-on Redis hot-state layer:
 * 1. Session hash (24h sliding TTL, zero PG FOR UPDATE locks)
 * 2. Multi-tab exclusive control via atomic Lua CAS (generation + control_token)
 * 3. O(1) single-key Token Bucket Lua rate limiter
 * 4. Virtual-thread Copilot task lease heartbeat (15s TTL)
 * 5. Cross-instance Pub/Sub (SSE events + STOP/STEER control) & Redis Streams (async report queue)
 */
@Service
public class RedisStateService {
    public static final String SSE_CHANNEL_PREFIX = "cc:sse:";
    public static final String CMD_CHANNEL_PREFIX = "cc:cmd:";
    public static final String REPORT_STREAM = "cc:stream:reports";
    public static final String REPORT_GROUP = "evaluators";
    private static final Duration SESSION_TTL = Duration.ofHours(24);
    private static final Duration CONTROL_TTL = Duration.ofHours(12);
    private static final Duration LEASE_TTL = Duration.ofSeconds(15);

    private static final DefaultRedisScript<List> ACQUIRE_CONTROL_SCRIPT = new DefaultRedisScript<>("""
        local curToken = redis.call('HGET', KEYS[1], 'token')
        local curGen = tonumber(redis.call('HGET', KEYS[1], 'generation') or '0')
        local expMs = tonumber(redis.call('HGET', KEYS[1], 'expiresAtMs') or '0')
        local nowMs = tonumber(ARGV[5])
        local expired = (expMs > 0 and expMs <= nowMs)
        if (not curToken) or curToken == '' or expired or curToken == ARGV[1] then
            local nextGen = curGen
            if expired or nextGen == 0 then
                nextGen = curGen + 1
            end
            local tok = (not expired and curToken and curToken ~= '') and curToken or ARGV[2]
            redis.call('HSET', KEYS[1], 'token', tok, 'generation', tostring(nextGen), 'userId', ARGV[3], 'expiresAtMs', ARGV[6])
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
            return {'ACQUIRED', tok, tostring(nextGen)}
        end
        redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
        return {'HELD', '', tostring(curGen)}
        """, List.class);

    private static final DefaultRedisScript<List> TAKEOVER_CONTROL_SCRIPT = new DefaultRedisScript<>("""
        local curGen = tonumber(redis.call('HGET', KEYS[1], 'generation') or '0')
        local expectedGen = tonumber(ARGV[4])
        if curGen ~= expectedGen then
            return {'CONFLICT', '', tostring(curGen)}
        end
        local nextGen = curGen + 1
        redis.call('HSET', KEYS[1], 'token', ARGV[1], 'generation', tostring(nextGen), 'userId', ARGV[2], 'expiresAtMs', ARGV[5])
        redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
        return {'ACQUIRED', ARGV[1], tostring(nextGen)}
        """, List.class);

    private static final DefaultRedisScript<List> VERIFY_CONTROL_SCRIPT = new DefaultRedisScript<>("""
        local vals = redis.call('HMGET', KEYS[1], 'token', 'generation', 'userId', 'expiresAtMs')
        local curToken = vals[1]
        local curGen = vals[2]
        local curUser = vals[3]
        local expMs = tonumber(vals[4] or '0')
        local nowMs = tonumber(ARGV[3])
        if (not curToken) or curToken == '' or curToken ~= ARGV[1] or curUser ~= ARGV[2] then
            return {'STALE', '0'}
        end
        if expMs > 0 and expMs <= nowMs then
            return {'STALE', '0'}
        end
        redis.call('HSET', KEYS[1], 'expiresAtMs', ARGV[4])
        redis.call('EXPIRE', KEYS[1], tonumber(ARGV[5]))
        return {'OK', tostring(curGen)}
        """, List.class);

    private static final DefaultRedisScript<Long> TOKEN_BUCKET_SCRIPT = new DefaultRedisScript<>("""
        local cap = tonumber(ARGV[1])
        local rate = tonumber(ARGV[2])
        local nowMs = tonumber(ARGV[3])
        local cost = tonumber(ARGV[4])
        local ttlSec = tonumber(ARGV[5])
        local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
        local tokens = tonumber(data[1])
        local ts = tonumber(data[2])
        if not tokens then
            tokens = cap
            ts = nowMs
        else
            local elapsed = math.max(0, nowMs - ts) / 1000.0
            tokens = math.min(cap, tokens + elapsed * rate)
            ts = nowMs
        end
        if tokens < cost then
            redis.call('HMSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(ts))
            redis.call('EXPIRE', KEYS[1], ttlSec)
            return 0
        end
        tokens = tokens - cost
        redis.call('HMSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(ts))
        redis.call('EXPIRE', KEYS[1], ttlSec)
        return 1
        """, Long.class);

    private static final DefaultRedisScript<List> XAUTOCLAIM_SCRIPT = new DefaultRedisScript<>("""
        local res = redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], tonumber(ARGV[3]), '0-0', 'COUNT', tonumber(ARGV[4]))
        local out = {}
        local entries = res[2]
        if entries then
            for _, item in ipairs(entries) do
                if item and item[1] and item[2] then
                    local fields = item[2]
                    table.insert(out, item[1])
                    table.insert(out, tostring(#fields))
                    for _, v in ipairs(fields) do
                        table.insert(out, v)
                    end
                end
            end
        end
        return out
        """, List.class);

    private final StringRedisTemplate redis;
    private final Clock clock;

    @Autowired
    public RedisStateService(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public RedisStateService(StringRedisTemplate redis) {
        this(redis, Clock.systemUTC());
    }

    public record ControlLease(String status, String token, long generation) {
        @Override
        public String toString() {
            return "ControlLease[status=" + status
                + ", token=" + Secrets.mask(token)
                + ", generation=" + generation
                + "]";
        }
    }

    // --- Sessions ---

    public void saveSession(String tokenHash, String userId, String username, String role) {
        String key = "cc:sess:" + tokenHash;
        String expiresAtMs = String.valueOf(clock.millis() + SESSION_TTL.toMillis());
        redis.opsForHash().putAll(key, Map.of(
            "userId", userId,
            "username", username,
            "role", role,
            "expiresAtMs", expiresAtMs));
        redis.expire(key, SESSION_TTL);
    }

    public Optional<Map<Object, Object>> getSession(String tokenHash) {
        String key = "cc:sess:" + tokenHash;
        Map<Object, Object> entries = redis.opsForHash().entries(key);
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        Object expObj = entries.get("expiresAtMs");
        if (expObj != null && Long.parseLong(String.valueOf(expObj)) <= clock.millis()) {
            redis.delete(key);
            return Optional.empty();
        }
        String nextExpiresAtMs = String.valueOf(clock.millis() + SESSION_TTL.toMillis());
        redis.opsForHash().put(key, "expiresAtMs", nextExpiresAtMs);
        redis.expire(key, SESSION_TTL);
        return Optional.of(entries);
    }

    public void deleteSession(String tokenHash) {
        redis.delete("cc:sess:" + tokenHash);
    }

    // --- Multi-Tab Exclusive Control (Atomic Lua CAS) ---

    public ControlLease acquireControl(UUID exerciseId, UUID userId, String clientToken) {
        String key = "cc:ctrl:" + exerciseId;
        String candidate = UUID.randomUUID().toString().replace("-", "");
        long nowMs = clock.millis();
        long expiresAtMs = nowMs + CONTROL_TTL.toMillis();
        List<?> res = redis.execute(ACQUIRE_CONTROL_SCRIPT, List.of(key),
            clientToken == null ? "" : clientToken,
            candidate,
            userId.toString(),
            String.valueOf(CONTROL_TTL.toSeconds()),
            String.valueOf(nowMs),
            String.valueOf(expiresAtMs));
        if (res == null || res.size() < 3) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Redis control acquire failed");
        }
        return new ControlLease(String.valueOf(res.get(0)), String.valueOf(res.get(1)), Long.parseLong(String.valueOf(res.get(2))));
    }

    public ControlLease takeoverControl(UUID exerciseId, UUID userId) {
        return takeoverControl(exerciseId, userId, currentGeneration(exerciseId));
    }

    public ControlLease takeoverControl(UUID exerciseId, UUID userId, long expectedGeneration) {
        if (expectedGeneration < 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "expectedGeneration must be >= 0");
        }
        String key = "cc:ctrl:" + exerciseId;
        String nextToken = UUID.randomUUID().toString().replace("-", "");
        long expiresAtMs = clock.millis() + CONTROL_TTL.toMillis();
        List<?> res = redis.execute(TAKEOVER_CONTROL_SCRIPT, List.of(key),
            nextToken,
            userId.toString(),
            String.valueOf(CONTROL_TTL.toSeconds()),
            String.valueOf(expectedGeneration),
            String.valueOf(expiresAtMs));
        if (res == null || res.size() < 3) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Redis control takeover failed");
        }
        String status = String.valueOf(res.get(0));
        long gen = Long.parseLong(String.valueOf(res.get(2)));
        if (!"ACQUIRED".equals(status)) {
            throw new BusinessException(ErrorCode.CONTROL_HELD,
                "Exercise control generation changed (current: " + gen + "); refresh and retry");
        }
        return new ControlLease(status, String.valueOf(res.get(1)), gen);
    }

    /** Atomically verifies X-Control-Token and renews TTL in a single Lua script, returning current generation (Go fenceEpoch). */
    public long verifyControl(UUID exerciseId, UUID userId, String token) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(ErrorCode.STALE_CONTROL, "Missing X-Control-Token header");
        }
        String key = "cc:ctrl:" + exerciseId;
        long nowMs = clock.millis();
        long expiresAtMs = nowMs + CONTROL_TTL.toMillis();
        List<?> res = redis.execute(VERIFY_CONTROL_SCRIPT, List.of(key),
            token,
            userId.toString(),
            String.valueOf(nowMs),
            String.valueOf(expiresAtMs),
            String.valueOf(CONTROL_TTL.toSeconds()));
        if (res == null || res.size() < 2) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Redis control verify failed");
        }
        if (!"OK".equals(String.valueOf(res.get(0)))) {
            throw new BusinessException(ErrorCode.STALE_CONTROL, "Exercise control is held by another tab; click Take Over");
        }
        return Long.parseLong(String.valueOf(res.get(1)));
    }

    public long currentGeneration(UUID exerciseId) {
        Object gen = redis.opsForHash().get("cc:ctrl:" + exerciseId, "generation");
        return gen == null ? 0L : Long.parseLong(String.valueOf(gen));
    }

    public void releaseControl(UUID exerciseId) {
        redis.delete("cc:ctrl:" + exerciseId);
    }

    // --- O(1) Token Bucket Rate Limiter ---

    /**
     * Evaluates O(1) token bucket quota. Returns {@code true} if allowed, {@code false} if exhausted,
     * and throws {@link BusinessException} with {@link ErrorCode#SERVICE_UNAVAILABLE} if Redis is unreachable.
     */
    public boolean allowRateLimit(String scope, String subject, int capacity, double refillPerSecond) {
        String key = "cc:rl:" + scope + ":" + subject;
        long ttlSec = Math.max(60L, (long) Math.ceil(capacity / Math.max(0.01, refillPerSecond)) * 2);
        Long allowed;
        try {
            allowed = redis.execute(TOKEN_BUCKET_SCRIPT, List.of(key),
                String.valueOf(capacity),
                String.valueOf(refillPerSecond),
                String.valueOf(clock.millis()),
                "1",
                String.valueOf(ttlSec));
        } catch (RuntimeException ex) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Rate limiter unavailable");
        }
        if (allowed == null) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Rate limiter unavailable");
        }
        return allowed > 0L;
    }

    public void checkRateLimit(String scope, String subject, int capacity, double refillPerSecond) {
        if (!allowRateLimit(scope, subject, capacity, refillPerSecond)) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "Rate limit exceeded for " + scope);
        }
    }

    // --- Copilot Task Lease Heartbeat ---

    public void renewTaskLease(UUID taskId, String instanceId) {
        redis.opsForValue().set("cc:lease:task:" + taskId, instanceId, LEASE_TTL);
    }

    public boolean isTaskLeaseAlive(UUID taskId) {
        return Boolean.TRUE.equals(redis.hasKey("cc:lease:task:" + taskId));
    }

    public void releaseTaskLease(UUID taskId) {
        redis.delete("cc:lease:task:" + taskId);
    }

    // --- Pub/Sub (SSE Events + Cross-Instance Control Commands) ---

    public void publishSse(UUID exerciseId, String payloadJson) {
        redis.convertAndSend(SSE_CHANNEL_PREFIX + exerciseId, payloadJson);
    }

    public void publishCommand(UUID exerciseId, String commandJson) {
        redis.convertAndSend(CMD_CHANNEL_PREFIX + exerciseId, commandJson);
    }

    // --- Redis Streams (Reliable Slow-Task Queue for Evaluation Reports) ---

    public void ensureReportStreamGroup() {
        try {
            redis.opsForStream().createGroup(REPORT_STREAM, ReadOffset.from("0-0"), REPORT_GROUP);
        } catch (Exception ex) {
            if (isBusyGroupError(ex)) {
                return;
            }
            if (!Boolean.TRUE.equals(redis.hasKey(REPORT_STREAM))) {
                var id = redis.opsForStream().add(MapRecord.create(REPORT_STREAM, Map.of("init", "1")));
                try {
                    redis.opsForStream().createGroup(REPORT_STREAM, ReadOffset.from("0-0"), REPORT_GROUP);
                } catch (Exception ex2) {
                    if (!isBusyGroupError(ex2)) {
                        throw ex2;
                    }
                } finally {
                    if (id != null) {
                        redis.opsForStream().delete(REPORT_STREAM, id);
                    }
                }
            } else {
                try {
                    redis.opsForStream().createGroup(REPORT_STREAM, ReadOffset.from("0-0"), REPORT_GROUP);
                } catch (Exception ex2) {
                    if (!isBusyGroupError(ex2)) {
                        throw ex2;
                    }
                }
            }
        }
    }

    public List<MapRecord<String, Object, Object>> claimPendingReports(String consumerName, Duration minIdle, int count) {
        long minIdleMs = Math.max(0L, minIdle == null ? 0L : minIdle.toMillis());
        int batchSize = Math.max(1, count);
        List<?> raw = redis.execute(
            XAUTOCLAIM_SCRIPT,
            List.of(REPORT_STREAM),
            REPORT_GROUP,
            consumerName,
            String.valueOf(minIdleMs),
            String.valueOf(batchSize)
        );
        return parseAutoClaimResponse(raw);
    }

    private static List<MapRecord<String, Object, Object>> parseAutoClaimResponse(List<?> flat) {
        if (flat == null || flat.isEmpty()) {
            return List.of();
        }
        List<MapRecord<String, Object, Object>> out = new ArrayList<>();
        int idx = 0;
        while (idx + 1 < flat.size()) {
            String id = String.valueOf(flat.get(idx++));
            int fieldElems = Integer.parseInt(String.valueOf(flat.get(idx++)));
            if (idx + fieldElems > flat.size()) {
                break;
            }
            Map<Object, Object> body = new LinkedHashMap<>();
            for (int j = 0; j + 1 < fieldElems; j += 2) {
                body.put(String.valueOf(flat.get(idx + j)), String.valueOf(flat.get(idx + j + 1)));
            }
            idx += fieldElems;
            if (!id.isBlank()) {
                out.add(StreamRecords.newRecord().in(REPORT_STREAM).withId(RecordId.of(id)).ofMap(body));
            }
        }
        return out;
    }

    private static boolean isBusyGroupError(Throwable ex) {
        Throwable cur = ex;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur.getMessage() != null && cur.getMessage().contains("BUSYGROUP")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    public void enqueueReport(UUID exerciseId, UUID userId) {
        redis.opsForStream().add(MapRecord.create(REPORT_STREAM, Map.of(
            "exerciseId", exerciseId.toString(),
            "userId", userId.toString()
        )));
    }

    public List<MapRecord<String, Object, Object>> readReportBatch(String consumerName, Duration block) {
        @SuppressWarnings("unchecked")
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
            Consumer.from(REPORT_GROUP, consumerName),
            StreamReadOptions.empty().count(4).block(block),
            StreamOffset.create(REPORT_STREAM, ReadOffset.lastConsumed())
        );
        return records == null ? List.of() : records;
    }

    public void ackReport(String recordId) {
        redis.opsForStream().acknowledge(REPORT_STREAM, REPORT_GROUP, recordId);
    }

    public boolean ping() {
        try {
            return Boolean.TRUE.equals(redis.execute((org.springframework.data.redis.core.RedisCallback<Boolean>) conn ->
                "PONG".equalsIgnoreCase(conn.ping())));
        } catch (Exception ex) {
            return false;
        }
    }
}
