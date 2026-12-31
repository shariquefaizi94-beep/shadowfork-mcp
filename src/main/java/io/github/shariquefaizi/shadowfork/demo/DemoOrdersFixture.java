package io.github.shariquefaizi.shadowfork.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.proxy.SideEffectTapProxy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;

/** Two local order-quote services: orders-v1, and orders-v2 as an AI might have patched it. */
public final class DemoOrdersFixture implements AutoCloseable {

    /** One running version of the service. */
    private static final class OrdersService implements AutoCloseable {
        private final String version;
        private final boolean planted;
        private final HttpServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpClient downstream = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        private volatile String downstreamUrl;

        OrdersService(String version, boolean planted) {
            this.version = version;
            this.planted = planted;
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            server.setExecutor(executor);
            server.createContext("/actuator/health", exchange -> respond(exchange, 200, Map.of("status", "UP")));
            server.createContext("/api/orders/quote", this::quote);
            server.start();
        }

        private void quote(HttpExchange exchange) throws IOException {
            JsonNode order = Json.MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String correlationId = exchange.getRequestHeaders().getFirst(SideEffectTapProxy.CORRELATION_HEADER);
            String tier = order.path("tier").asString();
            int quantity = order.path("quantity").asInt();

            // Planted bug 1: the patch switched to banker's rounding.
            BigDecimal total = order.path("unitPrice").decimalValue().multiply(BigDecimal.valueOf(quantity))
                    .setScale(2, planted ? RoundingMode.HALF_EVEN : RoundingMode.HALF_UP);
            boolean large = total.compareTo(new BigDecimal("500")) >= 0;

            if (planted && tier.equals("BULK")) {
                pause(65); // Planted bug 3: one query per line item instead of one per order.
            }
            call("/webhooks/inventory", correlationId, Map.of("sku", order.path("sku").asString(), "quantity", quantity));
            if (tier.equals("ENTERPRISE") && large && !planted) { // Planted bug 2: v2 lost this webhook.
                call("/webhooks/billing", correlationId,
                        Map.of("orderId", order.path("orderId").asString(), "amount", total));
            }

            var body = new LinkedHashMap<String, Object>();
            body.put("requestId", UUID.randomUUID().toString()); // the next three are noise, not regressions
            body.put("timestamp", Instant.now().toString());
            body.put("serverVersion", version);
            body.put("orderId", order.path("orderId").asString());
            body.put("tier", tier);
            body.put("quantity", quantity);
            body.put("total", total);
            body.put("currency", "USD");
            respond(exchange, 200, body);
        }

        private void call(String path, String correlationId, Map<String, Object> payload) throws IOException {
            if (downstreamUrl == null) {
                return;
            }
            var request = HttpRequest.newBuilder(URI.create(downstreamUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload)));
            if (correlationId != null) {
                request.header(SideEffectTapProxy.CORRELATION_HEADER, correlationId);
            }
            try {
                downstream.send(request.build(), HttpResponse.BodyHandlers.discarding());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static void respond(HttpExchange exchange, int status, Object body) throws IOException {
            try (exchange) {
                byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        private static void pause(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
            downstream.shutdownNow();
        }
    }

    static {
        System.setProperty("sun.net.httpserver.nodelay", "true"); // see SideEffectTapProxy
    }

    private final OrdersService baseline = new OrdersService("orders-v1", false);
    private final OrdersService candidate;

    /** @param planted false to compare v1 with a v2 that has no bugs */
    public DemoOrdersFixture(boolean planted) {
        candidate = new OrdersService("orders-v2", planted);
    }

    public String baselineUrl() {
        return baseline.url();
    }

    public String candidateUrl() {
        return candidate.url();
    }

    /**
     * What DOWNSTREAM_BASE_URL does for a real service. Also warms both services up, so that no replayed request
     * pays for class loading. Those calls carry no correlation id, and the replay engine discards them.
     */
    public void routeDownstream(String baselineTapUrl, String candidateTapUrl) {
        redirectDownstream(baselineTapUrl, candidateTapUrl);
        for (int i = 0; i < 40; i++) {
            warmUp(baseline);
            warmUp(candidate);
        }
    }

    /** Changes the downstream address without the warm-up calls. */
    public void redirectDownstream(String baselineUrl, String candidateUrl) {
        baseline.downstreamUrl = baselineUrl;
        candidate.downstreamUrl = candidateUrl;
    }

    public static String traffic() {
        try (var in = DemoOrdersFixture.class.getResourceAsStream("/fixtures/orders-traffic.ndjson")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void warmUp(OrdersService service) {
        String order = "{\"orderId\":\"warmup\",\"tier\":\"STANDARD\",\"sku\":\"X\",\"quantity\":1,\"unitPrice\":1.00}";
        try {
            service.downstream.send(HttpRequest.newBuilder(URI.create(service.url() + "/api/orders/quote"))
                    .POST(HttpRequest.BodyPublishers.ofString(order)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        baseline.close();
        candidate.close();
    }
}
