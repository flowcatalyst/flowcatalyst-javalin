package io.flowcatalyst.function;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [DispatchJob] and [DispatchResult] (`docs/spec/function-context.md` §3a): values are values,
/// the builder sets what it is given and nothing else, and a refusal says whether to retry.
class DispatchJobTest {

    @Test
    void thePayloadAndTheMetadataAreCopiedAndTheMetadataKeepsItsOrder() {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("z", "1");
        metadata.put("a", "2");
        DispatchJob job = new DispatchJob("a.s.t", "/p", payload, null, null, null, null, null, null, null, null, null,
                null, null, metadata);
        payload[0] = 'x';
        metadata.put("later", "3");
        job.payload()[0] = 'y';

        assertThat(new String(job.payload(), StandardCharsets.UTF_8)).isEqualTo("{}");
        assertThat(List.copyOf(job.metadata().keySet())).containsExactly("z", "a");
        assertThatThrownBy(() -> job.metadata().put("k", "v")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(job).isEqualTo(new DispatchJob("a.s.t", "/p", "{}".getBytes(StandardCharsets.UTF_8), null, null,
                null, null, null, null, null, null, null, null, null, Map.of("z", "1", "a", "2")));
        assertThat(job.toString()).doesNotContain("{}").contains("payload.length=2");
    }

    @Test
    void theBuilderSetsWhatItIsGivenAndLeavesTheRestToThePlatform() {
        DispatchJob bare = DispatchJob.to("a.s.t", "/p").build();
        assertThat(bare).isEqualTo(new DispatchJob("a.s.t", "/p", null, null, null, null, null, null, null, null, null,
                null, null, null, Map.of()));

        DispatchJob full = DispatchJob.to("a.s.t", "/p").payload(new byte[]{1}).contentType("text/plain").code("a:b")
                .subject("s").messageGroup("g").mode(DispatchJob.Mode.NEXT_ON_ERROR).correlationId("c").causationId("k")
                .descriptor("d").maxRetries(0).timeoutSeconds(9).dataOnly(false).metadata("m", "1").metadata("m", "2")
                .build();
        assertThat(full).isEqualTo(new DispatchJob("a.s.t", "/p", new byte[]{1}, "text/plain", "a:b", "s", "g",
                DispatchJob.Mode.NEXT_ON_ERROR, "c", "k", "d", 0, 9, false, Map.of("m", "2")));
        assertThatThrownBy(() -> DispatchJob.to(null, "/p")).isInstanceOf(NullPointerException.class);
    }

    @Test
    void onlyAFiveHundredRefusalIsRetryable() {
        assertThat(new DispatchResult.Refused("UNAVAILABLE", 503, "down").retryable()).isTrue();
        assertThat(new DispatchResult.Refused("X", 500, "x").retryable()).isTrue();
        assertThat(new DispatchResult.Refused("DISPATCH_TARGET_UNAVAILABLE", 409, "x").retryable()).isFalse();
        assertThat(new DispatchResult.Refused("DISPATCH_NOT_DECLARED", 403, "x").retryable()).isFalse();
    }
}
