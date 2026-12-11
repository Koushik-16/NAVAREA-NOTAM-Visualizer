package com.dpl.navnotam.security;

import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Checks a sign-in against the accounts table. Every attempt costs one full password hash, whether the
 * name exists or not, and every failure gives the same answer, so neither timing nor wording reveals
 * which names exist or which accounts are locked or disabled.
 */
@Component
public class DatabaseAuthenticationProvider implements AuthenticationProvider {

    /** Held while the person still has to replace a password someone else chose. */
    public static final String PASSWORD_CHANGE_REQUIRED = "PASSWORD_CHANGE_REQUIRED";
    public static final String FAILURE = "The user name or password is not correct, or the account is locked or disabled.";
    private static final int MAX_INPUT = 256;

    private final UserService users;
    private final PasswordEncoder encoder;
    private final AuditLog audit;
    private final String dummyHash;

    public DatabaseAuthenticationProvider(UserService users, PasswordEncoder encoder, AuditLog audit) {
        this.users = users;
        this.encoder = encoder;
        this.audit = audit;
        this.dummyHash = encoder.encode("timing-equaliser-not-a-real-password");
    }

    @Override
    public Authentication authenticate(Authentication authentication) {
        String name = UserService.normalize(authentication.getName());
        Object credentials = authentication.getCredentials();
        String password = credentials == null ? "" : credentials.toString();
        if (name.isEmpty() || name.length() > MAX_INPUT || password.length() > MAX_INPUT) {
            encoder.matches("x", dummyHash);
            throw new BadCredentialsException(FAILURE);
        }
        Optional<UserService.AppUser> found = users.find(name);
        boolean matches = encoder.matches(password, found.map(UserService.AppUser::passwordHash).orElse(dummyHash));
        if (found.isEmpty()) {
            audit.record(name, "LOGIN_FAILED", name, "unknown user");
            throw new BadCredentialsException(FAILURE);
        }
        UserService.AppUser user = found.get();
        if (user.lockedAt(Instant.now())) {
            audit.record(name, "LOGIN_FAILED", name, "account locked");
            throw new BadCredentialsException(FAILURE);
        }
        if (!matches) {
            users.recordFailure(user);
            audit.record(name, "LOGIN_FAILED", name, "wrong password");
            throw new BadCredentialsException(FAILURE);
        }
        if (!user.enabled()) {
            audit.record(name, "LOGIN_FAILED", name, "account disabled");
            throw new BadCredentialsException(FAILURE);
        }
        users.recordSuccess(user, encoder.upgradeEncoding(user.passwordHash()) ? encoder.encode(password) : null);
        audit.record(name, "LOGIN", name, user.role());
        // Only here is the password itself at hand, so this is where a password from before the current
        // rules is caught. It still opens the account, but only to choose a new one.
        boolean belowPolicy = !PasswordPolicy.meets(password, user.username());
        if (belowPolicy && !user.mustChangePassword()) {
            users.requirePasswordChange(user, "password does not meet the current rules");
        }
        List<GrantedAuthority> authorities = authorities(user.role(), user.mustChangePassword() || belowPolicy);
        if (belowPolicy) {
            authorities.add(new SimpleGrantedAuthority(PASSWORD_BELOW_POLICY));
        }
        return UsernamePasswordAuthenticationToken.authenticated(new User(user.username(), "", authorities), null, authorities);
    }

    /** Held with PASSWORD_CHANGE_REQUIRED when the reason is the password rules rather than an administrator. */
    public static final String PASSWORD_BELOW_POLICY = "PASSWORD_BELOW_POLICY";

    static List<GrantedAuthority> authorities(String role, boolean mustChangePassword) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
        if (mustChangePassword) {
            authorities.add(new SimpleGrantedAuthority(PASSWORD_CHANGE_REQUIRED));
        }
        return authorities;
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
    }
}
