package com.ai.agentlearning.agent.delegation;

import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.agent.sub.ticket.TicketAgent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 编号的来源约束。主、子模型都可能从工具说明里复制示例编号，模型给出的委派文本不能充当证据。
 * 每次只从主会话已存在的消息快照取值。并行分支之间看不到尚未完成的结果，
 * 串行委派则能读取上一步经 Java 校验并写入工具消息的 orderNo。
 */
final class QueryEvidence {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9_-]+");
    private final Set<String> supplied = new HashSet<>();
    private final Set<String> verified = new HashSet<>();

    static QueryEvidence from(List<Msg> messages) {
        var evidence = new QueryEvidence();
        for (Msg message : messages) {
            if (message.getRole() == MsgRole.USER) {
                TOKEN.matcher(message.getTextContent()).results().forEach(match ->
                        evidence.supplied.add(match.group().toUpperCase(Locale.ROOT)));
            } else if (message.getRole() == MsgRole.TOOL) {
                message.getContentBlocks(ToolResultBlock.class).forEach(evidence::collect);
            }
        }
        return evidence;
    }

    private void collect(ToolResultBlock tool) {
        if (!OrderAgent.DOMAIN.name().equals(tool.getName()) && !TicketAgent.DOMAIN.name().equals(tool.getName())) return;
        for (var block : tool.getOutput()) {
            if (!(block instanceof TextBlock text)) continue;
            try {
                var response = JSON.readValue(text.getText(), AgentResponse.class);
                if (response == null || response.status() != AgentStatus.COMPLETED
                        || !tool.getName().equals(response.agentId()) || response.data() == null) continue;
                if (response.data().isArray()) response.data().forEach(this::addRow);
                else addRow(response.data());
            } catch (JsonProcessingException ignored) {
                // 旧版本或损坏的工具消息不能作为编号来源，缺信息时重新向用户确认。
            }
        }
    }

    private void addRow(JsonNode row) {
        for (String field : List.of("orderNo", "ticketNo")) {
            if (row.path(field).isTextual()) verified.add(field + "/" + row.path(field).asText());
        }
    }

    boolean allows(String field, String id) {
        return supplied.contains(id.toUpperCase(Locale.ROOT)) || verified.contains(field + "/" + id);
    }
}
