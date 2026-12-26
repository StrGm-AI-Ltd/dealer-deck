package com.strgmai.dealer.controller;

import static com.strgmai.dealer.api.model.ServerType.EXTERNAL;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
import static org.springframework.http.MediaType.TEXT_EVENT_STREAM;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.security.AuthFilter;
import com.strgmai.dealer.service.ChatService;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * POST /v1/chat/completions. Described in the DEALER OpenAPI document but hand-written, because it streams
 * server-sent events and the generated Spring interfaces return one object (the streaming exception, D100). It
 * validates the request and streams what {@link ChatService} opens.
 */
@RestController
public class ChatController {
    private final ChatService chatService;
    private final ChatErrorEvents chatErrorEvents;
    private final ObjectMapper mapper;

    public ChatController(
            final ChatService chatService,
            final ChatErrorEvents chatErrorEvents,
            final ObjectMapper mapper
    ) {
        this.chatService = chatService;
        this.chatErrorEvents = chatErrorEvents;
        this.mapper = mapper;
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<StreamingResponseBody> chat(
            @RequestBody final String rawBody,
            @RequestHeader(value = "X-Session-Id", required = false) final @Nullable String sessionIdHeader,
            @RequestHeader(value = "X-Request-Priority", required = false) final @Nullable Integer requestPriority,
            final HttpServletRequest servletRequest,
            final HttpServletResponse servletResponse
    ) {
        final var clientConfig = (ClientConfig) servletRequest.getAttribute(
                AuthFilter.CLIENT_CONFIG_ATTRIBUTE
        );
        if (clientConfig == null) {
            throw new ApiException(
                    UNAUTHORIZED,
                    "authentication_error",
                    "A client API key is required"
            );
        }
        final ChatRequest chatRequest;
        try {
            chatRequest = ChatRequest.parse(rawBody, mapper);
        } catch (JacksonException exception) {
            throw new ApiException(
                    BAD_REQUEST,
                    "invalid_request_error",
                    "The request body isn't valid JSON",
                    null,
                    exception
            );
        }
        if (!chatRequest.stream()) {
            throw new ApiException(
                    BAD_REQUEST,
                    "invalid_request_error",
                    "DEALER streams only in v0.5: set \"stream\": true"
            );
        }
        // TODO(#111): reject with 400 a request whose messages isn't an array of objects
        if (sessionIdHeader == null) {
            throw invalidSessionId(null);
        }
        final SessionId sessionId;
        try {
            sessionId = new SessionId(sessionIdHeader);
        } catch (IllegalArgumentException exception) {
            throw invalidSessionId(exception);
        }
        final Priority priority;
        try {
            priority = requestPriority == null ? Priority.DEFAULT_REQUEST : new Priority(requestPriority);
        } catch (IllegalArgumentException exception) {
            throw new ApiException(
                    BAD_REQUEST,
                    "invalid_request_error",
                    "X-Request-Priority must be between %s and %s"
                            .formatted(Priority.MIN, Priority.MAX),
                    "X-Request-Priority",
                    exception
            );
        }
        final var requestedModel = chatRequest.model();
        if (requestedModel == null) {
            throw new ApiException(BAD_REQUEST, "invalid_request_error", "Missing \"model\"");
        }
        final var chatRelay = chatService.openChatStream(
                clientConfig,
                sessionId,
                requestedModel,
                priority,
                chatRequest
        );
        // the headers are set as the stream starts, and name the profile that the request is on then. If a lost lease's
        // request is placed again after that (#118), a comment names the new profile (#553)
        final StreamingResponseBody responseBody = out -> chatRelay.relayTo(
                out,
                chatErrorEvents::errorEvent,
                ChatController::placementComment,
                profileRef -> {
                    servletResponse.setHeader(
                            "X-Dealer-Server",
                            profileRef.serverRef().name().value()
                    );
                    servletResponse.setHeader(
                            "X-Dealer-Profile",
                            profileRef.profile().id().value()
                    );
                    servletResponse.setHeader("X-Dealer-Egress", egress(profileRef));
                }
        );
        return ResponseEntity.ok().contentType(TEXT_EVENT_STREAM).body(responseBody);
    }

    /**
     * The comment that names a profile decided after the headers went out (#553). It carries the facts that the headers
     * carry: the server, the profile, and whether the server is inside or outside. The standard for event streams tells
     * a client to ignore it.
     */
    static byte[] placementComment(final ModelProfileRef profileRef) {
        return ": dealer-placement server=%s profile=%s egress=%s\n\n"
                .formatted(
                        profileRef.serverRef().name(),
                        profileRef.profile().id(),
                        egress(profileRef)
                )
                .getBytes(UTF_8);
    }

    /** Whether the profile's server is inside or outside, in the API's words: {@code local} or {@code external}. */
    private static String egress(final ModelProfileRef profileRef) {
        return (profileRef.external() ? EXTERNAL : LOCAL).getValue();
    }

    /** {@code cause}: why the header isn't a valid session id, or null when it's missing. */
    private static ApiException invalidSessionId(final @Nullable IllegalArgumentException cause) {
        return new ApiException(
                BAD_REQUEST,
                "invalid_request_error",
                "Missing or invalid required header X-Session-Id",
                null,
                cause
        );
    }
}
