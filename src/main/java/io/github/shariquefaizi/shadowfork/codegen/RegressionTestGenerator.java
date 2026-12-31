package io.github.shariquefaizi.shadowfork.codegen;

import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplayRun;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SanitizedRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import org.springframework.stereotype.Component;

/**
 * Writes a JUnit 5 class that asserts the baseline behavior behind every divergence. The class needs
 * only JUnit and the JDK, so it compiles in any project: see templates/regression-test.java.txt.
 */
@Component
public class RegressionTestGenerator {

    private static final String DEFAULT_PACKAGE = "shadowfork.regression";
    private static final String DEFAULT_CLASS = "ShadowForkRegressionTest";

    private final ShadowForkProperties.Diff settings;
    private final String template;

    public RegressionTestGenerator(ShadowForkProperties properties) {
        this.settings = properties.diff();
        try (var in = getClass().getResourceAsStream("/templates/regression-test.java.txt")) {
            this.template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public GeneratedTestSuite generate(ReplayRun run, DiffReport report, String packageName, String className) {
        String pkg = packageName == null || packageName.isBlank() ? DEFAULT_PACKAGE : packageName;
        String cls = className == null || className.isBlank() ? DEFAULT_CLASS : className;
        if (!SourceVersion.isName(pkg) || !SourceVersion.isIdentifier(cls) || SourceVersion.isKeyword(cls)) {
            throw new IllegalArgumentException("Not a valid Java package or class name: " + pkg + "." + cls);
        }
        Map<String, SanitizedRequest> requests = new HashMap<>();
        run.pairs().forEach(p -> requests.putIfAbsent(p.request().id(), p.request()));

        var methods = new StringBuilder();
        var notCovered = new ArrayList<String>();
        int count = 0;
        for (Divergence d : report.divergences()) {
            SanitizedRequest request = d.requestId() == null ? null : requests.get(d.requestId());
            String assertion = assertion(d);
            if (request == null || assertion == null) {
                notCovered.add(d.type() + " " + (d.requestId() == null ? "(whole run)" : d.requestId()) + ": "
                        + (request == null ? "outbound call carried no correlation header, so no single request reproduces it"
                        : "the baseline did not respond, so there is no behavior to lock down"));
                continue;
            }
            count++;
            methods.append("""

                        @Test
                        @DisplayName(%s)
                        void %s_%03d() throws Exception {
                    %s    }
                    """.formatted(literal(title(d)), d.type().name().toLowerCase(Locale.ROOT), count,
                    body(d, request, assertion)));
        }
        String source = template
                .replace("%PACKAGE%", pkg)
                .replace("%CLASS%", cls)
                .replace("%RUN_ID%", report.runId())
                .replace("%TESTS%", methods.toString().stripTrailing());
        return new GeneratedTestSuite(report.runId(), pkg, cls, count, source, notCovered);
    }

    private static String title(Divergence d) {
        String where = d.sideEffect() == null ? "" : " " + d.sideEffect();
        return d.type() + " " + d.requestId() + where + (d.jsonPath() == null ? "" : " " + d.jsonPath());
    }

    private String body(Divergence d, SanitizedRequest request, String assertion) {
        String headers = request.headers().entrySet().stream()
                .flatMap(h -> Stream.of(literal(h.getKey()), literal(h.getValue())))
                .collect(Collectors.joining(", "));
        String send = "send(%s, %s, %s%s)".formatted(literal(request.method()), literal(request.target()),
                request.body() == null ? "null" : literal(request.body()), headers.isEmpty() ? "" : ", " + headers);
        return switch (d.type()) {
            case LATENCY_REGRESSION -> "        " + assertion.formatted(send) + "\n";
            default -> "        Reply reply = " + send + ";\n        " + assertion + "\n";
        };
    }

    /** One statement, or null if there is no baseline behavior to assert. */
    private String assertion(Divergence d) {
        return switch (d.type()) {
            case TRANSPORT_ERROR -> d.baseline().startsWith("\"") ? null
                    : "assertEquals(" + d.baseline() + ", reply.status());";
            case STATUS_CHANGE -> "assertEquals(" + d.baseline() + ", reply.status());";
            case SCHEMA_BREAK, VALUE_DRIFT -> bodyAssertion(d, "List.of(reply.body())");
            case SIDE_EFFECT_DIFF -> d.jsonPointer() == null && isCount(d)
                    ? "assertOutboundCalls(reply, %s, %s);".formatted(literal(d.sideEffect()), d.baseline())
                    : bodyAssertion(d, "outboundBodies(reply, " + literal(d.sideEffect()) + ")");
            case LATENCY_REGRESSION -> "assertFasterThan(%.0f, () -> %%s);"
                    .formatted(Math.ceil(settings.latencyBudgetMs(Double.parseDouble(d.baseline()))));
        };
    }

    private static boolean isCount(Divergence d) {
        return d.message().startsWith("Outbound call ");
    }

    private static String bodyAssertion(Divergence d, String bodies) {
        if (d.jsonPointer() == null) {
            return "assertText(%s, %s);".formatted(literal(d.baseline()), bodies);
        }
        if (d.baseline() == null) {
            return "assertAbsent(%s, %s);".formatted(literal(d.jsonPointer()), bodies);
        }
        String method = d.jsonPath().endsWith(".length()") && d.message().toLowerCase(Locale.ROOT).contains("array length")
                ? "assertLength" : d.message().toLowerCase(Locale.ROOT).contains("value changed") ? "assertValue" : "assertType";
        return "%s(%s, %s, %s);".formatted(method, literal(d.jsonPointer()), literal(d.baseline()), bodies);
    }

    /** Java string literal. Captured traffic is untrusted, so everything outside printable ASCII is escaped. */
    static String literal(String text) {
        var out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c > 0x7e) {
                        // Octal for control characters: a unicode escape would be read before the literal is.
                        out.append(c < 0x20 ? "\\%03o".formatted((int) c) : "\\u%04x".formatted((int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
