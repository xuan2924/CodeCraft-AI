package ai.codecraft.health;

import ai.codecraft.common.ApiResponse;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.sandbox.SandboxRouter;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final JdbcClient jdbc;
    private final RedisStateService redis;
    private final SandboxRouter sandboxRouter;

    public HealthController(JdbcClient jdbc, RedisStateService redis, SandboxRouter sandboxRouter) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.sandboxRouter = sandboxRouter;
    }

    @GetMapping("/api/health")
    public ApiResponse<Map<String, Object>> health() {
        boolean dbOk = checkDb();
        boolean redisOk = redis.ping();
        Map<String, Object> nodes = sandboxRouter.healthAll();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", dbOk && redisOk ? "UP" : "DEGRADED");
        status.put("db", dbOk ? "UP" : "DOWN");
        status.put("redis", redisOk ? "UP" : "DOWN");
        status.put("sandboxNodes", nodes);
        status.put("timestamp", Instant.now().toString());
        return ApiResponse.ok(status);
    }

    private boolean checkDb() {
        try {
            Integer one = jdbc.sql("SELECT 1").query(Integer.class).single();
            return one != null && one == 1;
        } catch (Exception ex) {
            return false;
        }
    }
}
