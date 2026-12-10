package com.ai.agentlearning.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.io.Serializable;

/** Repository 层基类，封装 Mapper 的通用单表操作入口。 */
public abstract class BaseRepository<T> {

    /** Repository 对应的 MyBatis-Plus Mapper。 */
    protected final BaseMapper<T> mapper;

    /** 通过构造器注入 Mapper，避免 Repository 使用字段注入。 */
    protected BaseRepository(BaseMapper<T> mapper) {
        this.mapper = mapper;
    }

    /** 按主键读取实体。 */
    public T getById(Serializable id) {
        return mapper.selectById(id);
    }

    /** 插入一条实体记录。 */
    public boolean save(T entity) {
        return mapper.insert(entity) == 1;
    }
}
