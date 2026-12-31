package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shariquefaizi.shadowfork.cli.CliRunner;
import io.github.shariquefaizi.shadowfork.demo.DemoOrdersFixture;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

class CliRunnerTest {

    @TempDir
    Path temp;

    @Test
    void exitsWithTwoAndWritesTheReportsForARegression() throws IOException {
        assertThat(compare(true)).isEqualTo(CliRunner.EXIT_REGRESSED);
        assertThat(Files.readString(temp.resolve("out/report.md")))
                .contains("## ShadowFork: REGRESSED", "`POST /webhooks/billing`", "`$.total`");
        assertThat(temp.resolve("out/audit.json")).exists();
        assertThat(temp.resolve("out/ShadowForkRegressionTest.java")).exists();
    }

    @Test
    void exitsWithZeroWhenNothingChanged() throws IOException {
        assertThat(compare(false)).isEqualTo(CliRunner.EXIT_VERIFIED);
        assertThat(Files.readString(temp.resolve("out/report.md"))).contains("## ShadowFork: VERIFIED");
        assertThat(temp.resolve("out/ShadowForkRegressionTest.java")).doesNotExist();
    }

    @Test
    void exitsWithOneWhenItCannotRun() throws IOException {
        Path traffic = Files.writeString(temp.resolve("t.ndjson"), "{\"path\":\"/x\"}");
        String nobody = "http://127.0.0.1:" + freePort();
        assertThat(run("--traffic=" + traffic, "--baseline-url=" + nobody, "--candidate-url=" + nobody))
                .isEqualTo(CliRunner.EXIT_FAILED);
        assertThat(run("--traffic=" + traffic, "--basline-url=" + nobody)).isEqualTo(CliRunner.EXIT_FAILED);
        assertThat(run("--traffic=" + temp.resolve("missing"), "--baseline-url=" + nobody,
                "--candidate-url=" + nobody)).isEqualTo(CliRunner.EXIT_FAILED);
    }

    private int compare(boolean planted) throws IOException {
        Path traffic = Files.writeString(temp.resolve("traffic.ndjson"), DemoOrdersFixture.traffic());
        try (var fixture = new DemoOrdersFixture(planted)) {
            fixture.routeDownstream(null, null); // warm up only
            int baselineTap = freePort();
            int candidateTap = freePort();
            fixture.redirectDownstream("http://127.0.0.1:" + baselineTap, "http://127.0.0.1:" + candidateTap);
            return run("--traffic=" + traffic, "--baseline-url=" + fixture.baselineUrl(),
                    "--candidate-url=" + fixture.candidateUrl(), "--baseline-tap-port=" + baselineTap,
                    "--candidate-tap-port=" + candidateTap, "--downstream-routed", "--concurrency=4",
                    "--out=" + temp.resolve("out"));
        }
    }

    private static int run(String... options) {
        var args = new ArrayList<>(List.of("--replay"));
        args.addAll(List.of(options));
        var runner = new CliRunner(TestPipeline.service());
        runner.run(new DefaultApplicationArguments(args.toArray(String[]::new)));
        return runner.getExitCode();
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
