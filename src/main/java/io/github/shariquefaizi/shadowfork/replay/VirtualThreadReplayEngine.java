package io.github.shariquefaizi.shadowfork.replay;

import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CapturedSideEffect;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.HttpExchangeResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.LatencyStats;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayPairResult;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayRun;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SanitizedRequest;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficCorpus;
import io.github.shariquefaizi.shadowfork.proxy.SideEffectTapProxy;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager.Sandbox;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Sends every request of a corpus to baseline and candidate and collects what each did. */
@Component
public class VirtualThreadReplayEngine {

    private record Exchanges(HttpExchangeResult baseline, HttpExchangeResult candidate) {
    }

    private final ShadowForkProperties.Replay settings;
    private final HttpClient client;

    public VirtualThreadReplayEngine(ShadowForkProperties properties) {
        this.settings = properties.replay();
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** @param concurrency requests in flight, or null for the configured default */
    public ReplayRun replay(Sandbox sandbox, TrafficCorpus corpus, Integer concurrency) {
        int permits = ShadowForkProperties.requireConcurrency(
                concurrency == null ? settings.concurrency() : concurrency);
        sandbox.runLock().lock();
        try {
            return doReplay(sandbox, corpus, permits);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Replay was interrupted", e);
        } finally {
            sandbox.runLock().unlock();
        }
    }

    private ReplayRun doReplay(Sandbox sandbox, TrafficCorpus corpus, int permits) throws InterruptedException {
        SandboxSession session = sandbox.session();
        String runId = "run-" + UUID.randomUUID().toString().substring(0, 8);
        warmUp(session);
        sandbox.baselineTap().drainUncorrelated();
        sandbox.candidateTap().drainUncorrelated();

        long started = System.nanoTime();
        List<Exchanges> exchanges = sendAll(session, corpus.requests(), runId, permits);
        double durationMs = millisSince(started);
        // Services may send webhooks after they respond.
        Thread.sleep(settings.sideEffectSettle());

        var pairs = new ArrayList<ReplayPairResult>();
        for (int i = 0; i < exchanges.size(); i++) {
            String correlationId = correlationId(runId, i);
            pairs.add(new ReplayPairResult(correlationId, corpus.requests().get(i),
                    exchanges.get(i).baseline(), exchanges.get(i).candidate(),
                    sandbox.baselineTap().drain(correlationId), sandbox.candidateTap().drain(correlationId)));
        }
        List<CapturedSideEffect> looseBaseline = sandbox.baselineTap().drainUncorrelated();
        List<CapturedSideEffect> looseCandidate = sandbox.candidateTap().drainUncorrelated();

        var summary = new ReplaySummary(runId, session.sandboxId(), corpus.corpusId(), pairs.size(), permits,
                round(durationMs), stats(pairs, ReplayPairResult::baseline), stats(pairs, ReplayPairResult::candidate),
                (int) pairs.stream().filter(p -> p.baseline().failed()).count(),
                (int) pairs.stream().filter(p -> p.candidate().failed()).count(),
                pairs.stream().mapToInt(p -> p.baselineSideEffects().size()).sum() + looseBaseline.size(),
                pairs.stream().mapToInt(p -> p.candidateSideEffects().size()).sum() + looseCandidate.size(),
                warnings(session, pairs, looseBaseline.size() + looseCandidate.size()));
        return new ReplayRun(summary, List.copyOf(pairs), looseBaseline, looseCandidate);
    }

    private List<Exchanges> sendAll(SandboxSession session, List<SanitizedRequest> requests, String runId, int permits)
            throws InterruptedException {
        var semaphore = new Semaphore(permits);
        var futures = new ArrayList<Future<Exchanges>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests.size(); i++) {
                int index = i;
                semaphore.acquire();
                futures.add(executor.submit(() -> {
                    try {
                        return sendPair(session, requests.get(index), correlationId(runId, index), index % 2 == 0);
                    } finally {
                        semaphore.release();
                    }
                }));
            }
        }
        var results = new ArrayList<Exchanges>();
        for (Future<Exchanges> future : futures) {
            try {
                results.add(future.get());
            } catch (ExecutionException e) {
                throw new IllegalStateException("Replay failed: " + e.getCause().getMessage(), e.getCause());
            }
        }
        return results;
    }

    /** The two sides go one after the other, and take turns going first, so neither gets a latency advantage. */
    private Exchanges sendPair(SandboxSession session, SanitizedRequest request, String correlationId,
                               boolean baselineFirst) throws InterruptedException {
        if (baselineFirst) {
            var baseline = send(session.baselineUrl(), request, correlationId);
            return new Exchanges(baseline, send(session.candidateUrl(), request, correlationId));
        }
        var candidate = send(session.candidateUrl(), request, correlationId);
        return new Exchanges(send(session.baselineUrl(), request, correlationId), candidate);
    }

    private HttpExchangeResult send(String baseUrl, SanitizedRequest request, String correlationId)
            throws InterruptedException {
        long started = System.nanoTime();
        try {
            var builder = HttpRequest.newBuilder(URI.create(baseUrl + request.target()))
                    .timeout(settings.requestTimeout())
                    .method(request.method(), request.body() == null
                            ? BodyPublishers.noBody() : BodyPublishers.ofString(request.body()));
            request.headers().forEach(builder::setHeader);
            settings.extraHeaders().forEach(builder::setHeader);
            builder.setHeader(SideEffectTapProxy.CORRELATION_HEADER, correlationId);
            HttpRequest built = builder.build();
            started = System.nanoTime();
            var response = client.send(built, BodyHandlers.ofString());
            return new HttpExchangeResult(response.statusCode(), response.body(), round(millisSince(started)), null);
        } catch (IOException | IllegalArgumentException e) {
            String reason = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            return new HttpExchangeResult(0, null, round(millisSince(started)), reason);
        }
    }

    /** Opens connections and loads classes so the first real request is not charged for it. */
    private void warmUp(SandboxSession session) throws InterruptedException {
        for (int i = 0; i < settings.warmupRequests(); i++) {
            for (String baseUrl : List.of(session.baselineUrl(), session.candidateUrl())) {
                try {
                    client.send(HttpRequest.newBuilder(URI.create(baseUrl + session.healthPath()))
                            .timeout(settings.requestTimeout()).build(), BodyHandlers.discarding());
                } catch (IOException e) {
                    return; // the replay itself reports unreachable services
                }
            }
        }
    }

    private static List<String> warnings(SandboxSession session, List<ReplayPairResult> pairs, int uncorrelated) {
        var warnings = new ArrayList<String>();
        long denied = pairs.stream().filter(p -> isDenied(p.baseline()) && isDenied(p.candidate())).count();
        if (denied > 0) {
            warnings.add(denied + " of " + pairs.size() + " requests got 401/403 from both sides, so their logic was "
                    + "never exercised. Captured credentials are stripped at ingest; set sandbox credentials in "
                    + "shadowfork.replay.extra-headers.");
        }
        long rejected = pairs.stream().filter(p -> p.baseline().status() >= 400 && !isDenied(p.baseline())).count();
        if (rejected > 0) {
            warnings.add(rejected + " of " + pairs.size() + " requests failed on the baseline with another 4xx/5xx. "
                    + "Redacted values or missing sandbox data can cause this and hide regressions.");
        }
        if (uncorrelated > 0) {
            warnings.add(uncorrelated + " outbound calls had no " + SideEffectTapProxy.CORRELATION_HEADER
                    + " header, so they are compared for the run as a whole. Forward the header to pin them to requests.");
        }
        if (!session.downstreamRoutedToTaps()) {
            warnings.add("Outbound calls were not confirmed to go to the taps. They may have reached real systems, "
                    + "and side-effect differences may be missing from this report.");
        }
        return List.copyOf(warnings);
    }

    private static boolean isDenied(HttpExchangeResult result) {
        return result.status() == 401 || result.status() == 403;
    }

    private static LatencyStats stats(List<ReplayPairResult> pairs, Function<ReplayPairResult, HttpExchangeResult> side) {
        return stats(pairs.stream().map(side).filter(r -> !r.failed())
                .mapToDouble(HttpExchangeResult::latencyMs).toArray());
    }

    /** Nearest-rank percentiles. */
    public static LatencyStats stats(double[] latencies) {
        if (latencies.length == 0) {
            return new LatencyStats(0, 0, 0, 0, 0, 0);
        }
        double[] sorted = latencies.clone();
        Arrays.sort(sorted);
        return new LatencyStats(sorted.length, percentile(sorted, 50), percentile(sorted, 95), percentile(sorted, 99),
                round(Arrays.stream(sorted).average().orElse(0)), sorted[sorted.length - 1]);
    }

    private static double percentile(double[] sorted, int percent) {
        return sorted[(int) Math.ceil(percent / 100.0 * sorted.length) - 1];
    }

    private static String correlationId(String runId, int index) {
        return runId + "-" + (index + 1);
    }

    private static double millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000.0;
    }

    private static double round(double millis) {
        return Math.round(millis * 100) / 100.0;
    }

    @PreDestroy
    void close() {
        client.shutdownNow();
    }
}
