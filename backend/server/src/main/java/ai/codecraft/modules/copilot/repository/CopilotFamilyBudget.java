package ai.codecraft.modules.copilot.repository;

import java.time.Instant;
import ai.codecraft.common.exception.BusinessException;
import ai.codecraft.modules.copilot.model.exception.CopilotErrorCode;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Update;

/** All writes join the owning admission/dispatch/observation transaction. */
public interface CopilotFamilyBudget {
    @Insert("INSERT INTO copilot_family_budget(root_task_id,exercise_id,max_model_calls,max_tool_steps,deadline_at) VALUES(#{id}::uuid,#{exercise}::uuid,#{calls},#{steps},#{deadline})")
    void family(String id, String exercise, int calls, int steps, Instant deadline);

    @Update("UPDATE copilot_task SET root_task_id=(SELECT root_task_id FROM copilot_task WHERE id=#{parent}::uuid) WHERE id=#{id}::uuid")
    void inheritFamily(String id, String parent);

    @Insert("""
        WITH admitted AS (UPDATE copilot_family_budget SET reserved_model_calls=reserved_model_calls+1
          WHERE root_task_id=(SELECT root_task_id FROM copilot_task WHERE id=#{task}::uuid) AND deadline_at>#{now}
          AND reserved_model_calls+settled_model_calls+unknown_model_calls<max_model_calls RETURNING root_task_id)
        INSERT INTO copilot_budget_charge(charge_id,root_task_id,task_id,kind,state,created_at)
        SELECT #{charge}::uuid,root_task_id,#{task}::uuid,#{kind},'RESERVED',#{now} FROM admitted
        """)
    int reserveCharge(String task, String charge, String kind, Instant now);

    default void reserveCall(String task, String charge, String kind, Instant now) {
        if (reserveCharge(task, charge, kind, now) != 1) throw new BusinessException(CopilotErrorCode.COPILOT_BUDGET_EXHAUSTED);
    }

    @Update("""
        WITH moved AS (UPDATE copilot_budget_charge SET state=CASE WHEN #{unknown} THEN 'UNKNOWN_OCCUPIED' ELSE 'SETTLED' END,settled_at=#{now}
          WHERE charge_id=#{charge}::uuid AND state='RESERVED' RETURNING root_task_id)
        UPDATE copilot_family_budget b SET reserved_model_calls=reserved_model_calls-1,
          settled_model_calls=settled_model_calls+CASE WHEN #{unknown} THEN 0 ELSE 1 END,
          unknown_model_calls=unknown_model_calls+CASE WHEN #{unknown} THEN 1 ELSE 0 END
          FROM moved WHERE b.root_task_id=moved.root_task_id
        """)
    int closeCharge(String charge, boolean unknown, Instant now);

    @Update("UPDATE copilot_family_budget SET used_tool_steps=used_tool_steps+#{count} WHERE root_task_id=(SELECT root_task_id FROM copilot_task WHERE id=#{task}::uuid) AND deadline_at>#{now} AND used_tool_steps+#{count}<=max_tool_steps")
    int chargeSteps(String task, int count, Instant now);

    default void consumeSteps(String task, int count, Instant now) {
        if (count < 1 || chargeSteps(task, count, now) != 1) throw new BusinessException(CopilotErrorCode.COPILOT_BUDGET_EXHAUSTED);
    }
}
