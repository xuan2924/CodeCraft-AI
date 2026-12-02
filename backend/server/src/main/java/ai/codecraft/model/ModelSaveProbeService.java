package ai.codecraft.model;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.model.ModelDtos.ModelConfigRequest;
import ai.codecraft.model.ModelDtos.ModelConfigView;
import ai.codecraft.model.ModelDtos.ModelSaveResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Saves a model config and synchronously probes it, keeping that orchestration out of the HTTP layer. */
@Service
public class ModelSaveProbeService {
    private final ModelConfigService configService;
    private final ModelGateway gateway;

    public ModelSaveProbeService(ModelConfigService configService, ModelGateway gateway) {
        this.configService = configService;
        this.gateway = gateway;
    }

    public ModelSaveResult createPersonal(UserSession user, ModelConfigRequest body) {
        return probePersonalSave(user, configService.createPersonal(user, body));
    }

    public ModelSaveResult updatePersonal(UserSession user, UUID configId, ModelConfigRequest body) {
        return probePersonalSave(user, configService.updatePersonal(user, configId, body));
    }

    public ModelSaveResult upsertPlatform(UserSession admin, String roleBinding, ModelConfigRequest body) {
        ModelConfigView saved = configService.upsertPlatform(admin, roleBinding, body);
        ModelTarget target = configService.resolvePlatformRole(roleBinding);
        return new ModelSaveResult(saved, gateway.testConnection(admin.userId(), target));
    }

    private ModelSaveResult probePersonalSave(UserSession user, ModelConfigView saved) {
        ModelTarget target = configService.resolvePersonal(user.userId(), saved.id());
        return new ModelSaveResult(saved, gateway.testConnection(user.userId(), target));
    }
}
