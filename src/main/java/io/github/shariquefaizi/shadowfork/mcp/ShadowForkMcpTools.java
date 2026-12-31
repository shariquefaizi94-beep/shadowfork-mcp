package io.github.shariquefaizi.shadowfork.mcp;

import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService.Analysis;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayRun;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxMode;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TeardownResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficFormat;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager.DockerSpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/** MCP surface: six tools and two resources over {@link ShadowForkService}. */
@Component
public class ShadowForkMcpTools {

    private static final int MAX_LISTED = 50;

    /** @param listed divergences included here; the report resource always has all of them */
    public record AnalysisResult(DiffReport report, int listed, String reportResource, String auditSchema,
                                 String auditSha256, boolean productionWritesBlocked) {
    }

    private final ShadowForkService service;

    public ShadowForkMcpTools(ShadowForkService service) {
        this.service = service;
    }

    @McpTool(name = "ingest_traffic", title = "Ingest traffic",
            description = "Load an NDJSON or HAR capture of HTTP requests. Strips credentials, redacts personal data "
                    + "and returns a corpusId. Give either content or path.",
            annotations = @McpTool.McpAnnotations(title = "Ingest traffic", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public CorpusSummary ingestTraffic(
            @McpToolParam(required = false, description = "The capture itself. NDJSON lines look like "
                    + "{\"id\",\"method\",\"path\",\"headers\":{},\"body\":{}}") String content,
            @McpToolParam(required = false, description = "Path of a capture file on the machine running ShadowFork; "
                    + "keeps the raw capture out of the conversation") String path,
            @McpToolParam(required = false, description = "NDJSON or HAR; detected if omitted") TrafficFormat format) {
        if (isBlank(content) == isBlank(path)) {
            throw new IllegalArgumentException("Give either content or path");
        }
        try {
            return service.ingest(isBlank(path) ? content : Files.readString(Path.of(path)), format);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    @McpTool(name = "fork_sandbox", title = "Fork sandbox",
            description = "Create a baseline/candidate pair. DOCKER starts both images on a private network with "
                    + "outbound calls going to a tap. ENDPOINT_PAIR attaches to two running services; point their "
                    + "downstream base URL at the returned tap URLs before replaying.",
            annotations = @McpTool.McpAnnotations(title = "Fork sandbox", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = false, openWorldHint = true))
    public SandboxSession forkSandbox(
            @McpToolParam(description = "DOCKER or ENDPOINT_PAIR") SandboxMode mode,
            @McpToolParam(required = false, description = "DOCKER: image in production today") String baselineImage,
            @McpToolParam(required = false, description = "DOCKER: patched image") String candidateImage,
            @McpToolParam(required = false, description = "ENDPOINT_PAIR: base URL of the baseline") String baselineUrl,
            @McpToolParam(required = false, description = "ENDPOINT_PAIR: base URL of the candidate") String candidateUrl,
            @McpToolParam(required = false, description = "ENDPOINT_PAIR: true only if both services send their outbound "
                    + "calls to the taps. Otherwise the audit does not claim that production writes were blocked")
            Boolean downstreamRoutedToTaps,
            @McpToolParam(required = false, description = "DOCKER: port the service listens on, default 8080")
            Integer containerPort,
            @McpToolParam(required = false, description = "Health path, default /actuator/health") String healthPath,
            @McpToolParam(required = false, description = "DOCKER: variable that receives the tap URL, default "
                    + "DOWNSTREAM_BASE_URL") String downstreamEnv,
            @McpToolParam(required = false, description = "DOCKER: more environment variables for both containers")
            Map<String, String> env) {
        return switch (mode) {
            case DOCKER -> service.sandboxes().forkDocker(new DockerSpec(baselineImage, candidateImage, containerPort,
                    healthPath, downstreamEnv, env, null));
            case ENDPOINT_PAIR -> service.sandboxes().attachEndpoints(baselineUrl, candidateUrl, healthPath,
                    Boolean.TRUE.equals(downstreamRoutedToTaps));
        };
    }

    @McpTool(name = "run_replay", title = "Run replay",
            description = "Send every request of a corpus to both sides of a sandbox and record responses, latency and "
                    + "outbound calls. Returns a runId. Read the warnings: they say when the evidence is weak.",
            annotations = @McpTool.McpAnnotations(title = "Run replay", readOnlyHint = false,
                    destructiveHint = true, idempotentHint = false, openWorldHint = true))
    public ReplaySummary runReplay(
            @McpToolParam(description = "From fork_sandbox") String sandboxId,
            @McpToolParam(description = "From ingest_traffic") String corpusId,
            @McpToolParam(required = false, description = "Requests in flight, 1 to 256, default 16. Use 1 if requests "
                    + "depend on each other") Integer concurrency) {
        return service.replay(sandboxId, corpusId, concurrency);
    }

    @McpTool(name = "analyze_diff", title = "Analyze diff",
            description = "Compare both sides of a run and return VERIFIED or REGRESSED with classified divergences.",
            annotations = @McpTool.McpAnnotations(title = "Analyze diff", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public AnalysisResult analyzeDiff(
            @McpToolParam(description = "From run_replay") String runId,
            @McpToolParam(required = false, description = "More JSON paths to ignore, such as $.items[*].etag or $..nonce")
            List<String> ignoredPaths) {
        Analysis analysis = service.analyze(runId, ignoredPaths);
        DiffReport full = analysis.report();
        List<Divergence> listed = full.divergences().stream().limit(MAX_LISTED).toList();
        var report = new DiffReport(full.runId(), full.verdict(), full.requestCount(), full.totalDivergences(),
                full.countsByType(), listed, full.baselineLatency(), full.candidateLatency(), full.warnings());
        return new AnalysisResult(report, listed.size(), "shadowfork://runs/" + runId + "/report",
                analysis.audit().schema(), analysis.audit().sha256(), analysis.audit().productionWritesBlocked());
    }

    @McpTool(name = "generate_regression_test", title = "Generate regression test",
            description = "Return the source of a JUnit 5 class that asserts the baseline behavior behind each "
                    + "divergence. Nothing is written to disk.",
            annotations = @McpTool.McpAnnotations(title = "Generate regression test", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public GeneratedTestSuite generateRegressionTest(
            @McpToolParam(description = "From run_replay") String runId,
            @McpToolParam(required = false, description = "Default shadowfork.regression") String packageName,
            @McpToolParam(required = false, description = "Default ShadowForkRegressionTest") String className) {
        return service.generateTest(runId, packageName, className);
    }

    @McpTool(name = "teardown_sandbox", title = "Tear down sandbox",
            description = "Stop the containers, network and taps of a sandbox. Attached endpoints keep running, and "
                    + "finished runs stay readable.",
            annotations = @McpTool.McpAnnotations(title = "Tear down sandbox", readOnlyHint = false,
                    destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public TeardownResult teardownSandbox(@McpToolParam(description = "From fork_sandbox") String sandboxId) {
        return service.teardown(sandboxId);
    }

    @McpResource(uri = "shadowfork://runs/{runId}/report", name = "run-report", title = "Run report",
            description = "Complete diff report as a traceproof.evidence.v1 bundle", mimeType = "application/json")
    public String runReport(String runId) {
        return Json.pretty(service.analysis(runId).audit());
    }

    @McpResource(uri = "shadowfork://runs/{runId}/side-effects", name = "run-side-effects", title = "Run side effects",
            description = "Outbound calls captured from baseline and candidate, per request",
            mimeType = "application/json")
    public String runSideEffects(String runId) {
        ReplayRun run = service.replayRun(runId);
        var requests = run.pairs().stream()
                .filter(p -> !p.baselineSideEffects().isEmpty() || !p.candidateSideEffects().isEmpty())
                .map(p -> {
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("requestId", p.request().id());
                    entry.put("baseline", p.baselineSideEffects());
                    entry.put("candidate", p.candidateSideEffects());
                    return entry;
                }).toList();
        var out = new LinkedHashMap<String, Object>();
        out.put("runId", runId);
        out.put("requests", requests);
        out.put("uncorrelatedBaseline", run.uncorrelatedBaseline());
        out.put("uncorrelatedCandidate", run.uncorrelatedCandidate());
        return Json.pretty(out);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
