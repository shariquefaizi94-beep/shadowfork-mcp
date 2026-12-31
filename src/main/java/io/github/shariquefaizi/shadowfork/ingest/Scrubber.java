package io.github.shariquefaizi.shadowfork.ingest;

import io.github.shariquefaizi.shadowfork.core.Json;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Removes credentials and personal data. Field names match regardless of case, "_" and "-". */
public final class Scrubber {

    public static final String REDACTED = "[REDACTED]";

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "x-auth-token", "x-session-token");

    private static final Set<String> SENSITIVE_FIELDS = Set.of(
            "email", "customeremail", "phone", "ssn", "password", "secret", "token",
            "cardnumber", "cvv", "iban", "apikey");

    private Scrubber() {
    }

    public static boolean isSensitiveHeader(String name) {
        return SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    public static boolean isSensitiveField(String name) {
        return SENSITIVE_FIELDS.contains(name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""));
    }

    /** Scrubs a JSON or form-encoded body. Other text is returned unchanged. */
    public static String scrubBody(String body, AtomicInteger redactions) {
        JsonNode json = Json.tryParseContainer(body);
        if (json != null) {
            int before = redactions.get();
            scrubJson(json, redactions);
            return redactions.get() == before ? body : Json.write(json);
        }
        return body != null && body.matches("[^\\s=&]+=[^\\s]*") ? scrubPairs(body, redactions) : body;
    }

    /** Scrubs sensitive query parameters in a "/path?query" target. */
    public static String scrubTarget(String target, AtomicInteger redactions) {
        int q = target.indexOf('?');
        return q < 0 ? target : target.substring(0, q + 1) + scrubPairs(target.substring(q + 1), redactions);
    }

    private static void scrubJson(JsonNode node, AtomicInteger redactions) {
        if (node instanceof ObjectNode object) {
            for (String name : object.propertyNames().stream().toList()) {
                JsonNode value = object.get(name);
                if (isSensitiveField(name) && !value.isNull()) {
                    object.put(name, REDACTED);
                    redactions.incrementAndGet();
                } else {
                    scrubJson(value, redactions);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(item -> scrubJson(item, redactions));
        }
    }

    private static String scrubPairs(String pairs, AtomicInteger redactions) {
        String[] parts = pairs.split("&", -1);
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0 && isSensitiveField(decode(parts[i].substring(0, eq)))) {
                parts[i] = parts[i].substring(0, eq) + "=%5BREDACTED%5D";
                redactions.incrementAndGet();
            }
        }
        return String.join("&", parts);
    }

    private static String decode(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return text;
        }
    }
}
