package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Accounts. Every change that affects what someone may do also ends that person's open sessions, so a
 * disabled, deleted or demoted account, or one whose password was reset, cannot carry on in an old tab.
 */
@Service
public class UserService {

    public static final String ADMIN = "ADMIN";
    public static final String USER = "USER";
    private static final Pattern USERNAME = Pattern.compile("[a-z0-9][a-z0-9._-]{2,31}");

    public record AppUser(long id, String username, String passwordHash, String role, boolean enabled,
                          boolean mustChangePassword, int failedAttempts, Instant lockedUntil) {

        public boolean lockedAt(Instant now) {
            return lockedUntil != null && lockedUntil.isAfter(now);
        }
    }

    private static final RowMapper<AppUser> ROW = (rs, i) -> new AppUser(rs.getLong("id"), rs.getString("username"),
            rs.getString("password_hash"), rs.getString("role"), rs.getBoolean("enabled"), rs.getBoolean("must_change_password"),
            rs.getInt("failed_attempts"), instant(rs.getTimestamp("locked_until")));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final PasswordEncoder encoder;
    private final SessionRegistry sessions;
    private final AuditLog audit;
    private final int maxFailedLogins;
    private final Duration lockout;

    public UserService(JdbcTemplate jdbc, TransactionTemplate transactions, PasswordEncoder encoder, SessionRegistry sessions,
                       AuditLog audit, AppProperties properties) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.encoder = encoder;
        this.sessions = sessions;
        this.audit = audit;
        this.maxFailedLogins = properties.security().maxFailedLogins();
        this.lockout = properties.security().lockout();
    }

    /** User names are compared in lower case, so "Admin" and "admin" are the same account. */
    public static String normalize(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    public Optional<AppUser> find(String username) {
        return jdbc.query("SELECT * FROM auth.app_user WHERE username = ?", ROW, normalize(username)).stream().findFirst();
    }

    private AppUser byId(long id) {
        return jdbc.query("SELECT * FROM auth.app_user WHERE id = ?", ROW, id).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No such user."));
    }

    public boolean anyEnabledAdmin() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM auth.app_user WHERE role = 'ADMIN' AND enabled", Integer.class);
        return count != null && count > 0;
    }

    public List<Map<String, Object>> list() {
        Instant now = Instant.now();
        return jdbc.query("""
                SELECT id, username, role, enabled, must_change_password, failed_attempts, locked_until, created_at, created_by,
                       password_changed_at, last_login_at
                FROM auth.app_user ORDER BY role, username
                """, (rs, i) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("username", rs.getString("username"));
            row.put("role", rs.getString("role"));
            row.put("enabled", rs.getBoolean("enabled"));
            row.put("mustChangePassword", rs.getBoolean("must_change_password"));
            Instant locked = instant(rs.getTimestamp("locked_until"));
            row.put("lockedUntil", locked != null && locked.isAfter(now) ? locked.toString() : null);
            row.put("createdAt", text(rs.getTimestamp("created_at")));
            row.put("createdBy", rs.getString("created_by"));
            row.put("passwordChangedAt", text(rs.getTimestamp("password_changed_at")));
            row.put("lastLoginAt", text(rs.getTimestamp("last_login_at")));
            row.put("activeSessions", sessions.getAllSessions(principal(rs.getString("username")), false).size());
            return row;
        });
    }

    public long create(String actor, String rawUsername, String password, String role, boolean mustChange) {
        String username = normalize(rawUsername);
        if (!USERNAME.matcher(username).matches()) {
            throw new IllegalArgumentException("A user name has 3 to 32 characters: lower-case letters, digits, dots, hyphens and underscores, starting with a letter or digit.");
        }
        String checkedRole = role(role);
        PasswordPolicy.check(password, username);
        try {
            Long id = jdbc.queryForObject("""
                    INSERT INTO auth.app_user (username, password_hash, role, must_change_password, created_by)
                    VALUES (?, ?, ?, ?, ?) RETURNING id
                    """, Long.class, username, encoder.encode(password), checkedRole, mustChange, actor);
            audit.record(actor, "USER_CREATED", username, "role " + checkedRole);
            return id;
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("A user with this name already exists.");
        }
    }

    /** An administrator's reset. The person must choose their own password at the next sign-in. */
    public void resetPassword(String actor, long id, String password) {
        AppUser user = byId(id);
        PasswordPolicy.check(password, user.username());
        jdbc.update("""
                UPDATE auth.app_user SET password_hash = ?, must_change_password = TRUE, failed_attempts = 0, locked_until = NULL,
                       password_changed_at = now() WHERE id = ?
                """, encoder.encode(password), id);
        endSessions(user.username(), java.util.Set.of());
        audit.record(actor, "PASSWORD_RESET", user.username(), null);
    }

    /** The person's own change. Their other sessions end, and this one carries on. */
    public void changeOwnPassword(String username, String current, String replacement, java.util.Set<String> keepSessionIds) {
        AppUser user = find(username).orElseThrow(() -> new IllegalArgumentException("No such user."));
        if (current == null || !encoder.matches(current, user.passwordHash())) {
            audit.record(username, "PASSWORD_CHANGE_FAILED", username, "wrong current password");
            throw new IllegalArgumentException("The current password is not correct.");
        }
        if (current.equals(replacement)) {
            throw new IllegalArgumentException("Choose a password different from the current one.");
        }
        PasswordPolicy.check(replacement, user.username());
        jdbc.update("UPDATE auth.app_user SET password_hash = ?, must_change_password = FALSE, password_changed_at = now() WHERE id = ?",
                encoder.encode(replacement), user.id());
        endSessions(user.username(), keepSessionIds);
        audit.record(username, "PASSWORD_CHANGED", username, null);
    }

    public void setEnabled(String actor, long id, boolean enabled) {
        AppUser user = guardedAdminChange(actor, id, () -> {
            AppUser target = byId(id);
            if (!enabled) {
                refuseSelf(actor, target, "disable");
                refuseLastAdmin(target);
            }
            jdbc.update("UPDATE auth.app_user SET enabled = ?, failed_attempts = 0, locked_until = NULL WHERE id = ?", enabled, id);
            return target;
        });
        if (!enabled) {
            endSessions(user.username(), java.util.Set.of());
        }
        audit.record(actor, enabled ? "USER_ENABLED" : "USER_DISABLED", user.username(), null);
    }

    public void setRole(String actor, long id, String role) {
        String checkedRole = role(role);
        AppUser user = guardedAdminChange(actor, id, () -> {
            AppUser target = byId(id);
            if (!checkedRole.equals(ADMIN)) {
                refuseSelf(actor, target, "remove administrator rights from");
                refuseLastAdmin(target);
            }
            jdbc.update("UPDATE auth.app_user SET role = ? WHERE id = ?", checkedRole, id);
            return target;
        });
        if (!user.role().equals(checkedRole)) {
            endSessions(user.username(), java.util.Set.of());
            audit.record(actor, "ROLE_CHANGED", user.username(), user.role() + " to " + checkedRole);
        }
    }

    public void unlock(String actor, long id) {
        AppUser user = byId(id);
        jdbc.update("UPDATE auth.app_user SET failed_attempts = 0, locked_until = NULL WHERE id = ?", id);
        audit.record(actor, "USER_UNLOCKED", user.username(), null);
    }

    public void delete(String actor, long id) {
        AppUser user = guardedAdminChange(actor, id, () -> {
            AppUser target = byId(id);
            refuseSelf(actor, target, "delete");
            refuseLastAdmin(target);
            jdbc.update("DELETE FROM auth.app_user WHERE id = ?", id);
            return target;
        });
        endSessions(user.username(), java.util.Set.of());
        audit.record(actor, "USER_DELETED", user.username(), null);
    }

    /** Counts a wrong password. Enough of them in a row lock the account for a while. */
    public void recordFailure(AppUser user) {
        Integer attempts = jdbc.queryForObject("""
                UPDATE auth.app_user SET failed_attempts = failed_attempts + 1 WHERE id = ? RETURNING failed_attempts
                """, Integer.class, user.id());
        if (attempts != null && attempts >= maxFailedLogins) {
            jdbc.update("UPDATE auth.app_user SET failed_attempts = 0, locked_until = ? WHERE id = ?",
                    Timestamp.from(Instant.now().plus(lockout)), user.id());
            audit.record(user.username(), "ACCOUNT_LOCKED", user.username(), attempts + " wrong passwords in a row, locked for " + lockout.toMinutes() + " minutes");
        }
    }

    public void recordSuccess(AppUser user, String upgradedHash) {
        if (upgradedHash != null) {
            jdbc.update("UPDATE auth.app_user SET password_hash = ? WHERE id = ?", upgradedHash, user.id());
        }
        jdbc.update("UPDATE auth.app_user SET failed_attempts = 0, locked_until = NULL, last_login_at = now() WHERE id = ?", user.id());
    }

    /** A password that met older, weaker rules still signs in, but must be replaced before anything else. */
    public void requirePasswordChange(AppUser user, String reason) {
        jdbc.update("UPDATE auth.app_user SET must_change_password = TRUE WHERE id = ?", user.id());
        audit.record(user.username(), "PASSWORD_CHANGE_REQUIRED", user.username(), reason);
    }

    /** Used at start-up to recover access to an administrator account from the server itself. */
    void setPasswordFromServer(String username, String password, boolean mustChange) {
        jdbc.update("""
                UPDATE auth.app_user SET password_hash = ?, must_change_password = ?, enabled = TRUE, role = 'ADMIN',
                       failed_attempts = 0, locked_until = NULL, password_changed_at = now() WHERE username = ?
                """, encoder.encode(password), mustChange, normalize(username));
        endSessions(normalize(username), java.util.Set.of());
    }

    /**
     * Changes that could leave nobody able to administer run under a table lock, so two administrators
     * acting at once cannot each remove the other's rights.
     */
    private AppUser guardedAdminChange(String actor, long id, Supplier<AppUser> change) {
        return transactions.execute(status -> {
            jdbc.execute("LOCK TABLE auth.app_user IN SHARE ROW EXCLUSIVE MODE");
            return change.get();
        });
    }

    private static void refuseSelf(String actor, AppUser target, String action) {
        if (target.username().equals(normalize(actor))) {
            throw new IllegalArgumentException("You cannot " + action + " your own account. Ask another administrator.");
        }
    }

    private void refuseLastAdmin(AppUser target) {
        if (!target.role().equals(ADMIN) || !target.enabled()) {
            return;
        }
        Integer others = jdbc.queryForObject("SELECT count(*) FROM auth.app_user WHERE role = 'ADMIN' AND enabled AND id <> ?", Integer.class, target.id());
        if (others == null || others == 0) {
            throw new IllegalArgumentException("This is the only active administrator. Make another user an administrator first.");
        }
    }

    private void endSessions(String username, java.util.Set<String> keepSessionIds) {
        for (SessionInformation session : sessions.getAllSessions(principal(username), false)) {
            if (!keepSessionIds.contains(session.getSessionId())) {
                session.expireNow();
            }
        }
    }

    /** Sessions are registered under this principal, which compares by user name alone. */
    static User principal(String username) {
        return new User(username, "", List.of());
    }

    private static String role(String role) {
        String value = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        if (!value.equals(ADMIN) && !value.equals(USER)) {
            throw new IllegalArgumentException("The role must be ADMIN or USER.");
        }
        return value;
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String text(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }
}
