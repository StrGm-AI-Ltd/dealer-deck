package com.strgmai.deck.local.client;

import static java.time.Instant.now;
import static java.util.Optional.empty;

import com.strgmai.deck.local.client.config.WorkerEndpoint;
import com.strgmai.deck.local.client.config.WorkerTimeouts;
import com.strgmai.deck.local.client.exception.LinkDownResponseException;
import com.strgmai.deck.local.client.exception.ModelFilesMissingResponseException;
import com.strgmai.deck.local.client.exception.WorkerConnectionException;
import com.strgmai.deck.local.client.exception.WorkerContractException;
import com.strgmai.deck.local.client.exception.WorkerKeyRejectedException;
import com.strgmai.deck.local.client.exception.WorkerRequestRejectedException;
import com.strgmai.deck.local.client.exception.WorkerResourceNotFoundException;
import com.strgmai.deck.local.client.exception.WorkerResponseException;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.LinkDownException;
import com.strgmai.deck.local.exception.ModelFilesMissingException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;
import com.strgmai.deck.local.service.WorkerPrograms;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ModelInstanceId;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The LOCAL server's adapter to its workers' programs: one {@link WorkerClient} per worker, with the worker's key read
 * from its key file, and the client's failures turned into {@link WorkerUnavailableException}, or the kind of it that
 * says why. A worker whose address or key changes gets a new client. A {@code 404} makes the worker unavailable, except
 * for the calls that name a model instance, where worker.yaml gives it for an instance the worker doesn't run.
 */
@Component
public class WorkerRegistry implements WorkerPrograms {
    private static final Logger log = LoggerFactory.getLogger(WorkerRegistry.class);

    /** A worker's client, with the address and key it was made for. */
    private record CachedClient(URI address, String workerKey, WorkerClient workerClient) {
        /** Whether it still fits its worker: the worker is at the same address, with the same key. */
        boolean isFor(final URI workerAddress, final String currentKey) {
            return address.equals(workerAddress) && workerKey.equals(currentKey);
        }

        @Override
        public String toString() {
            return "CachedClient[" + address + "]";
        }
    }

    private final WorkerTimeouts timeouts;
    private final Map<WorkerId, CachedClient> clients = new ConcurrentHashMap<>();

    public WorkerRegistry(final LocalProperties properties) {
        this.timeouts = new WorkerTimeouts(
                properties.workerConnectTimeout(),
                properties.workerReadTimeout()
        );
    }

    @Override
    public List<InferenceServer> inferenceServerInstances(final Worker worker) {
        return call(worker, WorkerClient::inferenceServerInstances);
    }

    @Override
    public Optional<InferenceServer> inferenceServerInstance(
            final Worker worker,
            final ModelInstanceId instanceId
    ) {
        return call(worker, workerClient -> {
            try {
                return Optional.of(workerClient.inferenceServerInstance(instanceId));
            } catch (WorkerResourceNotFoundException exception) {
                // the expected answer for an instance the worker doesn't run, or no longer runs
                return empty();
            }
        });
    }

    @Override
    public InferenceServer startInferenceServerInstance(
            final Worker worker,
            final ModelInstanceId instanceId,
            final InferenceServerStartRequest startRequest
    ) {
        // the worker checks its link when the request arrives (D429)
        final var askedAt = now();
        return call(worker, workerClient -> {
            try {
                return workerClient.startInferenceServerInstance(instanceId, startRequest);
            } catch (ModelFilesMissingResponseException exception) {
                throw new ModelFilesMissingException(worker.name(), exception.reason(), exception);
            } catch (LinkDownResponseException exception) {
                throw new LinkDownException(worker.name(), exception.reason(), askedAt, exception);
            } catch (WorkerRequestRejectedException exception) {
                throw new InferenceServerStartRefusedException(worker.name(), exception.reason(), exception);
            }
        });
    }

    @Override
    public void stopInferenceServerInstance(final Worker worker, final ModelInstanceId instanceId) {
        call(worker, workerClient -> {
            try {
                return Optional.of(workerClient.stopInferenceServerInstance(instanceId));
            } catch (WorkerResourceNotFoundException exception) {
                // already gone: what a stop asks for
                log.debug(
                        "Worker {} runs no inference server for instance {} any more",
                        worker.name(),
                        instanceId
                );
                return empty();
            }
        });
    }

    @Override
    public WorkerReading reading(final Worker worker) {
        final var resources = call(worker, WorkerClient::workerResources);
        return new WorkerReading(
                resources.freeMemory(),
                resources.engines(),
                resources.configurationRevision(),
                resources.linkState()
        );
    }

    @Override
    public WorkerModelFiles modelFiles(final Worker worker) {
        return call(worker, WorkerClient::workerModelFiles);
    }

    /**
     * Calls {@code worker}'s program, and turns its failures into this layer's: a worker that couldn't be reached, or
     * didn't answer in time, may answer if asked again; one that refused DECK's key, refused the call, had nothing at the
     * call's path, or answered outside worker.yaml won't. A {@code request} that expects a {@code 404}, as for an instance
     * the worker doesn't run, catches it itself.
     */
    private <T> T call(final Worker worker, final Function<WorkerClient, T> request) {
        try {
            return request.apply(clientOf(worker));
        } catch (WorkerResourceNotFoundException exception) {
            // a program without the call's endpoint, such as one older than DECK, or another program at its address
            throw new WorkerUnavailableException(
                    worker.name(),
                    "its program answered 404 Not Found: %s".formatted(exception.reason()),
                    exception
            );
        } catch (WorkerConnectionException exception) {
            throw new WorkerUnreachableException(
                    worker.name(),
                    String.valueOf(exception.getMessage()),
                    exception
            );
        } catch (WorkerKeyRejectedException exception) {
            throw new WorkerKeyRefusedException(worker.name(), exception);
        } catch (WorkerContractException | WorkerResponseException exception) {
            throw new WorkerUnavailableException(
                    worker.name(),
                    String.valueOf(exception.getMessage()),
                    exception
            );
        }
    }

    private WorkerClient clientOf(final Worker worker) {
        final var workerKey = workerKeyOf(worker);
        final var cachedClient = clients.compute(worker.id(), (workerId, cached) ->
                cached != null && cached.isFor(worker.address(), workerKey) ? cached : newClient(worker, workerKey));
        return cachedClient.workerClient();
    }

    private CachedClient newClient(final Worker worker, final String workerKey) {
        log.debug("Worker {}'s program is at {}", worker.name(), worker.address());
        return new CachedClient(
                worker.address(),
                workerKey,
                new WorkerClient(
                        new WorkerEndpoint(worker.address().toString(), workerKey),
                        timeouts
                )
        );
    }

    /** The worker's key, read from its key file each time, so a replaced key takes effect at the next call. */
    private static String workerKeyOf(final Worker worker) {
        final String workerKey;
        try {
            workerKey = Files.readString(worker.keyFile()).strip();
        } catch (IOException exception) {
            throw new WorkerUnavailableException(
                    worker.name(),
                    "its key file " + worker.keyFile() + " can't be read",
                    exception
            );
        }
        if (workerKey.isEmpty()) {
            throw new WorkerUnavailableException(
                    worker.name(),
                    "its key file " + worker.keyFile() + " is empty"
            );
        }
        // the JDK refuses a header that can't carry the key, and its exception would hold the key (#599)
        if (!ApiKey.isSendable(workerKey)) {
            throw new WorkerUnavailableException(
                    worker.name(),
                    "its key file " + worker.keyFile() + " holds a character outside visible ASCII, from ! to ~"
            );
        }
        return workerKey;
    }
}
