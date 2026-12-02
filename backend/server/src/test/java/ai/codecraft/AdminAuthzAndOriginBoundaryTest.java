package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ai.codecraft.auth.AuthController;
import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.LoginRequest;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthModels.UserView;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.GlobalExceptionHandler;
import ai.codecraft.common.OriginPolicy;
import ai.codecraft.common.TraceAndOriginFilter;
import ai.codecraft.exercise.TerminalHandshakeInterceptor;
import ai.codecraft.exercise.TerminalWsHandler;
import ai.codecraft.exercise.WebSocketConfig;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelController;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.TestConnectionResult;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.model.ModelSaveProbeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.support.OriginHandshakeInterceptor;

class AdminAuthzAndOriginBoundaryTest {

    @Test
    void regularUserIsForbiddenFromTestingPlatformModelDirectly() {
        ModelConfigService configService = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        ModelController controller = new ModelController(
            configService, gateway, new ModelSaveProbeService(configService, gateway));

        UserSession normalUser = new UserSession(UUID.randomUUID(), "alice", "USER", "hash-user");
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/admin/models/INTERVIEWER/test");
        req.setAttribute(AuthInterceptor.SESSION_ATTR, normalUser);

        assertThatThrownBy(() -> controller.testPlatform("INTERVIEWER", req))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.FORBIDDEN);

        verifyNoInteractions(configService, gateway);
    }

    @Test
    void authInterceptorRejectsRegularUserOnAllAdminEndpointsAndAllowsAdminEverywhere() throws Exception {
        AuthService authService = mock(AuthService.class);
        UserSession normalUser = new UserSession(UUID.randomUUID(), "alice", "USER", "hash-user");
        UserSession adminUser = new UserSession(UUID.randomUUID(), "root", "ADMIN", "hash-admin");
        when(authService.authenticate("user-token")).thenReturn(Optional.of(normalUser));
        when(authService.authenticate("admin-token")).thenReturn(Optional.of(adminUser));

        AuthInterceptor interceptor = new AuthInterceptor(authService);

        for (String adminPath : new String[]{
            "/api/admin/models/INTERVIEWER/test",
            "/api/admin/users",
            "/api/admin/future-endpoint",
            "//api/admin/users"
        }) {
            MockHttpServletRequest userReq = new MockHttpServletRequest("POST", adminPath);
            userReq.setCookies(new Cookie(AuthInterceptor.SESSION_COOKIE, "user-token"));
            assertThatThrownBy(() -> interceptor.preHandle(userReq, new MockHttpServletResponse(), new Object()))
                .as("Regular user must be rejected on %s", adminPath)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
        }

        // Admin can call admin endpoints AND normal exercise endpoints
        MockHttpServletRequest adminApiReq = new MockHttpServletRequest("POST", "/api/admin/models/INTERVIEWER/test");
        adminApiReq.setCookies(new Cookie(AuthInterceptor.SESSION_COOKIE, "admin-token"));
        assertThat(interceptor.preHandle(adminApiReq, new MockHttpServletResponse(), new Object())).isTrue();

        MockHttpServletRequest adminExerciseReq = new MockHttpServletRequest("POST", "/api/exercises");
        adminExerciseReq.setCookies(new Cookie(AuthInterceptor.SESSION_COOKIE, "admin-token"));
        assertThat(interceptor.preHandle(adminExerciseReq, new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    void adminModelTestEndpointReturns403ForUserAnd200ForAdminViaMvc() throws Exception {
        AuthService authService = mock(AuthService.class);
        ModelConfigService configService = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);

        UserSession normalUser = new UserSession(UUID.randomUUID(), "alice", "USER", "hash-user");
        UserSession adminUser = new UserSession(UUID.randomUUID(), "root", "ADMIN", "hash-admin");
        when(authService.authenticate("user-token")).thenReturn(Optional.of(normalUser));
        when(authService.authenticate("admin-token")).thenReturn(Optional.of(adminUser));

        ModelTarget target = new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Platform", "CUSTOM", ModelProtocol.OPENAI_CHAT,
            "https://api.example.com/v1", "gpt-4o", "sk-secret", 128000, 4096, false, null, null, null
        );
        when(configService.resolvePlatformRole("INTERVIEWER")).thenReturn(target);
        when(gateway.testConnection(adminUser.userId(), target))
            .thenReturn(new TestConnectionResult(true, 42L, "gpt-4o", "ok", null));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new ModelController(configService, gateway, new ModelSaveProbeService(configService, gateway)))
            .setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new AuthInterceptor(authService))
            .build();

        mvc.perform(post("/api/admin/models/INTERVIEWER/test")
                .cookie(new Cookie(AuthInterceptor.SESSION_COOKIE, "user-token")))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mvc.perform(get("/api/admin/models")
                .cookie(new Cookie(AuthInterceptor.SESSION_COOKIE, "user-token")))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mvc.perform(post("/api/admin/models/INTERVIEWER/test")
                .cookie(new Cookie(AuthInterceptor.SESSION_COOKIE, "admin-token")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.ok").value(true));

        verify(gateway).testConnection(adminUser.userId(), target);
    }

    private static AppProperties propsWithOrigin(String publicOrigin) {
        return new AppProperties(
            publicOrigin,
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            false,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "rpc-secret"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "proxy-hmac-secret-test"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    @Test
    void traceAndOriginFilterRejectsUnknownLocalhostPortsAndCrossSiteHeaders() throws Exception {
        TraceAndOriginFilter filter = new TraceAndOriginFilter(
            new OriginPolicy(propsWithOrigin("http://localhost:5173")));

        for (String blockedOrigin : new String[]{
            "http://localhost:9999",
            "http://127.0.0.1:8080",
            "https://localhost:5173",
            "http://localhost:5173@evil.example",
            "null",
            "https://evil.example"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/exercises");
            req.addHeader("Origin", blockedOrigin);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            assertThat(res.getStatus()).as("Expected 403 for Origin %s", blockedOrigin).isEqualTo(403);
            assertThat(chain.getRequest()).isNull();
        }

        // Sec-Fetch-Site: cross-site rejected even without Origin or with trusted Origin
        MockHttpServletRequest crossSiteNoOrigin = new MockHttpServletRequest("POST", "/api/exercises");
        crossSiteNoOrigin.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse crossSiteRes = new MockHttpServletResponse();
        filter.doFilter(crossSiteNoOrigin, crossSiteRes, new MockFilterChain());
        assertThat(crossSiteRes.getStatus()).isEqualTo(403);

        MockHttpServletRequest crossSiteWithOrigin = new MockHttpServletRequest("DELETE", "/api/models/123");
        crossSiteWithOrigin.addHeader("Sec-Fetch-Site", "cross-site");
        crossSiteWithOrigin.addHeader("Origin", "http://localhost:5173");
        MockHttpServletResponse crossSiteWithOriginRes = new MockHttpServletResponse();
        filter.doFilter(crossSiteWithOrigin, crossSiteWithOriginRes, new MockFilterChain());
        assertThat(crossSiteWithOriginRes.getStatus()).isEqualTo(403);

        // Sec-Fetch-Site: same-site without Origin must also be rejected
        MockHttpServletRequest sameSiteNoOrigin = new MockHttpServletRequest("PUT", "/api/models/123");
        sameSiteNoOrigin.addHeader("Sec-Fetch-Site", "same-site");
        MockHttpServletResponse sameSiteRes = new MockHttpServletResponse();
        filter.doFilter(sameSiteNoOrigin, sameSiteRes, new MockFilterChain());
        assertThat(sameSiteRes.getStatus()).isEqualTo(403);

        // Exact configured loopback port twin 127.0.0.1:5173 is allowed for local dev
        MockHttpServletRequest localTwin = new MockHttpServletRequest("POST", "/api/exercises");
        localTwin.addHeader("Origin", "http://127.0.0.1:5173");
        localTwin.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse twinRes = new MockHttpServletResponse();
        MockFilterChain twinChain = new MockFilterChain();
        filter.doFilter(localTwin, twinRes, twinChain);
        assertThat(twinRes.getStatus()).isEqualTo(200);
        assertThat(twinChain.getRequest()).isNotNull();

        // Non-loopback production origin must not allow localhost at all
        TraceAndOriginFilter prodFilter = new TraceAndOriginFilter(
            new OriginPolicy(propsWithOrigin("https://codecraft.example.com")));
        MockHttpServletRequest prodLocalhost = new MockHttpServletRequest("POST", "/api/exercises");
        prodLocalhost.addHeader("Origin", "http://localhost:5173");
        MockHttpServletResponse prodLocalRes = new MockHttpServletResponse();
        prodFilter.doFilter(prodLocalhost, prodLocalRes, new MockFilterChain());
        assertThat(prodLocalRes.getStatus()).isEqualTo(403);

        MockHttpServletRequest prodOk = new MockHttpServletRequest("POST", "/api/exercises");
        prodOk.addHeader("Origin", "https://codecraft.example.com");
        prodOk.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse prodOkRes = new MockHttpServletResponse();
        MockFilterChain prodOkChain = new MockFilterChain();
        prodFilter.doFilter(prodOk, prodOkRes, prodOkChain);
        assertThat(prodOkRes.getStatus()).isEqualTo(200);
        assertThat(prodOkChain.getRequest()).isNotNull();
    }

    @Test
    void traceAndOriginFilterSanitizesMaliciousRequestIdAndWritesValidJson() throws Exception {
        TraceAndOriginFilter filter = new TraceAndOriginFilter(
            new OriginPolicy(propsWithOrigin("http://localhost:5173")));
        ObjectMapper mapper = new ObjectMapper();

        for (String malicious : new String[]{
            "bad\",\"injected\":\"yes",
            "bad\\trace",
            "bad\r\nX-Injected: 1"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/exercises");
            req.addHeader("Origin", "https://evil.example");
            req.addHeader("X-Request-Id", malicious);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());

            assertThat(res.getStatus()).isEqualTo(403);
            String headerTrace = res.getHeader("X-Request-Id");
            assertThat(headerTrace).matches("^[A-Za-z0-9._-]{1,64}$");

            JsonNode json = mapper.readTree(res.getContentAsString());
            assertThat(json.path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(json.path("traceId").asText()).isEqualTo(headerTrace);
            assertThat(json.has("injected")).isFalse();
        }
    }

    @Test
    void webSocketConfigRegistersExplicitOriginAllowlistAndHandshakeInterceptorWithoutWildcardHttps() throws Exception {
        TerminalWsHandler handler = mock(TerminalWsHandler.class);
        AuthService authService = mock(AuthService.class);
        OriginPolicy policy = new OriginPolicy(propsWithOrigin("https://codecraft.example.com"));
        TerminalHandshakeInterceptor handshakeInterceptor = new TerminalHandshakeInterceptor(authService, policy);
        WebSocketConfig config = new WebSocketConfig(handler, handshakeInterceptor, policy);

        WebSocketHandlerRegistry registry = mock(WebSocketHandlerRegistry.class);
        WebSocketHandlerRegistration registration = mock(WebSocketHandlerRegistration.class);
        when(registry.addHandler(handler, "/api/exercises/{id}/terminal")).thenReturn(registration);
        when(registration.addInterceptors(any(HandshakeInterceptor[].class))).thenReturn(registration);
        when(registration.setAllowedOrigins(any(String[].class))).thenReturn(registration);
        when(registration.setAllowedOriginPatterns(any(String[].class))).thenReturn(registration);

        config.registerWebSocketHandlers(registry);

        verify(registration, never()).setAllowedOriginPatterns(any(String[].class));

        ArgumentCaptor<HandshakeInterceptor[]> interceptorCaptor = ArgumentCaptor.forClass(HandshakeInterceptor[].class);
        verify(registration).addInterceptors(interceptorCaptor.capture());
        assertThat(interceptorCaptor.getValue()).contains(handshakeInterceptor);

        ArgumentCaptor<String[]> originCaptor = ArgumentCaptor.forClass(String[].class);
        verify(registration).setAllowedOrigins(originCaptor.capture());
        String[] registeredOrigins = originCaptor.getValue();
        assertThat(registeredOrigins)
            .containsExactly("https://codecraft.example.com")
            .doesNotContain("https://*", "http://localhost:*", "http://127.0.0.1:*");

        // Verify Spring's real OriginHandshakeInterceptor rejects cross-site https origin with these registered origins
        OriginHandshakeInterceptor springOriginGuard = new OriginHandshakeInterceptor(Arrays.asList(registeredOrigins));
        MockHttpServletRequest crossReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        crossReq.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        MockHttpServletResponse crossRes = new MockHttpServletResponse();
        assertThat(springOriginGuard.beforeHandshake(
            new ServletServerHttpRequest(crossReq),
            new ServletServerHttpResponse(crossRes),
            handler,
            new HashMap<>()
        )).isFalse();
        assertThat(crossRes.getStatus()).isEqualTo(403);
    }

    @Test
    void terminalHandshakeInterceptorRejectsCrossSiteOriginsAndUnauthenticatedUpgrades() {
        AuthService authService = mock(AuthService.class);
        UserSession user = new UserSession(UUID.randomUUID(), "alice", "USER", "hash-user");
        when(authService.authenticate("valid-session")).thenReturn(Optional.of(user));
        when(authService.authenticate("invalid-session")).thenReturn(Optional.empty());

        OriginPolicy policy = new OriginPolicy(propsWithOrigin("http://localhost:5173"));
        TerminalHandshakeInterceptor interceptor = new TerminalHandshakeInterceptor(authService, policy);
        WebSocketHandler wsHandler = mock(WebSocketHandler.class);

        // Cross-site https Origin -> 403
        MockHttpServletRequest crossOriginReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        crossOriginReq.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        crossOriginReq.addHeader(HttpHeaders.COOKIE, AuthInterceptor.SESSION_COOKIE + "=valid-session");
        MockHttpServletResponse crossOriginRes = new MockHttpServletResponse();
        assertThat(interceptor.beforeHandshake(
            new ServletServerHttpRequest(crossOriginReq),
            new ServletServerHttpResponse(crossOriginRes),
            wsHandler,
            new HashMap<>()
        )).isFalse();
        assertThat(crossOriginRes.getStatus()).isEqualTo(403);

        // Unknown localhost port -> 403
        MockHttpServletRequest unknownPortReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        unknownPortReq.addHeader(HttpHeaders.ORIGIN, "http://localhost:9999");
        unknownPortReq.addHeader(HttpHeaders.COOKIE, AuthInterceptor.SESSION_COOKIE + "=valid-session");
        MockHttpServletResponse unknownPortRes = new MockHttpServletResponse();
        assertThat(interceptor.beforeHandshake(
            new ServletServerHttpRequest(unknownPortReq),
            new ServletServerHttpResponse(unknownPortRes),
            wsHandler,
            new HashMap<>()
        )).isFalse();
        assertThat(unknownPortRes.getStatus()).isEqualTo(403);

        // Sec-Fetch-Site: cross-site -> 403
        MockHttpServletRequest crossSiteHeaderReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        crossSiteHeaderReq.addHeader("Sec-Fetch-Site", "cross-site");
        crossSiteHeaderReq.addHeader(HttpHeaders.ORIGIN, "http://localhost:5173");
        crossSiteHeaderReq.addHeader(HttpHeaders.COOKIE, AuthInterceptor.SESSION_COOKIE + "=valid-session");
        MockHttpServletResponse crossSiteHeaderRes = new MockHttpServletResponse();
        assertThat(interceptor.beforeHandshake(
            new ServletServerHttpRequest(crossSiteHeaderReq),
            new ServletServerHttpResponse(crossSiteHeaderRes),
            wsHandler,
            new HashMap<>()
        )).isFalse();
        assertThat(crossSiteHeaderRes.getStatus()).isEqualTo(403);

        // Valid Origin but missing session cookie -> 401
        MockHttpServletRequest unauthReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        unauthReq.addHeader(HttpHeaders.ORIGIN, "http://localhost:5173");
        unauthReq.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse unauthRes = new MockHttpServletResponse();
        assertThat(interceptor.beforeHandshake(
            new ServletServerHttpRequest(unauthReq),
            new ServletServerHttpResponse(unauthRes),
            wsHandler,
            new HashMap<>()
        )).isFalse();
        assertThat(unauthRes.getStatus()).isEqualTo(401);

        // Valid Origin + Sec-Fetch-Site + valid session cookie -> allowed & session attached
        MockHttpServletRequest validReq = new MockHttpServletRequest("GET", "/api/exercises/1/terminal");
        validReq.addHeader(HttpHeaders.ORIGIN, "http://localhost:5173");
        validReq.addHeader("Sec-Fetch-Site", "same-origin");
        validReq.addHeader(HttpHeaders.COOKIE, AuthInterceptor.SESSION_COOKIE + "=valid-session");
        MockHttpServletResponse validRes = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();
        assertThat(interceptor.beforeHandshake(
            new ServletServerHttpRequest(validReq),
            new ServletServerHttpResponse(validRes),
            wsHandler,
            attrs
        )).isTrue();
        assertThat(attrs.get(AuthInterceptor.SESSION_ATTR)).isEqualTo(user);
    }

    @Test
    void authLoginAndLogoutCookiesEnforceHttpOnlyAndSameSiteLax() {
        AuthService authService = mock(AuthService.class);
        UserView user = new UserView(UUID.randomUUID(), "alice", "USER", false, Instant.parse("2026-12-01T00:00:00Z"));
        when(authService.login(anyString(), anyString(), anyString()))
            .thenReturn(new AuthService.LoginResult("raw-session-token", user));

        AuthController controller = new AuthController(authService);

        MockHttpServletRequest loginReq = new MockHttpServletRequest("POST", "/api/auth/login");
        loginReq.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse loginRes = new MockHttpServletResponse();
        controller.login(new LoginRequest("alice", "secret123"), loginReq, loginRes);

        String loginCookie = loginRes.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(loginCookie)
            .isNotNull()
            .contains(AuthInterceptor.SESSION_COOKIE + "=raw-session-token")
            .contains("HttpOnly")
            .contains("SameSite=Lax")
            .contains("Path=/");

        MockHttpServletRequest logoutReq = new MockHttpServletRequest("POST", "/api/auth/logout");
        logoutReq.setAttribute(AuthInterceptor.SESSION_ATTR, new UserSession(user.id(), "alice", "USER", "hash"));
        MockHttpServletResponse logoutRes = new MockHttpServletResponse();
        controller.logout(logoutReq, logoutRes);

        String logoutCookie = logoutRes.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(logoutCookie)
            .isNotNull()
            .contains(AuthInterceptor.SESSION_COOKIE + "=")
            .contains("HttpOnly")
            .contains("SameSite=Lax")
            .contains("Max-Age=0");
    }
}
