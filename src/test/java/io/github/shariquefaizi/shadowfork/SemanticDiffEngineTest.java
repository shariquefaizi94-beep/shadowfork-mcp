package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shariquefaizi.shadowfork.diff.SemanticDiffEngine;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CapturedSideEffect;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffVerdict;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceSeverity;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceType;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.HttpExchangeResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.LatencyStats;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayPairResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayRun;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SanitizedRequest;
import io.github.shariquefaizi.shadowfork.replay.VirtualThreadReplayEngine;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SemanticDiffEngineTest {

    private final SemanticDiffEngine engine = new SemanticDiffEngine(TestPipeline.PROPERTIES);

    @Test
    void ignoresNoiseWithZeroFalsePositives() {
        for (int i = 0; i < 200; i++) {
            DiffReport report = diff(noisy(i, "10.0"), noisy(i + 1, "10.00"));
            assertThat(report.divergences()).isEmpty();
            assertThat(report.verdict()).isEqualTo(DiffVerdict.VERIFIED);
        }
    }

    private static String noisy(int i, String total) {
        return """
                {"requestId":"r%d","timestamp":%d,"serverVersion":"v%d","total":%s,
                 "link":"/orders/%s","nested":{"createdAt":"2026-01-%02dT10:00:00.%dZ","ids":["%s"]}}
                """.formatted(i, i, i, total, UUID.randomUUID(), i % 28 + 1, i, UUID.randomUUID());
    }

    @Test
    void classifiesBodyChanges() {
        assertOnly(diff("{\"a\":1}", "{\"a\":2}"), DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, "$.a", "1", "2");
        assertOnly(diff("{\"a\":1}", "{\"a\":\"1\"}"), DivergenceType.SCHEMA_BREAK, DivergenceSeverity.HIGH, "$.a", "1", "\"1\"");
        assertOnly(diff("{\"a\":{\"b\":1}}", "{\"a\":{}}"), DivergenceType.SCHEMA_BREAK, DivergenceSeverity.HIGH, "$.a.b", "1", null);
        assertOnly(diff("{\"a\":[1,2]}", "{\"a\":[1]}"), DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, "$.a.length()", "2", "1");
        assertOnly(diff("plain", "other"), DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, null, "\"plain\"", "\"other\"");
    }

    @Test
    void addedFieldIsReportedButDoesNotFailTheRun() {
        DiffReport report = diff("{\"a\":1}", "{\"a\":1,\"b\":2}");
        assertOnly(report, DivergenceType.SCHEMA_BREAK, DivergenceSeverity.LOW, "$.b", null, "2");
        assertThat(report.verdict()).isEqualTo(DiffVerdict.VERIFIED);
    }

    @Test
    void hidesPersonalDataInReports() {
        assertOnly(diff("{\"email\":\"a@example.com\"}", "{\"email\":\"b@example.com\"}"), DivergenceType.VALUE_DRIFT,
                DivergenceSeverity.HIGH, "$.email", "\"[REDACTED]\"", "\"[REDACTED]\"");
    }

    @Test
    void appliesWildcardIgnoredPaths() {
        String a = "{\"items\":[{\"etag\":1,\"v\":1}],\"deep\":{\"x\":{\"nonce\":1}}}";
        String b = "{\"items\":[{\"etag\":2,\"v\":1}],\"deep\":{\"x\":{\"nonce\":2}}}";
        assertThat(diff(a, b).totalDivergences()).isEqualTo(2);
        assertThat(engine.analyze(run(pair(ok(a, 1), ok(b, 1), List.of(), List.of())),
                List.of("$.items[*].etag", "$..nonce")).divergences()).isEmpty();
    }

    @Test
    void classifiesStatusAndTransportChanges() {
        var failed = new HttpExchangeResult(0, null, 1, "ConnectException");
        var error = new HttpExchangeResult(500, "oops", 1, null);
        assertThat(types(pair(ok("{}", 1), error, List.of(), List.of()))).containsExactly(DivergenceType.STATUS_CHANGE);
        assertThat(types(pair(ok("{}", 1), failed, List.of(), List.of()))).containsExactly(DivergenceType.TRANSPORT_ERROR);
        // No answer from either side is missing evidence, never a pass.
        DiffReport nothing = engine.analyze(run(pair(failed, failed, List.of(), List.of())), null);
        assertThat(nothing.verdict()).isEqualTo(DiffVerdict.REGRESSED);
    }

    @Test
    void comparesSideEffectsRegardlessOfOrder() {
        var a = effect("/hook", "{\"n\":1}");
        var b = effect("/hook", "{\"n\":2}");
        var changed = effect("/hook", "{\"n\":3}");
        assertThat(types(pair(ok("{}", 1), ok("{}", 1), List.of(a, b), List.of(b, a)))).isEmpty();
        assertThat(types(pair(ok("{}", 1), ok("{}", 1), List.of(a), List.of()))).containsExactly(DivergenceType.SIDE_EFFECT_DIFF);

        Divergence d = engine.analyze(run(pair(ok("{}", 1), ok("{}", 1), List.of(a, b), List.of(b, changed))), null)
                .divergences().get(0);
        assertThat(d.type()).isEqualTo(DivergenceType.SIDE_EFFECT_DIFF);
        assertThat(List.of(d.sideEffect(), d.jsonPath(), d.baseline(), d.candidate()))
                .containsExactly("POST /hook", "$.n", "1", "3");
    }

    @Test
    void flagsP99OnlyWhenRatioAndAbsoluteDeltaAreExceeded() {
        assertThat(types(pair(ok("{}", 2), ok("{}", 20), List.of(), List.of()))).isEmpty();       // 10x, but only 18 ms
        assertThat(types(pair(ok("{}", 200), ok("{}", 260), List.of(), List.of()))).isEmpty();    // 60 ms, but only 1.3x
        assertThat(types(pair(ok("{}", 10), ok("{}", 80), List.of(), List.of())))
                .containsExactly(DivergenceType.LATENCY_REGRESSION);
    }

    @Test
    void oneSlowRequestDoesNotFailTheRunButTwoDo() {
        DiffReport once = engine.analyze(slowRun(1), null);
        assertThat(once.divergences()).singleElement()
                .satisfies(d -> assertThat(d.severity()).isEqualTo(DivergenceSeverity.LOW));
        assertThat(once.verdict()).isEqualTo(DiffVerdict.VERIFIED);

        DiffReport twice = engine.analyze(slowRun(2), null);
        assertThat(twice.divergences()).singleElement()
                .satisfies(d -> assertThat(d.severity()).isEqualTo(DivergenceSeverity.MEDIUM));
        assertThat(twice.verdict()).isEqualTo(DiffVerdict.REGRESSED);
    }

    @Test
    void usesNearestRankPercentiles() {
        LatencyStats stats = VirtualThreadReplayEngine.stats(IntStream.rangeClosed(1, 100).asDoubleStream().toArray());
        assertThat(stats).isEqualTo(new LatencyStats(100, 50, 95, 99, 50.5, 100));
    }

    // ---- helpers ----

    private DiffReport diff(String baseline, String candidate) {
        return engine.analyze(run(pair(ok(baseline, 1), ok(candidate, 1), List.of(), List.of())), null);
    }

    private List<DivergenceType> types(ReplayPairResult pair) {
        return engine.analyze(run(pair), null).divergences().stream().map(Divergence::type).toList();
    }

    private static void assertOnly(DiffReport report, DivergenceType type, DivergenceSeverity severity, String path,
                                   String baseline, String candidate) {
        assertThat(report.divergences()).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(type);
            assertThat(d.severity()).isEqualTo(severity);
            assertThat(d.jsonPath()).isEqualTo(path);
            assertThat(d.baseline()).isEqualTo(baseline);
            assertThat(d.candidate()).isEqualTo(candidate);
        });
    }

    private static ReplayRun slowRun(int slow) {
        var pairs = IntStream.range(0, 20)
                .mapToObj(i -> pair(ok("{}", 10), ok("{}", i < slow ? 200 : 10), List.of(), List.of())).toList();
        LatencyStats b = VirtualThreadReplayEngine.stats(pairs.stream().mapToDouble(p -> p.baseline().latencyMs()).toArray());
        LatencyStats c = VirtualThreadReplayEngine.stats(pairs.stream().mapToDouble(p -> p.candidate().latencyMs()).toArray());
        return new ReplayRun(new ReplaySummary("run", "s", "c", 20, 1, 1, b, c, 0, 0, 0, 0, List.of()),
                pairs, List.of(), List.of());
    }

    private static HttpExchangeResult ok(String body, double latencyMs) {
        return new HttpExchangeResult(200, body, latencyMs, null);
    }

    private static CapturedSideEffect effect(String target, String body) {
        return new CapturedSideEffect("c", "POST", target, Map.of(), body);
    }

    private static ReplayPairResult pair(HttpExchangeResult baseline, HttpExchangeResult candidate,
                                         List<CapturedSideEffect> before, List<CapturedSideEffect> after) {
        return new ReplayPairResult("c", new SanitizedRequest("r1", "GET", "/", Map.of(), null), baseline, candidate,
                before, after);
    }

    private static ReplayRun run(ReplayPairResult pair) {
        LatencyStats b = VirtualThreadReplayEngine.stats(new double[] {pair.baseline().latencyMs()});
        LatencyStats c = VirtualThreadReplayEngine.stats(new double[] {pair.candidate().latencyMs()});
        return new ReplayRun(new ReplaySummary("run", "s", "c", 1, 1, 1, b, c, 0, 0, 0, 0, List.of()),
                List.of(pair), List.of(), List.of());
    }
}
