package com.prismgate.gateway.service;

import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import com.prismgate.gateway.repository.RequestAuditLogRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步请求审计日志落库服务。
 * 采用“内存有界队列 + 独立后台守护线程定时/定量批量刷盘”模式，
 * 严禁在 Reactor Netty EventLoop 上直接执行任何数据库写入，队满时采取指标告警+安全丢弃策略保障核心转发链路不受拖累。
 */
@Service
public class AuditLogAsyncService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogAsyncService.class);

    private final RequestAuditLogRepository auditLogRepository;
    private final GatewayProperties.AuditProperties auditProperties;
    private final ArrayBlockingQueue<RequestAuditLog> queue;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong enqueuedCount = new AtomicLong(0);
    private final AtomicLong flushedCount = new AtomicLong(0);
    private final AtomicLong droppedCount = new AtomicLong(0);

    private final Counter enqueuedCounter;
    private final Counter flushedCounter;
    private final Counter droppedCounter;
    private final Counter failedBatchCounter;
    private final Timer batchFlushTimer;

    private volatile Thread workerThread;

    public AuditLogAsyncService(
            RequestAuditLogRepository auditLogRepository,
            GatewayProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.auditLogRepository = auditLogRepository;
        this.auditProperties = properties.audit();
        this.queue = new ArrayBlockingQueue<>(auditProperties.queueCapacity());

        Gauge.builder("prismgate.audit.queue.size", queue, ArrayBlockingQueue::size)
                .description("当前审计日志内存有界队列积压条数")
                .register(meterRegistry);
        this.enqueuedCounter = Counter.builder("prismgate.audit.enqueued.total")
                .description("成功进入异步队列的审计日志总数")
                .register(meterRegistry);
        this.flushedCounter = Counter.builder("prismgate.audit.flushed.total")
                .description("成功批量写入 MySQL 的审计日志总数")
                .register(meterRegistry);
        this.droppedCounter = Counter.builder("prismgate.audit.dropped.total")
                .description("因有界队列满而丢弃的审计日志总数")
                .register(meterRegistry);
        this.failedBatchCounter = Counter.builder("prismgate.audit.batch.failed.total")
                .description("审计日志批量落库失败批次数")
                .register(meterRegistry);
        this.batchFlushTimer = Timer.builder("prismgate.audit.batch.flush.duration")
                .description("审计日志单次批量写库耗时")
                .register(meterRegistry);
    }

    @PostConstruct
    public void start() {
        if (running.compareAndSet(false, true)) {
            Thread t = new Thread(this::flushLoop, "prismgate-audit-flusher");
            t.setDaemon(true);
            t.start();
            this.workerThread = t;
            log.info("审计日志异步批量落库引擎已启动: queueCapacity={}, batchSize={}, flushIntervalMs={}",
                    auditProperties.queueCapacity(), auditProperties.batchSize(), auditProperties.flushIntervalMs());
        }
    }

    /**
     * 非阻塞投递审计日志至有界队列，安全供 Netty EventLoop 调用。
     */
    public boolean enqueue(RequestAuditLog auditLog) {
        if (auditLog == null) {
            return false;
        }
        boolean accepted = queue.offer(auditLog);
        if (accepted) {
            enqueuedCount.incrementAndGet();
            enqueuedCounter.increment();
        } else {
            long dropped = droppedCount.incrementAndGet();
            droppedCounter.increment();
            if (dropped == 1 || dropped % 100 == 0) {
                log.warn("审计日志有界队列已满(capacity={})，触发保护性丢弃，累计丢弃={}条",
                        auditProperties.queueCapacity(), dropped);
            }
        }
        return accepted;
    }

    private void flushLoop() {
        int batchSize = auditProperties.batchSize();
        long flushIntervalMs = auditProperties.flushIntervalMs();
        List<RequestAuditLog> batch = new ArrayList<>(batchSize);
        long lastFlushNanos = System.nanoTime();

        while (running.get() || !queue.isEmpty()) {
            try {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFlushNanos);
                long remainingWaitMs = Math.max(10L, flushIntervalMs - elapsedMs);

                RequestAuditLog first = queue.poll(remainingWaitMs, TimeUnit.MILLISECONDS);
                if (first != null) {
                    batch.add(first);
                    queue.drainTo(batch, batchSize - batch.size());
                }

                boolean reachedBatchSize = batch.size() >= batchSize;
                boolean reachedInterval = !batch.isEmpty()
                        && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFlushNanos) >= flushIntervalMs;
                boolean drainingOnShutdown = !running.get() && !batch.isEmpty();

                if (reachedBatchSize || reachedInterval || drainingOnShutdown) {
                    persistBatch(batch);
                    batch.clear();
                    lastFlushNanos = System.nanoTime();
                }
            } catch (InterruptedException ie) {
                if (!running.get()) {
                    break;
                }
            } catch (Exception ex) {
                log.error("审计日志异步刷盘循环发生异常", ex);
            }
        }

        if (!batch.isEmpty()) {
            persistBatch(batch);
            batch.clear();
        }
    }

    /**
     * 立即排空当前队列并写入数据库（仅允许非 EventLoop 线程调用，主要用于测试或运维手动刷盘）。
     */
    public int flushNow() {
        int totalWritten = 0;
        List<RequestAuditLog> batch = new ArrayList<>(auditProperties.batchSize());
        while (queue.drainTo(batch, auditProperties.batchSize()) > 0) {
            totalWritten += persistBatch(batch);
            batch.clear();
        }
        return totalWritten;
    }

    private int persistBatch(List<RequestAuditLog> batch) {
        if (batch.isEmpty()) {
            return 0;
        }
        Timer.Sample sample = Timer.start();
        try {
            int inserted = auditLogRepository.batchInsert(batch);
            flushedCount.addAndGet(inserted);
            flushedCounter.increment(inserted);
            return inserted;
        } catch (Exception ex) {
            failedBatchCounter.increment();
            log.error("批量写入 {} 条审计日志至 MySQL 失败: {}", batch.size(), ex.getMessage());
            return 0;
        } finally {
            sample.stop(batchFlushTimer);
        }
    }

    @PreDestroy
    public void shutdown() {
        if (running.compareAndSet(true, false)) {
            Thread t = this.workerThread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(auditProperties.shutdownDrainTimeoutMs());
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!queue.isEmpty()) {
                flushNow();
            }
            log.info("审计日志异步引擎优雅停机完成: enqueued={}, flushed={}, dropped={}",
                    enqueuedCount.get(), flushedCount.get(), droppedCount.get());
        }
    }

    public int getQueueSize() {
        return queue.size();
    }

    public int getQueueCapacity() {
        return auditProperties.queueCapacity();
    }

    public long getEnqueuedCount() {
        return enqueuedCount.get();
    }

    public long getFlushedCount() {
        return flushedCount.get();
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }
}
