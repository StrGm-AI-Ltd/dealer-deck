package com.strgmai.worker.security;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.strgmai.util.AuthorizationHeaders;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.mapper.WorkerApiMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Every worker endpoint requires the worker's own key, except the API document. Only the worker's DECK server has the
 * key. At startup, the key is read once from its file. The key is compared in constant time. The exemption matches the
 * raw path whole, so a {@code ..}, a {@code ;} or an encoded character can't make another request look like the
 * document.
 */
@Component
public class WorkerKeyFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(WorkerKeyFilter.class);
    private static final String BEARER = "Bearer";
    /** What anyone may read without the key: worker.yaml, and the shared schemas it refers to. */
    private static final Set<String> DOCUMENTS = Set.of(
            "/openapi/worker.yaml",
            "/openapi/common.yaml"
    );

    private final byte[] workerKey;
    private final String unauthorizedBody;

    public WorkerKeyFilter(final WorkerProperties properties, final ObjectMapper mapper) {
        try {
            this.workerKey = Files.readString(properties.keyFile()).strip().getBytes(UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The worker's key can't be read from " + properties.keyFile(),
                    exception
            );
        }
        if (workerKey.length == 0) {
            throw new IllegalStateException(
                    "The worker's key file " + properties.keyFile() + " is empty"
            );
        }
        this.unauthorizedBody = mapper.writeValueAsString(
                WorkerApiMapper.errorResponse(
                        "Missing or invalid worker key",
                        "authentication_error",
                        null
                )
        );
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        // OncePerRequestFilter already skips an error dispatch, so /error needs no exemption of its own
        final var method = request.getMethod();
        final var reads = "GET".equals(method) || "HEAD".equals(method);
        return reads && DOCUMENTS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain
    ) throws ServletException, IOException {
        final var presentedKey = AuthorizationHeaders.apiKeyIn(
                request.getHeader(HttpHeaders.AUTHORIZATION)
        );
        if (presentedKey == null || !MessageDigest.isEqual(workerKey, presentedKey.getBytes(UTF_8))) {
            // never the key itself: only that the key was missing or wrong
            log.warn(
                    "Refused {} {} from {}: {} worker key",
                    request.getMethod(),
                    request.getRequestURI(),
                    request.getRemoteAddr(),
                    presentedKey == null ? "no" : "a wrong"
            );
            response.setStatus(UNAUTHORIZED.value());
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, BEARER);
            response.setContentType(APPLICATION_JSON_VALUE);
            response.getWriter().write(unauthorizedBody);
            return;
        }
        chain.doFilter(request, response);
    }
}
