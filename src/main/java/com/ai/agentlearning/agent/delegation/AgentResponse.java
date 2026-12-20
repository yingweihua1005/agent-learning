package com.ai.agentlearning.agent.delegation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;

/**
 * 返回给主模型的工具结果。业务失败也走正常的工具返回通道，使其他并行分支可以完成。
 * 管理层负责决定追问、继续委派还是汇总。这里不传密钥、原始异常或子模型的中间发言。
 */
public record AgentResponse(String taskId, String agentId, AgentStatus status, String message,
                            JsonNode data, String errorCode) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public ToolResultBlock asToolResult() {
        return ToolResultBlock.text(JSON.valueToTree(this).toString());
    }
}
