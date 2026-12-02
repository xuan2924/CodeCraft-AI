-- Append-only v3 constraints and usage-scope migration. V1__init.sql stays immutable as the baseline.

-- model_configs: scope/owner/role-binding coherence and case-insensitive personal names.
ALTER TABLE model_configs
    ADD CONSTRAINT chk_model_configs_scope_binding CHECK (
        (scope = 'PERSONAL' AND owner_user_id IS NOT NULL AND role_binding IS NULL)
        OR (scope = 'PLATFORM' AND owner_user_id IS NULL AND role_binding IS NOT NULL)
    );
CREATE UNIQUE INDEX idx_model_configs_personal_name ON model_configs(owner_user_id, lower(name)) WHERE scope = 'PERSONAL';

-- user_skills: replace the case-sensitive UNIQUE(user_id, name) with a functional unique index.
ALTER TABLE user_skills DROP CONSTRAINT IF EXISTS user_skills_user_id_name_key;
CREATE UNIQUE INDEX idx_user_skills_user_name_lower ON user_skills(user_id, lower(name));

-- Unfinished-list query and single-running guards.
CREATE INDEX idx_exercises_user_unfinished ON exercises(user_id, created_at DESC, id DESC) WHERE state <> 'ENDED';
CREATE UNIQUE INDEX idx_test_runs_one_running ON test_runs(exercise_id) WHERE state = 'RUNNING';
CREATE UNIQUE INDEX idx_command_runs_one_running ON command_runs(exercise_id) WHERE state = 'RUNNING';
CREATE UNIQUE INDEX idx_copilot_tasks_one_active_main
    ON copilot_tasks(conversation_id)
    WHERE kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL');

-- llm_usage_logs: usage scope, platform config attribution, and protocol CHECK.
-- 'UNKNOWN' keeps failure-only rows recordable when the target is never resolved
-- (rate limit, SSRF rejection, body limit, or stream failure before target resolution).
ALTER TABLE llm_usage_logs
    ADD COLUMN model_config_id uuid REFERENCES model_configs(id) ON DELETE SET NULL,
    ADD COLUMN scope text NOT NULL DEFAULT 'PERSONAL' CHECK (scope IN ('PERSONAL', 'PLATFORM')),
    ADD CONSTRAINT chk_llm_usage_protocol
        CHECK (protocol IN ('OPENAI_CHAT', 'OPENAI_RESPONSES', 'ANTHROPIC', 'UNKNOWN'));

DROP INDEX idx_llm_usage_user;
CREATE INDEX idx_llm_usage_user ON llm_usage_logs(user_id, scope, created_at DESC);
CREATE INDEX idx_llm_usage_scope ON llm_usage_logs(scope, model_config_id, created_at DESC);
