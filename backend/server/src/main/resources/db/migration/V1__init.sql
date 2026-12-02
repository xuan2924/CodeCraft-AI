-- CodeCraft-AI v2 clean baseline schema (14 tables, real foreign keys with ON DELETE CASCADE, zero hidden triggers).

CREATE TABLE users (
    id uuid PRIMARY KEY,
    username text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    role text NOT NULL CHECK (role IN ('ADMIN', 'USER')),
    disabled boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE model_configs (
    id uuid PRIMARY KEY,
    owner_user_id uuid REFERENCES users(id) ON DELETE CASCADE,
    scope text NOT NULL CHECK (scope IN ('PERSONAL', 'PLATFORM')),
    role_binding text CHECK (role_binding IN ('INTERVIEWER', 'EVALUATOR')),
    name text NOT NULL,
    preset text NOT NULL DEFAULT 'CUSTOM',
    protocol text NOT NULL CHECK (protocol IN ('OPENAI_CHAT', 'OPENAI_RESPONSES', 'ANTHROPIC')),
    base_url text NOT NULL,
    model_id text NOT NULL,
    api_key_ciphertext bytea NOT NULL,
    api_key_iv bytea NOT NULL,
    context_window integer NOT NULL DEFAULT 128000,
    max_output_tokens integer NOT NULL DEFAULT 8192,
    thinking_mode text NOT NULL DEFAULT 'OFF' CHECK (thinking_mode IN ('OFF', 'ON')),
    reasoning_effort text,
    thinking_budget_tokens integer,
    temperature double precision,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_model_configs_scope_binding CHECK (
        (scope = 'PERSONAL' AND owner_user_id IS NOT NULL AND role_binding IS NULL)
        OR (scope = 'PLATFORM' AND owner_user_id IS NULL AND role_binding IS NOT NULL)
    )
);
CREATE INDEX idx_model_configs_owner ON model_configs(owner_user_id) WHERE owner_user_id IS NOT NULL;
CREATE UNIQUE INDEX idx_model_configs_platform_role ON model_configs(role_binding) WHERE scope = 'PLATFORM' AND role_binding IS NOT NULL;
CREATE UNIQUE INDEX idx_model_configs_personal_name ON model_configs(owner_user_id, lower(name)) WHERE scope = 'PERSONAL';

CREATE TABLE user_skills (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name text NOT NULL,
    description text NOT NULL,
    content text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX idx_user_skills_user_name_lower ON user_skills(user_id, lower(name));

CREATE TABLE exercises (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    problem_id text NOT NULL,
    problem_title text NOT NULL,
    sandbox_node_id text NOT NULL DEFAULT 'default',
    state text NOT NULL CHECK (state IN ('READY', 'ACTIVE', 'ENDED')),
    stage text NOT NULL DEFAULT 'BASE' CHECK (stage IN ('BASE', 'CHALLENGE')),
    revision bigint NOT NULL DEFAULT 0,
    duration_seconds integer NOT NULL DEFAULT 2700,
    started_at timestamptz,
    ended_at timestamptz,
    selected_model_id uuid REFERENCES model_configs(id) ON DELETE SET NULL,
    approval_mode text NOT NULL DEFAULT 'AUTO' CHECK (approval_mode IN ('ASK', 'AUTO')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_exercises_user_created ON exercises(user_id, created_at DESC);
CREATE INDEX idx_exercises_user_unfinished ON exercises(user_id, created_at DESC, id DESC) WHERE state <> 'ENDED';

CREATE TABLE test_runs (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    target text NOT NULL CHECK (target IN ('BASE', 'CHALLENGE')),
    revision bigint NOT NULL,
    state text NOT NULL CHECK (state IN ('RUNNING', 'PASSED', 'FAILED', 'COMPILE_ERROR', 'TIMEOUT', 'CANCELLED', 'ERROR')),
    passed_count integer NOT NULL DEFAULT 0,
    failed_count integer NOT NULL DEFAULT 0,
    error_count integer NOT NULL DEFAULT 0,
    skipped_count integer NOT NULL DEFAULT 0,
    compile_ms bigint NOT NULL DEFAULT 0,
    test_ms bigint NOT NULL DEFAULT 0,
    cases_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    compile_errors_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    output text NOT NULL DEFAULT '',
    started_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);
CREATE INDEX idx_test_runs_exercise ON test_runs(exercise_id, started_at DESC);
CREATE UNIQUE INDEX idx_test_runs_one_running ON test_runs(exercise_id) WHERE state = 'RUNNING';

CREATE TABLE command_runs (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    source text NOT NULL CHECK (source IN ('USER', 'COPILOT')),
    command text NOT NULL,
    directory text NOT NULL DEFAULT '',
    state text NOT NULL CHECK (state IN ('RUNNING', 'EXITED', 'TIMEOUT', 'CANCELLED', 'ERROR')),
    exit_code integer,
    base_revision bigint NOT NULL,
    result_revision bigint,
    changed_paths_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    output text NOT NULL DEFAULT '',
    started_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);
CREATE INDEX idx_command_runs_exercise ON command_runs(exercise_id, started_at DESC);
CREATE UNIQUE INDEX idx_command_runs_one_running ON command_runs(exercise_id) WHERE state = 'RUNNING';

CREATE TABLE copilot_conversations (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    title text NOT NULL DEFAULT 'Default',
    summary_text text,
    summary_through_seq integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_copilot_conv_exercise ON copilot_conversations(exercise_id, created_at ASC);

CREATE TABLE copilot_tasks (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    conversation_id uuid NOT NULL REFERENCES copilot_conversations(id) ON DELETE CASCADE,
    parent_task_id uuid REFERENCES copilot_tasks(id) ON DELETE CASCADE,
    kind text NOT NULL DEFAULT 'MAIN' CHECK (kind IN ('MAIN', 'SUBAGENT')),
    state text NOT NULL CHECK (state IN ('RUNNING', 'WAITING_APPROVAL', 'COMPLETED', 'CANCELLED', 'FAILED', 'INTERRUPTED')),
    prompt text NOT NULL,
    result_summary text,
    error_message text,
    started_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);
CREATE INDEX idx_copilot_tasks_conv ON copilot_tasks(conversation_id, started_at DESC);
CREATE UNIQUE INDEX idx_copilot_tasks_one_active_main
    ON copilot_tasks(conversation_id)
    WHERE kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL');

CREATE TABLE copilot_messages (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES copilot_conversations(id) ON DELETE CASCADE,
    seq integer NOT NULL,
    role text NOT NULL CHECK (role IN ('USER', 'ASSISTANT', 'TOOL', 'SYSTEM')),
    content text NOT NULL DEFAULT '',
    thinking text,
    tool_calls_json jsonb,
    tool_call_id text,
    tool_name text,
    provider_protocol text,
    subagent_task_id uuid REFERENCES copilot_tasks(id) ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (conversation_id, seq)
);

CREATE TABLE copilot_followups (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES copilot_conversations(id) ON DELETE CASCADE,
    prompt text NOT NULL,
    state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED', 'DISPATCHED', 'CANCELLED')),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_copilot_followups_conv ON copilot_followups(conversation_id, created_at ASC);

CREATE TABLE copilot_btw_messages (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    conversation_id uuid NOT NULL REFERENCES copilot_conversations(id) ON DELETE CASCADE,
    role text NOT NULL CHECK (role IN ('USER', 'ASSISTANT')),
    content text NOT NULL,
    thinking text,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_copilot_btw_conv ON copilot_btw_messages(conversation_id, created_at ASC);

CREATE TABLE interviewer_messages (
    id uuid PRIMARY KEY,
    exercise_id uuid NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
    mode text NOT NULL CHECK (mode IN ('CLARIFY', 'HINT', 'DEFENSE')),
    hint_level integer,
    role text NOT NULL CHECK (role IN ('USER', 'ASSISTANT')),
    content text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_interviewer_exercise ON interviewer_messages(exercise_id, created_at ASC);

CREATE TABLE evaluation_reports (
    exercise_id uuid PRIMARY KEY REFERENCES exercises(id) ON DELETE CASCADE,
    state text NOT NULL CHECK (state IN ('QUEUED', 'RUNNING', 'READY', 'FAILED')),
    model_name text,
    content_markdown text NOT NULL DEFAULT '',
    summary_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    error_message text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE llm_usage_logs (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    exercise_id uuid REFERENCES exercises(id) ON DELETE SET NULL,
    model_config_id uuid REFERENCES model_configs(id) ON DELETE SET NULL,
    scope text NOT NULL DEFAULT 'PERSONAL' CHECK (scope IN ('PERSONAL', 'PLATFORM')),
    source text NOT NULL CHECK (source IN ('COPILOT', 'SUBAGENT', 'BTW', 'COMPACTION', 'INTERVIEWER', 'EVALUATOR', 'PROXY', 'TEST')),
    model_id text NOT NULL,
    protocol text NOT NULL CHECK (protocol IN ('OPENAI_CHAT', 'OPENAI_RESPONSES', 'ANTHROPIC')),
    input_tokens integer NOT NULL DEFAULT 0,
    cached_tokens integer NOT NULL DEFAULT 0,
    output_tokens integer NOT NULL DEFAULT 0,
    latency_ms bigint NOT NULL DEFAULT 0,
    status text NOT NULL DEFAULT 'OK',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_llm_usage_user ON llm_usage_logs(user_id, scope, created_at DESC);
CREATE INDEX idx_llm_usage_exercise ON llm_usage_logs(exercise_id, created_at DESC) WHERE exercise_id IS NOT NULL;
CREATE INDEX idx_llm_usage_scope ON llm_usage_logs(scope, model_config_id, created_at DESC);
