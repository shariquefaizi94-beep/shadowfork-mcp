package io.github.shariquefaizi.shadowfork;

import io.github.shariquefaizi.shadowfork.audit.TraceProofExporter;
import io.github.shariquefaizi.shadowfork.codegen.RegressionTestGenerator;
import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import io.github.shariquefaizi.shadowfork.core.ShadowForkService;
import io.github.shariquefaizi.shadowfork.diff.SemanticDiffEngine;
import io.github.shariquefaizi.shadowfork.ingest.TrafficIngestor;
import io.github.shariquefaizi.shadowfork.replay.VirtualThreadReplayEngine;
import io.github.shariquefaizi.shadowfork.sandbox.SandboxManager;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The pipeline with default settings and no Spring context. */
final class TestPipeline {

    static final ShadowForkProperties PROPERTIES = new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("shadowfork", ShadowForkProperties.class);

    private TestPipeline() {
    }

    static ShadowForkService service() {
        return new ShadowForkService(new TrafficIngestor(), new SandboxManager(PROPERTIES),
                new VirtualThreadReplayEngine(PROPERTIES), new SemanticDiffEngine(PROPERTIES),
                new RegressionTestGenerator(PROPERTIES), new TraceProofExporter());
    }
}
