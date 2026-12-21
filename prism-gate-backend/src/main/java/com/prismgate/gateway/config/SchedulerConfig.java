package com.prismgate.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * 线程隔离调度器配置。
 * 所有阻塞型 JDBC 读写操作必须显式调度到 boundedElastic 线程池，绝不允许污染 Reactor Netty EventLoop。
 */
@Configuration
public class SchedulerConfig {

    @Bean(name = "jdbcScheduler")
    public Scheduler jdbcScheduler() {
        return Schedulers.boundedElastic();
    }

    /**
     * 运行时线程隔离守卫：确保当前调用不位于 Reactor 非阻塞 EventLoop 线程上。
     */
    public static void assertOffNonBlockingThread(String operation) {
        if (Schedulers.isInNonBlockingThread()) {
            throw new IllegalStateException(
                    "线程隔离违规：禁止在非阻塞 EventLoop 线程 [" + Thread.currentThread().getName()
                            + "] 上执行阻塞 JDBC 操作: " + operation);
        }
    }
}
