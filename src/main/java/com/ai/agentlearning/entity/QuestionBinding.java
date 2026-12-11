package com.ai.agentlearning.entity;

/**
 * 请求键首次使用时保存的绑定；失败后允许重跑，但原会话和原提问摘要保持不变。
 *
 * <p>绑定独立于执行尝试：请求键在首问尚未拿到 sessionId 时就已经确定，
 * 因此即使首帧丢失、客户端没收到 sessionId，也能凭同一个 requestId 找回原会话。
 * 提问只存 SHA-256 摘要而不存正文，避免幂等表再保存一份用户提问。
 *
 * @param sessionId    与该请求绑定的会话标识
 * @param questionHash 原始提问的 SHA-256 十六进制摘要，用于识别同键不同请求
 */
public record QuestionBinding(String sessionId, String questionHash) {
}
