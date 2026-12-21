package com.prismgate.gateway;

import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import com.prismgate.gateway.repository.RequestAuditLogRepository;
import com.prismgate.gateway.service.AuditLogAsyncService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证审计日志有界队列非阻塞入队、满队保护性丢弃以及批量异步落库机制。
 */
class AuditLogAsyncServiceTest {

    @Test
    void shouldDropWithoutBlockingWhenQueueIsFullAndFlushInBatches() {
        RequestAuditLogRepository mockRepo = mock(RequestAuditLogRepository.class);
        List<Integer> batchSizes = new CopyOnWriteArrayList<>();
        when(mockRepo.batchInsert(anyList())).thenAnswer(invocation -> {
            List<RequestAuditLog> batch = new ArrayList<>(invocation.getArgument(0));
            batchSizes.add(batch.size());
            return batch.size();
        });

        GatewayProperties props = new GatewayProperties(
                null,
                null,
                new GatewayProperties.AuditProperties(5, 3, 5000, 1000),
                null,
                null,
                null,
                null
        );
        AuditLogAsyncService service = new AuditLogAsyncService(mockRepo, props, new SimpleMeterRegistry());

        // 未启动后台刷盘线程时连续灌入 8 条：前 5 条进入有界队列，后 3 条非阻塞丢弃
        for (int i = 0; i < 8; i++) {
            service.enqueue(sampleLog("req-" + i));
        }

        assertThat(service.getQueueSize()).isEqualTo(5);
        assertThat(service.getEnqueuedCount()).isEqualTo(5);
        assertThat(service.getDroppedCount()).isEqualTo(3);

        // 触发手动排空，校验按 batchSize=3 分两批写入（3 + 2）
        int written = service.flushNow();
        assertThat(written).isEqualTo(5);
        assertThat(service.getQueueSize()).isEqualTo(0);
        assertThat(service.getFlushedCount()).isEqualTo(5);
        assertThat(batchSizes).containsExactly(3, 2);
    }

    private RequestAuditLog sampleLog(String requestId) {
        return new RequestAuditLog(
                null, requestId, "trace-1", 1L, "demo-tenant", "pg-sk-demo...",
                "gpt-4o-mini", "mock-llm-primary", "mock-gpt-4o-mini-primary",
                true, false, false, 200, "COMPLETE", 25L, 120L, 10, 20, 30,
                BigDecimal.valueOf(0.000014), null, null, "127.0.0.1", LocalDateTime.now()
        );
    }
}
