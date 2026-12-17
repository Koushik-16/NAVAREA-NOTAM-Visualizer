package com.dpl.navnotam.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;

/**
 * Runs for signed-in requests. Someone who still has to replace a password chosen by an administrator
 * can do nothing else until they have. Costly requests are limited per person, so one account cannot
 * keep the server busy for everyone else.
 */
public class AccountStateFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED_DURING_CHANGE = Set.of("/api/auth/me", "/api/auth/password", "/api/auth/logout");
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final RateLimits limits;
    private final Duration maxLifetime;

    public AccountStateFilter(RateLimits limits, Duration maxLifetime) {
        this.limits = limits;
        this.maxLifetime = maxLifetime;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()) {
            chain.doFilter(request, response);
            return;
        }
        // A session ends after its maximum lifetime even while in use, so a stolen session cookie cannot be
        // kept alive indefinitely by activity.
        HttpSession session = request.getSession(false);
        if (session != null && System.currentTimeMillis() - session.getCreationTime() > maxLifetime.toMillis()) {
            session.invalidate();
            SecurityContextHolder.clearContext();
            if (SecurityResponses.isApi(request)) {
                SecurityResponses.json(response, 401, "Your session reached its maximum length. Sign in again.", "signedOut");
            } else {
                response.sendRedirect(request.getContextPath() + "/login.html");
            }
            return;
        }
        String path = SecurityResponses.path(request);
        boolean mustChange = auth.getAuthorities().stream().anyMatch(a -> DatabaseAuthenticationProvider.PASSWORD_CHANGE_REQUIRED.equals(a.getAuthority()));
        if (mustChange && !ALLOWED_DURING_CHANGE.contains(path) && !SecurityConfig.isPublic(path)) {
            if (SecurityResponses.isApi(request)) {
                SecurityResponses.json(response, 403, "Choose a new password before continuing.", "passwordChangeRequired");
            } else {
                response.sendRedirect(request.getContextPath() + "/login.html");
            }
            return;
        }
        int limit = limitFor(request.getMethod(), path);
        if (limit > 0 && !limits.tryAcquire("user:" + auth.getName() + ":" + bucket(path), limit, MINUTE)) {
            response.setHeader("Retry-After", "60");
            SecurityResponses.json(response, 429, "Too many requests of this kind. Wait a minute and try again.");
            return;
        }
        chain.doFilter(request, response);
    }

    /** Requests per minute per person for costly work, or 0 for no limit. */
    static int limitFor(String method, String path) {
        if ("POST".equals(method)) {
            return switch (path) {
                case "/api/documents/preview", "/api/documents" -> 30;
                case "/api/preview" -> 60;
                case "/api/auth/password" -> 10;
                case "/gis/route" -> 240;
                case "/api/scene/journey" -> 60;
                default -> path.startsWith("/api/admin/") ? 60 : 0;
            };
        }
        return path.startsWith("/api/warnings/export") ? 20 : 0;
    }

    private static String bucket(String path) {
        return path.startsWith("/api/warnings/export") ? "export" : path;
    }
}
