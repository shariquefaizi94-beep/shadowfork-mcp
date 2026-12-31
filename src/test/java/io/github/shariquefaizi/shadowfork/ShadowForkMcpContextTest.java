package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shariquefaizi.shadowfork.demo.DemoOrdersFixture;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ShadowForkMcpContextTest {

    @Autowired
    McpSyncServer server;

    @LocalServerPort
    int port;

    @Test
    void registersSixToolsWithHintsAndTwoResources() {
        assertThat(server.listTools()).extracting(McpSchema.Tool::name).containsExactlyInAnyOrder(
                "ingest_traffic", "fork_sandbox", "run_replay", "analyze_diff", "generate_regression_test",
                "teardown_sandbox");
        assertThat(server.listTools()).allSatisfy(tool -> {
            assertThat(tool.description()).isNotBlank();
            assertThat(tool.annotations().readOnlyHint()).isNotNull();
            assertThat(tool.annotations().destructiveHint()).isNotNull();
        });
        assertThat(server.listResourceTemplates()).extracting(McpSchema.ResourceTemplate::uriTemplate)
                .containsExactlyInAnyOrder("shadowfork://runs/{runId}/report", "shadowfork://runs/{runId}/side-effects");
    }

    @Test
    void refusesRequestsThatNameAnotherSite() throws Exception {
        assertThat(status("evil.example", null)).contains(" 403");
        assertThat(status("127.0.0.1", "http://evil.example")).contains(" 403");
        assertThat(status("127.0.0.1", "null")).contains(" 403");
        assertThat(status("localhost", "http://localhost:6274")).doesNotContain(" 403");
    }

    /** A plain socket, because Java's HTTP client does not let a caller set Host. */
    private String status(String host, String origin) throws IOException {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.getOutputStream().write(("GET /mcp HTTP/1.1\r\nHost: " + host + ":" + port + "\r\n"
                    + (origin == null ? "" : "Origin: " + origin + "\r\n")
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
        }
    }

    @Test
    void runsTheWholeFlowOverStreamableHttp() {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port).endpoint("/mcp").build();
        try (McpSyncClient client = McpClient.sync(transport).build(); var fixture = new DemoOrdersFixture(true)) {
            client.initialize();
            String corpusId = value(call(client, "ingest_traffic", Map.of("content", DemoOrdersFixture.traffic())), "corpusId");
            String sandbox = call(client, "fork_sandbox", Map.of("mode", "ENDPOINT_PAIR",
                    "baselineUrl", fixture.baselineUrl(), "candidateUrl", fixture.candidateUrl(),
                    "downstreamRoutedToTaps", true));
            String sandboxId = value(sandbox, "sandboxId");
            fixture.routeDownstream(value(sandbox, "baselineTapUrl"), value(sandbox, "candidateTapUrl"));
            String runId = value(call(client, "run_replay", Map.of("sandboxId", sandboxId, "corpusId", corpusId)), "runId");
            assertThat(call(client, "analyze_diff", Map.of("runId", runId))).contains("REGRESSED", "traceproof.evidence.v1");
            assertThat(call(client, "generate_regression_test", Map.of("runId", runId))).contains("@Test");
            assertThat(read(client, "shadowfork://runs/" + runId + "/report")).contains("\"sha256\"");
            assertThat(read(client, "shadowfork://runs/" + runId + "/side-effects")).contains("/webhooks/billing");
            assertThat(call(client, "teardown_sandbox", Map.of("sandboxId", sandboxId))).contains("\"tapsStopped\":2");
        }
    }

    private static String call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        var result = client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertThat(result.isError()).as(tool + ": " + text).isNotEqualTo(true);
        return text;
    }

    private static String read(McpSyncClient client, String uri) {
        var result = client.readResource(McpSchema.ReadResourceRequest.builder(uri).build());
        return ((McpSchema.TextResourceContents) result.contents().get(0)).text();
    }

    private static String value(String json, String field) {
        return io.github.shariquefaizi.shadowfork.core.Json.MAPPER.readTree(json).get(field).asString();
    }
}
