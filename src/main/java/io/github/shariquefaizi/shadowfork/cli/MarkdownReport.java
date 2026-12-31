package io.github.shariquefaizi.shadowfork.cli;

import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.LatencyStats;

/** A summary that can be pasted into a pull request comment. */
final class MarkdownReport {

    private static final int MAX_ROWS = 50;
    private static final int MAX_VALUE = 80;

    private MarkdownReport() {
    }

    static String render(DiffReport report) {
        var out = new StringBuilder();
        out.append("## ShadowFork: ").append(report.verdict()).append("\n\n");
        out.append(report.requestCount()).append(" requests replayed, ")
                .append(report.totalDivergences()).append(" divergences.\n");
        report.warnings().forEach(w -> out.append("\n> **Warning:** ").append(w).append('\n'));

        out.append("\n| Latency | p50 ms | p95 ms | p99 ms |\n|---|---|---|---|\n");
        latency(out, "Baseline", report.baselineLatency());
        latency(out, "Candidate", report.candidateLatency());

        if (report.totalDivergences() > 0) {
            out.append("\n| Severity | Type | Request | Where | Baseline | Candidate |\n|---|---|---|---|---|---|\n");
            report.divergences().stream().limit(MAX_ROWS).forEach(d -> row(out, d));
            if (report.totalDivergences() > MAX_ROWS) {
                out.append('\n').append(report.totalDivergences() - MAX_ROWS).append(" more are in audit.json.\n");
            }
        }
        return out.toString();
    }

    private static void latency(StringBuilder out, String name, LatencyStats stats) {
        out.append("| ").append(name).append(" | ").append(stats.p50()).append(" | ").append(stats.p95())
                .append(" | ").append(stats.p99()).append(" |\n");
    }

    private static void row(StringBuilder out, Divergence d) {
        out.append("| ").append(d.severity()).append(" | ").append(d.type()).append(" | ")
                .append(code(d.requestId())).append(" | ").append(code(ConsoleReport.where(d))).append(" | ")
                .append(code(d.baseline())).append(" | ").append(code(d.candidate())).append(" |\n");
    }

    /** Values come from the services, so they are shown as code: no links, HTML or mentions. */
    private static String code(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replaceAll("\\s+", " ").replace('`', '\'').replace("|", "\\|");
        if (flat.length() > MAX_VALUE) {
            flat = flat.substring(0, MAX_VALUE).replaceAll("\\\\$", "") + "...";
        }
        return "`" + flat + "`";
    }
}
