package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.Divergence;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DivergenceType;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager.DockerSpec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;

/** Runs real containers where Docker is available (as on GitHub Actions) and is skipped elsewhere. */
@EnabledIf("dockerAvailable")
class DockerSandboxTest {

    /** A service that calls DOWNSTREAM_BASE_URL and forwards the correlation header. */
    private static final String SERVICE = """
            import os, urllib.request
            from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
            class Handler(BaseHTTPRequestHandler):
                def do_GET(self):
                    if self.path == '/work':
                        call = urllib.request.Request(os.environ['DOWNSTREAM_BASE_URL'] + '/webhook', data=b'{"n":1}')
                        call.add_header('X-ShadowFork-Correlation-Id', self.headers['X-ShadowFork-Correlation-Id'])
                        urllib.request.urlopen(call).read()
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(b'{"ok":true}')
            ThreadingHTTPServer(('', 8080), Handler).serve_forever()
            """;
    private static final String IMAGE = "python:3.13-alpine";

    static boolean dockerAvailable() {
        return DockerClientFactory.instance().isDockerAvailable();
    }

    private final ShadowForkService service = TestPipeline.service();

    @Test
    void forksContainersCapturesTheirCallsAndCleansUp() {
        var sandbox = service.sandboxes().forkDocker(new DockerSpec(IMAGE, IMAGE, 8080, "/health", null, Map.of(),
                List.of("python", "-c", SERVICE)));
        try {
            var corpus = service.ingest("{\"id\":\"w\",\"method\":\"GET\",\"path\":\"/work\"}", null);
            var replay = service.replay(sandbox.sandboxId(), corpus.corpusId(), 1);
            assertThat(replay.baselineSideEffects()).isEqualTo(1);
            assertThat(replay.candidateSideEffects()).isEqualTo(1);
            var analysis = service.analyze(replay.runId(), null);
            assertThat(analysis.report().divergences()).extracting(Divergence::type)
                    .isSubsetOf(DivergenceType.LATENCY_REGRESSION); // one sample, so timing proves nothing here
            assertThat(analysis.audit().productionWritesBlocked()).isTrue();
        } finally {
            var teardown = service.teardown(sandbox.sandboxId());
            assertThat(teardown.containersStopped()).isEqualTo(2);
            assertThat(teardown.networksRemoved()).isEqualTo(1);
            assertThat(teardown.tapsStopped()).isEqualTo(2);
            assertThat(teardown.errors()).isEmpty();
        }
    }

    @Test
    void cleansUpWhenAContainerCannotStart() {
        assertThatThrownBy(() -> service.sandboxes().forkDocker(new DockerSpec(IMAGE, IMAGE, 8080, "/health", null,
                Map.of(), List.of("python", "-c", "raise SystemExit(1)"))))
                .hasMessageContaining("Could not fork the Docker sandbox");
        assertThat(service.sandboxes().activeCount()).isZero();
    }
}
