package io.github.shariquefaizi.shadowfork.sandbox;

import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxMode;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.SandboxSession;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TeardownResult;
import io.github.shariquefaizi.shadowfork.proxy.SideEffectTapProxy;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** Creates sandboxes and owns everything that has to be cleaned up afterwards. */
@Component
public class SandboxManager {

    private static final Logger log = LoggerFactory.getLogger(SandboxManager.class);
    private static final String HOST_FROM_CONTAINER = "host.testcontainers.internal";

    /** Null fields fall back to shadowfork.sandbox.*; command null keeps the image default. */
    public record DockerSpec(String baselineImage, String candidateImage, Integer containerPort, String healthPath,
                             String downstreamEnv, Map<String, String> env, List<String> command) {
    }

    /** A running sandbox. Runs on one sandbox take turns, because its taps are shared. */
    public static final class Sandbox {
        private final List<GenericContainer<?>> containers = new ArrayList<>();
        private final List<SideEffectTapProxy> taps = new ArrayList<>();
        private final ReentrantLock runLock = new ReentrantLock();
        private Network network;
        private SandboxSession session;

        public SandboxSession session() {
            return session;
        }

        public SideEffectTapProxy baselineTap() {
            return taps.get(0);
        }

        public SideEffectTapProxy candidateTap() {
            return taps.get(1);
        }

        public ReentrantLock runLock() {
            return runLock;
        }
    }

    private final Map<String, Sandbox> sandboxes = new ConcurrentHashMap<>();
    private final ShadowForkProperties.Sandbox defaults;

    public SandboxManager(ShadowForkProperties properties) {
        this.defaults = properties.sandbox();
    }

    /**
     * Attaches to two services that are already running.
     *
     * @param downstreamRoutedToTaps whether the caller has pointed (or will point, before the replay) the outbound
     *                               calls of both services at the tap URLs in the returned session
     */
    public SandboxSession attachEndpoints(String baselineUrl, String candidateUrl, String healthPath,
                                          boolean downstreamRoutedToTaps) {
        return attachEndpoints(baselineUrl, candidateUrl, healthPath, downstreamRoutedToTaps, 0, 0);
    }

    /** Same, with fixed tap ports, so that services can be configured before the taps exist. 0 picks a free port. */
    public SandboxSession attachEndpoints(String baselineUrl, String candidateUrl, String healthPath,
                                          boolean downstreamRoutedToTaps, int baselineTapPort, int candidateTapPort) {
        String baseline = requireHttpUrl("baselineUrl", baselineUrl);
        String candidate = requireHttpUrl("candidateUrl", candidateUrl);
        var sandbox = new Sandbox();
        try {
            openTaps(sandbox, baselineTapPort, candidateTapPort);
            return register(sandbox, SandboxMode.ENDPOINT_PAIR, baseline, candidate,
                    orDefault(healthPath, defaults.healthPath()), downstreamRoutedToTaps);
        } catch (RuntimeException e) {
            release("(failed fork)", sandbox);
            throw e;
        }
    }

    /** Starts baseline and candidate containers whose outbound calls go to their own tap. */
    public SandboxSession forkDocker(DockerSpec spec) {
        if (isBlank(spec.baselineImage()) || isBlank(spec.candidateImage())) {
            throw new IllegalArgumentException("Docker mode needs baselineImage and candidateImage");
        }
        int port = spec.containerPort() == null ? defaults.containerPort() : spec.containerPort();
        String healthPath = orDefault(spec.healthPath(), defaults.healthPath());
        var sandbox = new Sandbox();
        try {
            openTaps(sandbox, 0, 0);
            Testcontainers.exposeHostPorts(sandbox.baselineTap().port(), sandbox.candidateTap().port());
            sandbox.network = Network.newNetwork();
            String baseline = startContainer(sandbox, "baseline", spec.baselineImage(), sandbox.baselineTap(),
                    port, healthPath, spec);
            String candidate = startContainer(sandbox, "candidate", spec.candidateImage(), sandbox.candidateTap(),
                    port, healthPath, spec);
            return register(sandbox, SandboxMode.DOCKER, baseline, candidate, healthPath, true);
        } catch (RuntimeException e) {
            release("(failed fork)", sandbox);
            throw new IllegalStateException("Could not fork the Docker sandbox: " + e.getMessage(), e);
        }
    }

    public Sandbox require(String sandboxId) {
        Sandbox sandbox = sandboxId == null ? null : sandboxes.get(sandboxId);
        if (sandbox == null) {
            throw new IllegalArgumentException("Unknown or already removed sandbox: " + sandboxId);
        }
        return sandbox;
    }

    /** Safe to call repeatedly. Waits for a replay in progress to finish. */
    public TeardownResult teardown(String sandboxId) {
        Sandbox sandbox = sandboxId == null ? null : sandboxes.remove(sandboxId);
        if (sandbox == null) {
            return new TeardownResult(sandboxId, false, 0, 0, 0, List.of());
        }
        sandbox.runLock.lock();
        try {
            return release(sandboxId, sandbox);
        } finally {
            sandbox.runLock.unlock();
        }
    }

    public int activeCount() {
        return sandboxes.size();
    }

    @PreDestroy
    void teardownAll() {
        // No waiting here: a hung replay must not block shutdown.
        List.copyOf(sandboxes.keySet()).forEach(id -> {
            Sandbox sandbox = sandboxes.remove(id);
            if (sandbox != null) {
                release(id, sandbox);
            }
        });
    }

    private void openTaps(Sandbox sandbox, int baselinePort, int candidatePort) {
        sandbox.taps.add(new SideEffectTapProxy(defaults.tapBindAddress(), baselinePort));
        sandbox.taps.add(new SideEffectTapProxy(defaults.tapBindAddress(), candidatePort));
    }

    private String startContainer(Sandbox sandbox, String alias, String image, SideEffectTapProxy tap, int port,
                                  String healthPath, DockerSpec spec) {
        var container = new GenericContainer<>(DockerImageName.parse(image))
                .withNetwork(sandbox.network)
                .withNetworkAliases(alias)
                .withAccessToHost(true)
                .withExposedPorts(port)
                .withEnv(spec.env() == null ? Map.of() : spec.env())
                .withEnv(orDefault(spec.downstreamEnv(), defaults.downstreamEnv()),
                        "http://" + HOST_FROM_CONTAINER + ":" + tap.port())
                .waitingFor(Wait.forHttp(healthPath).forPort(port).withStartupTimeout(defaults.startupTimeout()));
        if (spec.command() != null && !spec.command().isEmpty()) {
            container.withCommand(spec.command().toArray(String[]::new));
        }
        // Registered before start() so that a container that never gets healthy is removed too.
        sandbox.containers.add(container);
        container.start();
        return "http://" + container.getHost() + ":" + container.getMappedPort(port);
    }

    private SandboxSession register(Sandbox sandbox, SandboxMode mode, String baselineUrl, String candidateUrl,
                                    String healthPath, boolean routed) {
        String id = "sandbox-" + UUID.randomUUID().toString().substring(0, 8);
        sandbox.session = new SandboxSession(id, mode, baselineUrl, candidateUrl,
                sandbox.baselineTap().url(), sandbox.candidateTap().url(), healthPath, routed);
        sandboxes.put(id, sandbox);
        return sandbox.session;
    }

    private static TeardownResult release(String id, Sandbox sandbox) {
        var errors = new ArrayList<String>();
        int containers = 0;
        for (GenericContainer<?> container : sandbox.containers) {
            containers += closeQuietly("container", container::stop, errors);
        }
        int networks = sandbox.network == null ? 0 : closeQuietly("network", sandbox.network::close, errors);
        int taps = 0;
        for (SideEffectTapProxy tap : sandbox.taps) {
            taps += closeQuietly("tap", tap::close, errors);
        }
        return new TeardownResult(id, true, containers, networks, taps, errors);
    }

    /** One failed cleanup step must not keep the others from running. */
    private static int closeQuietly(String what, Runnable close, List<String> errors) {
        try {
            close.run();
            return 1;
        } catch (RuntimeException e) {
            log.warn("Could not clean up {}", what, e);
            errors.add(what + ": " + e.getMessage());
            return 0;
        }
    }

    private static String requireHttpUrl(String name, String value) {
        try {
            URI uri = URI.create(value == null ? "" : value.strip());
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (http && uri.getHost() != null && uri.getQuery() == null && uri.getFragment() == null) {
                return uri.toString().replaceAll("/+$", "");
            }
        } catch (IllegalArgumentException malformed) {
            // reported below
        }
        throw new IllegalArgumentException(name + " must be an http(s) base URL without a query");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String orDefault(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }
}
