package com.ai.agentlearning.mapper;

import com.ai.agentlearning.entity.ConversationSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 会话表的 MyBatis-Plus Mapper，只承载单表 CRUD。 */
@Mapper
public interface ConversationSessionMapper extends BaseMapper<ConversationSession> {
}
