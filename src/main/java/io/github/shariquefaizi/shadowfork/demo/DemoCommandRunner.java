package io.github.shariquefaizi.shadowfork.demo;

import io.github.shariquefaizi.shadowfork.cli.ConsoleReport;
import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService.Analysis;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffVerdict;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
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
            ConsoleReport.ingest(out, corpus);

            SandboxSession sandbox = service.sandboxes().attachEndpoints(
                    fixture.baselineUrl(), fixture.candidateUrl(), null, true);
            try {
                fixture.routeDownstream(sandbox.baselineTapUrl(), sandbox.candidateTapUrl());
                out.printf("FORK     orders-v1 (baseline) and orders-v2 (%s candidate)%n",
                        planted ? "AI-patched" : "fixed");

                ReplaySummary replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), CONCURRENCY);
                ConsoleReport.replay(out, replay);

                Analysis analysis = service.analyze(replay.runId(), null);
                ConsoleReport.diff(out, analysis.report());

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
}
