package ai.strgm.dealer.security;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.service.ClientService;
import ai.strgm.util.AuthorizationHeaders;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.MessageDigest;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Clients authenticate with their API key (D85), which {@link ClientService} looks up in DEALER's database: only an
 * active client gets in. The metrics key may read /metrics only, and the admin key the client management API
 * ({@code /admin/*}) only.
 */
@Component
public class AuthFilter extends OncePerRequestFilter {
    public static final String CLIENT_ATTRIBUTE = "dealer.client";
    private static final String ADMIN_PATH = "/admin/";
    private final DealerProperties properties;
    private final ClientService clientService;

    public AuthFilter(final DealerProperties properties, final ClientService clientService) {
        this.properties = properties;
        this.clientService = clientService;
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        final var path = request.getRequestURI();
        return path.startsWith("/actuator") || path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs")
                || path.startsWith("/openapi/") || path.equals("/error") || path.equals("/favicon.ico");
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain
    ) throws ServletException, IOException {
        final var apiKey = AuthorizationHeaders.apiKeyIn(request.getHeader("Authorization"));
        if (request.getRequestURI().startsWith(ADMIN_PATH)) {
            filterAdminRequest(apiKey, request, response, chain);
            return;
        }
        final var client = clientService.authenticate(apiKey);
        if (client.isPresent()) {
            request.setAttribute(CLIENT_ATTRIBUTE, client.get());
            chain.doFilter(request, response);
        } else if (properties.metricsKey().equals(apiKey) && request.getRequestURI().startsWith("/metrics")) {
            chain.doFilter(request, response);
        } else {
            refuse(response, UNAUTHORIZED, "Invalid API key", "authentication_error");
        }
    }

    /** The admin key gets in; a client's key or the metrics key is known, but can't manage clients. */
    private void filterAdminRequest(
            final @Nullable String apiKey,
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain
    ) throws ServletException, IOException {
        if (isAdminKey(apiKey)) {
            chain.doFilter(request, response);
        } else if (properties.metricsKey().equals(apiKey) || clientService.authenticate(apiKey).isPresent()) {
            refuse(response, FORBIDDEN, "This key can't manage clients", "permission_error");
        } else {
            refuse(response, UNAUTHORIZED, "Invalid API key", "authentication_error");
        }
    }

    /** Compared in constant time, so the time an answer takes says nothing about how much of the key was right. */
    private boolean isAdminKey(final @Nullable String apiKey) {
        return apiKey != null && !properties.adminKey().isBlank()
                && MessageDigest.isEqual(properties.adminKey().getBytes(UTF_8), apiKey.getBytes(UTF_8));
    }

    private static void refuse(
            final HttpServletResponse response,
            final HttpStatus status,
            final String message,
            final String type
    ) throws IOException {
        response.setStatus(status.value());
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":{\"message\":\"" + message + "\",\"type\":\"" + type + "\"}}");
    }
}
