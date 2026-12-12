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
 * <p><b>计数口径</b>：只有纯文本消息参与计数，工具定义（{@code ToolSchema}）当前工程不使用
 * （Agent 不带工具），但保留入口以便将来接入；每条消息的固定开销（角色标记、消息分隔）
 * 用一个保守常数计入，避免低估导致准入漏放。这个口径是"估算中的精确"——文本部分逐 token
 * 精确，结构开销用上界近似，整体偏保守（宁可少放，不可超限）。
 */
@Component
public class TokenCounter {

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
     * <p>只取 {@code getTextContent()}：当前工程消息体是纯文本，没有多模态内容块。
     * 角色（USER/ASSISTANT）本身也占 token，用固定开销计入而不是忽略。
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
        }
        return total;
    }

    /**
     * 统计工具定义占用的 token 数。当前工程不使用工具，恒为 0；
     * 保留方法是为了让准入计算口径完整——将来接入工具时只需在此实现序列化计数，
     * 调用方（准入中间件）无需改动。
     *
     * @param tools 工具定义列表；当前恒为空
     * @return 工具定义的 token 数，当前实现恒为 0
     */
    public int countTools(List<ToolSchema> tools) {
        return 0;
    }
}
