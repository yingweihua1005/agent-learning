package com.ai.agentlearning.knowledge;

import com.ai.agentlearning.config.KnowledgeProperties;
import java.util.regex.Pattern;

/** 明确政策咨询优先于个人查询。只有纯政策问题才可在未命中时直接降级，混合任务仍交给主助手。 */
public record KnowledgePolicy(KnowledgeMode mode, boolean policyOnly, String reason) {
    private static final Pattern GREETING = Pattern.compile("(?i)(你好呀?|您好|在吗|谢谢你?|多谢|再见|hi|hello)[！!。？?，,~～]*");
    private static final Pattern RULE = Pattern.compile(
            "规则|政策|规定|流程|条件|收费|多少钱|费用标准|保修|质保|赔偿|赔付|补偿|"
            + "(?:如何|怎么|怎样)(?:申请|办理|退款|退货|报修)|(?:可不可以|能不能|可以|能否|还能).{0,10}(?:退[款货]|改.{0,4}地址)|"
            + "(?:退款|退钱|退回|发货|到账|签收).{0,12}(?:多久|几天|时效|期限)|"
            + "(?:多久|几天|一般什么时候).{0,8}(?:到账|发货|退回|退款)");
    private static final Pattern PERSONAL = Pattern.compile(
            "我的|我这|这[笔单个]|本人|名下|[a-zA-Z_-]{1,16}[0-9]+|[0-9]{5,}|"
            + "(?:查|看|最近|列出).{0,12}(?:订单|工单|退款|物流)|(?:订单|工单|退款|物流).{0,10}(?:状态|进度|详情|列表|到了吗|到账了吗)");

    public static KnowledgePolicy resolve(String question, KnowledgeProperties.Policy policy) {
        if (!policy.enabled()) return new KnowledgePolicy(KnowledgeMode.AUTO, false,"POLICY_DISABLED");
        String text = question.replaceAll("(?U)\\s+", "");
        if (GREETING.matcher(text).matches()) return new KnowledgePolicy(KnowledgeMode.SKIP, false,"GREETING");
        boolean personal = PERSONAL.matcher(text).find();
        // “如果已签收再查退款政策”需要先通过领域工具验证上游条件。
        if (personal && text.matches(".*(?:如果|若|只有).{1,40}再(?:查|搜|看|问).*")) {
            return new KnowledgePolicy(KnowledgeMode.AUTO, false,"CONDITIONAL_QUERY");
        }
        boolean rule = RULE.matcher(text).find();
        if (rule || policy.requiredTerms().stream().anyMatch(text::contains)) {
            return new KnowledgePolicy(KnowledgeMode.REQUIRED, !personal,rule ? "POLICY_KEYWORD" : "CUSTOM_REQUIRED_TERM");
        }
        return new KnowledgePolicy(personal ? KnowledgeMode.AUTO : policy.defaultMode(), false,personal ? "PERSONAL_QUERY" : "DEFAULT_MODE");
    }
}
