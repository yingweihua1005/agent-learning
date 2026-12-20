package com.ai.agentlearning.memory;

import com.ai.agentlearning.observability.TurnTrace;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

public class MemoryTools {
    /** 写记忆工具名；TokenBudgetMiddleware 在记忆不可用时按此名精确移除，其余工具保留。 */
    public static final String SAVE_TOOL_NAME = "memory_save";

    @Tool(name = SAVE_TOOL_NAME, description = "提交一条当前用户本人明确表达的稳定属性或长期偏好，禁止保存临时请求。")
    public String save(@ToolParam(name="key",description="允许的属性名") String key,
                       @ToolParam(name="value",description="允许的规范值") String value,
                       @ToolParam(name="evidence",description="包含该值的本轮原文完整短句") String evidence,
                       RuntimeContext context) {
        MemoryRun run = context.get(MemoryRun.KEY);
        var save = TurnTrace.from(context).child("MEMORY_SAVE","记忆候选");
        if (run == null || run.epoch == 0) {
            save.end("SKIPPED");
            return "未开启记忆";
        }
        synchronized (run.pending) {
            run.usedTool = true;
            var candidate = new MemoryPolicy.Candidate(key,value,evidence);
            if (!MemoryPolicy.accepts(run.question,candidate,false)) {
                save.end("REJECTED");
                return "未通过校验，请勿重试";
            }
            // 收集候选记忆放 pending 中，此时并不写入，等待回答成功后统一写入
            run.pending.put(key,candidate);
            save.attr("pending",run.pending.size()).end("SUCCESS");
            return "已收集候选，回答成功后才提交，不能确认已保存";
        }
    }
}
