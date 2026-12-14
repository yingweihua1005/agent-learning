package com.ai.agentlearning.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 会话内短期记忆的全部开关与阈值，集中绑定 {@code agent.memory.*} 配置。
 *
 * <p>把参数收在一个配置类里，是为了让讲解时能一处看清「短期记忆由哪几道防线、哪几个数字控制」：
 * 冷恢复条数、压缩触发阈值、压缩收益守卫、失败熔断、输入 token 准入。各中间件只依赖本类，
 * 不各自散落 {@code @Value}，改一处配置即可对照整条链路。
 */
@ConfigurationProperties(prefix = "agent.memory")
public class MemoryProperties {

    /** Redis 连接地址。 */
    private String redisUrl = "redis://localhost:6379";
    /** Redis 会话状态的键前缀；与同实例其他业务隔离。 */
    private String stateKeyPrefix = "agent-learning:short-term:";
    /**
     * 会话状态空闲过期时长（小时）；空闲超时后 Redis 里的状态键自动删除，下一轮触发冷启动恢复。
     *
     * <p>由 {@code MemoryConfiguration.agentStateStore} 换算成秒交给 {@code TtlAgentStateStore}，
     * 采用<b>滑动</b>过期：会话每次被读取或写入都会续期，只有真正空闲超过该时长才会消失。
     * 配置为非正数会在启动时抛 {@code IllegalArgumentException}——拒绝「状态永不过期」的无效配置，
     * 避免写错时静默退化成 Redis 持续增长。
     */
    private int stateIdleTtlHours = 48;

    /** 冷启动恢复相关配置。 */
    private Context context = new Context();
    /** 上下文压缩与收益守卫相关配置。 */
    private Compaction compaction = new Compaction();
    /** 调用前输入 token 准入配置。 */
    private Token token = new Token();

    public String getRedisUrl() {
        return redisUrl;
    }

    public void setRedisUrl(String redisUrl) {
        this.redisUrl = redisUrl;
    }

    public String getStateKeyPrefix() {
        return stateKeyPrefix;
    }

    public void setStateKeyPrefix(String stateKeyPrefix) {
        this.stateKeyPrefix = stateKeyPrefix;
    }

    public int getStateIdleTtlHours() {
        return stateIdleTtlHours;
    }

    public void setStateIdleTtlHours(int stateIdleTtlHours) {
        this.stateIdleTtlHours = stateIdleTtlHours;
    }

    public Context getContext() {
        return context;
    }

    public void setContext(Context context) {
        this.context = context;
    }

    public Compaction getCompaction() {
        return compaction;
    }

    public void setCompaction(Compaction compaction) {
        this.compaction = compaction;
    }

    public Token getToken() {
        return token;
    }

    public void setToken(Token token) {
        this.token = token;
    }

    /** 冷启动恢复：Redis 热状态缺失时，从 MySQL 已完成轮次重建上下文的约束。 */
    public static class Context {
        /** 最多恢复多少轮；null 表示用压缩保留基线。 */
        private Integer recoveryTurnLimit = 10;
        /** 恢复注入的 token 硬预算；null 表示回落到 compaction.keepTokens。 */
        private Integer recoveryMaxTokens;

        public Integer getRecoveryTurnLimit() {
            return recoveryTurnLimit;
        }

        public void setRecoveryTurnLimit(Integer recoveryTurnLimit) {
            this.recoveryTurnLimit = recoveryTurnLimit;
        }

        public Integer getRecoveryMaxTokens() {
            return recoveryMaxTokens;
        }

        public void setRecoveryMaxTokens(Integer recoveryMaxTokens) {
            this.recoveryMaxTokens = recoveryMaxTokens;
        }
    }

    /** 上下文压缩：触发阈值、保留带宽，以及「失败/无收益不提交」的三道守卫阈值。 */
    public static class Compaction {
        /** 对话 token 超过该值触发压缩。 */
        private int triggerTokens = 32_000;
        /** 压缩后保留的最近原文 token 预算。 */
        private int keepTokens = 8_000;
        /** 触发压缩的消息条数阈值；null 表示只按 token 触发。 */
        private Integer triggerMessages;
        /** 收益守卫：压缩后 token 必须小于 原 token ×(1 - minShrinkRatio)。 */
        private double minShrinkRatio = 0.30;
        /** 连续失败达到该次数后，本会话暂停自动压缩（熔断）。 */
        private int maxConsecutiveFailures = 3;
        /** 失败计数的 TTL（小时），到期自动清零，避免永久熔断。 */
        private int failureTtlHours = 24;

        public int getTriggerTokens() {
            return triggerTokens;
        }

        public void setTriggerTokens(int triggerTokens) {
            this.triggerTokens = triggerTokens;
        }

        public int getKeepTokens() {
            return keepTokens;
        }

        public void setKeepTokens(int keepTokens) {
            this.keepTokens = keepTokens;
        }

        public Integer getTriggerMessages() {
            return triggerMessages;
        }

        public void setTriggerMessages(Integer triggerMessages) {
            this.triggerMessages = triggerMessages;
        }

        public double getMinShrinkRatio() {
            return minShrinkRatio;
        }

        public void setMinShrinkRatio(double minShrinkRatio) {
            this.minShrinkRatio = minShrinkRatio;
        }

        public int getMaxConsecutiveFailures() {
            return maxConsecutiveFailures;
        }

        public void setMaxConsecutiveFailures(int maxConsecutiveFailures) {
            this.maxConsecutiveFailures = maxConsecutiveFailures;
        }

        public int getFailureTtlHours() {
            return failureTtlHours;
        }

        public void setFailureTtlHours(int failureTtlHours) {
            this.failureTtlHours = failureTtlHours;
        }
    }

    /** 输入 token 准入：整包输入（system + 历史 + 本轮 + 工具）超限时 fail-closed。 */
    public static class Token {
        /** 整包输入 token 上限；null 表示不启用准入。 */
        private Integer maxInputTokens;

        public Integer getMaxInputTokens() {
            return maxInputTokens;
        }

        public void setMaxInputTokens(Integer maxInputTokens) {
            this.maxInputTokens = maxInputTokens;
        }
    }
}
