package com.ai.agentlearning.mapper;

import com.ai.agentlearning.entity.ConversationSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** agent_conversation 表的 MyBatis-Plus Mapper。 */
@Mapper
public interface ConversationSessionMapper extends BaseMapper<ConversationSession> {
}
