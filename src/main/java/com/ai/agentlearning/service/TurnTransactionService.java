package com.ai.agentlearning.service;

import com.ai.agentlearning.concurrency.SessionLock;

/**
 * 问答轮次的多表写入服务，保证「会话表 + turn 表」的写入落在同一个数据库事务里。
 *
 * <p><b>为什么独立成一个 bean</b>：{@code @Transactional} 靠 AOP 代理生效，只有<b>跨 bean 调用</b>
 * 才会经过代理。同类内部的 {@code this.xxx()} 调用绕过了代理，注解会静默失效——
 * 既不报错也不回滚。所以事务方法必须放在一个被注入的独立 bean 上，由调用方通过代理调用。
 *
 * <p><b>本接口只放「需要多表原子性」的方法</b>。单表单条 UPDATE（如置 FAILED、置 INTERRUPTED）
 * 本身就是原子的，不需要事务，也就不放在这里。
 *
 * <p><b>轮次栅栏（active_turn_id）</b>：{@link #createRunningTurn} 在同一事务里登记本轮为会话
 * 当前认可的执行者，{@link #completeTurn} 提交时再校验同一个值。新轮次接管后，旧轮次即使
 * 晚收到模型结果也无法提交。这是独立于 Redis 租约的第二道栅栏——租约过期后 Redis 不再可信，
 * 但数据库仍然能拦住旧轮次。
 */
public interface TurnTransactionService {

    /**
     * 绑定请求键并找回或创建会话；返回本次请求应当使用的会话标识。
     *
     * <p>绑定与会话创建必须同生共死：没有事务时会出现「绑定指向一个不存在的会话」，
     * 客户端首帧丢失后重试就会拿到一个查不到的会话标识。
     *
     * <p>同键已绑定其他提问或会话时抛 {@code RequestConflictException}：这类冲突
     * 无论重试多少次都不会成功，客户端必须换一个新的请求键。
     *
     * @param userId             用户标识
     * @param requestedSessionId 客户端传入的会话标识；首次提问为 null
     * @param requestId          客户端请求键，可为 null
     * @param question           用户本轮提问
     * @return 本次请求生效的会话标识
     */
    String resolveSession(String userId, String requestedSessionId, String requestId, String question);

    /**
     * 在一个事务中登记本轮执行者并插入 RUNNING 记录。
     *
     * <p>先取得会话行锁再校验租约：等待行锁期间可能已被另一实例接管，此时事务回滚，
     * 不会用陈旧的 Redis 租约覆盖那一实例登记的执行者。
     *
     * <p>插入撞唯一索引 {@code uk_turn_session_request_id} 时会抛
     * {@code DuplicateKeyException}，它会先触发本事务回滚，再向上抛出，
     * 因此<b>调用方必须在事务边界之外捕获</b>它——放在实现方法内部捕获会让事务继续提交。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    服务端生成的轮次标识
     * @param question  用户本轮提问
     * @param requestId 客户端请求键，可为 null
     * @param lock      本轮持有的会话租约
     */
    void createRunningTurn(String userId, String sessionId, String turnId,
            String question, String requestId, SessionLock lock);

    /**
     * 在一个事务中校验执行者、提交回答并更新会话活跃时间。
     *
     * <p>先在会话行校验执行者再提交轮次：新轮次接管或会话被删除后，旧轮次不能再写入
     * 成功状态，即使它先前读到过有效的 Redis 令牌。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param answer    本轮完整回答
     * @param lock      本轮持有的会话租约
     */
    void completeTurn(String userId, String sessionId, String turnId, String answer, SessionLock lock);
}
