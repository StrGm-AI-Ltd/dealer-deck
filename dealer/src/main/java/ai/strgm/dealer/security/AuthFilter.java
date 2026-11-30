package ai.strgm.dealer.security;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.service.ClientService;
import ai.strgm.util.AuthorizationHeaders;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Clients authenticate with their API key (D85), which {@link ClientService} looks up in DEALER's database: only an
 * active client gets in. The metrics key may read /metrics only.
 */
@Component
public class AuthFilter extends OncePerRequestFilter {
    public static final String CLIENT_ATTRIBUTE = "dealer.client";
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
        final var client = clientService.authenticate(apiKey);
        if (client.isPresent()) {
            request.setAttribute(CLIENT_ATTRIBUTE, client.get());
            chain.doFilter(request, response);
        } else if (properties.metricsKey().equals(apiKey) && request.getRequestURI().startsWith("/metrics")) {
            chain.doFilter(request, response);
        } else {
            response.setStatus(UNAUTHORIZED.value());
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":{\"message\":\"Invalid API key\",\"type\":\"authentication_error\"}}");
        }
    }
}
