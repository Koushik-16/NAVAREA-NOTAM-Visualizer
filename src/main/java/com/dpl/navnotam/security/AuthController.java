package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** The signed-in person's own account. Signing in and out are handled by the security filters. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserService users;
    private final AppProperties properties;
    private final InitialAdminPassword initialPassword;
    private final SecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    public AuthController(UserService users, AppProperties properties, InitialAdminPassword initialPassword) {
        this.users = users;
        this.properties = properties;
        this.initialPassword = initialPassword;
    }

    /**
     * Who is signed in. Open to anyone, so the sign-in page can ask without the browser logging a refusal;
     * a visitor who is not signed in learns only that.
     */
    @GetMapping("/me")
    public void me(Authentication authentication, HttpServletResponse response) throws IOException {
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken || !authentication.isAuthenticated()) {
            response.setContentType("application/json");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write("{\"signedIn\":false}");
            return;
        }
        SecurityConfig.currentUser(response, authentication, properties);
    }

    /**
     * Replaces the person's own password. The session gets a new id, other sessions of this account end,
     * and the requirement to change a password chosen by someone else is lifted.
     */
    @PostMapping("/password")
    public void changePassword(@RequestBody Map<String, String> body, Authentication authentication,
                               HttpServletRequest request, HttpServletResponse response) throws IOException {
        // Sessions are stored in the database, where the new id is written only when this request ends. Until
        // then the session is found under its old id, so both ids mark this session as the one to keep.
        String oldSessionId = request.getSession().getId();
        String newSessionId = request.changeSessionId();
        users.changeOwnPassword(authentication.getName(), body.get("currentPassword"), body.get("newPassword"),
                java.util.Set.copyOf(java.util.List.of(oldSessionId, newSessionId)));
        initialPassword.discardFor(authentication.getName());

        List<GrantedAuthority> kept = authentication.getAuthorities().stream()
                .filter(a -> !DatabaseAuthenticationProvider.PASSWORD_CHANGE_REQUIRED.equals(a.getAuthority())
                        && !DatabaseAuthenticationProvider.PASSWORD_BELOW_POLICY.equals(a.getAuthority()))
                .map(a -> (GrantedAuthority) a).toList();
        Authentication updated = UsernamePasswordAuthenticationToken.authenticated(new User(authentication.getName(), "", kept), null, kept);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(updated);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        SecurityConfig.currentUser(response, updated, properties);
    }
}
