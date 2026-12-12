package com.dpl.navnotam.alert;

import com.dpl.navnotam.security.AuditLog;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Watches (areas and routes to hear about) and their alerts, each account's own. */
@RestController
public class AlertController {

    /** Which alerts to mark seen: the given ids, or all of the account's when empty. */
    public record SeenInput(List<Long> ids) {
    }

    public record EnabledInput(Boolean enabled) {
    }

    private final AlertService alerts;
    private final AuditLog audit;

    public AlertController(AlertService alerts, AuditLog audit) {
        this.alerts = alerts;
        this.audit = audit;
    }

    @GetMapping("/api/watches")
    public List<Map<String, Object>> watches(Authentication user) {
        return alerts.watches(user.getName());
    }

    @PostMapping("/api/watches")
    public Map<String, Object> create(@RequestBody AlertService.WatchInput watch, Authentication user) {
        Map<String, Object> created = alerts.create(watch, user.getName());
        audit.record(user.getName(), "WATCH_CREATED", String.valueOf(created.get("name")), "watch " + created.get("id"));
        return created;
    }

    @PostMapping("/api/watches/{id:\\d+}/enabled")
    public Map<String, Object> setEnabled(@PathVariable long id, @RequestBody EnabledInput input, Authentication user) {
        alerts.setEnabled(id, Boolean.TRUE.equals(input.enabled()), user.getName());
        return Map.of("id", id, "enabled", Boolean.TRUE.equals(input.enabled()));
    }

    @DeleteMapping("/api/watches/{id:\\d+}")
    public Map<String, Object> delete(@PathVariable long id, Authentication user) {
        alerts.delete(id, user.getName());
        audit.record(user.getName(), "WATCH_DELETED", "watch " + id, null);
        return Map.of("deleted", id);
    }

    @GetMapping("/api/alerts")
    public Map<String, Object> list(@RequestParam(defaultValue = "false") boolean unseen,
                                    @RequestParam(defaultValue = "100") int limit, Authentication user) {
        return alerts.alerts(user.getName(), unseen, limit);
    }

    @PostMapping("/api/alerts/seen")
    public Map<String, Object> seen(@RequestBody SeenInput input, Authentication user) {
        return Map.of("marked", alerts.markSeen(user.getName(), input == null ? List.of() : input.ids()));
    }
}
