package com.ai.agentlearning.config;

import com.ai.agentlearning.service.impl.TurnSweeper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.IntervalTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * 注册后台定时任务。
 *
 * <p>用 {@link SchedulingConfigurer} 显式注册，而不是给方法加 {@code @Scheduled}：
 * {@code @Scheduled(fixedDelayString = "1m")} 只接受毫秒数或 ISO-8601 时长字符串，
 * 写 {@code 1m} 会在启动时抛 {@code NumberFormatException}；显式注册可以直接把
 * {@code Duration} 交给调度器，语义无歧义。
 *
 * <p>调度器只负责「按间隔触发」，<b>不保证多实例互斥</b>。真正保证多 Pod 下只有一个实例
 * 执行扫描的是 {@link TurnSweeper} 内部的分布式锁——每个 Pod 都会按时触发，
 * 但只有一个能抢到锁真正执行。
 */
@Configuration
@EnableScheduling
public class SchedulingConfiguration implements SchedulingConfigurer {

    private static final Logger LOGGER = LoggerFactory.getLogger(SchedulingConfiguration.class);

    /** 孤儿轮次回收任务。 */
    private final TurnSweeper turnSweeper;
    /** 并发配置：提供扫描间隔。 */
    private final ConcurrencyProperties properties;

    /** 使用构造器注入回收任务与并发配置。 */
    public SchedulingConfiguration(TurnSweeper turnSweeper, ConcurrencyProperties properties) {
        this.turnSweeper = turnSweeper;
        this.properties = properties;
    }

    /**
     * 注册孤儿回收任务。
     *
     * <p>使用 {@code fixedDelay}（上一次结束后再计时）而非 {@code fixedRate}：
     * 避免任务耗时超过间隔时堆叠执行。初始延迟与间隔相同，让应用启动后先完成自身初始化
     * 再开始扫描。
     *
     * @param registrar Spring 提供的调度任务注册器
     */
    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        // 任务体内部已捕获全部异常；这里再包一层，确保任何意外的 Error 都不会
        // 让调度线程因未捕获异常而退出（线程退出后整个定时任务都不会再触发）。
        Runnable task = () -> {
            try {
                turnSweeper.sweep();
            } catch (Throwable throwable) {
                LOGGER.error("孤儿轮次回收任务出现未预期错误", throwable);
            }
        };
        registrar.addFixedDelayTask(new IntervalTask(task, properties.orphanSweepInterval(),
                properties.orphanSweepInterval()));
        LOGGER.info("已注册孤儿轮次回收任务，间隔={}，判定阈值={}",
                properties.orphanSweepInterval(), properties.orphanTurnTimeout());
    }
}
