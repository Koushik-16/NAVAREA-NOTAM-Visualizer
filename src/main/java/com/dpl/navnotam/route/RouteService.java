package com.dpl.navnotam.route;

import com.dpl.navnotam.parse.GeoMath;
import com.dpl.navnotam.search.WarningFilter;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Saved routes, and the warnings a route passes. A route belongs to the account that made it. Other accounts can
 * open a route only when it is shared, and only its owner can change it; an administrator can also delete it.
 * Saving checks the version the page last read, so two people editing the same route cannot overwrite each other.
 */
@Service
public class RouteService {

    public static final int MAX_WAYPOINTS = 500;
    static final int MAX_ROUTES_LISTED = 500;
    static final int MAX_WARNINGS_ALONG = 500;
    static final int MAX_NAME = 120;
    static final int MAX_WAYPOINT_NAME = 60;
    static final int MAX_NOTES = 4000;
    static final double MAX_SPEED_KN = 60;
    static final double MAX_CORRIDOR_NM = 200;
    static final double MAX_TURN_RADIUS_NM = 50;

    /** A route as the page sends it. departure is an ISO date-time or empty; version is the one read, for updates. */
    public record RouteInput(String name, Boolean shared, String notes, String departure, Double speedKn, Double corridorNm,
                             List<WaypointInput> waypoints, Integer version) {
    }

    public record WaypointInput(String name, Double lat, Double lon, String legType, Double speedKn, Double turnRadiusNm) {
    }

    /** A checked route: what is stored, and what the warnings along it are worked out from. */
    record Checked(String name, boolean shared, String notes, Instant departure, double speedKn, double corridorNm,
                   List<RouteGeometry.Waypoint> waypoints, RouteGeometry.Result geometry) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public RouteService(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    // ---- Checking what the page sent ----

    Checked check(RouteInput input, boolean needName) {
        if (input == null) {
            throw new IllegalArgumentException("No route was sent.");
        }
        String name = input.name() == null ? "" : input.name().strip();
        if (needName && name.isEmpty()) {
            throw new IllegalArgumentException("Give the route a name.");
        }
        if (name.length() > MAX_NAME) {
            throw new IllegalArgumentException("The route name can be at most " + MAX_NAME + " characters.");
        }
        String notes = input.notes() == null || input.notes().isBlank() ? null : input.notes().strip();
        if (notes != null && notes.length() > MAX_NOTES) {
            throw new IllegalArgumentException("The notes can be at most " + MAX_NOTES + " characters.");
        }
        double speed = input.speedKn() == null ? 12 : input.speedKn();
        if (!(speed > 0 && speed <= MAX_SPEED_KN)) {
            throw new IllegalArgumentException("The speed must be more than 0 and at most " + (int) MAX_SPEED_KN + " knots.");
        }
        double corridor = input.corridorNm() == null ? 5 : input.corridorNm();
        if (!(corridor >= 0 && corridor <= MAX_CORRIDOR_NM)) {
            throw new IllegalArgumentException("The corridor must be 0 to " + (int) MAX_CORRIDOR_NM + " NM wide on each side.");
        }
        Instant departure = null;
        if (input.departure() != null && !input.departure().isBlank()) {
            try {
                departure = OffsetDateTime.parse(input.departure().strip()).toInstant();
            } catch (DateTimeParseException e) {
                try {
                    departure = Instant.parse(input.departure().strip());
                } catch (DateTimeParseException again) {
                    throw new IllegalArgumentException("The departure time is not a date and time.");
                }
            }
        }
        List<WaypointInput> given = input.waypoints() == null ? List.of() : input.waypoints();
        if (given.size() < 2) {
            throw new IllegalArgumentException("A route needs at least two waypoints.");
        }
        if (given.size() > MAX_WAYPOINTS) {
            throw new IllegalArgumentException("A route can have at most " + MAX_WAYPOINTS + " waypoints.");
        }
        List<RouteGeometry.Waypoint> waypoints = new ArrayList<>(given.size());
        for (int i = 0; i < given.size(); i++) {
            WaypointInput w = given.get(i);
            String label = "Waypoint " + (i + 1);
            if (w == null || w.lat() == null || w.lon() == null || !Double.isFinite(w.lat()) || !Double.isFinite(w.lon())
                    || Math.abs(w.lat()) > 90 || Math.abs(w.lon()) > 180) {
                throw new IllegalArgumentException(label + " needs a latitude (90S to 90N) and a longitude (180W to 180E).");
            }
            if (Math.abs(w.lat()) > 85) {
                throw new IllegalArgumentException(label + " is too close to a pole to be drawn on this chart.");
            }
            String wpName = w.name() == null || w.name().isBlank() ? null : w.name().strip();
            if (wpName != null && wpName.length() > MAX_WAYPOINT_NAME) {
                throw new IllegalArgumentException(label + ": the name can be at most " + MAX_WAYPOINT_NAME + " characters.");
            }
            String legType = w.legType() == null || w.legType().isBlank() ? "GC" : w.legType().strip().toUpperCase(java.util.Locale.ROOT);
            if (!legType.equals("GC") && !legType.equals("RL")) {
                throw new IllegalArgumentException(label + ": the leg must be GC (great circle) or RL (rhumb line).");
            }
            if (w.speedKn() != null && !(w.speedKn() > 0 && w.speedKn() <= MAX_SPEED_KN)) {
                throw new IllegalArgumentException(label + ": the speed must be more than 0 and at most " + (int) MAX_SPEED_KN + " knots.");
            }
            double radius = w.turnRadiusNm() == null ? 0 : w.turnRadiusNm();
            if (!(radius >= 0 && radius <= MAX_TURN_RADIUS_NM)) {
                throw new IllegalArgumentException(label + ": the turn radius must be 0 to " + (int) MAX_TURN_RADIUS_NM + " NM.");
            }
            waypoints.add(new RouteGeometry.Waypoint(wpName, w.lat(), w.lon(), legType, w.speedKn(), radius));
        }
        RouteGeometry.Result geometry = RouteGeometry.build(waypoints, speed);
        return new Checked(name, Boolean.TRUE.equals(input.shared()), notes, departure, speed, corridor, waypoints, geometry);
    }

    // ---- Reading ----

    /** The account's own routes and the ones others share, most recently changed first. */
    public List<Map<String, Object>> list(String user) {
        return jdbc.query("""
                SELECT r.id, r.name, r.owner, r.shared, r.departure, r.speed_kn, r.corridor_nm, r.length_nm, r.duration_h, r.updated_at,
                       (SELECT count(*) FROM route_waypoint w WHERE w.route_id = r.id) AS waypoint_count
                FROM route r WHERE r.owner = :user OR r.shared
                ORDER BY (r.owner = :user) DESC, r.updated_at DESC LIMIT :limit
                """, new MapSqlParameterSource("user", user).addValue("limit", MAX_ROUTES_LISTED), (rs, n) -> {
            Map<String, Object> row = summary(rs, user);
            row.put("waypointCount", rs.getInt("waypoint_count"));
            return row;
        });
    }

    public Map<String, Object> get(long id, String user, boolean admin) {
        Map<String, Object> route = readable(id, user, admin);
        route.put("waypoints", jdbc.query("""
                SELECT name, lat, lon, leg_type, speed_kn, turn_radius_nm FROM route_waypoint WHERE route_id = :id ORDER BY seq
                """, new MapSqlParameterSource("id", id), (rs, n) -> {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("name", rs.getString("name"));
            w.put("lat", rs.getDouble("lat"));
            w.put("lon", rs.getDouble("lon"));
            w.put("legType", rs.getString("leg_type"));
            w.put("speedKn", rs.getObject("speed_kn"));
            w.put("turnRadiusNm", rs.getDouble("turn_radius_nm"));
            return w;
        }));
        return route;
    }

    private Map<String, Object> readable(long id, String user, boolean admin) {
        try {
            Map<String, Object> route = jdbc.queryForObject("""
                    SELECT id, name, owner, shared, notes, departure, speed_kn, corridor_nm, length_nm, duration_h, updated_at, created_at, version
                    FROM route WHERE id = :id
                    """, new MapSqlParameterSource("id", id), (rs, n) -> {
                Map<String, Object> row = summary(rs, user);
                row.put("notes", rs.getString("notes"));
                row.put("createdAt", instant(rs, "created_at"));
                row.put("version", rs.getInt("version"));
                return row;
            });
            if (route != null && (Boolean.TRUE.equals(route.get("mine")) || Boolean.TRUE.equals(route.get("shared")) || admin)) {
                return route;
            }
        } catch (EmptyResultDataAccessException e) {
            // Reported below, the same as a route the account may not see, so the answer does not reveal which.
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such route, or it is not shared with you.");
    }

    private static Map<String, Object> summary(ResultSet rs, String user) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("name", rs.getString("name"));
        row.put("owner", rs.getString("owner"));
        row.put("mine", user.equals(rs.getString("owner")));
        row.put("shared", rs.getBoolean("shared"));
        row.put("departure", instant(rs, "departure"));
        row.put("speedKn", rs.getDouble("speed_kn"));
        row.put("corridorNm", rs.getDouble("corridor_nm"));
        row.put("lengthNm", rs.getDouble("length_nm"));
        row.put("durationHours", rs.getDouble("duration_h"));
        row.put("updatedAt", instant(rs, "updated_at"));
        return row;
    }

    // ---- Writing ----

    public Map<String, Object> create(RouteInput input, String user) {
        Checked route = check(input, true);
        Long id = transactions.execute(status -> {
            Long created = jdbc.queryForObject("""
                    INSERT INTO route (name, owner, shared, notes, departure, speed_kn, corridor_nm, length_nm, duration_h, geom)
                    VALUES (:name, :owner, :shared, :notes, :departure, :speed, :corridor, :length, :duration, ST_GeomFromText(:wkt, 4326))
                    RETURNING id
                    """, routeParams(route).addValue("owner", user), Long.class);
            insertWaypoints(created, route.waypoints());
            return created;
        });
        return get(id, user, false);
    }

    public Map<String, Object> update(long id, RouteInput input, String user) {
        Checked route = check(input, true);
        if (input.version() == null) {
            throw new IllegalArgumentException("The route version is missing. Open the route again.");
        }
        transactions.executeWithoutResult(status -> {
            String owner = ownerForUpdate(id, user, false);
            if (!user.equals(owner)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only " + owner + ", who made this route, can change it. Save a copy instead.");
            }
            int changed = jdbc.update("""
                    UPDATE route SET name = :name, shared = :shared, notes = :notes, departure = :departure, speed_kn = :speed,
                        corridor_nm = :corridor, length_nm = :length, duration_h = :duration, geom = ST_GeomFromText(:wkt, 4326),
                        version = version + 1, updated_at = now()
                    WHERE id = :id AND version = :version
                    """, routeParams(route).addValue("id", id).addValue("version", input.version()));
            if (changed == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This route was changed elsewhere since you opened it. Open it again to see the changes, or save yours as a copy.");
            }
            jdbc.update("DELETE FROM route_waypoint WHERE route_id = :id", new MapSqlParameterSource("id", id));
            insertWaypoints(id, route.waypoints());
        });
        return get(id, user, false);
    }

    /** The route's name, for the security log. */
    public String delete(long id, String user, boolean admin) {
        return transactions.execute(status -> {
            String owner = ownerForUpdate(id, user, admin);
            if (!user.equals(owner) && !admin) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only " + owner + ", who made this route, or an administrator can delete it.");
            }
            MapSqlParameterSource params = new MapSqlParameterSource("id", id);
            String name = jdbc.queryForObject("SELECT name FROM route WHERE id = :id", params, String.class);
            jdbc.update("DELETE FROM route WHERE id = :id", params);
            return name;
        });
    }

    /**
     * The route's owner, with its row locked for the rest of the transaction. A route the account may not even see
     * (another account's, not shared) is reported exactly like a missing one, so ids cannot be probed for routes.
     */
    private String ownerForUpdate(long id, String user, boolean admin) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("SELECT owner, shared FROM route WHERE id = :id FOR UPDATE", new MapSqlParameterSource("id", id));
        } catch (EmptyResultDataAccessException e) {
            row = null;
        }
        if (row == null || !(user.equals(row.get("owner")) || Boolean.TRUE.equals(row.get("shared")) || admin)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such route, or it is not shared with you.");
        }
        return (String) row.get("owner");
    }

    private static MapSqlParameterSource routeParams(Checked route) {
        return new MapSqlParameterSource()
                .addValue("name", route.name())
                .addValue("shared", route.shared())
                .addValue("notes", route.notes())
                .addValue("departure", route.departure() == null ? null : route.departure().atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("speed", route.speedKn())
                .addValue("corridor", route.corridorNm())
                .addValue("length", route.geometry().lengthNm())
                .addValue("duration", route.geometry().durationHours())
                .addValue("wkt", route.geometry().lineWkt());
    }

    private void insertWaypoints(long routeId, List<RouteGeometry.Waypoint> waypoints) {
        MapSqlParameterSource[] rows = new MapSqlParameterSource[waypoints.size()];
        for (int i = 0; i < waypoints.size(); i++) {
            RouteGeometry.Waypoint w = waypoints.get(i);
            rows[i] = new MapSqlParameterSource()
                    .addValue("route", routeId).addValue("seq", i).addValue("name", w.name())
                    .addValue("lat", w.lat()).addValue("lon", w.lon()).addValue("leg", w.legType())
                    .addValue("speed", w.speedKn(), Types.DOUBLE).addValue("radius", w.turnRadiusNm());
        }
        jdbc.batchUpdate("""
                INSERT INTO route_waypoint (route_id, seq, name, lat, lon, leg_type, speed_kn, turn_radius_nm)
                VALUES (:route, :seq, :name, :lat, :lon, :leg, :speed, :radius)
                """, rows);
    }

    // ---- Warnings along a route ----

    /**
     * The warnings with an area within the corridor of the route, not cancelled, and in force at some time between
     * departure and arrival (or now, without a departure time). For each: how close the route comes, where, and when
     * the ship is there, and whether the warning is in force at that moment.
     */
    public Map<String, Object> plan(RouteInput input) {
        Checked route = check(input, false);
        RouteGeometry.Result geometry = route.geometry();
        Instant start = route.departure() != null ? route.departure() : Instant.now();
        Instant end = start.plusSeconds(Math.round(geometry.durationHours() * 3600));
        double maxLat = 0;
        for (RouteGeometry.PathPoint p : geometry.path()) {
            maxLat = Math.max(maxLat, Math.abs(p.lat()));
        }
        // A box around the route that surely holds the corridor, so the spatial index does the first cut.
        double pad = route.corridorNm() / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(Math.min(85, maxLat + route.corridorNm() / 60.0)))) + 0.01;

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("wkt", geometry.wkt())
                .addValue("pad", pad)
                .addValue("metres", route.corridorNm() * 1852.0)
                .addValue("start", start.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("end", end.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("limit", MAX_WARNINGS_ALONG + 1);
        List<Map<String, Object>> rows = jdbc.query("""
                WITH r AS (SELECT ST_GeomFromText(:wkt, 4326) AS g),
                near AS (
                    SELECT a.warning_id, a.id AS area_id, a.geom,
                           ST_Distance(a.geom::geography, r.g::geography) AS metres,
                           ST_ClosestPoint(r.g, a.geom) AS closest
                    FROM warning_area a, r
                    WHERE a.geom && ST_Expand(r.g, :pad) AND ST_DWithin(a.geom::geography, r.g::geography, :metres)
                ),
                best AS (
                    SELECT DISTINCT ON (warning_id) warning_id, metres, closest FROM near ORDER BY warning_id, metres
                )
                SELECT w.id, w.identifier, w.warning_type, w.severity, w.severity_rank, w.category, w.place, w.general_area,
                       w.navtex_ids, w.valid_from, w.valid_to, w.valid_to_estimated, w.permanent, left(w.body, 200) AS snippet,
                       """ + WarningFilter.STATUS_SQL + """
                        AS status, b.metres, ST_Y(b.closest) AS lat, ST_X(b.closest) AS lon,
                       (SELECT ST_AsGeoJSON(ST_Collect(n.geom), 5) FROM near n WHERE n.warning_id = w.id) AS geometry
                FROM best b JOIN warning w ON w.id = b.warning_id
                WHERE w.cancelled_by IS NULL
                  AND (w.permanent OR w.valid_to IS NULL OR w.valid_to >= :start)
                  AND (w.valid_from IS NULL OR w.valid_from <= :end)
                ORDER BY w.severity_rank DESC, b.metres
                LIMIT :limit
                """, params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("identifier", rs.getString("identifier"));
            row.put("type", rs.getString("warning_type"));
            row.put("severity", rs.getString("severity"));
            row.put("category", rs.getString("category"));
            row.put("place", rs.getString("place") != null ? rs.getString("place") : rs.getString("general_area"));
            row.put("navtexIds", rs.getString("navtex_ids"));
            row.put("validFrom", instant(rs, "valid_from"));
            row.put("validTo", instant(rs, "valid_to"));
            row.put("validToEstimated", rs.getBoolean("valid_to_estimated"));
            row.put("permanent", rs.getBoolean("permanent"));
            row.put("status", rs.getString("status"));
            row.put("snippet", rs.getString("snippet"));
            row.put("distanceNm", rs.getDouble("metres") / 1852.0);
            row.put("closest", new double[] {rs.getDouble("lat"), rs.getDouble("lon")});
            row.put("geometry", rs.getString("geometry"));
            return row;
        });
        boolean truncated = rows.size() > MAX_WARNINGS_ALONG;
        if (truncated) {
            rows = new ArrayList<>(rows.subList(0, MAX_WARNINGS_ALONG));
        }

        // When the ship is nearest each warning, and whether the warning is in force then. The ship takes about
        // corridor / speed hours to pass through a corridor's width, so that is the margin either side.
        for (Map<String, Object> row : rows) {
            double[] closest = (double[]) row.get("closest");
            RouteGeometry.PathPoint nearest = nearestPathPoint(geometry.path(), closest);
            Instant eta = start.plusSeconds(Math.round(nearest.hours() * 3600));
            long marginSeconds = Math.round(Math.max(route.corridorNm(), 1) / route.speedKn() * 3600);
            Instant validFrom = (Instant) row.get("validFrom");
            Instant validTo = (Instant) row.get("validTo");
            boolean inForce = (validFrom == null || !validFrom.isAfter(eta.plusSeconds(marginSeconds)))
                    && (Boolean.TRUE.equals(row.get("permanent")) || validTo == null || !validTo.isBefore(eta.minusSeconds(marginSeconds)));
            row.put("alongNm", nearest.nm());
            row.put("eta", eta.toString());
            row.put("inForceAtPass", inForce);
            row.put("inside", ((double) row.get("distanceNm")) < 0.01);
        }
        rows.sort((a, b) -> Double.compare((double) a.get("alongNm"), (double) b.get("alongNm")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lengthNm", geometry.lengthNm());
        out.put("durationHours", geometry.durationHours());
        out.put("departure", start.toString());
        out.put("arrival", end.toString());
        out.put("departureGiven", route.departure() != null);
        out.put("corridorNm", route.corridorNm());
        out.put("legs", geometry.legs());
        out.put("waypoints", geometry.waypoints());
        out.put("warnings", rows);
        out.put("truncated", truncated);
        return out;
    }

    /** The path point nearest a position. The path is densified to a few miles, so this is close to the exact point. */
    static RouteGeometry.PathPoint nearestPathPoint(List<RouteGeometry.PathPoint> path, double[] position) {
        RouteGeometry.PathPoint best = path.get(0);
        double bestDistance = Double.MAX_VALUE;
        for (RouteGeometry.PathPoint p : path) {
            double d = GeoMath.distanceNm(new double[] {p.lat(), RouteGeometry.normalized(p.lon())}, position);
            if (d < bestDistance) {
                bestDistance = d;
                best = p;
            }
        }
        return best;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
