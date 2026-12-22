package com.strgmai.worker.client;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.service.ReadinessProbe;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Asks an inference server whether it's ready. Once its model has loaded, {@code llama-server} answers {@code /health}
 * with 200. Before that, it answers with 503. {@code rpc-server} is ready once it accepts a connection.
 */
// TODO(#204): how each engine says it's ready, for example QuarkStar's
@Component
public class InferenceServerProbe implements ReadinessProbe {
    private static final Logger log = LoggerFactory.getLogger(InferenceServerProbe.class);

    private final WorkerProperties properties;
    private final RestClient restClient;

    public InferenceServerProbe(final WorkerProperties properties) {
        this.properties = properties;
        // HttpURLConnection, not the JDK's HttpClient. For a plain http:// call, HttpClient loads the whole TLS stack
        // and a thread of its own: about 7 MB of a board's memory
        final var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(properties.probeTimeout());
        requestFactory.setReadTimeout(properties.probeTimeout());
        this.restClient = RestClient.builder().requestFactory(requestFactory).build();
    }

    @Override
    public boolean isReady(final InstanceRole role, final IpAddress host, final int port) {
        return switch (role) {
            case MAIN -> answersHealth(host, port);
            case HELPER -> acceptsConnection(host, port);
        };
    }

    private boolean answersHealth(final IpAddress host, final int port) {
        try {
            return restClient.get()
                    .uri(URI.create("http://" + InferenceServerAddress.of(host, port) + "/health"))
                    .retrieve()
                    .toBodilessEntity()
                    .getStatusCode()
                    .is2xxSuccessful();
        } catch (RestClientException exception) {
            // still loading (503), or not listening yet: asked again at the next interval
            log.debug("llama-server at {}:{} isn't ready yet", host, port, exception);
            return false;
        }
    }

    private boolean acceptsConnection(final IpAddress host, final int port) {
        try (var socket = new Socket()) {
            // a literal, so it's parsed, never looked up
            socket.connect(
                    new InetSocketAddress(host.value(), port),
                    (int) properties.probeTimeout().toMillis()
            );
            return true;
        } catch (IOException exception) {
            // not listening yet: asked again at the next interval
            log.debug("rpc-server at {}:{} isn't ready yet", host, port, exception);
            return false;
        }
    }
}
