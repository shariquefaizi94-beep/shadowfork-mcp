package io.github.shariquefaizi.shadowfork.ingest;

import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SanitizedRequest;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficCorpus;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficFormat;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Turns an NDJSON or HAR capture into a scrubbed, replayable corpus. */
@Component
public class TrafficIngestor {

    /** Describe the original connection, not the request, so they must not be replayed. */
    private static final Set<String> CONNECTION_HEADERS = Set.of(
            "host", "content-length", "connection", "keep-alive", "transfer-encoding", "te", "trailer",
            "upgrade", "expect", "accept-encoding", "proxy-connection", "http2-settings");

    /** @param format null to detect it */
    public TrafficCorpus ingest(String content, TrafficFormat format) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Traffic capture is empty");
        }
        String text = content.startsWith("\uFEFF") ? content.substring(1) : content;
        TrafficFormat resolved = format != null ? format : detect(text);
        var counters = new Counters();
        List<SanitizedRequest> requests = resolved == TrafficFormat.HAR
                ? parseHar(text, counters) : parseNdjson(text, counters);
        if (requests.isEmpty()) {
            throw new IllegalArgumentException("Traffic capture contains no requests");
        }
        var routes = new TreeMap<String, Integer>();
        requests.forEach(r -> routes.merge(r.method() + " " + r.target().split("\\?", 2)[0], 1, Integer::sum));
        String id = "corpus-" + UUID.randomUUID().toString().substring(0, 8);
        return new TrafficCorpus(id, resolved, List.copyOf(requests), new CorpusSummary(
                id, resolved, requests.size(), counters.headers.get(), counters.fields.get(), routes));
    }

    static TrafficFormat detect(String content) {
        JsonNode whole = Json.tryParseContainer(content);
        return whole != null && whole.path("log").path("entries").isArray() ? TrafficFormat.HAR : TrafficFormat.NDJSON;
    }

    private List<SanitizedRequest> parseNdjson(String content, Counters counters) {
        var requests = new ArrayList<SanitizedRequest>();
        int lineNumber = 0;
        for (String line : content.split("\\R")) {
            lineNumber++;
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = Json.tryParseContainer(line);
            if (node == null || !node.isObject()) {
                // The line itself may hold secrets, so it is not quoted.
                throw new IllegalArgumentException("Line " + lineNumber + " is not a JSON object");
            }
            var headers = new LinkedHashMap<String, String>();
            node.path("headers").properties().forEach(h -> headers.put(h.getKey(), h.getValue().asString()));
            JsonNode body = node.path("body");
            String bodyText = body.isMissingNode() || body.isNull() ? null
                    : body.isString() ? body.asString() : Json.write(body);
            String url = node.hasNonNull("path") ? node.get("path").asString() : text(node, "url");
            requests.add(sanitize("Line " + lineNumber, text(node, "id"), text(node, "method"), url, headers,
                    bodyText, requests.size(), counters));
        }
        return requests;
    }

    private List<SanitizedRequest> parseHar(String content, Counters counters) {
        JsonNode root = Json.tryParseContainer(content);
        if (root == null || !root.path("log").path("entries").isArray()) {
            throw new IllegalArgumentException("Not a HAR file: log.entries is missing");
        }
        var requests = new ArrayList<SanitizedRequest>();
        for (JsonNode entry : root.path("log").path("entries")) {
            JsonNode request = entry.path("request");
            var headers = new LinkedHashMap<String, String>();
            request.path("headers").forEach(h -> headers.put(text(h, "name"), text(h, "value")));
            requests.add(sanitize("HAR entry " + requests.size(), null, text(request, "method"), text(request, "url"),
                    headers, text(request.path("postData"), "text"), requests.size(), counters));
        }
        return requests;
    }

    private SanitizedRequest sanitize(String where, String id, String method, String url, Map<String, String> headers,
                                      String body, int index, Counters counters) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(where + " has no path or url");
        }
        var kept = new LinkedHashMap<String, String>();
        headers.forEach((name, value) -> {
            if (name == null || value == null || name.startsWith(":")
                    || CONNECTION_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            if (Scrubber.isSensitiveHeader(name)) {
                counters.headers.incrementAndGet();
            } else {
                kept.put(name, value);
            }
        });
        return new SanitizedRequest(
                id != null ? id : "req-%04d".formatted(index + 1),
                method == null ? "GET" : method.toUpperCase(Locale.ROOT),
                Scrubber.scrubTarget(toTarget(where, url), counters.fields),
                kept,
                body == null || body.isEmpty() ? null : Scrubber.scrubBody(body, counters.fields));
    }

    /** Keeps only path and query, so a replay can never reach the host that was captured. */
    private static String toTarget(String where, String url) {
        if (url.startsWith("/")) {
            return url;
        }
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null) {
                throw new IllegalArgumentException();
            }
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + " needs a path starting with \"/\" or an absolute URL");
        }
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }

    private static final class Counters {
        final AtomicInteger headers = new AtomicInteger();
        final AtomicInteger fields = new AtomicInteger();
    }
}
