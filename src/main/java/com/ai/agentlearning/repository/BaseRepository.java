package com.ai.agentlearning.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.io.Serializable;

/** Repository 层基类，封装 Mapper 的通用单表操作入口。 */
public abstract class BaseRepository<T> {

    /**
     * 返回本 Repository 对应的 Mapper，由子类提供。
     *
     * <p>为什么不直接在基类里 {@code @Resource private BaseMapper<T> mapper}：
     * 泛型字段的 {@code T} 在运行时已被擦除，Spring 无法从字段声明推断出具体类型，
     * 会同时匹配 {@code TurnMapper} 和 {@code ConversationSessionMapper} 并报
     * 「required a single bean, but 2 were found」。因此改由子类用
     * {@code @Resource} 注入自己那个具体类型的 Mapper，再通过本方法暴露给基类复用。
     *
     * @return 本 Repository 的 Mapper
     */
    protected abstract BaseMapper<T> mapper();

    /** 按主键读取实体。 */
    public T getById(Serializable id) {
        return mapper().selectById(id);
    }

    /** 插入一条实体记录。 */
    public boolean save(T entity) {
        return mapper().insert(entity) == 1;
    }
}
