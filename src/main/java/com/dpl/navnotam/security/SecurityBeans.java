package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import jakarta.servlet.SessionCookieConfig;
import jakarta.servlet.SessionTrackingMode;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.servlet.ConfigurableServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.security.SpringSessionBackedSessionRegistry;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.net.InetAddress;
import java.util.EnumSet;
import java.util.Map;

/** Beans the security set-up and the account service both need, kept apart so neither depends on the other. */
@Configuration
public class SecurityBeans {

    static final String SESSION_COOKIE = "NAVNOTAM_SESSION";
    private static final int BCRYPT_STRENGTH = 12;

    /** bcrypt at cost 12. The {bcrypt} prefix lets a stronger scheme be adopted later without locking anyone out. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new DelegatingPasswordEncoder("bcrypt", Map.of("bcrypt", new BCryptPasswordEncoder(BCRYPT_STRENGTH)));
    }

    /**
     * Sessions are stored in PostgreSQL (auth.spring_session), so this registry sees every session of an
     * account on every application server. Ending them, when an account is disabled or its password
     * changes, therefore works however many servers there are.
     */
    @Bean
    <S extends Session> SessionRegistry sessionRegistry(FindByIndexNameSessionRepository<S> sessions) {
        return new SpringSessionBackedSessionRegistry<>(sessions);
    }

    /**
     * The session cookie, set here rather than through server.servlet.* so it is the same when the WAR runs
     * in an external Tomcat: HttpOnly, SameSite=Strict, Secure whenever the request came over HTTPS.
     */
    @Bean
    CookieSerializer cookieSerializer() {
        DefaultCookieSerializer cookie = new DefaultCookieSerializer();
        cookie.setCookieName(SESSION_COOKIE);
        cookie.setUseHttpOnlyCookie(true);
        cookie.setSameSite("Strict");
        cookie.setCookiePath(null);
        return cookie;
    }

    /**
     * Session cookie rules, set on the servlet context so they also hold when the WAR runs in an external
     * Tomcat, where server.servlet.* settings do not apply. Sessions are carried by cookie only, never in URLs.
     */
    @Bean
    ServletContextInitializer sessionCookieRules(AppProperties properties) {
        return context -> {
            context.setSessionTrackingModes(EnumSet.of(SessionTrackingMode.COOKIE));
            context.setSessionTimeout((int) Math.max(1, properties.security().sessionTimeout().toMinutes()));
            SessionCookieConfig cookie = context.getSessionCookieConfig();
            cookie.setName(SESSION_COOKIE);
            cookie.setHttpOnly(true);
            cookie.setAttribute("SameSite", "Strict");
        };
    }

    /**
     * Refuses to start the built-in server on a network address without HTTPS, since sign-in passwords
     * would then cross the network readable by anyone on it. HTTPS here, or a TLS proxy in front (which
     * the forwarded-headers setting declares), satisfies it. An operator can still override deliberately.
     */
    @Bean
    WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> insecureNetworkGuard(AppProperties properties,
                                                                                       org.springframework.core.env.Environment environment) {
        // Only called for the built-in server. An external Tomcat has its own connector and TLS settings.
        return factory -> {
            InetAddress address = address(environment.getProperty("server.address"));
            boolean onlyThisComputer = address != null && address.isLoopbackAddress();
            boolean https = environment.getProperty("server.ssl.enabled", Boolean.class, true)
                    && (environment.containsProperty("server.ssl.key-store") || environment.containsProperty("server.ssl.bundle")
                    || environment.containsProperty("server.ssl.certificate"));
            boolean behindProxy = environment.containsProperty("server.forward-headers-strategy")
                    && !"none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy"));
            if (!onlyThisComputer && !https && !behindProxy && !properties.security().allowInsecureHttp()) {
                throw new IllegalStateException("Refusing to listen on " + (address == null ? "all network addresses" : address.getHostAddress())
                        + " without HTTPS, because passwords would cross the network unencrypted. Set up HTTPS (SERVER_SSL_*), put the"
                        + " application behind an HTTPS proxy (SERVER_FORWARD_HEADERS_STRATEGY=native), or listen on this computer only"
                        + " (SERVER_ADDRESS=127.0.0.1). In services.ini: APP_HTTPS_CERT, APP_BEHIND_PROXY=yes, or APP_HOST=127.0.0.1; APP_ALLOW_HTTP=yes overrides this check.");
            }
        };
    }

    /** The configured listening address, or null for all addresses. A name that does not resolve counts as all. */
    private static InetAddress address(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return InetAddress.getByName(configured.trim());
        } catch (java.net.UnknownHostException e) {
            return null;
        }
    }
}
