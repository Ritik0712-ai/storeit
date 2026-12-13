package com.cloudvault.security;

import com.cloudvault.entity.User;
import com.cloudvault.service.SentinelTelemetryService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Captures 401/403/429/5xx security telemetry across all StoreIt routes without duplicating
 * events already emitted by controller-level hooks (SentinelTelemetryService.EMITTED_ATTR).
 */
@Component
@RequiredArgsConstructor
public class SentinelSecurityFilter extends OncePerRequestFilter {

    private final SentinelTelemetryService sentinelTelemetry;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (Boolean.TRUE.equals(request.getAttribute(SentinelTelemetryService.EMITTED_ATTR))) {
                return;
            }
            int code = response.getStatus();
            if (code == 401 || code == 403 || code == 429 || code >= 500) {
                String path = request.getRequestURI();
                boolean isAdmin = path != null && (path.startsWith("/admin") || path.startsWith("/api/v1/admin"));
                String type = code == 429 ? "api.rate_limit_exceeded"
                        : code >= 500 ? "api.error_spike"
                        : isAdmin ? "api.restricted_endpoint_access"
                        : code == 403 ? "authorization.denied"
                        : "authentication.failure";

                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("method", request.getMethod());
                attrs.put("status_code", code);
                attrs.put("admin_route", isAdmin);

                sentinelTelemetry.emit(
                        type,
                        "failure",
                        resolveActorEmail(),
                        "http_endpoint",
                        path,
                        attrs,
                        request
                );
            }
        }
    }

    private String resolveActorEmail() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return null;
        Object principal = auth.getPrincipal();
        if (principal instanceof User u) return u.getEmail();
        if (principal instanceof UserPrincipal up) return up.getEmail();
        String name = auth.getName();
        return (name == null || "anonymousUser".equals(name)) ? null : name;
    }
}
