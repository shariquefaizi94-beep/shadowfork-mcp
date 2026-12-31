package io.github.shariquefaizi.shadowfork.config;

import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceSeverity;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "shadowfork")
public record ShadowForkProperties(
        @DefaultValue Replay replay,
        @DefaultValue Diff diff,
        @DefaultValue Sandbox sandbox) {

    public static final int MAX_CONCURRENCY = 256;

    /** @param extraHeaders sent with every replayed request; for sandbox-only credentials */
    public record Replay(
            @DefaultValue("16") int concurrency,
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("30s") Duration requestTimeout,
            @DefaultValue("250ms") Duration sideEffectSettle,
            @DefaultValue("5") int warmupRequests,
            @DefaultValue Map<String, String> extraHeaders) {

        public Replay {
            requireConcurrency(concurrency);
        }
    }

    /**
     * p99 is flagged only if it exceeds both baseline * latencyRatio and baseline + latencyMinDelta.
     *
     * @param latencyMinSlowRequests with fewer candidate requests over that limit, the finding is only LOW
     * @param failOn lowest severity that turns the verdict into REGRESSED
     */
    public record Diff(
            @DefaultValue("1.5") double latencyRatio,
            @DefaultValue("25ms") Duration latencyMinDelta,
            @DefaultValue("2") int latencyMinSlowRequests,
            @DefaultValue("MEDIUM") DivergenceSeverity failOn,
            @DefaultValue({"$.timestamp", "$.requestId", "$.traceId", "$.serverVersion"})
            List<String> ignoredPaths) {

        public double latencyBudgetMs(double baselineP99) {
            return Math.max(baselineP99 * latencyRatio, baselineP99 + latencyMinDelta.toMillis());
        }
    }

    public record Sandbox(
            @DefaultValue("8080") int containerPort,
            @DefaultValue("/actuator/health") String healthPath,
            @DefaultValue("DOWNSTREAM_BASE_URL") String downstreamEnv,
            @DefaultValue("120s") Duration startupTimeout,
            @DefaultValue("127.0.0.1") String tapBindAddress) {
    }

    public static int requireConcurrency(int value) {
        if (value < 1 || value > MAX_CONCURRENCY) {
            throw new IllegalArgumentException("concurrency must be between 1 and " + MAX_CONCURRENCY + ", got " + value);
        }
        return value;
    }
}
