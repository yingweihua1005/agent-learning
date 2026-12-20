package com.ai.agentlearning.knowledge;

import com.ai.agentlearning.observability.TurnTrace;
import com.ai.agentlearning.memory.MemoryRun;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

/** 主助手只能提供查询词。授权、库名、召回数量和追踪标识均由服务端决定。 */
public record KnowledgeTools(KnowledgeRecall recall) implements AgentTool {
    public static final String NAME = "knowledge_search";

    @Override public String getName() { return NAME; }
    @Override public boolean isReadOnly() { return true; }
    @Override public String getDescription() {
        return "检索平台规则、费用、赔付、售后流程和服务时效。本轮资料不足时补查，不查询个人订单或工单。";
    }
    @Override public Map<String, Object> getParameters() {
        return Map.of("type", "object", "required", List.of("query"), "additionalProperties", false,
                "properties", Map.of("query", Map.of("type", "string", "maxLength", 600,
                        "description", "独立的知识问题，省略账号、单号及无关对话")));
    }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        var context = param.getRuntimeContext();
        MemoryRun memory = context == null ? null : context.get(MemoryRun.KEY);
        if (memory != null) memory.usedTool = true;
        var input = param.getInput();
        if (input.size() != 1 || !(input.get("query") instanceof String query)
                || query.isBlank() || query.length() > 600) {
            TurnTrace.from(context).child("RAG_SEARCH","知识工具补查").attr("reason","INVALID_ARGUMENTS").end("REJECTED");
            return Mono.just(ToolResultBlock.text(KnowledgeResult.INVALID.name()));
        }
        return recall.search(context, query).map(result -> ToolResultBlock.text(result.name()));
    }
}
