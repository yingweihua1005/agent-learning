package com.ai.agentlearning.mapper;

import com.ai.agentlearning.entity.QuestionBinding;
import com.ai.agentlearning.entity.Turn;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 保存问答轮次，并为客户端请求键提供原子绑定。 */
@Mapper
public interface TurnMapper extends BaseMapper<Turn> {

    /**
     * 首次保存请求键绑定；并发使用同一个请求键时，保留先写入的会话及提问摘要。
     *
     * <p>{@code ON DUPLICATE KEY UPDATE request_id = request_id} 是「无操作更新」：
     * 主键已存在时既不报错也不改动任何列，因此并发下先写入的一方胜出，
     * 后到的一方会读到同一份绑定并由调用方校验是否与自己的会话、提问一致。
     *
     * @param userId       用户标识
     * @param requestId    客户端请求键
     * @param sessionId    候选会话标识
     * @param questionHash 原始提问的 SHA-256 十六进制摘要
     */
    @Insert("""
            INSERT INTO agent_question_request (user_id, request_id, session_id, question_sha256)
            VALUES (#{userId}, #{requestId}, #{sessionId}, #{questionHash})
            ON DUPLICATE KEY UPDATE request_id = request_id
            """)
    void bindRequest(@Param("userId") String userId, @Param("requestId") String requestId,
            @Param("sessionId") String sessionId, @Param("questionHash") String questionHash);

    /**
     * 在绑定事务内读取当前记录；锁定读可以看到另一实例先提交的绑定。
     *
     * <p>必须与 {@link #bindRequest} 在同一个事务内调用：{@code FOR UPDATE} 会锁住这一行，
     * 使「写入绑定 → 读取生效绑定」之间不会被另一个实例插入不同的会话或提问。
     *
     * @param userId    用户标识
     * @param requestId 客户端请求键
     * @return 当前生效的绑定；不存在时返回 null
     */
    @Select("""
            SELECT session_id AS sessionId, question_sha256 AS questionHash
            FROM agent_question_request WHERE user_id = #{userId} AND request_id = #{requestId}
            FOR UPDATE
            """)
    QuestionBinding findRequestBinding(@Param("userId") String userId, @Param("requestId") String requestId);
}
