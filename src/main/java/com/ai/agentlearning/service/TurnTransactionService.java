package com.ai.agentlearning.service;

/**
 * 问答轮次的多表写入服务，保证「会话表 + turn 表」的写入落在同一个数据库事务里。
 *
 * <p><b>为什么独立成一个 bean</b>：{@code @Transactional} 靠 AOP 代理生效，只有<b>跨 bean 调用</b>
 * 才会经过代理。同类内部的 {@code this.xxx()} 调用绕过了代理，注解会静默失效——
 * 既不报错也不回滚。所以事务方法必须放在一个被注入的独立 bean 上，由调用方通过代理调用。
 *
 * <p><b>本接口只放「需要多表原子性」的方法</b>。单表单条 UPDATE（如置 FAILED、置 INTERRUPTED）
 * 本身就是原子的，不需要事务，也就不放在这里。
 */
public interface TurnTransactionService {

    /**
     * 在一个事务中创建新会话（如需要）并插入本轮 RUNNING 记录。
     *
     * <p>原子性是必需的：没有事务时会出现「会话建好了但轮次没插进去」的空壳会话，
     * 而调用方的失败收口逻辑假定的是「要么都成功、要么都没落库」。
     *
     * <p>插入撞唯一索引 {@code uk_turn_session_request_id} 时会抛
     * {@code DuplicateKeyException}，它会先触发本事务回滚，再向上抛出，
     * 因此<b>调用方必须在事务边界之外捕获</b>它——放在实现方法内部捕获会让事务继续提交。
     *
     * @param userId     提问用户标识
     * @param newSession 是否为首次提问（需要新建会话）
     * @param sessionId  会话标识
     * @param turnId     服务端生成的轮次标识
     * @param question   用户本轮提问
     * @param requestId  客户端幂等键，可为 null
     */
    void createRunningTurn(String userId, boolean newSession, String sessionId,
            String turnId, String question, String requestId);

    /**
     * 在一个事务中把轮次置为 SUCCEEDED 并更新会话活跃时间。
     *
     * <p>两步必须同生共死：轮次成功而会话活跃时间没更新，会让会话列表的排序与实际不符；
     * 反过来则更糟——会话看起来活跃，轮次却还停在 RUNNING，会被孤儿回收误判。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param answer    本轮完整回答
     */
    void completeTurn(String userId, String sessionId, String turnId, String answer);
}
