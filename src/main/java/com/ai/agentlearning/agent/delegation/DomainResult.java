package com.ai.agentlearning.agent.delegation;

import static com.ai.agentlearning.agent.delegation.AgentStatus.*;

import com.ai.agentlearning.agent.sub.Domain;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import java.util.List;
import java.util.Set;

/** 将测试 MCP 的文本协议转换成可信业务字段。模型只能选择操作，不能自己签发 COMPLETED。 */
public record DomainResult(AgentStatus status, JsonNode data, String errorCode) {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public static DomainResult error(AgentStatus status, String code) {
        return new DomainResult(status, null, code);
    }

    /** 按真实返回结构区分集合与单笔结果。详情的业务编号必须匹配已经核验的入参。 */
    public static DomainResult read(Domain domain, Set<String> verified, ToolResultBlock block) {
        if (block.getState() == ToolResultState.DENIED) return error(DENIED, "ACCESS_DENIED");
        String text = block.getOutput().stream().filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast).map(TextBlock::getText).findFirst().orElse("").strip();
        // SDK 2.0.5 的 text/of 可能返回 RUNNING。只有收到完整合法的 JSON 才能认定查询成功。
        if (block.getState() != ToolResultState.SUCCESS && block.getState() != ToolResultState.RUNNING) {
            if (text.contains("不存在或不属于当前用户")) return error(NOT_FOUND, "NOT_FOUND");
            if (text.contains("身份校验失败")) return error(DENIED, "ACCESS_DENIED");
            return error(UNAVAILABLE, "MCP_ERROR");
        }
        if (text.startsWith("[mcp-timing] ")) text = text.substring(text.indexOf('\n') + 1);
        try {
            JsonNode body = JSON.readTree(text);
            if (body.isArray()) {
                if (body.isEmpty()) return error(NOT_FOUND, "EMPTY");
                var rows = JSON.createArrayNode();
                for (var row : body) rows.add(project(domain, row));
                return new DomainResult(COMPLETED, rows, null);
            }
            if (body.path(domain.idField()).isTextual() && verified.contains(body.path(domain.idField()).textValue())) {
                return new DomainResult(COMPLETED, project(domain, body), null);
            }
        } catch (JsonProcessingException | IllegalArgumentException badData) {
            // 损坏数据与查无记录含义不同。不能将未校验的原文传给模型或写入日志。
        }
        return error(FAILED, "INVALID_MCP_RESULT");
    }

    private static ObjectNode project(Domain domain, JsonNode row) {
        if (row.path(domain.idField()).asText("").isBlank() || !row.path(domain.idField()).isTextual()
                || !row.path(domain.statusField()).isTextual() || row.path(domain.statusField()).asText().isBlank()) {
            throw new IllegalArgumentException("缺少编号或状态");
        }
        ObjectNode safe = JSON.createObjectNode();
        for (String field : domain.fields()) {
            if (row.path(field).isValueNode()) safe.set(field, row.get(field));
        }
        // 嵌套对象也逐项选择，避免扩展 MCP 响应时将收货人、地址、签收人等字段带入上下文。
        if ("orderNo".equals(domain.idField()) && row.path("logistics").isObject()) {
            var logistics = safe.putObject("logistics");
            for (String field : List.of("status", "carrier", "trackingNo", "estimatedDelivery")) {
                JsonNode value = row.path("logistics").path(field);
                if (value.isTextual()) logistics.set(field, value);
            }
        }
        return safe;
    }
}
