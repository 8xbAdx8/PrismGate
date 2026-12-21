package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.service.SseUsageTap;
import org.springframework.core.io.buffer.*;
import reactor.core.publisher.Flux;
import java.io.ByteArrayOutputStream;

/** Hold heartbeats and role-only frames until generation begins. */
final class FirstOutputGate {
    static Flux<DataBuffer> apply(Flux<DataBuffer> upstream, ObjectMapper mapper) {
        return Flux.defer(() -> {
            var probe = new SseUsageTap(mapper, 0);
            var prefix = new ByteArrayOutputStream();
            return upstream.handle((buf, sink) -> {
                if (probe.ready()) {
                    sink.next(buf);
                    return;
                }
                try {
                    if (prefix.size() + buf.readableByteCount() > 256 * 1024) {
                        sink.error(new IllegalStateException("SSE prefix too large"));
                        return;
                    }
                    probe.inspect(buf);
                    byte[] bytes = new byte[buf.readableByteCount()];
                    buf.read(bytes);
                    prefix.writeBytes(bytes);
                    if (probe.ready()) {
                        sink.next(DefaultDataBufferFactory.sharedInstance.wrap(prefix.toByteArray()));
                        prefix.reset();
                    }
                } finally {
                    DataBufferUtils.release(buf);
                }
            });
        });
    }
}
