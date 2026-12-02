package ai.codecraft.copilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class CopilotControllerBtwNullBodyTest {
    @Test
    void btwWithNullBodyDelegatesNullPromptInsteadOfThrowingNpe() {
        CopilotAgentLoop agent = mock(CopilotAgentLoop.class);
        UserSession session = new UserSession(UUID.randomUUID(), "alice", "USER", "tok");
        UUID exerciseId = UUID.randomUUID();
        UUID convId = UUID.randomUUID();
        BtwMessageView reply = new BtwMessageView(UUID.randomUUID(), convId, "USER", "question", null, Instant.now());
        when(agent.askBtw(session, exerciseId, convId, "ctrl-1", null)).thenReturn(reply);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/btw");
        req.setAttribute(AuthInterceptor.SESSION_ATTR, session);

        ApiResponse<BtwMessageView> response =
            new CopilotController(agent).btw(exerciseId, convId, "ctrl-1", null, req);

        assertThat(response.data()).isSameAs(reply);
        verify(agent).askBtw(session, exerciseId, convId, "ctrl-1", null);
    }
}
