package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.redis.RedisStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Thin HTTP routing controller for the Host LLM Proxy; delegates all proxy logic to {@link LlmProxyService}
 * and ensures committed streaming responses never rethrow {@link BusinessException} into global error handlers.
 */
@RestController
public class LlmProxyController {
    public static final int MAX_BODY_BYTES = LlmProxyService.MAX_BODY_BYTES;
    private static final Logger LOG = LoggerFactory.getLogger(LlmProxyController.class);

    private final LlmProxyService proxyService;

    @Autowired
    public LlmProxyController(LlmProxyService proxyService) {
        this.proxyService = proxyService;
    }

    public LlmProxyController(
        ProxyTokenService tokenService,
        ModelConfigService configService,
        ExerciseService exerciseService,
        RedisStateService redis,
        SsrfGuard ssrfGuard,
        ObjectMapper mapper,
        ExecutorService virtualExecutor,
        AppProperties properties
    ) {
        this(new LlmProxyService(
            tokenService,
            configService,
            exerciseService,
            redis,
            ssrfGuard,
            mapper,
            virtualExecutor,
            properties
        ));
    }

    @RequestMapping("/internal/llm-proxy/**")
    public void forward(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            proxyService.forward(req, res);
        } catch (BusinessException ex) {
            if (res.isCommitted()) {
                LOG.warn("Suppressing post-commit BusinessException on proxy response: {}", ex.getMessage());
                return;
            }
            throw ex;
        }
    }
}
