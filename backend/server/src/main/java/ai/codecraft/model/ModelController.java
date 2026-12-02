package ai.codecraft.model;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.model.ModelDtos.ModelConfigRequest;
import ai.codecraft.model.ModelDtos.ModelConfigView;
import ai.codecraft.model.ModelDtos.ModelSaveResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.TestConnectionResult;
import ai.codecraft.model.ModelDtos.UsageSummary;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ModelController {
    private final ModelConfigService configService;
    private final ModelGateway gateway;

    public ModelController(ModelConfigService configService, ModelGateway gateway) {
        this.configService = configService;
        this.gateway = gateway;
    }

    @GetMapping("/api/models")
    public ApiResponse<List<ModelConfigView>> listPersonal(HttpServletRequest req) {
        return ApiResponse.ok(configService.listPersonal(AuthInterceptor.current(req)));
    }

    @PostMapping("/api/models")
    public ApiResponse<ModelSaveResult> createPersonal(@RequestBody ModelConfigRequest body, HttpServletRequest req) {
        UserSession user = AuthInterceptor.current(req);
        ModelConfigView saved = configService.createPersonal(user, body);
        return ApiResponse.ok(probePersonalSave(user, saved));
    }

    @PutMapping("/api/models/{id}")
    public ApiResponse<ModelSaveResult> updatePersonal(
        @PathVariable UUID id,
        @RequestBody ModelConfigRequest body,
        HttpServletRequest req
    ) {
        UserSession user = AuthInterceptor.current(req);
        ModelConfigView saved = configService.updatePersonal(user, id, body);
        return ApiResponse.ok(probePersonalSave(user, saved));
    }

    @DeleteMapping("/api/models/{id}")
    public ApiResponse<Void> deletePersonal(@PathVariable UUID id, HttpServletRequest req) {
        configService.deletePersonal(AuthInterceptor.current(req), id);
        return ApiResponse.ok();
    }

    @PostMapping("/api/models/{id}/test")
    public ApiResponse<TestConnectionResult> testPersonal(@PathVariable UUID id, HttpServletRequest req) {
        UserSession user = AuthInterceptor.current(req);
        ModelTarget target = configService.resolvePersonal(user.userId(), id);
        return ApiResponse.ok(gateway.testConnection(user.userId(), target));
    }

    @GetMapping("/api/models/usage")
    public ApiResponse<UsageSummary> usage(
        @RequestParam(required = false) UUID exerciseId,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(configService.usageSummary(AuthInterceptor.current(req).userId(), exerciseId));
    }

    @GetMapping("/api/admin/models")
    public ApiResponse<List<ModelConfigView>> listPlatform(HttpServletRequest req) {
        return ApiResponse.ok(configService.listPlatform(AuthInterceptor.current(req)));
    }

    @PutMapping("/api/admin/models/{roleBinding}")
    public ApiResponse<ModelSaveResult> upsertPlatform(
        @PathVariable String roleBinding,
        @RequestBody ModelConfigRequest body,
        HttpServletRequest req
    ) {
        UserSession admin = AuthInterceptor.current(req);
        String role = roleBinding.toUpperCase(Locale.ROOT);
        ModelConfigView saved = configService.upsertPlatform(admin, role, body);
        ModelTarget target = configService.resolvePlatformRole(role);
        return ApiResponse.ok(new ModelSaveResult(saved, gateway.testConnection(admin.userId(), target)));
    }

    @PostMapping("/api/admin/models/{roleBinding}/test")
    public ApiResponse<TestConnectionResult> testPlatform(@PathVariable String roleBinding, HttpServletRequest req) {
        UserSession admin = AuthInterceptor.current(req);
        AuthService.requireAdmin(admin);
        ModelTarget target = configService.resolvePlatformRole(roleBinding.toUpperCase(Locale.ROOT));
        return ApiResponse.ok(gateway.testConnection(admin.userId(), target));
    }

    @GetMapping("/api/admin/models/usage")
    public ApiResponse<UsageSummary> platformUsage(
        @RequestParam(required = false) UUID modelConfigId,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(configService.platformUsageSummary(AuthInterceptor.current(req), modelConfigId));
    }

    /** Save endpoints report connectivity synchronously so the client can surface a definitive result. */
    private ModelSaveResult probePersonalSave(UserSession user, ModelConfigView saved) {
        ModelTarget target = configService.resolvePersonal(user.userId(), saved.id());
        return new ModelSaveResult(saved, gateway.testConnection(user.userId(), target));
    }
}
