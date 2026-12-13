package com.example.agentlearning.memory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 轮次持久化 Mapper：写入已完成轮次，并为冷启动恢复提供按会话查询成功轮次的能力。
 */
@Mapper
public interface ConversationTurnMapper extends BaseMapper<ConversationTurn> {
}
