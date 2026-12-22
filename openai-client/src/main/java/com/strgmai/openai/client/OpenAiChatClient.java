package com.strgmai.openai.client;

import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.RATE_LIMITED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.REQUEST_REJECTED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.UNAVAILABLE;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.UNREADABLE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static org.springframework.http.HttpStatus.OK;

import com.strgmai.openai.client.exception.OpenAiErrorResponseException;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason;
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import com.strgmai.util.IdleTimeoutInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A client of one OpenAI-compatible server's streamed chat completion: a provider, or an inference server on a board.
 * The client hides the HTTP underneath:
 * <ul>
 * <li>the request body: the server's own name for the model, a streamed answer, and a report of the tokens used;</li>
 * <li>the server's error statuses, which become {@link OpenAiErrorResponseException}s;</li>
 * <li>connection failures, which become {@link OpenAiUnreachableException}s;</li>
 * <li>the server-sent events, which an {@link OpenAiChatStream} reads.</li>
 * </ul>
 */
public class OpenAiChatClient {
    private final String serverLabel;
    private final Duration idleTimeout;
    private final ObjectMapper mapper;
    private final OpenAiChatApi chatApi;

    /**
     * A client of the server at {@code baseUrl}. Errors name the server by {@code serverLabel}, for example
     * "Provider nebius" (#426).
     * <ul>
     * <li>{@code idleTimeout}: once a chat's answer has started, how long it may send nothing before it's cut off.</li>
     * <li>{@code maxChatDuration}: the longest time that a chat may take, even while the answer keeps sending. It's
     * measured from the request to the end of the answer. It also bounds the wait for the answer to start, which the
     * idle timeout doesn't cover. Spring's read timeout is the only bound on that wait, and it's a deadline on the
     * whole response.</li>
     * </ul>
     */
    public OpenAiChatClient(
            final String serverLabel,
            final URI baseUrl,
            final Duration connectTimeout,
            final Duration idleTimeout,
            final Duration maxChatDuration,
            final ObjectMapper mapper
    ) {
        this.serverLabel = serverLabel;
        this.idleTimeout = idleTimeout;
        this.mapper = mapper;
        final var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build());
        requests.setReadTimeout(maxChatDuration);
        // the chat path is relative to the base URL, which may or may not end in a slash
        final var address = baseUrl.toString();
        final var restClient = RestClient.builder()
                .requestFactory(requests)
                .baseUrl(address.endsWith("/") ? address : address + "/")
                .defaultStatusHandler(status -> !status.isSameCodeAs(OK), (chatRequest, response) -> {
                    throw errorResponse(response);
                })
                .build();
        this.chatApi = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                .build()
                .createClient(OpenAiChatApi.class);
    }

    /**
     * Opens a streamed chat completion of the model that the server calls {@code upstreamModelName}. The request's
     * {@code Authorization} header is {@code authorization}. The request asks the server to report the tokens used,
     * which the events carry. The events name the model {@code servedModelName}, never the server's own name for it.
     * Close the stream once it's read.
     */
    public OpenAiChatStream openChatStream(
            final String authorization,
            final ModelName upstreamModelName,
            final ModelName servedModelName,
            final ChatRequest chatRequest
    ) {
        final var upstreamRequest = (ObjectNode) mapper.readTree(chatRequest.json());
        upstreamRequest.put("model", upstreamModelName.value());
        upstreamRequest.put("stream", true);
        upstreamRequest.putObject("stream_options").put("include_usage", true);
        try {
            final var events = chatApi.openChatStream(authorization, upstreamRequest.toString());
            // an empty body is a stream that ended at once, before the completion did
            final var answer = events == null ? InputStream.nullInputStream() : events;
            return new OpenAiChatStream(
                    new IdleTimeoutInputStream(answer, idleTimeout),
                    mapper,
                    serverLabel,
                    servedModelName
            );
        } catch (ResourceAccessException exception) {
            // the connection failure's own message, not the wrapper's. A refused connection's failure has no message,
            // so its name is used.
            // RestClient always wraps an I/O failure, so the cause is never missing. The wrapper is only
            // requireNonNullElse's fallback.
            final Throwable failure = requireNonNullElse(exception.getCause(), exception);
            final var connectionFailure = requireNonNullElse(failure.getMessage(), failure.getClass().getSimpleName());
            throw new OpenAiUnreachableException(
                    "%s unreachable: %s".formatted(serverLabel, connectionFailure),
                    isTimeout(failure),
                    exception
            );
        }
    }

    /** Whether the connection's failure is a timeout: connecting, or waiting for the answer to start. */
    private static boolean isTimeout(final Throwable failure) {
        return failure instanceof HttpTimeoutException || failure instanceof SocketTimeoutException;
    }

    /**
     * The server's error response as an exception: what its status means, and its body and Retry-After, as it sent
     * them.
     */
    private OpenAiErrorResponseException errorResponse(final ClientHttpResponse response) throws IOException {
        final var status = response.getStatusCode().value();
        final var message = "%s error %s".formatted(serverLabel, status);
        final String errorBody;
        try (var body = response.getBody()) {
            errorBody = new String(body.readAllBytes(), UTF_8);
        } catch (IOException exception) {
            return new OpenAiErrorResponseException(UNREADABLE, message, "", null, exception);
        }
        return new OpenAiErrorResponseException(
                reason(status),
                message,
                errorBody,
                response.getHeaders().getFirst("Retry-After"),
                null
        );
    }

    /**
     * What the server's error status means: retry later, a rejected credential, a rejected request, or anything else.
     */
    private static Reason reason(final int status) {
        final var httpStatus = HttpStatus.resolve(status);
        return httpStatus == null ? UNAVAILABLE : switch (httpStatus) {
            case TOO_MANY_REQUESTS -> RATE_LIMITED;
            case UNAUTHORIZED, FORBIDDEN -> CREDENTIAL_REJECTED;
            case BAD_REQUEST, NOT_FOUND, UNPROCESSABLE_CONTENT -> REQUEST_REJECTED;
            default -> UNAVAILABLE;
        };
    }
}
