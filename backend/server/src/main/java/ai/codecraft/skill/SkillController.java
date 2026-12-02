package ai.codecraft.skill;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.skill.SkillService.SkillRequest;
import ai.codecraft.skill.SkillService.SkillView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/skills")
public class SkillController {
    private final SkillService skillService;

    public SkillController(SkillService skillService) {
        this.skillService = skillService;
    }

    @GetMapping
    public ApiResponse<List<SkillView>> list(HttpServletRequest req) {
        return ApiResponse.ok(skillService.list(AuthInterceptor.current(req)));
    }

    @PostMapping
    public ApiResponse<SkillView> create(@RequestBody SkillRequest body, HttpServletRequest req) {
        return ApiResponse.ok(skillService.create(AuthInterceptor.current(req), body));
    }

    @PutMapping("/{id}")
    public ApiResponse<SkillView> update(@PathVariable UUID id, @RequestBody SkillRequest body, HttpServletRequest req) {
        return ApiResponse.ok(skillService.update(AuthInterceptor.current(req), id, body));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable UUID id, HttpServletRequest req) {
        skillService.delete(AuthInterceptor.current(req), id);
        return ApiResponse.ok();
    }
}
