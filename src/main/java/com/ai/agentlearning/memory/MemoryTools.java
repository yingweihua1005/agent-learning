package com.ai.agentlearning.memory;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

public class MemoryTools {
    @Tool(name = "memory_save", description = "提交一条当前用户本人明确表达的稳定属性或长期偏好，禁止保存临时请求。")
    public String save(@ToolParam(name="key",description="允许的属性名") String key,
                       @ToolParam(name="value",description="允许的规范值") String value,
                       @ToolParam(name="evidence",description="包含该值的本轮原文完整短句") String evidence,
                       RuntimeContext context) {
        MemoryRun run = context.get(MemoryRun.KEY);
        if (run == null || run.epoch == 0) return "未开启记忆";
        synchronized (run.pending) {
            run.usedTool = true;
            var candidate = new MemoryPolicy.Candidate(key,value,evidence);
            if (!MemoryPolicy.accepts(run.question,candidate,false)) return "未通过校验，请勿重试";
            run.pending.put(key,candidate);
            return "已收集候选，回答成功后才提交，不能确认已保存";
        }
    }
}
