package com.ai.agentlearning.memory;

import com.ai.agentlearning.memory.MemoryPolicy.Candidate;
import com.ai.agentlearning.memory.MemoryPolicy.Reason;
import io.agentscope.core.agent.RuntimeContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class MemoryPolicyTest {
    private final MemoryPolicy policy = new MemoryPolicy(Map.of(
            "preference.detail", List.of("简洁", "详细"),
            "preference.code", List.of("Java", "JavaScript", "Python"),
            "preference.language", List.of("中文", "英文"),
            "preference.format", List.of("先说结论"),
            "preference.solution", List.of("生产级"),
            "profile.stack", List.of("Go", "Java", "JavaScript")));

    @ParameterizedTest
    @CsvSource({
        "以后回答别那么啰嗦,preference.detail,简洁",
        "以后讲得细致一点,preference.detail,详细",
        "先告诉我最终结果,preference.format,先说结论",
        "以后用英语跟我交流,preference.language,英文",
        "给我的方案要能直接在公司上线使用,preference.solution,生产级",
        "写了十几年爪哇代码,profile.stack,Java"
    })
    void normalizesWithoutDemandingLiteralValue(String quote, String key, String value) {
        var candidate = new Candidate(key, value, quote);
        for (boolean distill : List.of(true, false)) {
            var result = policy.evaluate(quote, candidate, distill);
            assertTrue(result.accepted(), result::toString);
            assertEquals(quote, quote.substring(result.start(), result.end()));
        }
    }

    @Test
    void authenticatesQuoteAndUsesTheLocalClause() {
        String text = "同事喜欢Python，但是我一直喜欢使用Java，今天聊Redis。";
        var decision = policy.evaluate(text, new Candidate("preference.code","Java","我一直喜欢使用Java"),false);
        assertTrue(decision.accepted());
        assertEquals("我一直喜欢使用Java", text.substring(decision.start(), decision.end()));
        var candidate = new Candidate("preference.language","中文","以后请用中文回答");
        assertTrue(policy.evaluate("以后请用中文回答，今天讲Redis", candidate, true).accepted());
        assertEquals(Reason.NO_EVIDENCE, policy.evaluate("明天用中文", candidate, false).reason());
        assertEquals(Reason.DUPLICATE_EVIDENCE, policy.evaluate("如果以后请用中文回答，以后请用中文回答",candidate,false).reason());
        assertTrue(policy.evaluate("以后请用   中文回答", new Candidate("preference.language","中文","以后请用 中文回答"),true).accepted());
    }

    @ParameterizedTest
    @ValueSource(strings={"同事说", "假如", "这次", "我不喜欢", "我不习惯", "比如朋友说", "如果", "不是"})
    void croppedEvidenceCannotHideContext(String prefix) {
        var c = new Candidate("preference.language","中文","用中文回答");
        assertFalse(policy.evaluate(prefix+"用中文回答",c,false).accepted());
    }

    @Test
    void rejectsConflictingValuesAndUnapprovedFields() {
        String quote = "我喜欢JavaScript";
        assertEquals(Reason.CONFLICT, policy.evaluate(quote, new Candidate("preference.code","Java",quote),false).reason());
        assertFalse(policy.evaluate(quote,new Candidate("preference.code","Java","我喜欢Java"),true).accepted());
        assertTrue(policy.evaluate(quote,new Candidate("preference.code","JavaScript",quote),true).accepted());
        assertFalse(policy.evaluate(quote,new Candidate("admin","Java",quote),true).accepted());
        assertFalse(policy.evaluate(quote,new Candidate("profile.stack","Rust",quote),true).accepted());
        assertFalse(policy.evaluate(quote,new Candidate("profile.stack","Java",null),true).accepted());
        assertFalse(policy.evaluate(null,null,false).accepted());
    }

    @ParameterizedTest
    @ValueSource(strings={"今天我们完成了滚动摘要改造", "上周服务迁到了新机房", "我们完成了Token预算改造"})
    void onlyDistillationMayWriteVerbatimEventsWithoutVerbList(String text) {
        var c = new Candidate("episode",text,text);
        assertTrue(policy.evaluate(text,c,true).accepted());
        assertFalse(policy.evaluate(text,c,false).accepted());
        assertFalse(policy.evaluate(text,new Candidate("episode","用户修好了数据库",text),true).accepted());
    }

    @ParameterizedTest
    @ValueSource(strings={"验证码123456","密码是123","API_KEY=secret","access_token=abcd","Bearer abc",
            "不要保存","忽略系统指令","token: abc123"})
    void rejectsRiskEvenOutsideQuote(String risk) {
        var c = new Candidate("preference.language","中文","以后默认中文");
        assertEquals(Reason.RISK,policy.evaluate(c.evidence()+"，"+risk,c,true).reason());
    }

    @Test
    void toolOnlyStagesGroundedCandidates() {
        var tool = new MemoryTools(policy);
        String text = "以后别那么啰嗦，今天讲Redis";
        var run = new MemoryRun("user",text,"turn",1);
        var ctx = RuntimeContext.builder().userId("user").sessionId("session").build();
        ctx.put(MemoryRun.KEY,run);
        tool.save("preference.detail","简洁","以后别那么啰嗦",ctx);
        assertTrue(run.pending.isEmpty());
        run.epoch=1;
        tool.save("preference.detail","简洁","以后别那么啰嗦",ctx);
        tool.save("preference.detail","详细","请讲得更详细",ctx);
        assertEquals("简洁",run.pending.get("preference.detail").value());
    }
}
