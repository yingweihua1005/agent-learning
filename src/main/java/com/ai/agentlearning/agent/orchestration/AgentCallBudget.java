package com.ai.agentlearning.agent.orchestration;

import com.ai.agentlearning.observability.TurnTrace;
import java.util.HashSet;
import java.util.Set;

/**
 * 每次用户提问持有一个预算，随 RuntimeContext 传播到所有子任务，绝不放进单例字段或 Redis。
 * SDK 可以并行订阅多个工具，检查与扣减必须原子完成。锁只保护计数，不包住模型或网络调用。
 */
public final class AgentCallBudget {
    public static final String KEY = "agent-learning.manager-budget";
    private final int maxTasks;
    private final int maxParallel;
    private final Set<String> seen = new HashSet<>();
    private int active;
    private int tokens;

    public AgentCallBudget(int maxTasks, int maxParallel, int tokens) {
        this.maxTasks = maxTasks;
        this.maxParallel = maxParallel;
        this.tokens = tokens;
    }

    /** 返回 null 表示已取得执行资格。相同请求仅在本轮去重，下一轮用户可以重新查询最新数据。 */
    public String acquire(String agent, String message) {
        return acquire(agent,message,TurnTrace.OFF);
    }

    public synchronized String acquire(String agent,String message,TurnTrace.Node node) {
        node.attr("activeBefore",active).attr("usedBefore",seen.size()).attr("maxTasks",maxTasks)
                .attr("maxParallel",maxParallel);
        String key = agent + "/" + message;
        if (seen.contains(key)) return "DUPLICATE_TASK";
        if (seen.size() >= maxTasks) return "TASK_LIMIT";
        if (active >= maxParallel) return "PARALLEL_LIMIT";
        seen.add(key);
        active++;
        return null;
    }

    /** 只归还并发名额，总次数不能回退，否则失败重试可能产生无限委派。 */
    public synchronized void release() { active--; }

    /** 统计所有主、子推理实际组装的输入估算值，独立于单次上下文窗口限制。 */
    public boolean reserveTokens(int count) {
        return reserveTokens(count,TurnTrace.OFF);
    }

    public synchronized boolean reserveTokens(int count, TurnTrace.Node node) {
        node.attr("remainingBefore",tokens);
        if (count < 0 || count > tokens) return false;
        tokens -= count;
        node.attr("remainingAfter",tokens);
        return true;
    }
}
