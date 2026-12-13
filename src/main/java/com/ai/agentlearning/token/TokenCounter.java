package com.ai.agentlearning.token;

import com.ai.agentlearning.config.TokenBudgetProperties;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ToolSchema;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 基于 tiktoken 的精确 token 计量器，供短期记忆的裁剪与调用前准入共用。
 *
 * <p>AgentScope SDK 只在模型调用<b>之后</b>通过 {@code ChatUsage} 给出用量，无法用于前置准入；
 * 因此这里用 jtokkit 在调用前对文本计数。它是纯函数式的本地计算：不访问网络、不读写状态，
 * 因此多实例部署下每个 Pod 用同一份 encoding 得到一致结果，无需共享存储。
 *
 * <p>文本按模型编码计量，工具定义和非文本块按 JSON 估算。
 */
@Component
public class TokenCounter {

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** 每条消息的结构开销（role 字段、消息边界等序列化 token），取保守上界。 */
    private static final int PER_MESSAGE_OVERHEAD = 8;

    /** jtokkit 编码注册表；默认实现会按需加载编码表，线程安全，可跨请求共享。 */
    private final EncodingRegistry registry = Encodings.newDefaultEncodingRegistry();

    /** 预算配置，提供编码名。 */
    @Resource
    private TokenBudgetProperties properties;

    /** 启动时解析好的编码实例；编码表较大，解析一次后复用。 */
    private Encoding encoding;

    /** 启动时按配置的编码名解析 tiktoken 编码；未知编码名直接失败，避免静默退化成错误计数。 */
    @PostConstruct
    public void init() {
        Optional<EncodingType> type = EncodingType.fromName(properties.encoding());
        if (type.isEmpty()) {
            throw new IllegalArgumentException("Unsupported token encoding: " + properties.encoding());
        }
        this.encoding = registry.getEncoding(type.get());
    }

    /**
     * 统计一段纯文本占用的 token 数。
     *
     * @param text 待计数文本；null 按 0 处理
     * @return tiktoken 精确 token 数
     */
    public int count(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return encoding.countTokens(text);
    }

    /**
     * 统计一组消息作为模型输入占用的 token 数（含每条消息的结构开销）。
     *
     * @param messages 消息列表；null 按空列表处理
     * @return 整组消息的 token 数上界估计
     */
    public int countMessages(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (Msg message : messages) {
            total += PER_MESSAGE_OVERHEAD + count(message.getTextContent());
            for (var block : message.getContent()) {
                if (!(block instanceof io.agentscope.core.message.TextBlock)) total += jsonTokens(block);
            }
        }
        return total;
    }

    public int countTools(List<ToolSchema> tools) {
        return tools == null || tools.isEmpty() ? 0 : jsonTokens(tools) + 12 * tools.size();
    }

    private int jsonTokens(Object value) {
        try {
            return count(JSON.writeValueAsString(value));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException("工具内容无法计量",ex);
        }
    }
}
