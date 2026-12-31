package io.github.shariquefaizi.shadowfork.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.shariquefaizi.shadowfork.ingest.Scrubber;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CapturedSideEffect;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for every downstream system of one sandboxed service. Records each call, answers
 * 202 and forwards nothing.
 */
public final class SideEffectTapProxy implements AutoCloseable {

    public static final String CORRELATION_HEADER = "X-ShadowFork-Correlation-Id";

    private static final String UNCORRELATED = "";
    private static final byte[] RESPONSE =
            "{\"status\":\"captured\",\"productionWrite\":false}".getBytes(StandardCharsets.UTF_8);

    static {
        // The JDK server otherwise adds about 40 ms per keep-alive response (Nagle plus delayed ACK).
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final Map<String, Queue<CapturedSideEffect>> captured = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** @param port 0 to let the system pick a free one */
    public SideEffectTapProxy(String bindAddress, int port) {
        try {
            server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        } catch (IOException e) {
            executor.close();
            throw new UncheckedIOException("Could not start the side-effect tap"
                    + (port == 0 ? "" : " on port " + port) + ": " + e.getMessage(), e);
        }
        server.setExecutor(executor);
        server.createContext("/", this::capture);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String url() {
        String host = server.getAddress().getHostString();
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port();
    }

    /** Removes and returns the calls made while handling one replayed request. */
    public List<CapturedSideEffect> drain(String correlationId) {
        Queue<CapturedSideEffect> calls = captured.remove(correlationId);
        return calls == null ? List.of() : List.copyOf(calls);
    }

    /** Removes and returns calls that did not carry the correlation header. */
    public List<CapturedSideEffect> drainUncorrelated() {
        return drain(UNCORRELATED);
    }

    private void capture(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String header = exchange.getRequestHeaders().getFirst(CORRELATION_HEADER);
            String correlationId = header == null ? UNCORRELATED : header;
            var headers = new TreeMap<String, String>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name, Scrubber.isSensitiveHeader(name) ? Scrubber.REDACTED : String.join(", ", values)));
            var redactions = new AtomicInteger();
            var call = new CapturedSideEffect(correlationId, exchange.getRequestMethod(),
                    Scrubber.scrubTarget(exchange.getRequestURI().toString(), redactions), headers,
                    Scrubber.scrubBody(body, redactions));
            captured.computeIfAbsent(correlationId, k -> new ConcurrentLinkedQueue<>()).add(call);

            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (exchange.getRequestMethod().equals("HEAD")) {
                exchange.sendResponseHeaders(202, -1);
            } else {
                exchange.sendResponseHeaders(202, RESPONSE.length);
                exchange.getResponseBody().write(RESPONSE);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
