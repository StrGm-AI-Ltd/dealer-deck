package com.strgmai.dealer.security;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.util.AuthorizationHeaders;
import com.strgmai.util.RequestPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Clients authenticate with their API key (D85). The metrics key may read only /metrics. */
@Component
public class AuthFilter extends OncePerRequestFilter {
    public static final String CLIENT_CONFIG_ATTRIBUTE = "dealer.client";
    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);
    private final DealerProperties properties;

    public AuthFilter(final DealerProperties properties) {
        this.properties = properties;
        if (properties.clients().isEmpty()) {
            log.warn("DEALER has no clients (dealer.clients), so it refuses every chat");
        }
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        return RequestPaths.isOpen(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain
    ) throws ServletException, IOException {
        final var presentedKey = AuthorizationHeaders.apiKeyIn(request.getHeader("Authorization"));
        final var clientConfig = properties.clients().stream()
                .filter(candidate -> candidate.key().matches(presentedKey))
                .findFirst();
        if (clientConfig.isPresent()) {
            request.setAttribute(CLIENT_CONFIG_ATTRIBUTE, clientConfig.get());
            chain.doFilter(request, response);
        } else if (properties.metricsKey().matches(presentedKey)
                && RequestPaths.isPlainPathUnder(request.getRequestURI(), "/metrics")) {
            chain.doFilter(request, response);
        } else {
            response.setStatus(UNAUTHORIZED.value());
            response.setContentType("application/json");
            response.getWriter()
                    .write(
                            "{\"error\":{\"message\":\"Invalid API key\",\"type\":\"authentication_error\"}}"
                    );
        }
    }
}
