package com.strgmai.deck.openai.client;

import static com.strgmai.deck.exception.ProviderErrorException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.RATE_LIMITED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.REQUEST_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNAVAILABLE;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNREADABLE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static org.springframework.http.HttpStatus.OK;

import com.strgmai.deck.exception.ProviderErrorException;
import com.strgmai.deck.exception.ProviderErrorException.Reason;
import com.strgmai.deck.exception.ProviderUnreachableException;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.openai.config.UpstreamProperties;
import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.types.ChatRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A client of the OpenAI-compatible provider in the server's settings, with its streamed chat completion
 * as a Java method. It hides the HTTP underneath:
 * <ul>
 * <li>the request body, and the credential DEALER forwarded;</li>
 * <li>the provider's error statuses, which become {@link ProviderErrorException}s, and connection failures, which
 * become {@link ProviderUnreachableException}s;</li>
 * <li>the server-sent events, which a {@link ProviderChatStream} reads.</li>
 * </ul>
 */
@Component
public class ProviderClient {
    private final String providerLabel;
    private final ObjectMapper mapper;
    private final ProviderChatApi providerChatApi;

    public ProviderClient(
            final UpstreamSettings upstreamSettings,
            final UpstreamProperties upstreamProperties,
            final ObjectMapper mapper
    ) {
        this.providerLabel = "Provider " + upstreamSettings.provider();
        this.mapper = mapper;
        final var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(upstreamProperties.connectTimeoutSeconds())).build());
        requests.setReadTimeout(Duration.ofMinutes(upstreamProperties.requestTimeoutMinutes()));
        // the chat path is relative to the base URL, which may or may not end in a slash
        final var providerAddress = upstreamSettings.baseUrl().toString();
        final var baseUrl = providerAddress.endsWith("/") ? providerAddress : providerAddress + "/";
        final var restClient = RestClient.builder().requestFactory(requests).baseUrl(baseUrl)
                .defaultStatusHandler(status -> !status.isSameCodeAs(OK), (providerRequest, providerResponse) -> {
                    throw providerError(providerResponse);
                })
                .build();
        this.providerChatApi = HttpServiceProxyFactory.builderFor(
                RestClientAdapter.create(restClient)
        )
                .build()
                .createClient(ProviderChatApi.class);
    }

    /**
     * Opens a streamed chat completion of {@code profile}'s model, under the provider's name for it, with the credential
     * DEALER forwarded. It asks the provider to report the tokens used, which the events carry. The events name the
     * model by its definition's name, never the provider's. Close the stream once it's read.
     */
    public ProviderChatStream openChatStream(
            final String providerAuthorization,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        final var providerRequest = (ObjectNode) mapper.readTree(chatRequest.json());
        providerRequest.put("model", profile.upstreamModelName().value());
        providerRequest.put("stream", true);
        providerRequest.putObject("stream_options").put("include_usage", true);
        try {
            final var events = providerChatApi.openChatStream(
                    providerAuthorization,
                    providerRequest.toString()
            );
            // an empty body is a stream that ended at once, before the completion did
            return new ProviderChatStream(
                    events == null ? InputStream.nullInputStream() : events,
                    mapper,
                    providerLabel,
                    profile.modelName()
            );
        } catch (ResourceAccessException exception) {
            // the connection failure's own message, not the wrapper's; a refused connection's has none, so its name
            final var cause = exception.getCause();
            throw new ProviderUnreachableException(providerLabel + " unreachable: "
                    + (cause == null ? exception.getMessage() : requireNonNullElse(cause.getMessage(), cause.getClass().getSimpleName())));
        }
    }

    /** The provider's error response as an exception: what its status means, and its body and Retry-After, as it sent them. */
    private ProviderErrorException providerError(
            final ClientHttpResponse providerResponse
    ) throws IOException {
        final var providerStatus = providerResponse.getStatusCode().value();
        final var message = providerLabel + " error " + providerStatus;
        final String providerErrorBody;
        try (var responseBody = providerResponse.getBody()) {
            providerErrorBody = new String(responseBody.readAllBytes(), UTF_8);
        } catch (IOException exception) {
            return new ProviderErrorException(UNREADABLE, message, "", null, exception);
        }
        return new ProviderErrorException(
                reason(providerStatus),
                message,
                providerErrorBody,
                providerResponse.getHeaders().getFirst("Retry-After")
        );
    }

    /** What the provider's error status means: retry later, a rejected credential, a rejected request, or anything else. */
    private static Reason reason(final int providerStatus) {
        final var status = HttpStatus.resolve(providerStatus);
        return status == null ? UNAVAILABLE : switch (status) {
            case TOO_MANY_REQUESTS -> RATE_LIMITED;
            case UNAUTHORIZED, FORBIDDEN -> CREDENTIAL_REJECTED;
            case BAD_REQUEST, NOT_FOUND, UNPROCESSABLE_CONTENT -> REQUEST_REJECTED;
            default -> UNAVAILABLE;
        };
    }
}
