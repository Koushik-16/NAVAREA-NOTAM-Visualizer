package com.dpl.navnotam.flight;

import com.dpl.navnotam.parse.AerodromeDirectory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Saved flights. A flight belongs to the account that made it; shared flights can be opened, not changed, by
 * everyone; an administrator can also delete one. Planned flights keep their checked plan request and are planned
 * again when opened (the weather and NOTAMs may have changed); flown flights keep their track.
 */
@Service
public class FlightService {

    static final int MAX_LISTED = 500;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final FlightPlanner planner;
    private final AerodromeDirectory aerodromes;

    public FlightService(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions, FlightPlanner planner, AerodromeDirectory aerodromes) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.planner = planner;
        this.aerodromes = aerodromes;
    }

    // ---- Reading ----

    /** The account's own flights and those others share, with a simplified line of each for the chart. */
    public List<Map<String, Object>> list(String user) {
        return jdbc.query("""
                SELECT f.id, f.name, f.owner, f.shared, f.kind, f.origin, f.destination, f.departure, f.distance_nm, f.duration_h,
                       f.fuel, f.fuel_unit, f.updated_at, ST_AsGeoJSON(ST_SimplifyPreserveTopology(f.geom, 0.02), 4) AS line
                FROM flight f WHERE f.owner = :user OR f.shared
                ORDER BY (f.owner = :user) DESC, coalesce(f.departure, f.updated_at) DESC LIMIT :limit
                """, new MapSqlParameterSource("user", user).addValue("limit", MAX_LISTED), (rs, n) -> {
            Map<String, Object> row = summary(rs, user);
            row.put("line", rs.getString("line"));
            return row;
        });
    }

    public Map<String, Object> get(long id, String user, boolean admin) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForObject("""
                    SELECT f.*, ST_AsGeoJSON(f.geom, 5) AS line FROM flight f WHERE f.id = :id
                    """, new MapSqlParameterSource("id", id), (rs, n) -> {
                Map<String, Object> r = summary(rs, user);
                r.put("version", rs.getInt("version"));
                r.put("createdAt", instant(rs.getTimestamp("created_at")));
                r.put("detail", rs.getString("detail"));
                r.put("line", rs.getString("line"));
                return r;
            });
        } catch (EmptyResultDataAccessException e) {
            row = null;
        }
        if (row == null || !(Boolean.TRUE.equals(row.get("mine")) || Boolean.TRUE.equals(row.get("shared")) || admin)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such flight, or it is not shared with you.");
        }
        String detail = (String) row.remove("detail");
        if ("PLANNED".equals(row.get("kind"))) {
            row.put("input", JSON.readValue(detail, FlightPlanner.FlightInput.class));
        } else {
            row.put("track", JSON.readValue(detail, Map.class).get("points"));
        }
        return row;
    }

    private static Map<String, Object> summary(ResultSet rs, String user) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("name", rs.getString("name"));
        row.put("owner", rs.getString("owner"));
        row.put("mine", user.equals(rs.getString("owner")));
        row.put("shared", rs.getBoolean("shared"));
        row.put("kind", rs.getString("kind"));
        row.put("origin", rs.getString("origin"));
        row.put("destination", rs.getString("destination"));
        row.put("departure", instant(rs.getTimestamp("departure")));
        row.put("distanceNm", rs.getDouble("distance_nm"));
        row.put("durationHours", rs.getObject("duration_h"));
        row.put("fuel", rs.getObject("fuel"));
        row.put("fuelUnit", rs.getString("fuel_unit"));
        row.put("updatedAt", instant(rs.getTimestamp("updated_at")));
        return row;
    }

    // ---- Planned flights ----

    public Map<String, Object> createPlanned(FlightPlanner.FlightInput input, String user) {
        FlightPlanner.Checked checked = planner.check(input, user, true);
        Map<String, Object> plan = planner.plan(checked);
        MapSqlParameterSource params = plannedParams(checked, input, plan).addValue("owner", user);
        Long id = jdbc.queryForObject("""
                INSERT INTO flight (owner, shared, kind, name, origin, destination, departure, distance_nm, duration_h, fuel, fuel_unit, detail, geom)
                VALUES (:owner, :shared, 'PLANNED', :name, :origin, :destination, :departure, :distance, :duration, :fuel, :unit,
                        CAST(:detail AS jsonb), ST_GeomFromText(:wkt, 4326))
                RETURNING id
                """, params, Long.class);
        return get(id, user, false);
    }

    public Map<String, Object> updatePlanned(long id, FlightPlanner.FlightInput input, String user) {
        FlightPlanner.Checked checked = planner.check(input, user, true);
        if (input.version() == null) {
            throw new IllegalArgumentException("The flight version is missing. Open the flight again.");
        }
        Map<String, Object> plan = planner.plan(checked);
        transactions.executeWithoutResult(status -> {
            String[] owner = ownerForUpdate(id, user, false);
            if (!user.equals(owner[0])) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only " + owner[0] + ", who made this flight, can change it. Save a copy instead.");
            }
            if (!"PLANNED".equals(owner[1])) {
                throw new IllegalArgumentException("A flown flight's track cannot be changed.");
            }
            int changed = jdbc.update("""
                    UPDATE flight SET shared = :shared, name = :name, origin = :origin, destination = :destination, departure = :departure,
                        distance_nm = :distance, duration_h = :duration, fuel = :fuel, fuel_unit = :unit, detail = CAST(:detail AS jsonb),
                        geom = ST_GeomFromText(:wkt, 4326), version = version + 1, updated_at = now()
                    WHERE id = :id AND version = :version
                    """, plannedParams(checked, input, plan).addValue("id", id).addValue("version", input.version()));
            if (changed == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This flight was changed elsewhere since you opened it. Open it again, or save yours as a copy.");
            }
        });
        return get(id, user, false);
    }

    @SuppressWarnings("unchecked")
    private MapSqlParameterSource plannedParams(FlightPlanner.Checked c, FlightPlanner.FlightInput input, Map<String, Object> plan) {
        // Only the checked fields are kept, normalised; the version is not part of the stored request.
        FlightPlanner.FlightInput stored = new FlightPlanner.FlightInput(c.name(), input.departure().strip().toUpperCase(Locale.ROOT),
                input.destination().strip().toUpperCase(Locale.ROOT),
                c.alternate() == null ? null : input.alternate().strip().toUpperCase(Locale.ROOT), c.route(), c.offBlock().toString(),
                c.aircraft().id(), c.cruiseFl(), c.cruiseTas(), c.rules(), c.type(), c.callsign(), c.extraFuel(), c.contingencyPct(),
                c.corridorNm(), c.persons(), c.remarks(), Boolean.TRUE.equals(input.shared()), null,
                c.stops().stream().map(s -> new FlightPlanner.StopInput(s.text(), s.route(), s.groundMinutes())).toList(),
                c.holdsText().isEmpty() ? null : c.holdsText());
        Map<String, Object> fuel = (Map<String, Object>) plan.get("fuel");
        List<double[]> path = (List<double[]>) plan.get("path");
        return new MapSqlParameterSource()
                .addValue("shared", Boolean.TRUE.equals(input.shared()))
                .addValue("name", c.name())
                .addValue("origin", c.departure().ident())
                .addValue("destination", c.destination().ident())
                .addValue("departure", c.offBlock().atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("distance", plan.get("distanceNm"))
                .addValue("duration", ((Number) plan.get("flightMinutes")).doubleValue() / 60.0)
                .addValue("fuel", fuel.get("block"))
                .addValue("unit", fuel.get("unit"))
                .addValue("detail", JSON.writeValueAsString(stored))
                .addValue("wkt", lineWkt(path));
    }

    // ---- Flown flights ----

    public Map<String, Object> importFlown(String filename, byte[] bytes, String name, boolean shared, String user) {
        TrackImport.Track track = TrackImport.read(filename, bytes);
        List<double[]> points = track.points();
        double[] first = points.get(0);
        double[] last = points.get(points.size() - 1);
        String origin = aerodromes.nearest(first[0], first[1], 5).map(AerodromeDirectory.Aerodrome::icao).orElse(NavData.icaoPosition(first[0], first[1]));
        String destination = aerodromes.nearest(last[0], last[1], 5).map(AerodromeDirectory.Aerodrome::icao).orElse(NavData.icaoPosition(last[0], last[1]));
        double distance = 0;
        for (int i = 1; i < points.size(); i++) {
            distance += FlightGeo.distanceNm(points.get(i - 1)[0], points.get(i - 1)[1], points.get(i)[0], points.get(i)[1]);
        }
        Double duration = Double.isFinite(first[3]) && Double.isFinite(last[3]) && last[3] > first[3] ? (last[3] - first[3]) / 3600.0 : null;
        Instant departure = Double.isFinite(first[3]) ? Instant.ofEpochSecond((long) first[3]) : null;
        String title = name != null && !name.isBlank() ? name.strip() : track.name() != null && !track.name().isBlank()
                ? track.name().strip() : origin + " - " + destination;
        if (title.length() > 120) {
            title = title.substring(0, 120);
        }
        List<Object[]> stored = new ArrayList<>(points.size());
        for (double[] p : points) {
            stored.add(new Object[] {Math.round(p[0] * 1e6) / 1e6, Math.round(p[1] * 1e6) / 1e6,
                    Double.isFinite(p[2]) ? Math.round(p[2]) : null, Double.isFinite(p[3]) ? (long) p[3] : null});
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("format", track.format());
        detail.put("points", stored);
        List<double[]> line = new ArrayList<>();
        for (double[] p : points) {
            line.add(new double[] {p[0], p[1]});
        }
        Long id = jdbc.queryForObject("""
                INSERT INTO flight (owner, shared, kind, name, origin, destination, departure, distance_nm, duration_h, detail, geom)
                VALUES (:owner, :shared, 'FLOWN', :name, :origin, :destination, :departure, :distance, :duration, CAST(:detail AS jsonb),
                        ST_GeomFromText(:wkt, 4326))
                RETURNING id
                """, new MapSqlParameterSource("owner", user).addValue("shared", shared).addValue("name", title)
                .addValue("origin", origin.length() > 40 ? origin.substring(0, 40) : origin)
                .addValue("destination", destination.length() > 40 ? destination.substring(0, 40) : destination)
                .addValue("departure", departure == null ? null : departure.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("distance", distance).addValue("duration", duration, Types.DOUBLE)
                .addValue("detail", JSON.writeValueAsString(detail)).addValue("wkt", lineWkt(line)), Long.class);
        return get(id, user, false);
    }

    // ---- Deleting ----

    public String delete(long id, String user, boolean admin) {
        return transactions.execute(status -> {
            String[] owner = ownerForUpdate(id, user, admin);
            if (!user.equals(owner[0]) && !admin) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only " + owner[0] + ", who made this flight, or an administrator can delete it.");
            }
            MapSqlParameterSource params = new MapSqlParameterSource("id", id);
            String name = jdbc.queryForObject("SELECT name FROM flight WHERE id = :id", params, String.class);
            jdbc.update("DELETE FROM flight WHERE id = :id", params);
            return name;
        });
    }

    /** [owner, kind], with the row locked; a flight the account may not see is reported like a missing one. */
    private String[] ownerForUpdate(long id, String user, boolean admin) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("SELECT owner, shared, kind FROM flight WHERE id = :id FOR UPDATE", new MapSqlParameterSource("id", id));
        } catch (EmptyResultDataAccessException e) {
            row = null;
        }
        if (row == null || !(user.equals(row.get("owner")) || Boolean.TRUE.equals(row.get("shared")) || admin)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such flight, or it is not shared with you.");
        }
        return new String[] {(String) row.get("owner"), (String) row.get("kind")};
    }

    /** A line for PostGIS: longitudes kept within -180..180 (geography follows the great circle across the date line). */
    static String lineWkt(List<double[]> points) {
        StringJoiner j = new StringJoiner(", ", "LINESTRING(", ")");
        int step = Math.max(1, points.size() / 5000);
        int count = 0;
        for (int i = 0; i < points.size(); i += step) {
            double[] p = points.get(i);
            j.add(String.format(Locale.ROOT, "%.6f %.6f", FlightGeo.normalized(p[1]), p[0]));
            count++;
        }
        double[] last = points.get(points.size() - 1);
        if ((points.size() - 1) % step != 0 || count < 2) {
            j.add(String.format(Locale.ROOT, "%.6f %.6f", FlightGeo.normalized(last[1]), last[0]));
        }
        return j.toString();
    }

    private static String instant(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
