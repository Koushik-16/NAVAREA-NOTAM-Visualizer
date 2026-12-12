package com.dpl.navnotam.alert;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Watches and their alerts. A watch is an area drawn on the chart or a saved route; every warning in force that
 * reaches it (within its buffer, at or above its severity, of its types) raises one alert per revision of that
 * warning. Warnings already in force when a watch is made are recorded as seen, so only what comes after alerts.
 * Checked after every store of warnings and once a minute. Everything here works without a network.
 */
@Service
public class AlertService {

    public static final int MAX_WATCHES_PER_ACCOUNT = 100;
    static final int MAX_ALERTS_LISTED = 300;
    static final Map<String, Integer> SEVERITY_RANKS = Map.of("INFO", 1, "LOW", 2, "MEDIUM", 3, "HIGH", 4, "CRITICAL", 5);
    static final Set<String> TYPES = Set.of("NAVAREA", "NOTAM", "COASTAL", "NAVTEX");

    public record WatchInput(String name, String kind, Map<String, Object> geometry, Long routeId, Double bufferNm,
                             String minSeverity, List<String> types) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public AlertService(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    // ---- Watches ----

    public List<Map<String, Object>> watches(String owner) {
        return jdbc.query("""
                SELECT wt.id, wt.name, wt.kind, wt.route_id, r.name AS route_name, wt.buffer_nm, wt.min_severity_rank, wt.types,
                       wt.enabled, wt.created_at, CASE WHEN wt.kind = 'AREA' THEN ST_AsGeoJSON(wt.geom, 6) END AS geometry,
                       (SELECT count(*) FROM alert a WHERE a.watch_id = wt.id AND a.seen_at IS NULL) AS unseen
                FROM watch wt LEFT JOIN route r ON r.id = wt.route_id
                WHERE wt.owner = :owner ORDER BY wt.created_at DESC
                """, new MapSqlParameterSource("owner", owner), (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("name", rs.getString("name"));
            row.put("kind", rs.getString("kind"));
            row.put("routeId", rs.getObject("route_id"));
            row.put("routeName", rs.getString("route_name"));
            row.put("bufferNm", rs.getDouble("buffer_nm"));
            row.put("minSeverity", severityName(rs.getInt("min_severity_rank")));
            row.put("types", List.of((Object[]) rs.getArray("types").getArray()));
            row.put("enabled", rs.getBoolean("enabled"));
            row.put("createdAt", instant(rs, "created_at"));
            row.put("geometry", rs.getString("geometry"));
            row.put("unseen", rs.getLong("unseen"));
            return row;
        });
    }

    public Map<String, Object> create(WatchInput input, String owner) {
        if (input == null) {
            throw new IllegalArgumentException("No watch was sent.");
        }
        String name = input.name() == null ? "" : input.name().strip();
        if (name.isEmpty() || name.length() > 120) {
            throw new IllegalArgumentException("Give the watch a name of at most 120 characters.");
        }
        String kind = input.kind() == null ? "" : input.kind().toUpperCase(Locale.ROOT);
        double buffer = input.bufferNm() == null ? 0 : input.bufferNm();
        if (!(buffer >= 0 && buffer <= 200)) {
            throw new IllegalArgumentException("The buffer must be 0 to 200 NM.");
        }
        int minRank = input.minSeverity() == null || input.minSeverity().isBlank() ? 0
                : SEVERITY_RANKS.getOrDefault(input.minSeverity().toUpperCase(Locale.ROOT), -1);
        if (minRank < 0) {
            throw new IllegalArgumentException("Unknown severity: " + input.minSeverity());
        }
        List<String> types = new ArrayList<>();
        for (String type : input.types() == null ? List.<String>of() : input.types()) {
            String upper = type == null ? "" : type.toUpperCase(Locale.ROOT);
            if (!TYPES.contains(upper)) {
                throw new IllegalArgumentException("Unknown warning type: " + type);
            }
            types.add(upper);
        }
        Long count = jdbc.queryForObject("SELECT count(*) FROM watch WHERE owner = :owner", new MapSqlParameterSource("owner", owner), Long.class);
        if (count != null && count >= MAX_WATCHES_PER_ACCOUNT) {
            throw new IllegalArgumentException("An account can have at most " + MAX_WATCHES_PER_ACCOUNT + " watches. Delete some first.");
        }

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("owner", owner).addValue("name", name).addValue("kind", kind).addValue("buffer", buffer)
                .addValue("rank", minRank).addValue("types", types.toArray(String[]::new), Types.ARRAY);
        String insert;
        if ("AREA".equals(kind)) {
            String geojson = geometryJson(input.geometry());
            params.addValue("geojson", geojson);
            Map<String, Object> check = jdbc.queryForMap("""
                    SELECT ST_IsValid(g) AS valid, GeometryType(g) AS type, ST_XMax(g) - ST_XMin(g) AS width, ST_YMax(g) - ST_YMin(g) AS height
                    FROM (SELECT ST_SetSRID(ST_GeomFromGeoJSON(:geojson), 4326) AS g) x
                    """, params);
            String type = String.valueOf(check.get("type"));
            if (!Boolean.TRUE.equals(check.get("valid")) || !(type.equals("POLYGON") || type.equals("MULTIPOLYGON"))) {
                throw new IllegalArgumentException("The area must be a valid polygon that does not cross itself.");
            }
            if (((Number) check.get("width")).doubleValue() > 180 || ((Number) check.get("height")).doubleValue() > 90) {
                throw new IllegalArgumentException("The area is too large. Draw a smaller one.");
            }
            insert = """
                    INSERT INTO watch (owner, name, kind, geom, buffer_nm, min_severity_rank, types)
                    VALUES (:owner, :name, 'AREA', ST_SetSRID(ST_GeomFromGeoJSON(:geojson), 4326), :buffer, :rank, :types::text[]) RETURNING id
                    """;
        } else if ("ROUTE".equals(kind)) {
            if (input.routeId() == null) {
                throw new IllegalArgumentException("Choose a saved route to watch.");
            }
            // Only a route the account may open: its own, or a shared one.
            Long visible = jdbc.queryForObject("SELECT count(*) FROM route WHERE id = :route AND (owner = :owner OR shared)",
                    new MapSqlParameterSource("route", input.routeId()).addValue("owner", owner), Long.class);
            if (visible == null || visible == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such route, or it is not shared with you.");
            }
            params.addValue("route", input.routeId());
            insert = """
                    INSERT INTO watch (owner, name, kind, route_id, buffer_nm, min_severity_rank, types)
                    VALUES (:owner, :name, 'ROUTE', :route, :buffer, :rank, :types::text[]) RETURNING id
                    """;
        } else {
            throw new IllegalArgumentException("A watch is an AREA or a ROUTE.");
        }
        Long id = transactions.execute(status -> {
            Long created = jdbc.queryForObject(insert, params, Long.class);
            // What already reaches it is recorded as seen: only warnings that come after this raise alerts.
            record(created, Instant.now());
            return created;
        });
        return watches(owner).stream().filter(w -> id.equals(w.get("id"))).findFirst().orElseThrow();
    }

    public void setEnabled(long id, boolean enabled, String owner) {
        int changed = jdbc.update("UPDATE watch SET enabled = :enabled WHERE id = :id AND owner = :owner",
                new MapSqlParameterSource("id", id).addValue("enabled", enabled).addValue("owner", owner));
        if (changed == 0) {
            throw notFound();
        }
        if (enabled) {
            // Switched back on: what arrived meanwhile is caught up on as seen, not as a flood of alerts.
            record(id, Instant.now());
        }
    }

    public void delete(long id, String owner) {
        int deleted = jdbc.update("DELETE FROM watch WHERE id = :id AND owner = :owner", new MapSqlParameterSource("id", id).addValue("owner", owner));
        if (deleted == 0) {
            throw notFound();
        }
    }

    // ---- Alerts ----

    /** New alerts for every enabled watch. Returns how many were raised. Called after warnings are stored, and each minute. */
    public int check() {
        return record(null, null);
    }

    @Scheduled(initialDelay = 20_000, fixedDelay = 60_000)
    public void scheduledCheck() {
        check();
    }

    /** Inserts an alert for each warning reaching a watch (one watch, or all when null), marked seen now when asked. */
    private int record(Long watchId, Instant seenAt) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("watch", watchId, Types.BIGINT)
                .addValue("seen", seenAt != null, Types.BOOLEAN);
        return jdbc.update("""
                WITH targets AS (
                    SELECT wt.id, wt.buffer_nm, wt.min_severity_rank, wt.types,
                           CASE WHEN wt.kind = 'AREA' THEN wt.geom ELSE r.geom END AS g
                    FROM watch wt LEFT JOIN route r ON r.id = wt.route_id
                    WHERE wt.enabled AND (CAST(:watch AS bigint) IS NULL OR wt.id = CAST(:watch AS bigint))
                )
                INSERT INTO alert (watch_id, warning_id, warning_revision, seen_at)
                SELECT t.id, w.id, w.revision, CASE WHEN CAST(:seen AS boolean) THEN now() END
                FROM targets t
                JOIN warning w ON w.severity_rank >= t.min_severity_rank
                     AND (cardinality(t.types) = 0 OR w.warning_type = ANY (t.types))
                     AND w.cancelled_at IS NULL
                     AND (w.permanent OR w.valid_to IS NULL OR w.valid_to >= now())
                WHERE t.g IS NOT NULL
                  AND EXISTS (SELECT 1 FROM warning_area a WHERE a.warning_id = w.id
                              AND a.geom && ST_Expand(t.g, t.buffer_nm / 20.0 + 0.01)
                              AND ST_DWithin(a.geom::geography, t.g::geography, t.buffer_nm * 1852))
                ON CONFLICT (watch_id, warning_id, warning_revision) DO NOTHING
                """, params);
    }

    public Map<String, Object> alerts(String owner, boolean unseenOnly, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource("owner", owner)
                .addValue("limit", Math.max(1, Math.min(limit, MAX_ALERTS_LISTED)));
        List<Map<String, Object>> items = jdbc.query("""
                SELECT a.id, a.created_at, a.seen_at, a.warning_revision, wt.id AS watch_id, wt.name AS watch_name,
                       w.id AS warning_id, w.identifier, w.warning_type, w.severity, w.place, w.general_area, left(w.body, 180) AS snippet,
                       w.valid_from, w.valid_to
                FROM alert a JOIN watch wt ON wt.id = a.watch_id JOIN warning w ON w.id = a.warning_id
                WHERE wt.owner = :owner""" + (unseenOnly ? " AND a.seen_at IS NULL" : "") + """
                 ORDER BY a.created_at DESC, a.id DESC LIMIT :limit
                """, params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("createdAt", instant(rs, "created_at"));
            row.put("seen", rs.getTimestamp("seen_at") != null);
            row.put("revision", rs.getInt("warning_revision"));
            row.put("watchId", rs.getLong("watch_id"));
            row.put("watchName", rs.getString("watch_name"));
            row.put("warningId", rs.getLong("warning_id"));
            row.put("identifier", rs.getString("identifier"));
            row.put("type", rs.getString("warning_type"));
            row.put("severity", rs.getString("severity"));
            row.put("place", rs.getString("place") != null ? rs.getString("place") : rs.getString("general_area"));
            row.put("snippet", rs.getString("snippet"));
            row.put("validFrom", instant(rs, "valid_from"));
            row.put("validTo", instant(rs, "valid_to"));
            return row;
        });
        Long unseen = jdbc.queryForObject("""
                SELECT count(*) FROM alert a JOIN watch wt ON wt.id = a.watch_id WHERE wt.owner = :owner AND a.seen_at IS NULL
                """, params, Long.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unseen", unseen == null ? 0 : unseen);
        out.put("items", items);
        return out;
    }

    /** Marks the account's alerts seen: the given ones, or all of them when ids is empty. */
    public int markSeen(String owner, List<Long> ids) {
        MapSqlParameterSource params = new MapSqlParameterSource("owner", owner);
        String only = "";
        if (ids != null && !ids.isEmpty()) {
            if (ids.size() > 1000) {
                throw new IllegalArgumentException("Too many alerts at once.");
            }
            params.addValue("ids", ids);
            only = " AND a.id IN (:ids)";
        }
        return jdbc.update("""
                UPDATE alert a SET seen_at = now() FROM watch wt
                WHERE wt.id = a.watch_id AND wt.owner = :owner AND a.seen_at IS NULL""" + only, params);
    }

    // ---- Helpers ----

    /** The polygon as GeoJSON text, checked for size so a request cannot hand PostGIS anything enormous. */
    @SuppressWarnings("unchecked")
    static String geometryJson(Map<String, Object> geometry) {
        if (geometry == null || !("Polygon".equals(geometry.get("type")) || "MultiPolygon".equals(geometry.get("type")))) {
            throw new IllegalArgumentException("Draw the area to watch as a polygon.");
        }
        Object coordinates = geometry.get("coordinates");
        int[] count = {0};
        if (!countPositions(coordinates, count) || count[0] < 4 || count[0] > 5000) {
            throw new IllegalArgumentException("The area needs 3 to 5000 corners of [longitude, latitude].");
        }
        StringBuilder json = new StringBuilder("{\"type\":\"").append(geometry.get("type")).append("\",\"coordinates\":");
        appendCoordinates(coordinates, json);
        return json.append('}').toString();
    }

    private static boolean countPositions(Object node, int[] count) {
        if (!(node instanceof List<?> list) || list.isEmpty()) {
            return false;
        }
        if (list.get(0) instanceof Number) {
            if (list.size() < 2 || !(list.get(1) instanceof Number lat) || !(list.get(0) instanceof Number lon)
                    || Math.abs(lat.doubleValue()) > 90 || Math.abs(lon.doubleValue()) > 360) {
                return false;
            }
            count[0]++;
            return true;
        }
        for (Object child : list) {
            if (!countPositions(child, count)) {
                return false;
            }
        }
        return true;
    }

    /** Rewrites the coordinates as numbers only, so nothing else from the request reaches the SQL text. */
    private static void appendCoordinates(Object node, StringBuilder out) {
        List<?> list = (List<?>) node;
        if (list.get(0) instanceof Number) {
            out.append('[').append(((Number) list.get(0)).doubleValue()).append(',').append(((Number) list.get(1)).doubleValue()).append(']');
            return;
        }
        out.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            appendCoordinates(list.get(i), out);
        }
        out.append(']');
    }

    private static String severityName(int rank) {
        return SEVERITY_RANKS.entrySet().stream().filter(e -> e.getValue() == rank).map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such watch.");
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
