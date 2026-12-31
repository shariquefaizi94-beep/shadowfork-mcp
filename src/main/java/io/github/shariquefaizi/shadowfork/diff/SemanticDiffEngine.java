package io.github.shariquefaizi.shadowfork.diff;

import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.ingest.Scrubber;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Compares what baseline and candidate did, ignoring values that change on every call. */
@Component
public class SemanticDiffEngine {

    private final ShadowForkProperties.Diff settings;

    public SemanticDiffEngine(ShadowForkProperties properties) {
        this.settings = properties.diff();
    }

    /** @param extraIgnoredPaths added to the configured ones; may be null */
    public DiffReport analyze(ReplayRun run, List<String> extraIgnoredPaths) {
        var ignored = new ArrayList<>(settings.ignoredPaths());
        if (extraIgnoredPaths != null) {
            ignored.addAll(extraIgnoredPaths);
        }
        var normalizer = new JsonNormalizer(ignored);
        var found = new ArrayList<Divergence>();
        for (ReplayPairResult pair : run.pairs()) {
            String id = pair.request().id();
            compareResponses(id, pair.baseline(), pair.candidate(), normalizer, found);
            compareSideEffects(id, pair.baselineSideEffects(), pair.candidateSideEffects(), normalizer, found);
        }
        compareSideEffects(null, run.uncorrelatedBaseline(), run.uncorrelatedCandidate(), normalizer, found);
        compareLatency(run, found);

        found.sort(Comparator.comparing(Divergence::severity).reversed().thenComparing(Divergence::type));
        var counts = new EnumMap<DivergenceType, Integer>(DivergenceType.class);
        found.forEach(d -> counts.merge(d.type(), 1, Integer::sum));
        boolean regressed = found.stream().anyMatch(d -> d.severity().compareTo(settings.failOn()) >= 0);
        return new DiffReport(run.summary().runId(), regressed ? DiffVerdict.REGRESSED : DiffVerdict.VERIFIED,
                run.pairs().size(), found.size(), counts, List.copyOf(found),
                run.summary().baselineLatency(), run.summary().candidateLatency(), run.summary().warnings());
    }

    // ---- responses ----

    private void compareResponses(String id, HttpExchangeResult baseline, HttpExchangeResult candidate,
                                  JsonNormalizer normalizer, List<Divergence> found) {
        if (baseline.failed() || candidate.failed()) {
            // If both sides failed there is no evidence either way, and that must not pass as VERIFIED.
            String message = baseline.failed() && candidate.failed() ? "Neither side responded, so nothing was compared"
                    : candidate.failed() ? "Candidate did not respond" : "Baseline did not respond";
            found.add(new Divergence(DivergenceType.TRANSPORT_ERROR, DivergenceSeverity.CRITICAL, id, null, null, null,
                    outcome(baseline), outcome(candidate), message));
            return;
        }
        if (baseline.status() != candidate.status()) {
            boolean newlyFailing = baseline.status() < 400 && candidate.status() >= 400;
            found.add(new Divergence(DivergenceType.STATUS_CHANGE,
                    newlyFailing ? DivergenceSeverity.CRITICAL : DivergenceSeverity.HIGH, id, null, null, null,
                    outcome(baseline), outcome(candidate),
                    "HTTP status changed from " + baseline.status() + " to " + candidate.status()));
            return; // bodies of different statuses are not comparable
        }
        compareBodies(id, null, baseline.body(), candidate.body(), normalizer, found);
    }

    private static String outcome(HttpExchangeResult result) {
        return result.failed() ? Json.write(result.error()) : String.valueOf(result.status());
    }

    /** @param sideEffect null for responses; otherwise the outbound call whose body this is */
    private void compareBodies(String id, String sideEffect, String baseline, String candidate,
                               JsonNormalizer normalizer, List<Divergence> found) {
        JsonNode left = Json.tryParseContainer(baseline);
        JsonNode right = Json.tryParseContainer(candidate);
        var context = new Context(id, sideEffect, found);
        if (left != null && right != null) {
            compareNodes("$", "", normalizer.normalize(left), normalizer.normalize(right), context);
        } else if (left != null || right != null) {
            context.add(DivergenceType.SCHEMA_BREAK, DivergenceSeverity.HIGH, "$", "", text(left, baseline),
                    text(right, candidate), "Body is JSON on only one side");
        } else {
            String a = JsonNormalizer.normalizeText(baseline == null ? "" : baseline);
            String b = JsonNormalizer.normalizeText(candidate == null ? "" : candidate);
            if (!a.equals(b)) {
                context.add(DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, null, null,
                        Json.write(a), Json.write(b), "Text body changed");
            }
        }
    }

    private static String text(JsonNode parsed, String raw) {
        return parsed != null ? Json.write(parsed) : Json.write(raw == null ? "" : raw);
    }

    private void compareNodes(String path, String pointer, JsonNode baseline, JsonNode candidate, Context context) {
        if (baseline.getNodeType() != candidate.getNodeType()) {
            context.add(DivergenceType.SCHEMA_BREAK, DivergenceSeverity.HIGH, path, pointer, Json.write(baseline),
                    Json.write(candidate), "Type changed from " + type(baseline) + " to " + type(candidate));
        } else if (baseline.isObject()) {
            var names = new TreeSet<>(baseline.propertyNames());
            names.addAll(candidate.propertyNames());
            for (String name : names) {
                String childPath = JsonNormalizer.child(path, name);
                String childPointer = pointer + "/" + name.replace("~", "~0").replace("/", "~1");
                if (!candidate.has(name)) {
                    context.add(DivergenceType.SCHEMA_BREAK, DivergenceSeverity.HIGH, childPath, childPointer,
                            Json.write(baseline.get(name)), null, "Field was removed");
                } else if (!baseline.has(name)) {
                    // Additive changes rarely break clients: reported, but below the default fail-on level.
                    context.add(DivergenceType.SCHEMA_BREAK, DivergenceSeverity.LOW, childPath, childPointer,
                            null, Json.write(candidate.get(name)), "Field was added");
                } else {
                    compareNodes(childPath, childPointer, baseline.get(name), candidate.get(name), context);
                }
            }
        } else if (baseline.isArray()) {
            if (baseline.size() != candidate.size()) {
                context.add(DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, path + ".length()", pointer,
                        String.valueOf(baseline.size()), String.valueOf(candidate.size()), "Array length changed");
                return;
            }
            for (int i = 0; i < baseline.size(); i++) {
                compareNodes(path + "[" + i + "]", pointer + "/" + i, baseline.get(i), candidate.get(i), context);
            }
        } else if (!sameValue(baseline, candidate)) {
            context.add(DivergenceType.VALUE_DRIFT, DivergenceSeverity.HIGH, path, pointer,
                    Json.write(baseline), Json.write(candidate), "Value changed");
        }
    }

    /** 10.0 and 10.00 are the same JSON number. */
    private static boolean sameValue(JsonNode a, JsonNode b) {
        return a.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }

    private static String type(JsonNode node) {
        return node.getNodeType().name().toLowerCase(Locale.ROOT);
    }

    /** Where a body comparison reports to. Differences inside an outbound call are all SIDE_EFFECT_DIFF. */
    private record Context(String requestId, String sideEffect, List<Divergence> found) {
        void add(DivergenceType type, DivergenceSeverity severity, String path, String pointer, String baseline,
                 String candidate, String message) {
            String field = pointer == null ? "" : pointer.substring(pointer.lastIndexOf('/') + 1);
            boolean hide = Scrubber.isSensitiveField(field);
            String redacted = Json.write(Scrubber.REDACTED);
            found.add(new Divergence(sideEffect == null ? type : DivergenceType.SIDE_EFFECT_DIFF, severity, requestId,
                    sideEffect, path, pointer,
                    hide && baseline != null ? redacted : baseline, hide && candidate != null ? redacted : candidate,
                    sideEffect == null ? message : "Outbound payload: " + message.toLowerCase(Locale.ROOT)));
        }
    }

    // ---- side effects ----

    private void compareSideEffects(String id, List<CapturedSideEffect> baseline, List<CapturedSideEffect> candidate,
                                    JsonNormalizer normalizer, List<Divergence> found) {
        var left = byCall(baseline);
        var right = byCall(candidate);
        var calls = new TreeSet<>(left.keySet());
        calls.addAll(right.keySet());
        for (String call : calls) {
            List<String> a = left.getOrDefault(call, List.of());
            List<String> b = right.getOrDefault(call, List.of());
            if (a.size() != b.size()) {
                String change = b.isEmpty() ? "was dropped" : a.isEmpty() ? "is new" : "is made a different number of times";
                found.add(new Divergence(DivergenceType.SIDE_EFFECT_DIFF, DivergenceSeverity.CRITICAL, id, call, null,
                        null, String.valueOf(a.size()), String.valueOf(b.size()), "Outbound call " + change));
                continue;
            }
            // Order of parallel calls is not significant, so cancel out equal payloads before pairing the rest.
            var restA = new ArrayList<>(a);
            var restB = new ArrayList<>(b);
            restA.removeIf(body -> {
                String wanted = canonical(body, normalizer);
                for (int i = 0; i < restB.size(); i++) {
                    if (canonical(restB.get(i), normalizer).equals(wanted)) {
                        restB.remove(i);
                        return true;
                    }
                }
                return false;
            });
            for (int i = 0; i < restA.size(); i++) {
                compareBodies(id, call, restA.get(i), restB.get(i), normalizer, found);
            }
        }
    }

    private static TreeMap<String, List<String>> byCall(List<CapturedSideEffect> effects) {
        var grouped = new TreeMap<String, List<String>>();
        effects.forEach(e -> grouped.computeIfAbsent(e.method() + " " + JsonNormalizer.normalizeText(e.target()),
                k -> new ArrayList<>()).add(e.body() == null ? "" : e.body()));
        return grouped;
    }

    private static String canonical(String body, JsonNormalizer normalizer) {
        JsonNode json = Json.tryParseContainer(body);
        return json == null ? JsonNormalizer.normalizeText(body) : Json.canonical(normalizer.normalize(json));
    }

    // ---- latency ----

    private void compareLatency(ReplayRun run, List<Divergence> found) {
        LatencyStats baseline = run.summary().baselineLatency();
        LatencyStats candidate = run.summary().candidateLatency();
        if (baseline.samples() == 0 || candidate.samples() == 0) {
            return;
        }
        double budget = settings.latencyBudgetMs(baseline.p99());
        if (candidate.p99() <= budget) {
            return;
        }
        // In a small corpus p99 is the slowest request, so one pause in the JVM or the network would fail the run.
        long slow = run.pairs().stream()
                .filter(p -> !p.candidate().failed() && p.candidate().latencyMs() > budget)
                .count();
        boolean repeated = slow >= settings.latencyMinSlowRequests();
        String slowest = run.pairs().stream()
                .filter(p -> !p.baseline().failed() && !p.candidate().failed())
                .max(Comparator.comparingDouble(p -> p.candidate().latencyMs() - p.baseline().latencyMs()))
                .map(p -> p.request().id()).orElse(null);
        found.add(new Divergence(DivergenceType.LATENCY_REGRESSION,
                repeated ? DivergenceSeverity.MEDIUM : DivergenceSeverity.LOW, slowest, null, null, null,
                String.valueOf(baseline.p99()), String.valueOf(candidate.p99()),
                "p99 rose from %.1f ms to %.1f ms; this request slowed down the most".formatted(baseline.p99(), candidate.p99())
                        + (repeated ? "" : ". Too few slow requests to tell it from a one-off pause")));
    }
}
