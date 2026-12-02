package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import ai.codecraft.auth.AuthService;
import ai.codecraft.auth.PasswordHasher;
import ai.codecraft.common.AppProperties;
import ai.codecraft.redis.RedisStateService;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;

class ApplicationConfigAndBootstrapTest {

    private static MockEnvironment loadApplicationEnv(MockEnvironment base) throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : sources) {
            base.getPropertySources().addLast(source);
        }
        return base;
    }

    private static AppProperties propsWithBootstrap(String username, String password) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            false,
            username,
            password,
            new AppProperties.Sandbox("default@127.0.0.1:9090", "rpc-secret"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "proxy-hmac-secret-test"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    @Test
    void applicationYamlHasNoHardcodedSecretsAndDisablesBaselineOnMigrate() throws Exception {
        ClassPathResource resource = new ClassPathResource("application.yml");
        String rawYaml = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(rawYaml).doesNotContain("admin12345");
        assertThat(rawYaml).doesNotContain("POSTGRES_PASSWORD:codecraft");

        MockEnvironment unsetEnv = loadApplicationEnv(new MockEnvironment());
        assertThat(unsetEnv.getProperty("spring.datasource.password")).isEmpty();
        assertThat(unsetEnv.getProperty("codecraft.bootstrap-admin-password")).isEmpty();
        assertThat(unsetEnv.getProperty("spring.flyway.baseline-on-migrate", Boolean.class)).isFalse();
        assertThat(unsetEnv.getProperty("codecraft.allow-local-model-urls", Boolean.class)).isFalse();
        assertThat(unsetEnv.getProperty("server.tomcat.max-http-form-post-size")).isEqualTo("33MB");
        assertThat(unsetEnv.getProperty("server.tomcat.max-swallow-size")).isEqualTo("33MB");
        assertThat(unsetEnv.getProperty("spring.servlet.multipart.max-file-size")).isEqualTo("33MB");
        assertThat(unsetEnv.getProperty("spring.servlet.multipart.max-request-size")).isEqualTo("33MB");

        MockEnvironment configuredEnv = loadApplicationEnv(
            new MockEnvironment()
                .withProperty("POSTGRES_PASSWORD", "env-pg-secret")
                .withProperty("BOOTSTRAP_ADMIN_PASSWORD", "EnvAdminPass#2026")
        );
        assertThat(configuredEnv.getProperty("spring.datasource.password")).isEqualTo("env-pg-secret");
        assertThat(configuredEnv.getProperty("codecraft.bootstrap-admin-password")).isEqualTo("EnvAdminPass#2026");
    }

    @Test
    void bootstrapAdminIfEmptySkipsBlankWhitespaceAndShortPasswordsWithoutFallback() {
        RedisStateService redis = mock(RedisStateService.class);
        for (String badPassword : List.of("", "        ", "short")) {
            RecordingUsersJdbc fakeJdbc = new RecordingUsersJdbc(0);
            AuthService svc = new AuthService(fakeJdbc.jdbcClient(), redis, propsWithBootstrap("admin", badPassword));
            svc.bootstrapAdminIfEmpty();
            assertThat(fakeJdbc.insertedUsers)
                .as("Password '%s' must not bootstrap any admin user", badPassword)
                .isEmpty();
        }

        RecordingUsersJdbc nullPasswordJdbc = new RecordingUsersJdbc(0);
        new AuthService(nullPasswordJdbc.jdbcClient(), redis, propsWithBootstrap("admin", null))
            .bootstrapAdminIfEmpty();
        assertThat(nullPasswordJdbc.insertedUsers).isEmpty();
    }

    @Test
    void bootstrapAdminIfEmptyCreatesHashedAdminWhenValidCredentialsProvided() {
        RedisStateService redis = mock(RedisStateService.class);
        RecordingUsersJdbc fakeJdbc = new RecordingUsersJdbc(0);
        AuthService svc = new AuthService(
            fakeJdbc.jdbcClient(),
            redis,
            propsWithBootstrap("admin", "StrongAdmin#2026")
        );

        svc.bootstrapAdminIfEmpty();

        assertThat(fakeJdbc.insertedUsers).hasSize(1);
        InsertedUser created = fakeJdbc.insertedUsers.getFirst();
        assertThat(created.username()).isEqualTo("admin");
        assertThat(PasswordHasher.verify("StrongAdmin#2026", created.passwordHash())).isTrue();
    }

    private record InsertedUser(UUID id, String username, String passwordHash) {}

    private static final class RecordingUsersJdbc {
        private final int initialCount;
        private final List<InsertedUser> insertedUsers = new ArrayList<>();

        private RecordingUsersJdbc(int initialCount) {
            this.initialCount = initialCount;
        }

        JdbcClient jdbcClient() {
            return (JdbcClient) Proxy.newProxyInstance(
                JdbcClient.class.getClassLoader(),
                new Class<?>[]{JdbcClient.class},
                (proxy, method, args) -> {
                    if ("sql".equals(method.getName())) {
                        return statementSpec((String) args[0], new ArrayList<>());
                    }
                    throw new UnsupportedOperationException("Unexpected JdbcClient method: " + method.getName());
                }
            );
        }

        private JdbcClient.StatementSpec statementSpec(String sql, List<Object> params) {
            return (JdbcClient.StatementSpec) Proxy.newProxyInstance(
                JdbcClient.StatementSpec.class.getClassLoader(),
                new Class<?>[]{JdbcClient.StatementSpec.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "params" -> {
                        for (Object arg : (Object[]) args[0]) {
                            params.add(arg);
                        }
                        yield proxy;
                    }
                    case "query" -> mappedQuerySpec();
                    case "update" -> {
                        if (sql.contains("INSERT INTO users")) {
                            insertedUsers.add(new InsertedUser(
                                (UUID) params.get(0),
                                (String) params.get(1),
                                (String) params.get(2)
                            ));
                            yield 1;
                        }
                        throw new UnsupportedOperationException("Unexpected update SQL: " + sql);
                    }
                    default -> throw new UnsupportedOperationException("Unexpected StatementSpec: " + method.getName());
                }
            );
        }

        private JdbcClient.MappedQuerySpec<?> mappedQuerySpec() {
            return (JdbcClient.MappedQuerySpec<?>) Proxy.newProxyInstance(
                JdbcClient.MappedQuerySpec.class.getClassLoader(),
                new Class<?>[]{JdbcClient.MappedQuerySpec.class},
                (proxy, method, args) -> {
                    if ("single".equals(method.getName())) {
                        return initialCount;
                    }
                    throw new UnsupportedOperationException("Unexpected MappedQuerySpec: " + method.getName());
                }
            );
        }
    }
}
