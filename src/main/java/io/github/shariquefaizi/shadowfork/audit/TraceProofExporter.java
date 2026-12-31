package io.github.shariquefaizi.shadowfork.audit;

import io.github.shariquefaizi.shadowfork.core.Json;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.CorpusSummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.DiffReport;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.ReplaySummary;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TraceProofAuditBundle;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Packages a run as a traceproof.evidence.v1 bundle. The digest detects changes to the bundle. It is not
 * a signature: someone who edits the bundle can also recompute it, so store the digest separately.
 */
@Component
public class TraceProofExporter {

    public static final String SCHEMA = "traceproof.evidence.v1";
    private static final String GENERATOR = "shadowfork-mcp/0.1.0";

    public TraceProofAuditBundle export(SandboxSession sandbox, CorpusSummary corpus, ReplaySummary replay,
                                        DiffReport report) {
        ObjectNode evidence = Json.MAPPER.createObjectNode();
        evidence.set("sandbox", Json.MAPPER.valueToTree(sandbox));
        evidence.set("corpus", Json.MAPPER.valueToTree(corpus));
        evidence.set("replay", Json.MAPPER.valueToTree(replay));
        evidence.set("diff", Json.MAPPER.valueToTree(report));
        boolean blocked = sandbox.downstreamRoutedToTaps();
        String scope = blocked
                ? "Calls to the injected downstream base URL ended at the tap and were not forwarded. "
                + "ShadowFork does not firewall calls to any other address."
                : "Not established: the caller did not confirm that outbound calls go to the taps.";
        var unsigned = new TraceProofAuditBundle(SCHEMA, GENERATOR, blocked, scope, evidence, null);
        return new TraceProofAuditBundle(SCHEMA, GENERATOR, blocked, scope, evidence, digest(Json.write(unsigned)));
    }

    /** True if the bundle still matches its own digest. */
    public static boolean verify(String bundleJson) {
        JsonNode bundle = Json.MAPPER.readTree(bundleJson);
        return digest(bundleJson).equals(bundle.path("sha256").asString(""));
    }

    /** SHA-256 over the UTF-8 canonical JSON (sorted keys, no whitespace) without the "sha256" field. */
    private static String digest(String bundleJson) {
        ObjectNode bundle = (ObjectNode) Json.MAPPER.readTree(bundleJson);
        bundle.remove("sha256");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(Json.canonical(bundle).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
