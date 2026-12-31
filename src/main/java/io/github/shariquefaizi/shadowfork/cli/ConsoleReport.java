package io.github.shariquefaizi.shadowfork.cli;

import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceType;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.LatencyStats;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import java.io.PrintStream;

/** The text that the command line and the demo print. */
public final class ConsoleReport {

    private ConsoleReport() {
    }

    public static void ingest(PrintStream out, CorpusSummary corpus) {
        out.printf("INGEST   %d requests (%s), %d auth headers stripped, %d personal fields redacted%n",
                corpus.requestCount(), corpus.format(), corpus.headersStripped(), corpus.fieldsRedacted());
    }

    public static void replay(PrintStream out, ReplaySummary replay) {
        out.printf("REPLAY   %d request pairs, %d in flight, %.0f ms%n",
                replay.requestCount(), replay.concurrency(), replay.durationMs());
        side(out, "baseline", replay.baselineLatency(), replay.baselineSideEffects());
        side(out, "candidate", replay.candidateLatency(), replay.candidateSideEffects());
        replay.warnings().forEach(w -> out.println("         warning: " + w));
    }

    public static void diff(PrintStream out, DiffReport report) {
        out.printf("DIFF     %d divergences%n", report.totalDivergences());
        for (DivergenceType type : DivergenceType.values()) {
            for (Divergence d : report.divergences()) {
                if (d.type() == type) {
                    out.printf("         %-18s %-8s %-7s %-22s %s -> %s%n", type, d.severity(), d.requestId(),
                            where(d), d.baseline(), d.candidate());
                }
            }
        }
    }

    static String where(Divergence d) {
        if (d.sideEffect() != null) {
            return d.jsonPath() != null ? d.sideEffect() + " " + d.jsonPath() : d.sideEffect();
        }
        if (d.jsonPath() != null) {
            return d.jsonPath();
        }
        return switch (d.type()) {
            case LATENCY_REGRESSION -> "p99 ms";
            case STATUS_CHANGE -> "status";
            default -> "response";
        };
    }

    private static void side(PrintStream out, String name, LatencyStats latency, int sideEffects) {
        out.printf("         %-9s p50 %5.1f ms   p95 %5.1f ms   p99 %5.1f ms   %d outbound calls%n",
                name, latency.p50(), latency.p95(), latency.p99(), sideEffects);
    }
}
