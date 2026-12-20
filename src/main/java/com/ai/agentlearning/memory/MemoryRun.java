package com.ai.agentlearning.memory;

import java.util.*;
import com.ai.agentlearning.observability.TurnTrace;

/** 仅本次尝试可见。模型调用工具只提交候选，最终执行权由成功轮次事务复核。 */
public final class MemoryRun {
    public static final String KEY = "agent-learning.memory-run";
    public final String user;
    public final String question;
    public final String turn;
    public final int attempt;
    public TurnTrace.Node diagnostic = TurnTrace.OFF;
    public long epoch;
    public long revision;
    public List<String> facts = List.of();
    public final Map<String,MemoryPolicy.Candidate> pending = new LinkedHashMap<>();
    public volatile boolean usedTool;
    public MemoryRun(String user, String question, String turn, int attempt) {
        this.user = user;
        this.question = question;
        this.turn = turn;
        this.attempt = attempt;
    }
}
