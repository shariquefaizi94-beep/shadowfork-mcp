package io.github.shariquefaizi.shadowfork.model;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Immutable data passed between the pipeline stages. */
public final class ShadowForkModels {

    private ShadowForkModels() {
    }

    // ---- traffic ----

    public enum TrafficFormat { NDJSON, HAR }

    /** @param target path plus query string, always starting with "/" */
    public record SanitizedRequest(String id, String method, String target, Map<String, String> headers, String body) {
    }

    public record TrafficCorpus(String corpusId, TrafficFormat format, List<SanitizedRequest> requests,
                                CorpusSummary summary) {
    }

    public record CorpusSummary(String corpusId, TrafficFormat format, int requestCount, int headersStripped,
                                int fieldsRedacted, Map<String, Integer> requestsByRoute) {
    }

    // ---- sandbox ----

    public enum SandboxMode { DOCKER, ENDPOINT_PAIR }

    /**
     * @param downstreamRoutedToTaps true if both services send outbound calls to their tap. Always true in
     *                               Docker mode, where ShadowFork injects the address; declared by the caller otherwise.
     */
    public record SandboxSession(String sandboxId, SandboxMode mode, String baselineUrl, String candidateUrl,
                                 String baselineTapUrl, String candidateTapUrl, String healthPath,
                                 boolean downstreamRoutedToTaps) {
    }

    public record CapturedSideEffect(String correlationId, String method, String target,
                                     Map<String, String> headers, String body) {
    }

    public record TeardownResult(String sandboxId, boolean found, int containersStopped, int networksRemoved,
                                 int tapsStopped, List<String> errors) {
    }

    // ---- replay ----

    /** @param error null on success; otherwise why no HTTP response arrived */
    public record HttpExchangeResult(int status, String body, double latencyMs, String error) {
        public boolean failed() {
            return error != null;
        }
    }

    public record ReplayPairResult(String correlationId, SanitizedRequest request,
                                   HttpExchangeResult baseline, HttpExchangeResult candidate,
                                   List<CapturedSideEffect> baselineSideEffects,
                                   List<CapturedSideEffect> candidateSideEffects) {
    }

    public record LatencyStats(int samples, double p50, double p95, double p99, double mean, double max) {
    }

    public record ReplaySummary(String runId, String sandboxId, String corpusId, int requestCount, int concurrency,
                                double durationMs, LatencyStats baselineLatency, LatencyStats candidateLatency,
                                int baselineTransportErrors, int candidateTransportErrors,
                                int baselineSideEffects, int candidateSideEffects,
                                List<String> warnings) {
    }

    /** Full replay evidence. Uncorrelated side effects arrived without the correlation header. */
    public record ReplayRun(ReplaySummary summary, List<ReplayPairResult> pairs,
                            List<CapturedSideEffect> uncorrelatedBaseline,
                            List<CapturedSideEffect> uncorrelatedCandidate) {
    }

    // ---- diff ----

    public enum DivergenceType {
        TRANSPORT_ERROR, STATUS_CHANGE, SCHEMA_BREAK, VALUE_DRIFT, SIDE_EFFECT_DIFF, LATENCY_REGRESSION
    }

    /** Declared in ascending order; compareTo is meaningful. */
    public enum DivergenceSeverity { LOW, MEDIUM, HIGH, CRITICAL }

    public enum DiffVerdict { VERIFIED, REGRESSED }

    /**
     * @param requestId   captured request that shows the divergence; null if it belongs to the run as a whole
     * @param sideEffect  "METHOD /path" of the outbound call, for SIDE_EFFECT_DIFF only
     * @param jsonPath    human-readable location in the body, or null
     * @param jsonPointer same location as an RFC 6901 pointer, or null
     * @param baseline    baseline value as JSON text (or a count, status or latency); null if absent
     * @param candidate   candidate value in the same form; null if absent
     */
    public record Divergence(DivergenceType type, DivergenceSeverity severity, String requestId, String sideEffect,
                             String jsonPath, String jsonPointer, String baseline, String candidate, String message) {
    }

    public record DiffReport(String runId, DiffVerdict verdict, int requestCount, int totalDivergences,
                             Map<DivergenceType, Integer> countsByType, List<Divergence> divergences,
                             LatencyStats baselineLatency, LatencyStats candidateLatency, List<String> warnings) {
    }

    // ---- outputs ----

    /** @param notCovered divergences that cannot be expressed as a repeatable test, with the reason */
    public record GeneratedTestSuite(String runId, String packageName, String className, int testCount,
                                     String source, List<String> notCovered) {
    }

    /** @param sha256 digest of the canonical JSON of every other field in this bundle */
    public record TraceProofAuditBundle(String schema, String generator, boolean productionWritesBlocked,
                                        String productionWritesScope, JsonNode evidence, String sha256) {
    }
}
