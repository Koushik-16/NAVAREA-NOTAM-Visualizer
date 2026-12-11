package com.dpl.navnotam.security;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Account management and the security log, for administrators. */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
public class UserAdminController {

    private final UserService users;
    private final AuditLog audit;

    public UserAdminController(UserService users, AuditLog audit) {
        this.users = users;
        this.audit = audit;
    }

    @GetMapping("/users")
    public List<Map<String, Object>> list() {
        return users.list();
    }

    /** New accounts must choose their own password when they first sign in. */
    @PostMapping("/users")
    public Map<String, Object> create(@RequestBody Map<String, String> body, Authentication actor) {
        long id = users.create(actor.getName(), body.get("username"), body.get("password"), body.getOrDefault("role", UserService.USER), true);
        return Map.of("id", id);
    }

    @PostMapping("/users/{id:\\d+}/password")
    public ResponseEntity<Void> resetPassword(@PathVariable long id, @RequestBody Map<String, String> body, Authentication actor) {
        users.resetPassword(actor.getName(), id, body.get("password"));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{id:\\d+}/enabled")
    public ResponseEntity<Void> setEnabled(@PathVariable long id, @RequestBody Map<String, Boolean> body, Authentication actor) {
        users.setEnabled(actor.getName(), id, Boolean.TRUE.equals(body.get("enabled")));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{id:\\d+}/role")
    public ResponseEntity<Void> setRole(@PathVariable long id, @RequestBody Map<String, String> body, Authentication actor) {
        users.setRole(actor.getName(), id, body.get("role"));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{id:\\d+}/unlock")
    public ResponseEntity<Void> unlock(@PathVariable long id, Authentication actor) {
        users.unlock(actor.getName(), id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/users/{id:\\d+}")
    public ResponseEntity<Void> delete(@PathVariable long id, Authentication actor) {
        users.delete(actor.getName(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/audit")
    public List<Map<String, Object>> audit(@RequestParam(defaultValue = "100") int limit, @RequestParam(required = false) Long before) {
        return audit.recent(limit, before);
    }
}
