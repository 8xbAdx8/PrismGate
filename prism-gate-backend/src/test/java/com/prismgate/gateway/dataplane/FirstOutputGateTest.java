package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.*;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;

class FirstOutputGateTest {
    private DataBuffer buffer(String data) {
        return DefaultDataBufferFactory.sharedInstance.wrap(data.getBytes(StandardCharsets.UTF_8));
    }

    @Test void heartbeatAndEmptyRoleCannotCommitResponse() {
        var source = Flux.just(buffer(": keepalive\n\n"), buffer("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n"));
        StepVerifier.create(FirstOutputGate.apply(source, new ObjectMapper())).verifyComplete();
    }

    @Test void replayPrefixOnceAndPreserveSubsequentBytes() {
        var prefix = ": hello\n\n";
        var token = "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\n";
        var done = "data: [DONE]\n\n";
        var data = Flux.just(buffer(prefix), buffer(token), buffer(done));
        StepVerifier.create(FirstOutputGate.apply(data, new ObjectMapper()))
                .assertNext(b -> assertThat(b.toString(StandardCharsets.UTF_8)).isEqualTo(prefix + token))
                .assertNext(b -> assertThat(b.toString(StandardCharsets.UTF_8)).isEqualTo(done))
                .verifyComplete();
    }
}
