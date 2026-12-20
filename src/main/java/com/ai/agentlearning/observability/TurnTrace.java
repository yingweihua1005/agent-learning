package com.ai.agentlearning.observability;

import com.ai.agentlearning.entity.TurnExecution;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.model.ChatUsage;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import reactor.core.publisher.SignalType;
import reactor.util.context.ContextView;

/**
 * 每次执行一个采集器。节点句柄即分支上下文，按父节点归属，不依赖线程或模型提供的 ID。
 * 同步区内只修改有界的元数据，绝不调用模型、数据库或外部服务。
 */
public final class TurnTrace {
    public static final Node OFF = new Node(null,0,0,"","",0);
    private final List<Node> nodes = new ArrayList<>();
    private final Instant started;
    private final LongSupplier clock;
    private final int limit;
    private boolean closed, truncated;
    private Long first;
    public final Node root;

    public TurnTrace(int limit) {
        this(limit,Instant.now());
    }

    private TurnTrace(int limit, Instant started) {
        this.started = started;
        this.limit = limit;
        long begin = System.nanoTime();
        clock = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);
        root = add(0,"TURN","整轮执行");
    }

    TurnTrace(LongSupplier clock, int limit) {
        this.started = Instant.now();
        this.clock = clock;
        this.limit = limit;
        root = add(0,"TURN","整轮执行");
    }

    public static Snapshot recovered(String user, TurnExecution key, Instant attemptStart) {
        return new TurnTrace(1,attemptStart).finish(user,key,"INTERRUPTED","ORPHAN_TIMEOUT");
    }

    public static Node from(RuntimeContext ctx) {
        Node n = ctx == null ? null : ctx.get(Node.class);
        return n == null ? OFF : n;
    }

    public static Node from(ContextView ctx) {
        return ctx.getOrDefault(Node.class, OFF);
    }

    private synchronized Node add(int parent, String type, String name) {
        if (closed) return OFF;
        if (nodes.size() >= limit) {
            truncated = true;
            return OFF;
        }
        Node n = new Node(this,nodes.size()+1,parent,type,name,clock.getAsLong());
        nodes.add(n);
        return n;
    }

    public synchronized void firstText() {
        if (first == null && !closed) {
            first = clock.getAsLong();
            root.child("FIRST_TEXT","首个正文分片").end("SUCCESS");
        }
    }

    public static final class Node {
        private final TurnTrace owner;
        private final int id, parent;
        private final String type, name;
        private final long start;
        private final Map<String,Object> fields = new LinkedHashMap<>();
        private String status;
        private long elapsed;

        private Node(TurnTrace owner,int id,int parent,String type,String name,long start) {
            this.owner=owner;
            this.id=id;
            this.parent=parent;
            this.type=type;
            this.name=name;
            this.start=start;
        }

        public int id() { return id; }
        public Node child(String type,String name) {
            return owner == null ? OFF : owner.add(id,type,name);
        }

        /** 只接受代码指定的计数、布尔值、枚举和有限标识。不要传入消息、参数、响应体、URL 或异常消息。 */
        public Node attr(String key,Object value) {
            if (owner == null || value == null) return this;
            synchronized (owner) {
                if (owner.closed || fields.size() >= 32) return this;
                if (value instanceof Number || value instanceof Boolean) fields.put(key,value);
                else if (value instanceof Enum<?> e) fields.put(key,e.name());
                else if (value instanceof String s && s.length() <= 128 && s.matches("[A-Za-z0-9_./:-]+"))
                    fields.put(key,s);
            }
            return this;
        }

        public void usage(ChatUsage usage) {
            // SDK 可能用全零对象表示供应商未上报。缓存和推理 Token 已分别计入输入和输出。
            if (owner == null || usage == null || (usage.getInputTokens() <= 0 && usage.getOutputTokens() <= 0)) return;
            attr("inputTokens",usage.getInputTokens()).attr("outputTokens",usage.getOutputTokens())
                    .attr("cachedTokens",usage.getCachedTokens()).attr("reasoningTokens",usage.getReasoningTokens());
        }

        public void end(String result) {
            if (owner == null) return;
            synchronized (owner) {
                if (owner.closed || status != null) return;
                status=result;
                elapsed=Math.max(0,owner.clock.getAsLong()-start);
            }
        }

        public void terminal(SignalType signal) {
            end(signal == SignalType.CANCEL ? "CANCELLED" : signal == SignalType.ON_ERROR ? "FAILED" : "SUCCESS");
        }

        public void error(Throwable e) {
            attr("error", e.getClass().getSimpleName());
            end(e instanceof java.util.concurrent.TimeoutException || e instanceof java.net.http.HttpTimeoutException
                    ? "TIMEOUT" : "FAILED");
        }
    }

    public record Entry(int id,int parentId,String type,String name,long startMs,long elapsedMs,
                        String status,Map<String,Object> attributes) {}

    public synchronized Snapshot finish(String user, TurnExecution key, String status, String code) {
        if (closed) return null;
        root.attr("reason",code).end(status);
        closed=true;
        long duration=root.elapsed;
        var entries = new ArrayList<Entry>();
        for (var n:nodes) {
            boolean unfinished = n.status == null;
            entries.add(new Entry(n.id,n.parent,n.type,n.name,n.start,
                    unfinished ? Math.max(0,duration-n.start) : n.elapsed,
                    unfinished ? "CANCELLED" : n.status,Map.copyOf(n.fields)));
        }
        boolean missing = entries.stream().anyMatch(n->n.type.equals("MODEL") && !n.attributes.containsKey("inputTokens"));
        String completeness = "ORPHAN_TIMEOUT".equals(code) ? "RECOVERED" : truncated || missing ? "PARTIAL" : "COMPLETE";
        return new Snapshot(UUID.randomUUID().toString(),user,key,started,duration,first,status,
                answerType(entries,status),code,completeness,List.copyOf(entries));
    }

    private static String answerType(List<Entry> entries,String status) {
        if (!"SUCCEEDED".equals(status)) return "NO_ANSWER";
        if (entries.stream().anyMatch(n->n.type.equals("RAG_FALLBACK"))) return "FALLBACK";
        var outcomes = entries.stream().filter(n->n.type.equals("DELEGATION")).map(Entry::status).toList();
        boolean ok = outcomes.contains("COMPLETED") || outcomes.contains("NOT_FOUND");
        boolean issue = outcomes.stream().anyMatch(s -> !s.equals("COMPLETED") && !s.equals("NOT_FOUND")) ||
                entries.stream().anyMatch(n->n.type.equals("RAG_SEARCH")
                        && Set.of("TIMEOUT","UNAVAILABLE","LIMIT","EMPTY").contains(n.status));
        if (ok && issue) return "PARTIAL";
        if (!issue && !outcomes.isEmpty() && outcomes.stream().allMatch("NOT_FOUND"::equals)) return "NOT_FOUND";
        if (!ok && outcomes.contains("NEED_INPUT")) return "NEED_INPUT";
        return issue ? "UNKNOWN" : "NORMAL";
    }

    public record Snapshot(String executionId,String user,TurnExecution key,Instant started,long totalMs,
                           Long firstTextMs,String status,String answerType,String errorCode,
                           String completeness,List<Entry> nodes) {
        public long count(String type) {
            return nodes.stream().filter(n->n.type.equals(type)).count();
        }

        public long usageCount() {
            return nodes.stream().filter(n->n.type.equals("MODEL") && n.attributes.containsKey("inputTokens")).count();
        }

        public long sum(String type,String field) {
            return nodes.stream().filter(n->n.type.equals(type)).mapToLong(n->field.equals("elapsedMs")
                    ? n.elapsedMs : n.attributes.get(field) instanceof Number x ? x.longValue() : 0).sum();
        }

        /** 合并重叠区间，避免并行委派使墙钟时间超过整轮耗时。 */
        public long wall(String type) {
            long total=0, right=0;
            for (var n:nodes) {
                if (!n.type.equals(type)) continue;
                long end=n.startMs+n.elapsedMs;
                total+=Math.max(0,end-Math.max(right,n.startMs));
                right=Math.max(right,end);
            }
            return total;
        }
    }
}
