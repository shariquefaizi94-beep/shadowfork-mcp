package io.github.shariquefaizi.shadowfork.demo;

import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService.Analysis;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffVerdict;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceType;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.LatencyStats;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TeardownResult;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

/**
 * Runs the whole pipeline against {@link DemoOrdersFixture} when started with --demo.
 * --strict exits with 2 on REGRESSED. --fixed swaps in a candidate without the planted bugs.
 */
@Component
public class DemoCommandRunner implements ApplicationRunner, ExitCodeGenerator {

    public static final int EXIT_REGRESSED = 2;
    private static final int CONCURRENCY = 4;

    private final ShadowForkService service;
    private int exitCode;

    public DemoCommandRunner(ShadowForkService service) {
        this.service = service;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (!args.containsOption("demo")) {
            return;
        }
        DiffVerdict verdict = runDemo(!args.containsOption("fixed"), System.out);
        exitCode = args.containsOption("strict") && verdict == DiffVerdict.REGRESSED ? EXIT_REGRESSED : 0;
        System.out.printf("%nVERDICT  %s (exit code %d)%n", verdict, exitCode);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private DiffVerdict runDemo(boolean planted, PrintStream out) throws IOException {
        out.println("ShadowFork MCP 0.1.0 - offline demo");
        out.println("AI may propose. Evidence must prove.");
        out.println();
        try (var fixture = new DemoOrdersFixture(planted)) {
            CorpusSummary corpus = service.ingest(DemoOrdersFixture.traffic(), null);
            out.printf("INGEST   %d requests (%s), %d auth headers stripped, %d personal fields redacted%n",
                    corpus.requestCount(), corpus.format(), corpus.headersStripped(), corpus.fieldsRedacted());

            SandboxSession sandbox = service.sandboxes().attachEndpoints(
                    fixture.baselineUrl(), fixture.candidateUrl(), null, true);
            try {
                fixture.routeDownstream(sandbox.baselineTapUrl(), sandbox.candidateTapUrl());
                out.printf("FORK     orders-v1 (baseline) and orders-v2 (%s candidate)%n",
                        planted ? "AI-patched" : "fixed");

                ReplaySummary replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), CONCURRENCY);
                out.printf("REPLAY   %d request pairs, %d in flight, %.0f ms%n",
                        replay.requestCount(), replay.concurrency(), replay.durationMs());
                printSide(out, "baseline", replay.baselineLatency(), replay.baselineSideEffects());
                printSide(out, "candidate", replay.candidateLatency(), replay.candidateSideEffects());
                replay.warnings().forEach(w -> out.println("         warning: " + w));

                Analysis analysis = service.analyze(replay.runId(), null);
                printDiff(out, analysis.report());

                GeneratedTestSuite tests = service.generateTest(replay.runId(), null, null);
                out.printf("CODEGEN  %s.java with %d tests%n", tests.className(), tests.testCount());

                Path audit = Path.of("shadowfork-audit-" + replay.runId() + ".json");
                Files.writeString(audit, Json.pretty(analysis.audit()));
                out.printf("AUDIT    %s, productionWritesBlocked=%s%n",
                        analysis.audit().schema(), analysis.audit().productionWritesBlocked());
                out.printf("         sha256 %s%n         %s%n", analysis.audit().sha256(), audit);
                return analysis.report().verdict();
            } finally {
                TeardownResult teardown = service.teardown(sandbox.sandboxId());
                out.printf("TEARDOWN %d taps stopped, %d errors%n", teardown.tapsStopped(), teardown.errors().size());
            }
        }
    }

    private static void printSide(PrintStream out, String name, LatencyStats latency, int sideEffects) {
        out.printf("         %-9s p50 %5.1f ms   p95 %5.1f ms   p99 %5.1f ms   %d outbound calls%n",
                name, latency.p50(), latency.p95(), latency.p99(), sideEffects);
    }

    private static void printDiff(PrintStream out, DiffReport report) {
        out.printf("DIFF     %d divergences%n", report.totalDivergences());
        for (DivergenceType type : DivergenceType.values()) {
            for (Divergence d : report.divergences()) {
                if (d.type() == type) {
                    String where = d.sideEffect() != null ? d.sideEffect() : d.jsonPath() != null ? d.jsonPath() : "p99 ms";
                    out.printf("         %-18s %-8s %-7s %-22s %s -> %s%n", type, d.severity(), d.requestId(), where,
                            d.baseline(), d.candidate());
                }
            }
        }
    }
}
