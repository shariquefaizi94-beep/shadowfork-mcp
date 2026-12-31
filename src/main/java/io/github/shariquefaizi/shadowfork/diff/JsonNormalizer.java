package io.github.shariquefaizi.shadowfork.diff;

import io.github.shariquefaizi.shadowfork.core.Json;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Drops ignored paths and replaces values that differ on every call with placeholders. */
final class JsonNormalizer {

    static final String UUID_REGEX = "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b";
    static final String TIMESTAMP_REGEX =
            "\\b\\d{4}-\\d{2}-\\d{2}[Tt]\\d{2}:\\d{2}(:\\d{2}([.,]\\d+)?)?([Zz]|[+-]\\d{2}:?\\d{2})?";

    private static final Pattern UUID = Pattern.compile(UUID_REGEX);
    private static final Pattern TIMESTAMP = Pattern.compile(TIMESTAMP_REGEX);
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z0-9_-]+");

    private final List<Pattern> ignored;

    JsonNormalizer(List<String> ignoredPaths) {
        this.ignored = ignoredPaths.stream().map(JsonNormalizer::compile).toList();
    }

    static String normalizeText(String text) {
        return TIMESTAMP.matcher(UUID.matcher(text).replaceAll("<UUID>")).replaceAll("<TIMESTAMP>");
    }

    JsonNode normalize(JsonNode node) {
        return normalize(node, "$");
    }

    private JsonNode normalize(JsonNode node, String path) {
        if (node.isObject()) {
            ObjectNode out = Json.MAPPER.createObjectNode();
            node.properties().forEach(field -> {
                String childPath = child(path, field.getKey());
                if (!isIgnored(childPath)) {
                    out.set(field.getKey(), normalize(field.getValue(), childPath));
                }
            });
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = Json.MAPPER.createArrayNode();
            for (int i = 0; i < node.size(); i++) {
                String childPath = path + "[" + i + "]";
                if (!isIgnored(childPath)) {
                    out.add(normalize(node.get(i), childPath));
                }
            }
            return out;
        }
        return node.isString() ? Json.MAPPER.getNodeFactory().stringNode(normalizeText(node.asString())) : node;
    }

    static String child(String path, String name) {
        return PLAIN_NAME.matcher(name).matches() ? path + "." + name : path + "['" + name + "']";
    }

    private boolean isIgnored(String path) {
        return ignored.stream().anyMatch(p -> p.matcher(path).matches());
    }

    /** Supports $.a.b, $.a[0], $.a[*].b, $['odd name'] and $..field (any depth). */
    private static Pattern compile(String path) {
        if (path == null || !path.matches("\\$(\\.|\\[).+")) {
            throw new IllegalArgumentException("Ignored path must look like $.field, $.list[*].field or $..field: " + path);
        }
        var regex = new StringBuilder("\\$");
        for (int i = 1; i < path.length(); ) {
            if (path.startsWith("..", i)) {
                regex.append("(?:.*)\\.");
                i += 2;
            } else if (path.startsWith("[*]", i)) {
                regex.append("\\[\\d+\\]");
                i += 3;
            } else {
                regex.append(Pattern.quote(path.substring(i, i + 1)));
                i++;
            }
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }
}
