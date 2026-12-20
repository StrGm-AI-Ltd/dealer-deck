package com.strgmai.deck.local.client;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.strgmai.worker.api.model.ModelFileState.MISSING;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import com.strgmai.deck.local.client.config.WorkerEndpoint;
import com.strgmai.deck.local.client.config.WorkerTimeouts;
import com.strgmai.deck.local.client.exception.ModelFilesMissingResponseException;
import com.strgmai.deck.local.client.exception.WorkerConnectionException;
import com.strgmai.deck.local.client.exception.WorkerContractException;
import com.strgmai.deck.local.client.exception.WorkerKeyRejectedException;
import com.strgmai.deck.local.client.exception.WorkerRequestRejectedException;
import com.strgmai.deck.local.client.exception.InferenceServerConflictException;
import com.strgmai.deck.local.client.exception.WorkerResourceNotFoundException;
import com.strgmai.deck.local.client.exception.WorkerResponseException;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.client.model.WorkerResources;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.model.Engine;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.WorkerModelName;
import com.strgmai.types.Share;
import com.strgmai.util.AuthorizationHeaders;
import com.strgmai.util.JsonFields;
import com.strgmai.worker.api.client.InstancesApi;
import com.strgmai.worker.api.client.ModelsApi;
import com.strgmai.worker.api.client.StatusApi;
import com.strgmai.worker.api.model.ConfiguredModel;
import com.strgmai.worker.api.model.ConfiguredModels;
import com.strgmai.worker.api.model.Instance;
import com.strgmai.worker.api.model.InstanceHelper;
import com.strgmai.worker.api.model.InstanceStart;
import com.strgmai.worker.api.model.ModelFileState;
import com.strgmai.worker.api.model.WorkerErrorCode;
import com.strgmai.worker.api.model.WorkerStatus;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * DECK's client of one worker's program (worker.yaml), which starts, lists and stops inference servers on its board,
 * with the worker's own key. Each worker gets its own, with its own HTTP client. Its failures are its own exceptions:
 * {@link WorkerConnectionException}, {@link WorkerContractException} for an answer outside worker.yaml, and
 * {@link WorkerResponseException} with its subclasses, such as {@link WorkerResourceNotFoundException} for a {@code 404},
 * whose meaning its caller decides.
 */
public final class WorkerClient {
    private static final Logger log = LoggerFactory.getLogger(WorkerClient.class);
    /**
     * Leaves a field without a value out, as worker.yaml expects: a helper has no context window, and a model on one
     * worker has no helpers, and neither may be null. A field a newer worker adds is ignored.
     */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .changeDefaultPropertyInclusion(inclusion -> inclusion.withValueInclusion(NON_NULL))
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(new SimpleModule()
                    .addDeserializer(ModelFileState.class, new ModelFileStateReader())
                    .addDeserializer(com.strgmai.worker.api.model.Engine.class, new EngineReader()))
            .build();

    private final WorkerEndpoint endpoint;
    private final InstancesApi instancesApi;
    private final StatusApi statusApi;
    private final ModelsApi modelsApi;

    public WorkerClient(final WorkerEndpoint endpoint, final WorkerTimeouts timeouts) {
        this.endpoint = endpoint;
        // HttpURLConnection, as the worker's own readiness probe: the JDK's HttpClient brings a TLS stack and a selector
        // thread for plain HTTP calls on the LAN
        final var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(timeouts.connect());
        requests.setReadTimeout(timeouts.read());
        final var restClient = RestClient.builder()
                .requestFactory(requests)
                .configureMessageConverters(converters -> converters.withJsonConverter(new JacksonJsonHttpMessageConverter(JSON_MAPPER)))
                .baseUrl(endpoint.baseUrl())
                .defaultHeader(AUTHORIZATION, AuthorizationHeaders.forApiKey(endpoint.workerKey()))
                .build();
        final var apis = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                .build();
        this.instancesApi = apis.createClient(InstancesApi.class);
        this.statusApi = apis.createClient(StatusApi.class);
        this.modelsApi = apis.createClient(ModelsApi.class);
    }

    /** What the worker has for models: its GPU memory and how much is free, its link to the other boards, and its storage. */
    public WorkerResources workerResources() {
        return call(statusApi::getWorkerStatus, WorkerClient::workerResources);
    }

    private static WorkerResources workerResources(final WorkerStatus workerStatus) {
        // a required field left out, or a value below none, is outside worker.yaml: IllegalArgumentException, which
        // call() reports as a broken contract
        final var gpu = requireField(workerStatus.getGpu(), "gpu");
        final var link = requireField(workerStatus.getLink(), "link");
        final var storage = requireField(workerStatus.getStorage(), "storage");
        return new WorkerResources(
                requireField(gpu.getMemoryBytes(), "gpu.memoryBytes"),
                new FreeMemoryBytes(requireField(gpu.getFreeMemoryBytes(), "gpu.freeMemoryBytes")),
                requireField(
                        gpu.getMemoryBandwidthBytesPerSecond(),
                        "gpu.memoryBandwidthBytesPerSecond"
                ),
                requireField(gpu.getFp16Teraflops(), "gpu.fp16Teraflops"),
                requireField(link.getAddress(), "link.address"),
                requireField(link.getBytesPerSecond(), "link.bytesPerSecond"),
                requireField(storage.getReadBytesPerSecond(), "storage.readBytesPerSecond"),
                enginesOf(workerStatus)
        );
    }

    /**
     * The engines a worker runs. A worker from before worker.yaml 0.4.0 doesn't say, and runs only llama.cpp, so DECK and
     * its workers can be upgraded in either order. An engine this DECK doesn't know reads as null, and is left out.
     */
    private static Set<Engine> enginesOf(final WorkerStatus workerStatus) {
        final var engines = workerStatus.getEngines();
        if (engines == null) {
            return Set.of(Engine.LLAMA_CPP);
        }
        return engines.stream()
                .filter(Objects::nonNull)
                .map(engine -> switch (engine) {
                    case LLAMA_CPP -> Engine.LLAMA_CPP;
                })
                .collect(toSet());
    }

    /** The models in the worker's configuration, and those whose files are present on its disk now. */
    public WorkerModelFiles workerModelFiles() {
        return call(modelsApi::listModels, WorkerClient::workerModelFiles);
    }

    private static WorkerModelFiles workerModelFiles(final ConfiguredModels configuredModels) {
        // a required field left out is outside worker.yaml: IllegalArgumentException, which call() reports as a broken contract
        return new WorkerModelFiles(requireField(configuredModels.getModels(), "models").stream()
                .collect(toMap(
                        WorkerClient::modelNameOf,
                        WorkerClient::fileStateOf,
                        WorkerClient::aModelNamedTwice
                )));
    }

    private static WorkerModelName modelNameOf(final ConfiguredModel configuredModel) {
        return requireField(configuredModel.getName(), "name for a model");
    }

    private static ModelFileState fileStateOf(final ConfiguredModel configuredModel) {
        return requireField(configuredModel.getFileState(), "fileState for a model");
    }

    /** Throws: a worker's answer that names a model twice is outside worker.yaml. */
    private static ModelFileState aModelNamedTwice(
            final ModelFileState firstState,
            final ModelFileState secondState
    ) {
        throw new IllegalArgumentException("The worker's answer names a model twice");
    }

    /** {@code value}, which worker.yaml requires; throws, naming {@code field}, if the worker left it out. */
    private static <T> T requireField(final @Nullable T value, final String field) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "The worker's answer has no %s, which worker.yaml requires".formatted(field)
            );
        }
        return value;
    }

    /**
     * Reads an engine, and one this DECK doesn't know as null, which the status's mapping leaves out (worker.yaml's
     * {@code Engine}): a newer worker may run engines this DECK can't use, which mustn't make its status unreadable.
     */
    private static final class EngineReader extends ValueDeserializer<com.strgmai.worker.api.model.@Nullable Engine> {
        @Override
        public com.strgmai.worker.api.model.@Nullable Engine deserialize(
                final JsonParser parser,
                final DeserializationContext context
        ) {
            final var engine = parser.getValueAsString();
            return Arrays.stream(com.strgmai.worker.api.model.Engine.values())
                    .filter(knownEngine -> knownEngine.getValue().equals(engine))
                    .findFirst()
                    .orElse(null);
        }
    }

    /**
     * Reads a model's file state, and one this DECK doesn't know as missing (worker.yaml's {@code ModelFileState}): a
     * newer worker may add states, such as a copy under way (#465), which mustn't make the whole report unreadable.
     */
    private static final class ModelFileStateReader extends ValueDeserializer<ModelFileState> {
        @Override
        public ModelFileState deserialize(
                final JsonParser parser,
                final DeserializationContext context
        ) {
            final var fileState = parser.getValueAsString();
            return Arrays.stream(ModelFileState.values())
                    .filter(knownState -> knownState.getValue().equals(fileState))
                    .findFirst()
                    .orElse(MISSING);
        }
    }

    /** Every inference server the worker runs, starting or stopping, each with the id of the model instance it's a part of. */
    public List<InferenceServer> inferenceServerInstances() {
        return call(
                instancesApi::listInstances,
                instances -> requireField(instances.getInstances(), "instances").stream()
                        .map(WorkerClient::inferenceServer)
                        .toList()
        );
    }

    /**
     * The inference server the worker runs for model instance {@code instanceId}. Throws
     * {@link WorkerResourceNotFoundException} if it runs none.
     */
    public InferenceServer inferenceServerInstance(final ModelInstanceId instanceId) {
        return call(() -> instancesApi.getInstance(instanceId), WorkerClient::inferenceServer);
    }

    /**
     * Starts an inference server for model instance {@code instanceId} as {@code startRequest} says, without waiting
     * for its model to load; if the worker already runs one for it, started the same way, that one is returned
     * unchanged, so a start whose answer was lost can be repeated. Throws {@link InferenceServerConflictException} if it
     * was started differently. After a {@link WorkerConnectionException}, whether it started is unknown: repeat the
     * start, or read it with {@link #inferenceServerInstance}.
     */
    public InferenceServer startInferenceServerInstance(
            final ModelInstanceId instanceId,
            final InferenceServerStartRequest startRequest
    ) {
        final var inferenceServer = call(
                () -> instancesApi.startInstance(instanceId, instanceStart(startRequest)),
                WorkerClient::inferenceServer
        );
        log.debug(
                "Worker {} is starting the {} part of instance {}: {}, share {}",
                endpoint,
                startRequest.role().getValue(),
                instanceId,
                startRequest.model(),
                startRequest.share()
        );
        return inferenceServer;
    }

    /**
     * Stops the inference server for model instance {@code instanceId}, whatever its state, without waiting: it's
     * stopping until its memory is free, then it's gone. Throws {@link WorkerResourceNotFoundException} if the worker
     * runs none. After a
     * {@link WorkerConnectionException}, whether it's stopping is unknown: repeat the stop, which changes nothing the
     * second time.
     */
    public InferenceServer stopInferenceServerInstance(final ModelInstanceId instanceId) {
        final var inferenceServer = call(
                () -> instancesApi.stopInstance(instanceId),
                WorkerClient::inferenceServer
        );
        log.debug("Worker {} is stopping its part of instance {}", endpoint, instanceId);
        return inferenceServer;
    }

    private static InstanceStart instanceStart(final InferenceServerStartRequest startRequest) {
        // no helpers rather than an empty list, as the document's examples show it
        final var helpers = startRequest.helpers().isEmpty() ? null : startRequest.helpers().stream()
                .map(helper -> new InstanceHelper(helper.address(), helper.share().value()))
                .toList();
        return new InstanceStart(startRequest.role(), startRequest.model())
                .contextWindow(startRequest.contextWindow())
                .share(startRequest.share().value())
                .helpers(helpers);
    }

    private static InferenceServer inferenceServer(final Instance instance) {
        return new InferenceServer(
                requireField(instance.getId(), "id for an instance"),
                requireField(instance.getRole(), "role for an instance"),
                requireField(instance.getModel(), "model for an instance"),
                new Share(requireField(instance.getShare(), "share for an instance")),
                requireField(instance.getState(), "state for an instance"),
                instance.getAddress(),
                instance.getFailure(),
                Instant.ofEpochMilli(requireField(
                        instance.getCreatedAtMs(),
                        "createdAtMs for an instance"
                ))
        );
    }

    /**
     * Makes a request and maps its body, turning an error status, a connection failure, and an answer outside worker.yaml
     * into this client's exceptions.
     */
    private <B, T> T call(final Supplier<ResponseEntity<B>> request, final Function<B, T> mapper) {
        try {
            final var body = request.get().getBody();
            if (body == null) {
                throw new WorkerContractException(endpoint.baseUrl(), "no body");
            }
            return mapper.apply(body);
        } catch (RestClientResponseException exception) {
            throw responseException(
                    exception.getStatusCode().value(),
                    exception.getResponseBodyAsString()
            );
        } catch (ResourceAccessException exception) {
            throw new WorkerConnectionException(endpoint.baseUrl(), exception);
        } catch (RestClientException | IllegalArgumentException exception) {
            // a body that doesn't parse, or a value worker.yaml doesn't allow, such as a share above 1 or a state a newer
            // program adds; the mapper's microtypes throw IllegalArgumentException
            throw new WorkerContractException(endpoint.baseUrl(), exception);
        }
    }

    private static WorkerResponseException responseException(final int status, final String body) {
        if (status == NOT_FOUND.value()) {
            return new WorkerResourceNotFoundException(status, body, errorMessage(body));
        }
        if (status == CONFLICT.value()) {
            return WorkerErrorCode.MODEL_FILES_MISSING.getValue().equals(errorCode(body))
                    ? new ModelFilesMissingResponseException(status, body, errorMessage(body))
                    : new InferenceServerConflictException(status, body);
        }
        if (status == BAD_REQUEST.value()) {
            return new WorkerRequestRejectedException(status, body, errorMessage(body));
        }
        if (status == UNAUTHORIZED.value()) {
            return new WorkerKeyRejectedException(status, body);
        }
        return new WorkerResponseException(status, body);
    }

    /** The code of worker.yaml's error body; blank if it has none, or isn't one. */
    private static String errorCode(final String body) {
        try {
            return JsonFields.text(JSON_MAPPER.readTree(body).path("error").path("code"));
        } catch (JacksonException exception) {
            return "";
        }
    }

    /** The message of worker.yaml's error body; the body as it came, if it isn't one. */
    private static String errorMessage(final String body) {
        try {
            final var message = JsonFields.text(JSON_MAPPER.readTree(body).path("error").path("message"));
            return message.isBlank() ? body : message;
        } catch (JacksonException exception) {
            return body;
        }
    }
}
