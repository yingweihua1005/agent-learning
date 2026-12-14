package com.ai.agentlearning.mapper;

import com.ai.agentlearning.entity.Turn;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * turn 表的 MyBatis-Plus Mapper。
 *
 * <p>只声明单表通用能力，不写自定义 SQL：「哪些轮次可恢复」「按什么游标取最近 N 条」
 * 这类口径统一收在 {@code TurnRepository}，避免查询条件散落在多个调用方。
 */
@Mapper
public interface TurnMapper extends BaseMapper<Turn> {
}
