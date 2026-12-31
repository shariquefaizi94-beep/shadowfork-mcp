package io.github.shariquefaizi.shadowfork.ingest;

import io.github.shariquefaizi.shadowfork.core.Json;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
            "authorization", "proxyauthorization", "cookie", "setcookie", "xauth", "xaccesskey");

    /** A header whose name ends like this carries a credential, whatever its prefix. */
    private static final List<String> SENSITIVE_HEADER_ENDINGS = List.of("token", "secret", "apikey");

    private static final Set<String> SENSITIVE_FIELDS = Set.of(
            "phone", "customerphone", "userphone", "mobile", "mobilenumber", "ssn", "pwd", "passwd",
            "authorization", "cvv", "cvc", "iban", "privatekey", "accesskey", "secretkey", "secretaccesskey");

    private static final List<String> SENSITIVE_FIELD_ENDINGS = List.of(
            "email", "emailaddress", "phonenumber", "password", "secret", "token", "cardnumber", "apikey");

    /** End in "token" but only say where a page of results starts. */
    private static final Set<String> PAGING_FIELDS = Set.of("pagetoken", "nextpagetoken", "continuationtoken");

    private Scrubber() {
    }

    public static boolean isSensitiveHeader(String name) {
        String key = simplify(name);
        return SENSITIVE_HEADERS.contains(key) || SENSITIVE_HEADER_ENDINGS.stream().anyMatch(key::endsWith);
    }

    public static boolean isSensitiveField(String name) {
        String key = simplify(name);
        return SENSITIVE_FIELDS.contains(key)
                || !PAGING_FIELDS.contains(key) && SENSITIVE_FIELD_ENDINGS.stream().anyMatch(key::endsWith);
    }

    private static String simplify(String name) {
        return name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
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
                // A flag such as "sendEmail": true is not personal data, and redacting it would change the request.
                if (isSensitiveField(name) && !value.isNull() && !value.isBoolean()) {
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
