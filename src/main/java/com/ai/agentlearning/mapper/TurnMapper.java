package com.ai.agentlearning.mapper;

import com.ai.agentlearning.entity.Turn;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 业务轮次与请求键共用 turn 表。 */
@Mapper
public interface TurnMapper extends BaseMapper<Turn> {}
