package com.ai.agentlearning.knowledge;

import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;

/** 纯政策提问缺少证据时直接返回。没有启动 Agent，自然也没有新的 Redis 快照。 */
public final class KnowledgeFallback extends AgentResultEvent {
    public KnowledgeFallback(KnowledgeResult status) {
        super(Msg.builder().role(MsgRole.ASSISTANT).textContent(status == KnowledgeResult.EMPTY
                ? "暂时没有查到相关规定，无法确认这项政策。"
                : "暂时无法确认这项政策，请稍后再试。").build());
    }
}
