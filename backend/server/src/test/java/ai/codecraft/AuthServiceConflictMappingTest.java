package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.redis.RedisStateService;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;

class AuthServiceConflictMappingTest {

    private static AppProperties properties() {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "",
            false,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "rpc-key"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "hmac"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10)));
    }

    private static AuthService authServiceWithInsertFailure(RuntimeException failure) {
        JdbcClient jdbc = mock(JdbcClient.class);
        StatementSpec insert = mock(StatementSpec.class);
        when(jdbc.sql(anyString())).thenReturn(insert);
        when(insert.params(any(Object[].class))).thenReturn(insert);
        when(insert.update()).thenThrow(failure);
        return new AuthService(jdbc, mock(RedisStateService.class), properties());
    }

    private static UserSession admin() {
        return new UserSession(UUID.randomUUID(), "root", "ADMIN", "admin-hash");
    }

    @Test
    void uniqueConstraintViolationIsMappedToConflict() {
        AuthService service = authServiceWithInsertFailure(
            new DuplicateKeyException("duplicate key value violates unique constraint \"users_username_key\""));

        assertThatThrownBy(() -> service.createUser(admin(), "alice", "password123", "USER"))
            .isInstanceOf(BusinessException.class)
            .extracting(ex -> ((BusinessException) ex).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    void nonUniqueIntegrityViolationIsNotSwallowedAsConflict() {
        AuthService service = authServiceWithInsertFailure(
            new DataIntegrityViolationException("null value in column \"role\" violates not-null constraint"));

        assertThatThrownBy(() -> service.createUser(admin(), "alice", "password123", "USER"))
            .isInstanceOf(DataIntegrityViolationException.class)
            .isNotInstanceOf(BusinessException.class);
    }

    @Test
    void databaseOutageIsNotSwallowedAsConflict() {
        AuthService service = authServiceWithInsertFailure(new DataAccessResourceFailureException("database is down"));

        assertThatThrownBy(() -> service.createUser(admin(), "alice", "password123", "USER"))
            .isInstanceOf(DataAccessResourceFailureException.class)
            .hasMessageContaining("database is down");
    }
}
