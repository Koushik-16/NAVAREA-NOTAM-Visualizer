package com.dpl.navnotam.route;

import com.dpl.navnotam.parse.GeoMath;
import com.dpl.navnotam.lanes.SeaLanes;
import com.dpl.navnotam.search.WarningFilter;
import com.dpl.navnotam.weather.WeatherService;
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
    /** Longest wait at one waypoint: 30 days. */
    static final double MAX_WAIT_HOURS = 720;
    /** Warnings that start up to this long after the ship passes are listed as starting soon. */
    public static final double SOON_HOURS = 5;

    /** A route as the page sends it. departure is an ISO date-time or empty; version is the one read, for updates. */
    public record RouteInput(String name, Boolean shared, String notes, String departure, Double speedKn, Double corridorNm,
                             List<WaypointInput> waypoints, Integer version, Double fuelTonnesPerDay, Double designSpeedKn) {
    }

    public record WaypointInput(String name, Double lat, Double lon, String legType, Double speedKn, Double turnRadiusNm, Double waitHours) {
    }

    /** A checked route: what is stored, and what the warnings along it are worked out from. */
    record Checked(String name, boolean shared, String notes, Instant departure, double speedKn, double corridorNm,
                   List<RouteGeometry.Waypoint> waypoints, RouteGeometry.Result geometry, Double fuelTonnesPerDay,
                   Double designSpeedKn) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final SeaLanes lanes;
    private final WeatherService weather;

    public RouteService(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions, SeaLanes lanes, WeatherService weather) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.lanes = lanes;
        this.weather = weather;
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
            double wait = w.waitHours() == null ? 0 : w.waitHours();
            if (!(wait >= 0 && wait <= MAX_WAIT_HOURS)) {
                throw new IllegalArgumentException(label + ": the wait must be 0 to " + (int) MAX_WAIT_HOURS + " hours.");
            }
            waypoints.add(new RouteGeometry.Waypoint(wpName, w.lat(), w.lon(), legType, w.speedKn(), radius, wait));
        }
        Double fuelPerDay = input.fuelTonnesPerDay();
        if (fuelPerDay != null && !(fuelPerDay > 0 && fuelPerDay <= 1000)) {
            throw new IllegalArgumentException("The fuel consumption must be more than 0 and at most 1000 tonnes a day.");
        }
        Double designSpeed = input.designSpeedKn();
        if (designSpeed != null && !(designSpeed > 0 && designSpeed <= MAX_SPEED_KN)) {
            throw new IllegalArgumentException("The design speed must be more than 0 and at most " + (int) MAX_SPEED_KN + " knots.");
        }
        if (fuelPerDay != null && designSpeed == null) {
            designSpeed = speed;
        }
        if (fuelPerDay == null) {
            designSpeed = null;
        }
        RouteGeometry.Result geometry = RouteGeometry.build(waypoints, speed);
        return new Checked(name, Boolean.TRUE.equals(input.shared()), notes, departure, speed, corridor, waypoints, geometry,
                fuelPerDay, designSpeed);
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
                SELECT name, lat, lon, leg_type, speed_kn, turn_radius_nm, wait_h FROM route_waypoint WHERE route_id = :id ORDER BY seq
                """, new MapSqlParameterSource("id", id), (rs, n) -> {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("name", rs.getString("name"));
            w.put("lat", rs.getDouble("lat"));
            w.put("lon", rs.getDouble("lon"));
            w.put("legType", rs.getString("leg_type"));
            w.put("speedKn", rs.getObject("speed_kn"));
            w.put("turnRadiusNm", rs.getDouble("turn_radius_nm"));
            w.put("waitHours", rs.getDouble("wait_h"));
            return w;
        }));
        return route;
    }

    private Map<String, Object> readable(long id, String user, boolean admin) {
        try {
            Map<String, Object> route = jdbc.queryForObject("""
                    SELECT id, name, owner, shared, notes, departure, speed_kn, corridor_nm, length_nm, duration_h, updated_at, created_at, version,
                           fuel_t_per_day, design_speed_kn
                    FROM route WHERE id = :id
                    """, new MapSqlParameterSource("id", id), (rs, n) -> {
                Map<String, Object> row = summary(rs, user);
                row.put("notes", rs.getString("notes"));
                row.put("createdAt", instant(rs, "created_at"));
                row.put("version", rs.getInt("version"));
                row.put("fuelTonnesPerDay", rs.getObject("fuel_t_per_day"));
                row.put("designSpeedKn", rs.getObject("design_speed_kn"));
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
                    INSERT INTO route (name, owner, shared, notes, departure, speed_kn, corridor_nm, length_nm, duration_h, geom,
                                       fuel_t_per_day, design_speed_kn)
                    VALUES (:name, :owner, :shared, :notes, :departure, :speed, :corridor, :length, :duration, ST_GeomFromText(:wkt, 4326),
                            :fuel, :designSpeed)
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
                        fuel_t_per_day = :fuel, design_speed_kn = :designSpeed, version = version + 1, updated_at = now()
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
                .addValue("wkt", route.geometry().lineWkt())
                .addValue("fuel", route.fuelTonnesPerDay(), Types.DOUBLE)
                .addValue("designSpeed", route.designSpeedKn(), Types.DOUBLE);
    }

    private void insertWaypoints(long routeId, List<RouteGeometry.Waypoint> waypoints) {
        MapSqlParameterSource[] rows = new MapSqlParameterSource[waypoints.size()];
        for (int i = 0; i < waypoints.size(); i++) {
            RouteGeometry.Waypoint w = waypoints.get(i);
            rows[i] = new MapSqlParameterSource()
                    .addValue("route", routeId).addValue("seq", i).addValue("name", w.name())
                    .addValue("lat", w.lat()).addValue("lon", w.lon()).addValue("leg", w.legType())
                    .addValue("speed", w.speedKn(), Types.DOUBLE).addValue("radius", w.turnRadiusNm()).addValue("wait", w.waitHours());
        }
        jdbc.batchUpdate("""
                INSERT INTO route_waypoint (route_id, seq, name, lat, lon, leg_type, speed_kn, turn_radius_nm, wait_h)
                VALUES (:route, :seq, :name, :lat, :lon, :leg, :speed, :radius, :wait)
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
                .addValue("end", end.plusSeconds(Math.round(SOON_HOURS * 3600)).atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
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
        // corridor / speed hours to pass through a corridor's width, so that is the margin either side. Where the
        // ship waits at a waypoint, it is there for the whole wait. A warning not in force then, but starting within
        // SOON_HOURS after the ship leaves, is marked with when it starts: a delay would put the ship in it.
        for (Map<String, Object> row : rows) {
            double[] closest = (double[]) row.get("closest");
            int index = nearestPathIndex(geometry.path(), closest);
            RouteGeometry.PathPoint nearest = geometry.path().get(index);
            double leaveHours = nearest.hours();
            for (int k = index + 1; k < geometry.path().size() && geometry.path().get(k).nm() - nearest.nm() < 1e-9; k++) {
                leaveHours = geometry.path().get(k).hours();
            }
            Instant eta = start.plusSeconds(Math.round(nearest.hours() * 3600));
            Instant leaves = start.plusSeconds(Math.round(leaveHours * 3600));
            long marginSeconds = Math.round(Math.max(route.corridorNm(), 1) / route.speedKn() * 3600);
            Instant validFrom = (Instant) row.get("validFrom");
            Instant validTo = (Instant) row.get("validTo");
            boolean inForce = (validFrom == null || !validFrom.isAfter(leaves.plusSeconds(marginSeconds)))
                    && (Boolean.TRUE.equals(row.get("permanent")) || validTo == null || !validTo.isBefore(eta.minusSeconds(marginSeconds)));
            row.put("alongNm", nearest.nm());
            row.put("eta", eta.toString());
            if (leaveHours > nearest.hours()) {
                row.put("etd", leaves.toString());
            }
            row.put("inForceAtPass", inForce);
            row.put("inside", ((double) row.get("distanceNm")) < 0.01);
            Double startsIn = startsAfterPass(inForce, validFrom, leaves);
            if (startsIn != null) {
                row.put("startsInHours", startsIn);
            }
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
        // COLREG Rule 10: how the route meets traffic separation schemes and other IMO routeing measures.
        List<double[]> sailed = new ArrayList<>(geometry.path().size());
        for (RouteGeometry.PathPoint p : geometry.path()) {
            sailed.add(new double[] {p.lat(), p.lon(), p.nm()});
        }
        out.put("rule10", lanes.check(sailed));
        out.put("rule10Available", lanes.featureCount() > 0);
        // Wind and seas at the times the ship is there, and the fuel for the voyage.
        out.put("voyage", VoyageWeather.assess(geometry, start, weather, route.fuelTonnesPerDay(), route.designSpeedKn()));
        return out;
    }

    // ---- Avoiding warnings ----

    static final double MAX_AVOID_MARGIN_NM = 50;
    static final int AVOID_PASSES = 4;
    static final Map<String, Integer> SEVERITY_RANKS = Map.of("INFO", 1, "LOW", 2, "MEDIUM", 3, "HIGH", 4, "CRITICAL", 5);

    /**
     * The route re-planned to keep marginNm clear of every warning at or above minSeverity that is in force while the
     * ship sails the leg it would meet. New waypoints ("Avoid 1", ...) are put on the legs that need them, keeping those
     * legs' manner and speed; the waypoints already there are never moved. A detour shifts the times further on, so
     * the result is checked again, a few times over. Nothing is stored: the page shows the proposal to accept or not.
     */
    public Map<String, Object> avoid(RouteInput input, Double marginNm, String minSeverity) {
        double margin = marginNm == null ? 2 : marginNm;
        if (!(margin >= 0 && margin <= MAX_AVOID_MARGIN_NM)) {
            throw new IllegalArgumentException("The safety margin must be 0 to " + (int) MAX_AVOID_MARGIN_NM + " NM.");
        }
        int minRank = minSeverity == null || minSeverity.isBlank() ? 4
                : SEVERITY_RANKS.getOrDefault(minSeverity.toUpperCase(java.util.Locale.ROOT), -1);
        if (minRank < 0) {
            throw new IllegalArgumentException("Unknown severity: " + minSeverity);
        }
        Checked route = check(input, false);
        Instant start = route.departure() != null ? route.departure() : Instant.now();
        RouteGeometry.Result before = route.geometry();

        List<RouteGeometry.Waypoint> waypoints = new ArrayList<>(route.waypoints());
        Map<Long, Map<String, Object>> avoided = new LinkedHashMap<>();
        Map<Long, Map<String, Object>> unavoidable = new LinkedHashMap<>();
        int added = 0;
        for (int pass = 0; pass < AVOID_PASSES; pass++) {
            RouteGeometry.Result geometry = RouteGeometry.build(waypoints, route.speedKn());
            List<RouteGeometry.Waypoint> next = new ArrayList<>();
            boolean changed = false;
            for (int i = 0; i < waypoints.size(); i++) {
                RouteGeometry.Waypoint from = waypoints.get(i);
                next.add(from);
                if (i == waypoints.size() - 1) {
                    break;
                }
                RouteGeometry.Waypoint to = waypoints.get(i + 1);
                double h0 = geometry.waypoints().get(i).etdHours();
                double h1 = geometry.waypoints().get(i + 1).etaHours();
                // The ship is near this leg for its own time, plus the time to sail the margin either side.
                double slack = Math.max(margin, 1) / route.speedKn();
                List<Map<String, Object>> obstacles = obstacles(legLine(geometry, i), start.plusSeconds(Math.round((h0 - slack) * 3600)),
                        start.plusSeconds(Math.round((h1 + slack) * 3600)), margin, minRank);
                if (obstacles.isEmpty()) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                List<List<double[]>> rings = obstacles.stream().map(o -> (List<double[]>) o.get("ring")).toList();
                RouteAvoidance.Detour detour = RouteAvoidance.detour(new double[] {from.lat(), from.lon()}, new double[] {to.lat(), to.lon()}, rings);
                Map<Long, Map<String, Object>> target = detour.blocked() ? unavoidable : avoided;
                for (Map<String, Object> o : obstacles) {
                    target.putIfAbsent((Long) o.get("id"), Map.of("id", o.get("id"), "identifier", o.get("identifier"), "severity", o.get("severity")));
                }
                for (double[] corner : detour.corners()) {
                    if (next.size() + (waypoints.size() - i) >= MAX_WAYPOINTS) {
                        break;
                    }
                    next.add(new RouteGeometry.Waypoint("Avoid " + (++added), corner[0], corner[1], from.legType(), from.speedKn(), 0, 0));
                    changed = true;
                }
            }
            waypoints = next;
            if (!changed) {
                break;
            }
        }
        unavoidable.keySet().removeAll(avoided.keySet());

        RouteGeometry.Result after = RouteGeometry.build(waypoints, route.speedKn());
        List<Map<String, Object>> outWaypoints = new ArrayList<>();
        for (RouteGeometry.Waypoint w : waypoints) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", w.name());
            row.put("lat", w.lat());
            row.put("lon", w.lon());
            row.put("legType", w.legType());
            row.put("speedKn", w.speedKn());
            row.put("turnRadiusNm", w.turnRadiusNm());
            row.put("waitHours", w.waitHours());
            outWaypoints.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("waypoints", outWaypoints);
        out.put("addedWaypoints", added);
        out.put("marginNm", margin);
        out.put("lengthNmBefore", before.lengthNm());
        out.put("lengthNmAfter", after.lengthNm());
        out.put("durationHoursBefore", before.durationHours());
        out.put("durationHoursAfter", after.durationHours());
        out.put("avoided", new ArrayList<>(avoided.values()));
        out.put("unavoidable", new ArrayList<>(unavoidable.values()));
        return out;
    }

    /** The sailed path from waypoint leg to waypoint leg + 1 as WKT, longitudes brought back within -180..180. */
    private static String legLine(RouteGeometry.Result geometry, int leg) {
        int first = geometry.waypoints().get(leg).pathIndex();
        int last = geometry.waypoints().get(leg + 1).pathIndex();
        if (last - first < 1) {
            return null;
        }
        java.util.StringJoiner points = new java.util.StringJoiner(",", "LINESTRING(", ")");
        Double previous = null;
        for (int k = first; k <= last; k++) {
            RouteGeometry.PathPoint p = geometry.path().get(k);
            double lon = RouteGeometry.normalized(p.lon());
            // A leg across the 180th meridian is not checked here rather than checked as a line round the globe.
            if (previous != null && Math.abs(lon - previous) > 180) {
                return null;
            }
            previous = lon;
            points.add(String.format(java.util.Locale.ROOT, "%.7f %.7f", lon, p.lat()));
        }
        return points.toString();
    }

    /** The warning areas within margin of a leg, in force in the window, each widened by the margin and given as its hull. */
    private List<Map<String, Object>> obstacles(String legWkt, Instant from, Instant to, double marginNm, int minRank) {
        if (legWkt == null) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("wkt", legWkt)
                .addValue("metres", Math.max(marginNm, 0.05) * 1852.0)
                .addValue("pad", marginNm / 20.0 + 0.05)
                .addValue("rank", minRank)
                .addValue("from", from.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("to", to.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        return jdbc.query("""
                WITH leg AS (SELECT ST_GeomFromText(:wkt, 4326) AS g)
                SELECT w.id, w.identifier, w.severity,
                       ST_AsText(ST_ConvexHull(ST_Buffer(a.geom::geography, :metres)::geometry)) AS hull
                FROM warning_area a JOIN warning w ON w.id = a.warning_id, leg
                WHERE w.cancelled_at IS NULL AND w.severity_rank >= :rank
                  AND (w.permanent OR w.valid_to IS NULL OR w.valid_to >= :from)
                  AND (w.valid_from IS NULL OR w.valid_from <= :to)
                  AND a.geom && ST_Expand(leg.g, :pad)
                  AND ST_DWithin(a.geom::geography, leg.g::geography, :metres)
                """, params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("identifier", rs.getString("identifier"));
            row.put("severity", rs.getString("severity"));
            row.put("ring", ring(rs.getString("hull")));
            return row;
        });
    }

    /** The outer ring of a WKT polygon as [lat, lon] points. */
    static List<double[]> ring(String wkt) {
        List<double[]> out = new ArrayList<>();
        if (wkt == null) {
            return out;
        }
        int open = wkt.lastIndexOf('(');
        int close = wkt.indexOf(')', open);
        String body = wkt.substring(wkt.indexOf("((") >= 0 ? wkt.indexOf("((") + 2 : open + 1, close);
        for (String pair : body.split(",")) {
            String[] xy = pair.trim().split("\\s+");
            if (xy.length >= 2) {
                out.add(new double[] {Double.parseDouble(xy[1]), Double.parseDouble(xy[0])});
            }
        }
        return out;
    }

    /** The path point nearest a position. The path is densified to a few miles, so this is close to the exact point. */
    static RouteGeometry.PathPoint nearestPathPoint(List<RouteGeometry.PathPoint> path, double[] position) {
        return path.get(nearestPathIndex(path, position));
    }

    /** The index of the path point nearest a position: the first of them, where the ship arrives, if it waits there. */
    static int nearestPathIndex(List<RouteGeometry.PathPoint> path, double[] position) {
        int best = 0;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < path.size(); i++) {
            RouteGeometry.PathPoint p = path.get(i);
            double d = GeoMath.distanceNm(new double[] {p.lat(), RouteGeometry.normalized(p.lon())}, position);
            if (d < bestDistance) {
                bestDistance = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Hours from the moment the ship (or aircraft) leaves the place where it passes a warning to the warning's start,
     * when the warning is not yet in force then but starts within SOON_HOURS; otherwise null.
     */
    public static Double startsAfterPass(boolean inForce, Instant validFrom, Instant leaves) {
        if (inForce || validFrom == null || !validFrom.isAfter(leaves)) {
            return null;
        }
        double hours = (validFrom.toEpochMilli() - leaves.toEpochMilli()) / 3_600_000.0;
        return hours <= SOON_HOURS ? Math.round(hours * 100) / 100.0 : null;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
