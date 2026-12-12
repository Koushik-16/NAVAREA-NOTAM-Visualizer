package com.dpl.navnotam.route;

import com.dpl.navnotam.security.AuditLog;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Route planning for everyone signed in. Each account keeps its own routes and can share them read-only. */
@RestController
@RequestMapping("/api/routes")
public class RouteController {

    private final RouteService routes;
    private final AuditLog audit;

    public RouteController(RouteService routes, AuditLog audit) {
        this.routes = routes;
        this.audit = audit;
    }

    @GetMapping
    public List<Map<String, Object>> list(Authentication user) {
        return routes.list(user.getName());
    }

    @GetMapping("/{id:\\d+}")
    public Map<String, Object> get(@PathVariable long id, Authentication user) {
        return routes.get(id, user.getName(), isAdmin(user));
    }

    /** The sailed path, times, and the warnings along a route as it stands on the page. Nothing is stored. */
    @PostMapping("/plan")
    public Map<String, Object> plan(@RequestBody RouteService.RouteInput route) {
        return routes.plan(route);
    }

    /** The route re-planned round the warnings it would meet: a proposal the page shows, nothing stored. */
    public record AvoidInput(RouteService.RouteInput route, Double marginNm, String minSeverity) {
    }

    @PostMapping("/avoid")
    public Map<String, Object> avoid(@RequestBody AvoidInput input) {
        if (input == null || input.route() == null) {
            throw new IllegalArgumentException("No route was sent.");
        }
        return routes.avoid(input.route(), input.marginNm(), input.minSeverity());
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody RouteService.RouteInput route, Authentication user) {
        Map<String, Object> saved = routes.create(route, user.getName());
        audit.record(user.getName(), "ROUTE_SAVED", String.valueOf(saved.get("name")), "new route " + saved.get("id"));
        return saved;
    }

    @PutMapping("/{id:\\d+}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody RouteService.RouteInput route, Authentication user) {
        Map<String, Object> saved = routes.update(id, route, user.getName());
        audit.record(user.getName(), "ROUTE_SAVED", String.valueOf(saved.get("name")), "route " + id + ", version " + saved.get("version"));
        return saved;
    }

    @DeleteMapping("/{id:\\d+}")
    public Map<String, Object> delete(@PathVariable long id, Authentication user) {
        String name = routes.delete(id, user.getName(), isAdmin(user));
        audit.record(user.getName(), "ROUTE_DELETED", name, "route " + id);
        return Map.of("deleted", id);
    }

    private static boolean isAdmin(Authentication user) {
        return user.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
