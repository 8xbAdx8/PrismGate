package com.prismgate.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.service.SseUsageTap;
import io.netty.buffer.ByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.NettyDataBufferFactory;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 SseUsageTap 对 NettyDataBuffer 跨分片与 usage chunk 的零破坏只读解析。
 */
class SseUsageTapTest {
    @Test void preservesSplitCharactersAndRequiresTerminalFrame() {
        var tap = new SseUsageTap(new ObjectMapper(), 3, true);
        var factory = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
        String wire = "data: {\"choices\":[{\"delta\":{\"content\":\"你好😊\"},\"finish_reason\":\"length\"}]}\n\n";
        for (byte b : wire.getBytes(StandardCharsets.UTF_8)) {
            DataBuffer buf = factory.wrap(new byte[]{b});
            tap.inspect(buf);
            DataBufferUtils.release(buf);
        }
        assertThat(tap.ready()).isTrue();
        assertThat(tap.cacheable()).isFalse();
        String done = "data: [DONE]\n\n";
        var end = factory.wrap(done.getBytes(StandardCharsets.UTF_8));
        tap.inspect(end);
        DataBufferUtils.release(end);
        assertThat(tap.replay()).isEqualTo(wire + done);
    }


    @Test
    void shouldExtractUsageFromNettyDataBuffersWithoutConsumingReadPosition() {
        NettyDataBufferFactory factory = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
        SseUsageTap tap = new SseUsageTap(new ObjectMapper(), 10);

        String part1 = "data: {\"id\":\"1\",\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n"
                + "data: {\"id\":\"1\",\"choices\":[],\"usa";
        String part2 = "ge\":{\"prompt_tokens\":18,\"completion_tokens\":24,\"total_tokens\":42}}\n\n"
                + "data: [DONE]\n\n";

        DataBuffer buf1 = factory.wrap(part1.getBytes(StandardCharsets.UTF_8));
        DataBuffer buf2 = factory.wrap(part2.getBytes(StandardCharsets.UTF_8));

        int before1 = buf1.readableByteCount();
        int before2 = buf2.readableByteCount();

        tap.inspect(buf1);
        tap.inspect(buf2);

        // 确保 readPosition 与 readableByteCount 丝毫未被消费
        assertThat(buf1.readableByteCount()).isEqualTo(before1);
        assertThat(buf2.readableByteCount()).isEqualTo(before2);

        TokenUsage usage = tap.resolveFinalUsage();
        assertThat(usage.promptTokens()).isEqualTo(18);
        assertThat(usage.completionTokens()).isEqualTo(24);
        assertThat(usage.totalTokens()).isEqualTo(42);

        DataBufferUtils.release(buf1);
        DataBufferUtils.release(buf2);
    }
}
