package koboolean.layarouter.config;

import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import koboolean.layarouter.policy.HybridSensitivityChecker;
import koboolean.layarouter.policy.OllamaSensitivityJudge;
import koboolean.layarouter.policy.SensitivityProperties;

import com.convaiinnovations.laya.Router;
import koboolean.layarouter.laya.LayaTierClassifier;
import koboolean.layarouter.policy.SensitivityChecker;
import koboolean.layarouter.policy.SensitivityVerdict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Creates the one {@link LayaTierClassifier} for the lifetime of the process and loads the model
 * before the Router serves anything: bean creation blocks startup, and a missing checkpoint or
 * graph fails startup instead of failing the first routing request.
 */
@Configuration(proxyBeanMethods = false)
public class LayaConfiguration {

    private static final Logger log = LoggerFactory.getLogger(LayaConfiguration.class);

    @Bean(destroyMethod = "close")
    public LayaTierClassifier layaTierClassifier(
            LayaRouterProperties properties,
            @Value("classpath:prompts/routing-system-prompt.st") Resource systemPromptResource
    ) {
        Path checkpoints = requireDirectory(properties.getCheckpointsRoot(), "router.laya.checkpoints-root (LAYA_CHECKPOINTS)");
        Path graphs = requireDirectory(properties.getOnnxRoot(), "router.laya.onnx-root (LAYA_ONNX_ROOT)");

        LayaTierClassifier classifier = new LayaTierClassifier(() -> {
            Router router = Router.builder()
                    .checkpointsRoot(checkpoints, graphs)
                    .maxLoaded(properties.getMaxLoaded())
                    .build();
            if (!properties.getPreload().isEmpty()) {
                router.preload(properties.getPreload());
            }
            return router;
        }, readResource(systemPromptResource));

        long started = System.nanoTime();
        classifier.warmUp();
        log.info("Laya warm-up completed in {} ms; Router is READY.", (System.nanoTime() - started) / 1_000_000);
        return classifier;
    }

    /**
     * The AUTO sensitivity checker. Off by default ({@code router.sensitivity.enabled} unset): every AUTO request is UNKNOWN and
     * stays on LOCAL-only Workers, as before - updating the Router never lets a request out on its own. On: rules + a local model
     * ({@link HybridSensitivityChecker}); a judge runtime that is down only makes requests UNKNOWN, routing keeps working.
     * <p>
     * {@code ROUTING_RESPONSE_SCHEMA_SENSITIVITY} (in {@code infra.node.capabilities}) promises that the schema is judged too, so it
     * fails startup without the checker. Declare a {@link SensitivityChecker} bean to replace this one.
     */
    @Bean
    @ConditionalOnMissingBean
    public SensitivityChecker sensitivityChecker(SensitivityProperties sensitivity, NodeProperties node) {
        sensitivity.validate();
        boolean declaresSchema = node.capabilities().contains(NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY);
        if (!sensitivity.enabled()) {
            if (declaresSchema) {
                throw new IllegalStateException("infra.node.capabilities declares ROUTING_RESPONSE_SCHEMA_SENSITIVITY but "
                        + "router.sensitivity.enabled is false - the schema would not be judged.");
            }
            log.warn("No SensitivityChecker is configured: requests with DataRoutingPolicy AUTO (or none) are routed "
                    + "to LOCAL-only workers only.");
            return request -> SensitivityVerdict.UNKNOWN;
        }
        log.info("AUTO sensitivity checker enabled: rules + local model {} (schema judged: {}, tool results: {}).", sensitivity.model(),
                declaresSchema, sensitivity.toolResultPolicy());
        OllamaSensitivityJudge judge = new OllamaSensitivityJudge(sensitivity.ollamaUrl(), sensitivity.model(), sensitivity.timeout(),
                sensitivity.numCtx());
        return new HybridSensitivityChecker(judge::judge, sensitivity.maxInputChars(), sensitivity.toolResultPolicy());
    }

    private static String readResource(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load Laya prompt: " + resource, e);
        }
    }

    private static Path requireDirectory(Path path, String name) {
        if (path == null || path.toString().isBlank()) {
            throw new IllegalStateException(name + " is not set. Prepare the checkpoints with laya-java's "
                    + "scripts/prepare_checkpoint.py and point this at the result - see the module README.");
        }
        if (!Files.isDirectory(path)) {
            throw new IllegalStateException(name + " is not a directory: " + path.toAbsolutePath());
        }
        return path;
    }
}
