package io.github.shariquefaizi.shadowfork.cli;

import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService.Analysis;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffVerdict;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.GeneratedTestSuite;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager.DockerSpec;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

/** Runs one comparison from the command line when started with --replay, for use in CI. */
@Component
public class CliRunner implements ApplicationRunner, ExitCodeGenerator {

    public static final int EXIT_VERIFIED = 0;
    public static final int EXIT_FAILED = 1;
    public static final int EXIT_REGRESSED = 2;

    static final String USAGE = """
            Usage: java -jar shadowfork-mcp.jar --replay --traffic=<file> <services> [options]

            Services, either two that are running:
              --baseline-url=<url>        the version in production today
              --candidate-url=<url>       the patched version
              --baseline-tap-port=<port>  port that receives the baseline's outbound calls
              --candidate-tap-port=<port> port that receives the candidate's outbound calls
              --downstream-routed         both services already send their outbound calls to those ports

            or two Docker images:
              --baseline-image=<image>    --candidate-image=<image>
              --container-port=<port>     default 8080
              --downstream-env=<name>     default DOWNSTREAM_BASE_URL
              --env=<name>=<value>        for both containers; repeatable

            Options:
              --out=<dir>                 default shadowfork-report
              --health-path=<path>        default /actuator/health
              --concurrency=<1..256>      default 16
              --ignore=<json path>        repeatable, such as $..etag

            Exit code: 0 VERIFIED, 2 REGRESSED, 1 the comparison could not run.
            """;

    private static final Set<String> ENDPOINT_OPTIONS = Set.of(
            "baseline-url", "candidate-url", "baseline-tap-port", "candidate-tap-port", "downstream-routed");
    private static final Set<String> DOCKER_OPTIONS = Set.of(
            "baseline-image", "candidate-image", "container-port", "downstream-env", "env");
    private static final Set<String> COMMON_OPTIONS = Set.of(
            "replay", "help", "traffic", "out", "health-path", "concurrency", "ignore");

    private final ShadowForkService service;
    private int exitCode;

    public CliRunner(ShadowForkService service) {
        this.service = service;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!args.containsOption("replay")) {
            return;
        }
        if (args.containsOption("help")) {
            System.out.print(USAGE);
            return;
        }
        try {
            exitCode = replay(args, System.out);
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            String reason = e instanceof IOException ? e.getClass().getSimpleName() + ": " + e.getMessage()
                    : e.getMessage();
            System.err.println("ERROR    " + reason);
            System.err.println("         Run with --replay --help for the options.");
            exitCode = EXIT_FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exitCode = EXIT_FAILED;
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private int replay(ApplicationArguments args, PrintStream out) throws IOException, InterruptedException {
        boolean docker = args.containsOption("baseline-image") || args.containsOption("candidate-image");
        validate(args, docker);
        String traffic = required(args, "traffic");
        CorpusSummary corpus = service.ingest(Files.readString(Path.of(traffic)), null);
        ConsoleReport.ingest(out, corpus);
        Integer concurrency = number(args, "concurrency");

        SandboxSession sandbox = docker ? fork(args) : attach(args);
        try {
            ReplaySummary replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), concurrency);
            ConsoleReport.replay(out, replay);
            List<String> ignored = args.getOptionValues("ignore");
            Analysis analysis = service.analyze(replay.runId(), ignored);
            ConsoleReport.diff(out, analysis.report());
            write(args, replay.runId(), analysis, out);

            DiffVerdict verdict = analysis.report().verdict();
            int code = verdict == DiffVerdict.REGRESSED ? EXIT_REGRESSED : EXIT_VERIFIED;
            out.printf("%nVERDICT  %s (exit code %d)%n", verdict, code);
            return code;
        } finally {
            service.teardown(sandbox.sandboxId());
        }
    }

    private void write(ApplicationArguments args, String runId, Analysis analysis, PrintStream out) throws IOException {
        Path dir = Path.of(args.containsOption("out") ? required(args, "out") : "shadowfork-report");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("report.md"), MarkdownReport.render(analysis.report()));
        Files.writeString(dir.resolve("audit.json"), Json.pretty(analysis.audit()));
        GeneratedTestSuite tests = service.generateTest(runId, null, null);
        Path test = dir.resolve(tests.className() + ".java");
        if (tests.testCount() > 0) {
            Files.writeString(test, tests.source());
        } else {
            Files.deleteIfExists(test); // left over from an earlier run
        }
        out.printf("OUTPUT   %s (report.md, audit.json%s)%n", dir,
                tests.testCount() > 0 ? ", " + test.getFileName() : "");
        out.printf("         audit sha256 %s%n", analysis.audit().sha256());
    }

    private SandboxSession attach(ApplicationArguments args) throws InterruptedException {
        String baseline = required(args, "baseline-url");
        String candidate = required(args, "candidate-url");
        boolean routed = args.containsOption("downstream-routed");
        Integer baselineTap = number(args, "baseline-tap-port");
        Integer candidateTap = number(args, "candidate-tap-port");
        if (routed && (baselineTap == null || candidateTap == null)) {
            throw new IllegalArgumentException(
                    "--downstream-routed needs --baseline-tap-port and --candidate-tap-port");
        }
        String healthPath = optional(args, "health-path");
        SandboxSession sandbox = service.sandboxes().attachEndpoints(baseline, candidate, healthPath, routed,
                baselineTap == null ? 0 : baselineTap, candidateTap == null ? 0 : candidateTap);
        try {
            // A service that is not there is a setup error, not a regression.
            requireReachable("baseline", sandbox.baselineUrl() + sandbox.healthPath());
            requireReachable("candidate", sandbox.candidateUrl() + sandbox.healthPath());
        } catch (RuntimeException | InterruptedException e) {
            service.teardown(sandbox.sandboxId());
            throw e;
        }
        return sandbox;
    }

    private SandboxSession fork(ApplicationArguments args) {
        var env = new LinkedHashMap<String, String>();
        if (args.containsOption("env")) {
            for (String pair : args.getOptionValues("env")) {
                int eq = pair.indexOf('=');
                if (eq < 1) {
                    throw new IllegalArgumentException("--env needs the form --env=NAME=value");
                }
                env.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return service.sandboxes().forkDocker(new DockerSpec(required(args, "baseline-image"),
                required(args, "candidate-image"), number(args, "container-port"), optional(args, "health-path"),
                optional(args, "downstream-env"), Map.copyOf(env), null));
    }

    /** A mistyped option must not be ignored silently: the run would then check something else. */
    private static void validate(ApplicationArguments args, boolean docker) {
        for (String name : args.getOptionNames()) {
            boolean setting = name.startsWith("shadowfork.") || name.startsWith("spring.")
                    || name.startsWith("logging.");
            if (!setting && !COMMON_OPTIONS.contains(name)
                    && !(docker ? DOCKER_OPTIONS : ENDPOINT_OPTIONS).contains(name)) {
                throw new IllegalArgumentException("Unknown option, or not for this kind of service: --" + name);
            }
        }
        if (!args.getNonOptionArgs().isEmpty()) {
            throw new IllegalArgumentException("Write options as --name=value, not \"--name value\"");
        }
    }

    private static void requireReachable(String side, String url) throws InterruptedException {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
                    BodyHandlers.discarding());
        } catch (IOException e) {
            throw new IllegalStateException("The " + side + " does not answer at " + url);
        }
    }

    private static String optional(ApplicationArguments args, String name) {
        return args.containsOption(name) ? required(args, name) : null;
    }

    private static String required(ApplicationArguments args, String name) {
        List<String> values = args.getOptionValues(name);
        if (values == null || values.size() != 1 || values.get(0).isBlank()) {
            throw new IllegalArgumentException("Give --" + name + "=<value> once");
        }
        return values.get(0);
    }

    private static Integer number(ApplicationArguments args, String name) {
        String value = optional(args, name);
        if (value == null) {
            return null;
        }
        try {
            int number = Integer.parseInt(value);
            if (number > 0 && number <= 65535) {
                return number;
            }
        } catch (NumberFormatException notANumber) {
            // reported below
        }
        throw new IllegalArgumentException("--" + name + " must be a number from 1 to 65535");
    }
}
