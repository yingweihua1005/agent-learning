package com.ai.agentlearning.observability;

import com.ai.agentlearning.entity.TurnExecution;
import lombok.extern.slf4j.Slf4j;

/** 取消、提交可能在不同线程上交错。只接受数据库更新赢家，待清理完成后投递一次。 */
@Slf4j
public final class AttemptDiagnostic {
    private final TurnTrace trace;
    private final DiagnosticWriter writer;
    private final String user;
    private final TurnExecution execution;
    private String status, reason;
    private boolean released;

    public AttemptDiagnostic(TurnTrace trace, DiagnosticWriter writer, String user, TurnExecution execution) {
        this.trace=trace;
        this.writer=writer;
        this.user=user;
        this.execution=execution;
    }

    public TurnTrace.Node root() { return trace == null ? TurnTrace.OFF : trace.root; }
    public void firstText() { if (trace != null) trace.firstText(); }

    public synchronized void confirmed(String outcome,String code) {
        if (status != null) return;
        status=outcome;
        reason=code;
        publishIfReady();
    }

    public synchronized void released() {
        if (released) return;
        released=true;
        publishIfReady();
    }

    private void publishIfReady() {
        if (released && status != null && trace != null) {
            try {
                writer.submit(trace.finish(user,execution,status,reason));
            } catch (RuntimeException e) {
                log.warn("提交诊断快照失败 type={}", e.getClass().getSimpleName());
            }
        }
    }
}
