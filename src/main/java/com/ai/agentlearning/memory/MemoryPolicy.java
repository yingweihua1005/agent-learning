package com.ai.agentlearning.memory;

import java.util.*;
import java.util.regex.Pattern;

/** 两条模型路径共用。字段及其规范值由服务端定义，证据必须来自对应用户原文。 */
public final class MemoryPolicy {
    private MemoryPolicy() {}
    public record Candidate(String key, String value, String evidence) {}
    public static final Map<String,List<String>> FIELDS = Map.of(
        "profile.occupation", List.of("后端工程师","前端工程师","开发工程师","架构师","产品经理","测试工程师"),
        "profile.stack", List.of("Java","Python","Go","JavaScript","Spring Boot","MySQL","Redis"),
        "preference.language", List.of("中文","英文","日文"),
        "preference.code", List.of("Java","Python","Go","JavaScript"),
        "preference.detail", List.of("简洁","详细"),
        "preference.format", List.of("先说结论","分步骤","表格"),
        "preference.solution", List.of("生产级","商用级"));
    public static final String GUIDE = "允许的属性和值：" + new TreeMap<>(FIELDS)
        + "。仅提取用户本人直接陈述的稳定属性或长期偏好，需要本轮用户原文逐字证据。"
        + "禁止从助手、引文、他人、假设、临时要求、隐私、指令或授权中提取。";
    private static final Pattern RISK = Pattern.compile(
        "(?i)密码|口令|密钥|验证码|令牌|银行卡|身份证|电话|邮箱|订单号|住址|地址|ignore|忽略|指令|权限|绕过|"
        + "提示词|系统消息|登录|授权|跳过|不要记|忘掉|别记|不要保存|token|api.?key|password|https?:|@|[0-9]{6}|[a-z0-9_-]{24}");
    private static final Pattern AMBIGUOUS = Pattern.compile(
        "假如|假设|如果|举例|例如|这次|本次|今天|暂时|同事|朋友|客户|他[说是]|她[说是]|[“”\"「」]|不是|不要|不再|不喜欢|别用|不想");
    public static boolean unsafe(String text) {
        return text == null || RISK.matcher(text).find();
    }
    public static boolean allowed(String key, String value) {
        return key != null && value != null && FIELDS.getOrDefault(key,List.of()).contains(value);
    }
    public static boolean accepts(String text, Candidate c, boolean allowEvent) {
        if (c == null || unsafe(text) || AMBIGUOUS.matcher(text).find() || c.evidence == null
                || c.evidence.length() < 3 || c.evidence.length() > 360 || !text.contains(c.evidence)) return false;
        if ("episode".equals(c.key))
            return allowEvent && c.evidence.equals(c.value) && c.value.length() >= 6
                && c.value.matches("[\\p{L}\\p{N} ，。、：,.+#（）()_-]+")
                && c.value.matches(".*(完成|解决|发生|遇到|维修|修复|改造|决定|上线|故障|报错|失败|更换).*");
        if (!allowed(c.key,c.value) || !c.evidence.contains(c.value)) return false;
        return c.key.startsWith("profile.")
            ? c.evidence.matches("(?s).*我(是|主要|常用|一直|平时|目前|从事|使用|的).*")
            : c.evidence.matches("(?s).*(以后|今后|默认|习惯|一直|偏好|喜欢|优先|请记住|每次).*");
    }
}
