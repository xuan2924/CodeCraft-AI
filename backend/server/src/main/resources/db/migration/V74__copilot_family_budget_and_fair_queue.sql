ALTER TABLE copilot_task ADD COLUMN root_task_id uuid,
  ADD COLUMN runnable_sequence bigserial NOT NULL,
  ADD COLUMN recent_progress_signatures text[] NOT NULL DEFAULT '{}';
UPDATE copilot_task SET root_task_id=id;
ALTER TABLE copilot_task ALTER COLUMN root_task_id SET NOT NULL;
CREATE INDEX copilot_task_family_queue ON copilot_task(root_task_id,runnable_sequence);

CREATE TABLE copilot_family_budget (
  root_task_id uuid PRIMARY KEY REFERENCES copilot_task(id) ON DELETE CASCADE,
  exercise_id uuid NOT NULL, deadline_at timestamptz NOT NULL,
  max_model_calls integer NOT NULL CHECK(max_model_calls>0),
  reserved_model_calls integer NOT NULL DEFAULT 0 CHECK(reserved_model_calls>=0),
  settled_model_calls integer NOT NULL DEFAULT 0 CHECK(settled_model_calls>=0),
  unknown_model_calls integer NOT NULL DEFAULT 0 CHECK(unknown_model_calls>=0),
  CHECK(reserved_model_calls+settled_model_calls+unknown_model_calls<=max_model_calls),
  max_tool_steps integer NOT NULL CHECK(max_tool_steps>0),
  used_tool_steps integer NOT NULL DEFAULT 0 CHECK(used_tool_steps BETWEEN 0 AND max_tool_steps)
);
CREATE TABLE copilot_budget_charge (
  charge_id uuid PRIMARY KEY, root_task_id uuid NOT NULL REFERENCES copilot_family_budget(root_task_id) ON DELETE CASCADE,
  task_id uuid NOT NULL, kind text NOT NULL CHECK(kind IN ('TURN','COMPACTION')),
  state text NOT NULL CHECK(state IN ('RESERVED','SETTLED','UNKNOWN_OCCUPIED')),
  created_at timestamptz NOT NULL, settled_at timestamptz
);
CREATE INDEX copilot_budget_charge_family ON copilot_budget_charge(root_task_id);
-- Historical tasks keep their own identity. Never grant fresh dispatch authority on upgrade.
INSERT INTO copilot_family_budget(root_task_id,exercise_id,deadline_at,max_model_calls,max_tool_steps)
SELECT id,exercise_id,created_at,12,32 FROM copilot_task;
