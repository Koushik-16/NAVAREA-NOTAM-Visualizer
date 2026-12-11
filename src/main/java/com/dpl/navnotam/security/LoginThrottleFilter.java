package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

/**
 * Refuses sign-in attempts from a network address that has failed too often recently. The per-account
 * lockout stops guessing one password; this stops one address trying many accounts.
 */
public class LoginThrottleFilter extends OncePerRequestFilter {

    static final String LOGIN_PATH = "/api/auth/login";

    private final RateLimits limits;
    private final int maxFailures;
    private final Duration window;

    public LoginThrottleFilter(RateLimits limits, AppProperties properties) {
        this.limits = limits;
        this.maxFailures = properties.security().maxFailedLoginsPerAddress();
        this.window = properties.security().lockout();
    }

    static String key(HttpServletRequest request) {
        return "login-fail:" + request.getRemoteAddr();
    }

    void recordFailure(HttpServletRequest request) {
        limits.add(key(request));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !("POST".equals(request.getMethod()) && LOGIN_PATH.equals(SecurityResponses.path(request)));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (limits.count(key(request), window) >= maxFailures) {
            // Not written to the security log: each failure that led here already was, and a flood must not fill it.
            response.setHeader("Retry-After", String.valueOf(window.toSeconds()));
            SecurityResponses.json(response, 429, "Too many failed sign-ins from this address. Wait " + window.toMinutes() + " minutes and try again.");
            return;
        }
        chain.doFilter(request, response);
    }
}
