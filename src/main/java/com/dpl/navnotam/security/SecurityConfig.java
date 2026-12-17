package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.header.writers.CrossOriginOpenerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter;

import java.io.IOException;
import java.util.Set;

/**
 * Who may do what. Everything needs a signed-in account except the sign-in page itself. Reading is for
 * every account; changing stored data, adding maps and the database view are for administrators only.
 * Controllers repeat the administrator checks, so a mistake here alone cannot open them.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final Set<String> PUBLIC = Set.of("/login.html", "/css/login.css", "/js/login.js", "/js/theme.js", "/error", "/api/health", "/api/auth/me");

    /**
     * Scripts and styles only from this application. Map drawing needs blob: workers and data:/blob:
     * images. Nothing may frame the page, and forms may only post back here. 'wasm-unsafe-eval' lets the
     * 3D globe compile its WebAssembly decoders; JavaScript eval() and new Function() stay blocked.
     */
    static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'self'",
            "script-src 'self' 'wasm-unsafe-eval'",
            "style-src 'self'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "connect-src 'self'",
            "worker-src 'self' blob:",
            "child-src 'self' blob:",
            "object-src 'none'",
            "base-uri 'none'",
            "form-action 'self'",
            "frame-ancestors 'none'");

    static boolean isPublic(String path) {
        return PUBLIC.contains(path);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, DatabaseAuthenticationProvider provider, SessionRegistry sessions,
                                            RateLimits limits, AppProperties properties) throws Exception {
        LoginThrottleFilter throttle = new LoginThrottleFilter(limits, properties);
        CookieCsrfTokenRepository csrfTokens = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfTokens.setCookieCustomizer(cookie -> cookie.sameSite("Strict"));

        http
                .authenticationProvider(provider)
                .authorizeHttpRequests(rules -> rules
                        // The page and the API share one origin, so no cross-origin preflight is ever needed, and
                        // OPTIONS would only list the methods a path takes.
                        .requestMatchers(HttpMethod.OPTIONS, "/**").denyAll()
                        .requestMatchers(PUBLIC.toArray(String[]::new)).permitAll()
                        .requestMatchers(HttpMethod.POST, LoginThrottleFilter.LOGIN_PATH).permitAll()
                        .requestMatchers("/admin.html", "/js/admin.js", "/css/admin.css", "/api/admin/**").hasRole(UserService.ADMIN)
                        .requestMatchers(HttpMethod.POST, "/api/documents", "/api/maps", "/api/maps/refresh").hasRole(UserService.ADMIN)
                        .requestMatchers(HttpMethod.GET, "/**").authenticated()
                        .requestMatchers(HttpMethod.HEAD, "/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/documents/preview", "/api/preview", "/api/auth/password", "/api/auth/logout").authenticated()
                        // Routes: who may change or delete which route is checked against its owner in RouteService.
                        .requestMatchers(HttpMethod.POST, "/api/routes", "/api/routes/plan", "/api/routes/avoid", "/api/routes/auto").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/routes/*").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/routes/*").authenticated()
                        // Watches and alerts: each account reaches only its own, checked in AlertService.
                        .requestMatchers(HttpMethod.POST, "/api/watches", "/api/watches/*/enabled", "/api/alerts/seen").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/watches/*").authenticated()
                        // Flights and aircraft profiles: owner checks in FlightService and AircraftProfiles.
                        .requestMatchers(HttpMethod.POST, "/api/flights", "/api/flights/plan", "/api/flights/ofp", "/api/flights/import",
                                "/api/aircraft").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/flights/*").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/flights/*", "/api/aircraft/*").authenticated()
                        // The briefing PDF: built from the same filters as the list, nothing stored.
                        .requestMatchers(HttpMethod.POST, "/api/briefing").authenticated()
                        // Drawing and playing a route: worked out from what is sent, nothing stored.
                        .requestMatchers(HttpMethod.POST, "/gis/route", "/api/scene/journey").authenticated()
                        // Anything not named above, such as PUT or DELETE on a path with no such action, is refused outright.
                        .anyRequest().denyAll())
                // The page reads the XSRF-TOKEN cookie and sends it back as a header on every change.
                .csrf(csrf -> csrf.spa().csrfTokenRepository(csrfTokens))
                .formLogin(form -> form
                        .loginPage("/login.html")
                        .loginProcessingUrl(LoginThrottleFilter.LOGIN_PATH)
                        .successHandler((request, response, authentication) -> currentUser(response, authentication, properties))
                        .failureHandler((request, response, exception) -> {
                            throttle.recordFailure(request);
                            SecurityResponses.json(response, 401, DatabaseAuthenticationProvider.FAILURE);
                        }))
                .logout(logout -> logout
                        .logoutUrl("/api/auth/logout")
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .deleteCookies(SecurityBeans.SESSION_COOKIE, "XSRF-TOKEN")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_NO_CONTENT)))
                .sessionManagement(session -> session
                        .sessionFixation(fixation -> fixation.changeSessionId())
                        .maximumSessions(-1)
                        .sessionRegistry(sessions)
                        .expiredSessionStrategy(event -> SecurityResponses.json(event.getResponse(), 401,
                                "Your session was ended, for example because your account changed. Sign in again.", "signedOut")))
                // After signing in, people always land on the main page. Remembering the page they asked
                // for would also let a crafted link send them somewhere unexpected.
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> {
                            if (SecurityResponses.isApi(request)) {
                                SecurityResponses.json(response, 401, "Sign in to continue.", "signedOut");
                            } else {
                                response.sendRedirect(request.getContextPath() + "/login.html");
                            }
                        })
                        .accessDeniedHandler((request, response, exception) -> {
                            if (SecurityResponses.isApi(request)) {
                                SecurityResponses.json(response, 403, "Your account is not allowed to do this.");
                            } else {
                                response.sendRedirect(request.getContextPath() + "/");
                            }
                        }))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN))
                        .crossOriginOpenerPolicy(coop -> coop.policy(CrossOriginOpenerPolicyHeaderWriter.CrossOriginOpenerPolicy.SAME_ORIGIN))
                        .crossOriginResourcePolicy(corp -> corp.policy(CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy.SAME_ORIGIN))
                        .httpStrictTransportSecurity(hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(31_536_000))
                        .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy",
                                "camera=(), microphone=(), geolocation=(), payment=(), usb=(), serial=(), bluetooth=(), interest-cohort=()")))
                .addFilterBefore(new RequestSizeFilter(), org.springframework.security.web.csrf.CsrfFilter.class)
                .addFilterBefore(throttle, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new AccountStateFilter(limits, properties.security().sessionMaxLifetime()), AuthorizationFilter.class);
        return http.build();
    }

    /** The signed-in account as the page needs it. Also the answer to a successful sign-in. */
    static void currentUser(HttpServletResponse response, Authentication authentication, AppProperties properties) throws IOException {
        response.setStatus(200);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        String role = authentication.getAuthorities().stream().map(a -> a.getAuthority())
                .filter(a -> a.startsWith("ROLE_")).map(a -> a.substring(5)).findFirst().orElse(UserService.USER);
        boolean mustChange = authentication.getAuthorities().stream()
                .anyMatch(a -> DatabaseAuthenticationProvider.PASSWORD_CHANGE_REQUIRED.equals(a.getAuthority()));
        boolean belowPolicy = authentication.getAuthorities().stream()
                .anyMatch(a -> DatabaseAuthenticationProvider.PASSWORD_BELOW_POLICY.equals(a.getAuthority()));
        // The user name has already passed the account name rule, so it needs no escaping here.
        response.getWriter().write("{\"signedIn\":true,\"username\":\"" + authentication.getName() + "\",\"role\":\"" + role
                + "\",\"mustChangePassword\":" + mustChange + ",\"passwordBelowPolicy\":" + belowPolicy
                + ",\"sessionMinutes\":" + properties.security().sessionTimeout().toMinutes() + "}");
    }

    static boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream().anyMatch(a -> ("ROLE_" + UserService.ADMIN).equals(a.getAuthority()));
    }

    static String name(HttpServletRequest request) {
        return request.getUserPrincipal() == null ? null : request.getUserPrincipal().getName();
    }
}
