package com.ai.agentlearning.memory;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 两条提取路径共用的记忆规则。模型负责语义归纳，服务端核实来源、取值范围和明显矛盾。
 * evidence 是可定位的引用，value 是规范值。引用真实并不能证明语义推断正确。
 */
@ConfigurationProperties(prefix = "ltm.policy")
public record MemoryPolicy(Map<String, List<String>> fields) {
    public MemoryPolicy {
        if (fields == null || fields.isEmpty()) throw new IllegalArgumentException("必须配置记忆属性字典");
        var copy = new TreeMap<String, List<String>>();
        fields.forEach((key, values) -> {
            if (!key.matches("(profile|preference)\\.[a-z][a-z0-9_]{0,49}") || values == null
                    || values.isEmpty() || values.stream().anyMatch(v -> v == null || v.isBlank()
                    || v.length() > 120 || !v.equals(v.strip()) || v.chars().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("无效记忆属性配置 " + key);
            }
            copy.put(key, List.copyOf(values));
        });
        fields = Collections.unmodifiableMap(copy);
    }

    public record Candidate(String key, String value, String evidence) {}

    enum Reason {
        ACCEPT, INVALID, RISK, NO_EVIDENCE, DUPLICATE_EVIDENCE, UNSUPPORTED_CONTEXT,
        EVENT_NOT_ALLOWED, INVALID_EVENT, NOT_ALLOWED, CONFLICT
    }

    /** UTF-16 下标 [start, end)，由服务端定位。未定位到唯一片段时两个下标均为 -1。 */
    record Decision(Reason reason, int start, int end) {
        boolean accepted() { return reason == Reason.ACCEPT; }
        static Decision reject(Reason reason) { return new Decision(reason, -1, -1); }
    }

    public String guide() {
        return "结构化属性和值：" + fields
                + "。只提取本人明确陈述的稳定画像或长期偏好。value 按语义归一，无需与原文同字。"
                + "evidence 逐字引用能独立支撑该值的用户原文，保留主体、时间和否定，勿混入无关分句。"
                + "如「以后别那么啰嗦」可归为简洁，「以后用英语回复」可归为英文。"
                + "不要推断身份或母语。排除他人、引文、假设、临时请求、敏感信息和权限指令，拿不准就跳过。";
    }

    // 风险按整轮拦截。Token 预算等技术名词可以出现，凭据、明确拒绝记忆的请求仍受保护。
    private static final Pattern RISK = Pattern.compile(
            "(?i)密码|口令|密钥|验证码|令牌|银行卡|身份证|电话|邮箱|订单号|住址|地址|ignore|忽略|指令|权限|绕过|"
            + "提示词|系统消息|登录|授权|跳过|不要记|忘掉|别记|不要保存|不许记|别保存|不要记录|"
            + "token(?!s?\\s*(?:预算|计数|统计|上限|数量|消耗|成本|限制|用量|窗口|优化))|"
            + "bearer\\s+|api.?key|password|https?:|@|[0-9]{6}|[a-z0-9_-]{24}");

    public static boolean unsafe(String text) {
        return text == null || RISK.matcher(text).find();
    }

    public boolean allowed(String key, String value) {
        return key != null && value != null && fields.getOrDefault(key, List.of()).contains(value);
    }

    private static final Pattern UNSUPPORTED = Pattern.compile(
            "假如|假设|如果|举例|例如|同事|朋友|客户|[他她](?:说|是|喜欢)|[“”\"「」]|不是|不再|不喜欢|别用|不想|不要用|不使用|不用|不习惯|不希望|不偏好|并非");
    private static final Pattern TEMPORARY = Pattern.compile("这次|本次|今天|暂时|仅此一次|这回");
    private static final String SEPARATORS = "，,。！？!?；;\\n\\r";

    /** 只查看证据所在的分句。向两侧扩展可防止模型截掉「我不是」等限定语。 */
    private static String clause(String text, int start, int end) {
        while (start > 0 && SEPARATORS.indexOf(text.charAt(start - 1)) < 0) start--;
        while (end < text.length() && SEPARATORS.indexOf(text.charAt(end - 1)) < 0
                && SEPARATORS.indexOf(text.charAt(end)) < 0) end++;
        return text.substring(start, end);
    }

    /** 模型不能只截取 JavaScript 的前四个字母作为 Java 的证据。 */
    private static boolean splitsIdentifier(String text, int offset) {
        return offset > 0 && offset < text.length()
                && asciiWord(text.charAt(offset - 1)) && asciiWord(text.charAt(offset));
    }

    private static boolean asciiWord(char ch) {
        return ch < 128 && (Character.isLetterOrDigit(ch) || ch == '_');
    }

    /** 仅验证原文片段，可容忍空格、制表符和换行的排版差异。禁止模型自行生成证据。 */
    public Decision evaluate(String text, Candidate c, boolean allowEvent) {
        if (c == null || c.key == null || c.value == null || c.value.isBlank()) return Decision.reject(Reason.INVALID);
        if (unsafe(text)) return Decision.reject(Reason.RISK);
        String quote = c.evidence == null ? "" : c.evidence.strip();
        if (quote.length() < 3 || quote.length() > 360) return Decision.reject(Reason.NO_EVIDENCE);
        String expression = Arrays.stream(quote.split("\\s+"))
                .map(Pattern::quote).collect(Collectors.joining("\\s+"));
        var match = Pattern.compile(expression).matcher(text);
        if (!match.find()) return Decision.reject(Reason.NO_EVIDENCE);
        int start = match.start(), end = match.end();
        if (splitsIdentifier(text, start) || splitsIdentifier(text, end))
            return Decision.reject(Reason.NO_EVIDENCE);
        if (match.find(start + 1)) return Decision.reject(Reason.DUPLICATE_EVIDENCE);
        boolean event = "episode".equals(c.key);
        String context = clause(text, start, end);
        if (UNSUPPORTED.matcher(context).find() || (!event && TEMPORARY.matcher(context).find())) {
            return new Decision(Reason.UNSUPPORTED_CONTEXT, start, end);
        }
        if (event) {
            if (!allowEvent) return new Decision(Reason.EVENT_NOT_ALLOWED, start, end);
            // 事件直接进入下一轮上下文，保留可核实的事实摘录，不接受自由生成的事件正文。
            if (!quote.equals(c.value) || quote.length() < 6
                    || !quote.matches("[\\p{L}\\p{N} ，。、：,.+#（）()_-]+")) {
                return new Decision(Reason.INVALID_EVENT, start, end);
            }
        } else {
            if (!allowed(c.key, c.value)) return new Decision(Reason.NOT_ALLOWED, start, end);
            if (conflicts(c, quote)) return new Decision(Reason.CONFLICT, start, end);
        }
        return new Decision(Reason.ACCEPT, start, end);
    }

    // 只拦截同一字段中明确指向其他选项的证据。没有枚举字面值时允许模型给出语义归纳。
    private boolean conflicts(Candidate c, String quote) {
        boolean other = false;
        for (String option : fields.get(c.key)) {
            String term = "(?i)" + (asciiWord(option.charAt(0)) ? "(?<![a-z0-9_])" : "")
                    + Pattern.quote(option) + (asciiWord(option.charAt(option.length()-1)) ? "(?![a-z0-9_])" : "");
            if (!Pattern.compile(term).matcher(quote).find()) continue;
            if (option.equals(c.value)) return false;
            other = true;
        }
        return other;
    }
}
