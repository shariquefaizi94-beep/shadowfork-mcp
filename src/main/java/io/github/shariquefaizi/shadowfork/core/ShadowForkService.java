package io.github.shariquefaizi.shadowfork.core;

import io.github.shariquefaizi.shadowfork.audit.TraceProofExporter;
import io.github.shariquefaizi.shadowfork.codegen.RegressionTestGenerator;
import io.github.shariquefaizi.shadowfork.diff.SemanticDiffEngine;
import io.github.shariquefaizi.shadowfork.ingest.TrafficIngestor;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayRun;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TeardownResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TraceProofAuditBundle;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficCorpus;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficFormat;
import io.github.shariquefaizi.shadowfork.replay.VirtualThreadReplayEngine;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** The pipeline shared by the MCP tools and the demo. Keeps the most recent corpora and runs in memory. */
@Service
public class ShadowForkService {

    private static final int MAX_KEPT = 50;

    /** A replay and the diff that was last computed for it. */
    public record Analysis(DiffReport report, TraceProofAuditBundle audit) {
    }

    private static final class StoredRun {
        final SandboxSession sandbox;
        final CorpusSummary corpus;
        final ReplayRun replay;
        volatile Analysis analysis;

        StoredRun(SandboxSession sandbox, CorpusSummary corpus, ReplayRun replay) {
            this.sandbox = sandbox;
            this.corpus = corpus;
            this.replay = replay;
        }
    }

    private final Map<String, TrafficCorpus> corpora = recent();
    private final Map<String, StoredRun> runs = recent();

    private final TrafficIngestor ingestor;
    private final SandboxManager sandboxes;
    private final VirtualThreadReplayEngine engine;
    private final SemanticDiffEngine differ;
    private final RegressionTestGenerator generator;
    private final TraceProofExporter exporter;

    public ShadowForkService(TrafficIngestor ingestor, SandboxManager sandboxes, VirtualThreadReplayEngine engine,
                             SemanticDiffEngine differ, RegressionTestGenerator generator,
                             TraceProofExporter exporter) {
        this.ingestor = ingestor;
        this.sandboxes = sandboxes;
        this.engine = engine;
        this.differ = differ;
        this.generator = generator;
        this.exporter = exporter;
    }

    public CorpusSummary ingest(String content, TrafficFormat format) {
        TrafficCorpus corpus = ingestor.ingest(content, format);
        corpora.put(corpus.corpusId(), corpus);
        return corpus.summary();
    }

    public SandboxManager sandboxes() {
        return sandboxes;
    }

    public ReplaySummary replay(String sandboxId, String corpusId, Integer concurrency) {
        TrafficCorpus corpus = corpora.get(corpusId);
        if (corpus == null) {
            throw new IllegalArgumentException("Unknown corpus: " + corpusId + ". Call ingest_traffic first.");
        }
        var sandbox = sandboxes.require(sandboxId);
        ReplayRun run = engine.replay(sandbox, corpus, concurrency);
        runs.put(run.summary().runId(), new StoredRun(sandbox.session(), corpus.summary(), run));
        return run.summary();
    }

    public Analysis analyze(String runId, List<String> extraIgnoredPaths) {
        StoredRun run = run(runId);
        DiffReport report = differ.analyze(run.replay, extraIgnoredPaths);
        run.analysis = new Analysis(report,
                exporter.export(run.sandbox, run.corpus, run.replay.summary(), report));
        return run.analysis;
    }

    /** The last analysis, or a fresh one with default settings if there is none yet. */
    public Analysis analysis(String runId) {
        Analysis existing = run(runId).analysis;
        return existing != null ? existing : analyze(runId, null);
    }

    public ReplayRun replayRun(String runId) {
        return run(runId).replay;
    }

    public GeneratedTestSuite generateTest(String runId, String packageName, String className) {
        return generator.generate(run(runId).replay, analysis(runId).report(), packageName, className);
    }

    public TeardownResult teardown(String sandboxId) {
        return sandboxes.teardown(sandboxId);
    }

    private StoredRun run(String runId) {
        StoredRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("Unknown run: " + runId + ". Call run_replay first.");
        }
        return run;
    }

    private static <V> Map<String, V> recent() {
        return Collections.synchronizedMap(new LinkedHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_KEPT;
            }
        });
    }
}
