package com.ai.agentlearning.controller;

import com.ai.agentlearning.memory.MemoryStore;
import jakarta.annotation.Resource;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 长期记忆管理接口：查看当前记忆、执行开关与条目管理。
 *
 * <p>本分支是单用户演示，不实现身份认证，userId 固定为 {@link #FIXED_USER_ID}，
 * 与问答链路写入 Redis 键空间、turn 表、记忆表用的是同一个值。
 * 接入真实认证后应把这里和问答链路一起换成可信的登录用户标识。
 */
@RestController
@RequestMapping("/api/memory")
public class MemoryController {

    /** 固定用户标识；必须与 ConversationServiceImpl 中的 FIXED_USER_ID 保持一致。 */
    private static final String FIXED_USER_ID = "agent-learning-user";

    /** 记忆存储：读取视图、执行管理变更。 */
    @Resource
    private MemoryStore memory;

    /**
     * 查看当前记忆：开关状态、版本、结构化条目、事件列表、失败任务数。
     *
     * @param before 事件分页游标，只返回编号小于它的 ACTIVE 事件
     * @return 记忆视图
     */
    @GetMapping
    public Map<String,Object> view(@RequestParam(defaultValue="9223372036854775807") long before) {
        return memory.view(FIXED_USER_ID,before);
    }

    /**
     * 执行一次管理变更并返回变更后的视图。
     *
     * <p>请求体里的 {@code revision} 是乐观锁：与当前版本不一致会抛
     * {@code RequestConflictException}，由 {@code ApiExceptionHandler} 转成 409，
     * 前端刷新后重试即可。
     *
     * @param cmd 变更指令
     * @return 变更后的记忆视图
     */
    @PostMapping
    public Map<String,Object> change(@RequestBody MemoryStore.Change cmd) {
        memory.change(FIXED_USER_ID,cmd);
        return memory.view(FIXED_USER_ID,Long.MAX_VALUE);
    }
}
