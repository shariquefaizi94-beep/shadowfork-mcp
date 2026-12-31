package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shariquefaizi.shadowfork.audit.TraceProofExporter;
import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.demo.DemoOrdersFixture;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffVerdict;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceType;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

class ShadowForkEndToEndTest {

    private final ShadowForkService service = TestPipeline.service();

    @TempDir
    Path temp;

    @Test
    void findsExactlyThePlantedBugsAndLocksThemDown() throws Exception {
        try (var fixture = new DemoOrdersFixture(true)) {
            var corpus = service.ingest(DemoOrdersFixture.traffic(), null);
            assertThat(corpus.requestCount()).isEqualTo(20);
            assertThat(corpus.fieldsRedacted()).isEqualTo(20);

            var sandbox = service.sandboxes().attachEndpoints(fixture.baselineUrl(), fixture.candidateUrl(), null, true);
            fixture.routeDownstream(sandbox.baselineTapUrl(), sandbox.candidateTapUrl());
            var replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), 4);
            assertThat(replay.warnings()).isEmpty();
            assertThat(replay.baselineSideEffects()).isEqualTo(23);

            var analysis = service.analyze(replay.runId(), null);
            var report = analysis.report();
            assertThat(report.verdict()).isEqualTo(DiffVerdict.REGRESSED);
            Map<DivergenceType, Set<String>> found = report.divergences().stream().collect(Collectors.groupingBy(
                    Divergence::type, Collectors.mapping(Divergence::requestId, Collectors.toSet())));
            assertThat(found).containsOnlyKeys(DivergenceType.VALUE_DRIFT, DivergenceType.SIDE_EFFECT_DIFF,
                    DivergenceType.LATENCY_REGRESSION);
            assertThat(found.get(DivergenceType.VALUE_DRIFT)).containsExactlyInAnyOrder("ord-01", "ord-04", "ord-11");
            assertThat(found.get(DivergenceType.SIDE_EFFECT_DIFF)).containsExactlyInAnyOrder("ord-03", "ord-08", "ord-17");
            assertThat(found.get(DivergenceType.LATENCY_REGRESSION)).hasSize(1).isSubsetOf("ord-05", "ord-10", "ord-16");

            String bundle = Json.pretty(analysis.audit());
            assertThat(analysis.audit().schema()).isEqualTo("traceproof.evidence.v1");
            assertThat(analysis.audit().productionWritesBlocked()).isTrue();
            assertThat(analysis.audit().sha256()).matches("[0-9a-f]{64}");
            assertThat(TraceProofExporter.verify(bundle)).isTrue();
            assertThat(TraceProofExporter.verify(bundle.replace("REGRESSED", "VERIFIED"))).isFalse();
            assertThat(bundle).doesNotContain("@example.com", "demo-token");

            var suite = service.generateTest(replay.runId(), "com.acme.orders", "OrdersRegressionTest");
            assertThat(suite.testCount()).isEqualTo(7);
            assertThat(suite.notCovered()).isEmpty();
            assertGeneratedTestTellsVersionsApart(suite, fixture);

            var teardown = service.teardown(sandbox.sandboxId());
            assertThat(teardown.tapsStopped()).isEqualTo(2);
            assertThat(teardown.errors()).isEmpty();
            assertThat(service.sandboxes().activeCount()).isZero();
            assertThat(service.teardown(sandbox.sandboxId()).found()).isFalse();
            assertThatThrownBy(() -> service.replay(sandbox.sandboxId(), corpus.corpusId(), 4))
                    .hasMessageContaining("already removed");
        }
    }

    @Test
    void verifiesACandidateWithoutBugs() {
        try (var fixture = new DemoOrdersFixture(false)) {
            var corpus = service.ingest(DemoOrdersFixture.traffic(), null);
            var sandbox = service.sandboxes().attachEndpoints(fixture.baselineUrl(), fixture.candidateUrl(), null, true);
            fixture.routeDownstream(sandbox.baselineTapUrl(), sandbox.candidateTapUrl());
            var replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), 4);
            var bodies = service.analyze(replay.runId(), null).report().divergences().stream()
                    .filter(d -> d.type() != DivergenceType.LATENCY_REGRESSION).toList(); // timing is up to the machine
            assertThat(bodies).isEmpty();
            service.teardown(sandbox.sandboxId());
        }
    }

    @Test
    void doesNotClaimBlockedWritesWhenTapsAreNotWired() {
        try (var fixture = new DemoOrdersFixture(false)) {
            var corpus = service.ingest(DemoOrdersFixture.traffic(), null);
            var sandbox = service.sandboxes().attachEndpoints(fixture.baselineUrl(), fixture.candidateUrl(), null, false);
            var replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), 1);
            assertThat(replay.warnings()).anyMatch(w -> w.contains("not confirmed"));
            assertThat(service.analyze(replay.runId(), null).audit().productionWritesBlocked()).isFalse();
            service.teardown(sandbox.sandboxId());
        }
    }

    @Test
    void validatesArguments() {
        assertThatThrownBy(() -> service.sandboxes().attachEndpoints("ftp://x", "http://y", null, true))
                .hasMessageContaining("baselineUrl");
        assertThatThrownBy(() -> service.analyze("nope", null)).hasMessageContaining("Unknown run");
        assertThat(service.sandboxes().activeCount()).isZero();
    }

    /** Compiles the generated class and runs it: it must pass on v1 and fail on v2. */
    private void assertGeneratedTestTellsVersionsApart(GeneratedTestSuite suite, DemoOrdersFixture fixture)
            throws Exception {
        Path source = temp.resolve(suite.className() + ".java");
        Files.writeString(source, suite.source());
        int compiled = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", temp.toString(), "-cp", System.getProperty("java.class.path"), source.toString());
        assertThat(compiled).as("generated source compiles").isZero();

        int tapPort;
        try (var socket = new ServerSocket(0)) {
            tapPort = socket.getLocalPort();
        }
        String tapUrl = "http://localhost:" + tapPort;
        fixture.redirectDownstream(tapUrl, tapUrl);

        var onBaseline = runGenerated(suite, fixture.baselineUrl(), tapPort);
        assertThat(onBaseline.getFailures()).as("failures on v1").isEmpty();
        assertThat(onBaseline.getTestsSucceededCount()).isEqualTo(7);
        assertThat(runGenerated(suite, fixture.candidateUrl(), tapPort).getTestsFailedCount()).isEqualTo(7);
    }

    private TestExecutionSummary runGenerated(GeneratedTestSuite suite, String baseUrl, int tapPort) throws Exception {
        System.setProperty("shadowfork.baseUrl", baseUrl);
        System.setProperty("shadowfork.tapPort", String.valueOf(tapPort));
        // A fresh class loader each time, because the generated class reads its settings once.
        try (var loader = new URLClassLoader(new URL[] {temp.toUri().toURL()}, getClass().getClassLoader())) {
            var listener = new SummaryGeneratingListener();
            Class<?> type = loader.loadClass(suite.packageName() + "." + suite.className());
            LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(type)).build(), listener);
            return listener.getSummary();
        } finally {
            System.clearProperty("shadowfork.baseUrl");
            System.clearProperty("shadowfork.tapPort");
        }
    }
}
