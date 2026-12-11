package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Makes sure someone can administer the application.
 * <ul>
 * <li>With no active administrator, one is created: from ADMIN_USER and ADMIN_PASSWORD when a valid
 * password is given, otherwise with a random one-time password written to a file only the server can read.</li>
 * <li>RESET_ADMIN=name gives that account a new one-time password the same way, for when every
 * administrator is locked out. It needs access to the server itself, so it cannot be triggered remotely.</li>
 * </ul>
 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserService users;
    private final AuditLog audit;
    private final InitialAdminPassword initialPassword;
    private final AppProperties properties;

    public AdminBootstrap(UserService users, AuditLog audit, InitialAdminPassword initialPassword, AppProperties properties) {
        this.users = users;
        this.audit = audit;
        this.initialPassword = initialPassword;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        String reset = properties.security().resetAdmin();
        if (reset != null && !reset.isBlank()) {
            resetFromServer(UserService.normalize(reset));
        }
        if (users.anyEnabledAdmin()) {
            return;
        }
        String username = UserService.normalize(properties.admin().username());
        if (username.isEmpty()) {
            username = "admin";
        }
        String configured = properties.admin().password();
        if (configured != null && !configured.isBlank()) {
            try {
                PasswordPolicy.check(configured, username);
                createOrRestore(username, configured, false);
                log.warn("Administrator account '{}' was set up from ADMIN_PASSWORD. Remove that setting now it has been used.", username);
                return;
            } catch (IllegalArgumentException e) {
                log.error("ADMIN_PASSWORD was not used: {} A one-time password is generated instead.", e.getMessage());
            }
        }
        // The file is written first: if it cannot be, no account is left with a password nobody knows.
        String password = InitialAdminPassword.generateFor(username);
        initialPassword.write(username, password);
        createOrRestore(username, password, true);
    }

    private void createOrRestore(String username, String password, boolean mustChange) {
        if (users.find(username).isPresent()) {
            users.setPasswordFromServer(username, password, mustChange);
            audit.record("server", "ADMIN_RESTORED", username, "no active administrator existed");
        } else {
            users.create("server", username, password, UserService.ADMIN, mustChange);
        }
    }

    private void resetFromServer(String username) throws Exception {
        if (users.find(username).isEmpty()) {
            log.error("RESET_ADMIN names '{}', but there is no such account. Nothing was changed.", username);
            return;
        }
        String password = InitialAdminPassword.generateFor(username);
        initialPassword.write(username, password);
        users.setPasswordFromServer(username, password, true);
        audit.record("server", "ADMIN_RESET_FROM_SERVER", username, "RESET_ADMIN was set at start-up");
        log.warn("RESET_ADMIN gave '{}' a new one-time password. Remove RESET_ADMIN before the next start.", username);
    }
}
