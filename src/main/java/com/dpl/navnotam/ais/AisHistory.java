package com.dpl.navnotam.ais;

import com.dpl.navnotam.config.LocalSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Past voyages from AIS: the positions heard, thinned to at most one a minute for each ship (sooner when it turns
 * or stops), written to the database in batches and kept for AIS_KEEP_DAYS (devices.ini). A voyage is a run of
 * positions without a gap of more than six hours.
 */
@Component
public class AisHistory {

    private static final Logger log = LoggerFactory.getLogger(AisHistory.class);
    static final long MIN_INTERVAL_MS = 60_000;
    static final double TURN_DEG = 10;
    static final int MAX_QUEUE = 200_000;
    static final long VOYAGE_GAP_S = 6 * 3600;
    static final int MAX_POINTS = 20_000;

    record Position(long mmsi, long at, double lat, double lon, Double sog, Double cog, Integer navStatus) {
    }

    record Static(String name, String callsign, Integer shipType, String destination) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final int keepDays;
    private final ConcurrentLinkedQueue<Position> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final Map<Long, Static> pendingStatic = new ConcurrentHashMap<>();
    private final Map<Long, long[]> lastStored = new ConcurrentHashMap<>();
    private final Map<Long, Double> lastCog = new ConcurrentHashMap<>();

    public AisHistory(NamedParameterJdbcTemplate jdbc, LocalSettings settings) {
        this.jdbc = jdbc;
        this.keepDays = settings.number("AIS_KEEP_DAYS", 30, 0, 3650);
    }

    public boolean enabled() {
        return keepDays > 0;
    }

    /** A position heard: queued for storing when the ship has moved on a minute, turned or changed speed a lot. */
    void position(long mmsi, long atMs, double lat, double lon, Double sog, Double cog, Integer navStatus) {
        if (!enabled() || queued.get() >= MAX_QUEUE) {
            return;
        }
        long[] last = lastStored.get(mmsi);
        Double previousCog = lastCog.get(mmsi);
        boolean turned = cog != null && previousCog != null && angle(cog, previousCog) >= TURN_DEG && sog != null && sog > 1;
        if (last != null && atMs - last[0] < MIN_INTERVAL_MS && !turned) {
            return;
        }
        if (last != null && atMs - last[0] < 5_000) {
            return;
        }
        lastStored.put(mmsi, new long[] {atMs});
        if (cog != null) {
            lastCog.put(mmsi, cog);
        }
        queue.add(new Position(mmsi, atMs, lat, lon, sog, cog, navStatus));
        queued.incrementAndGet();
    }

    void details(long mmsi, String name, String callsign, Integer shipType, String destination) {
        if (enabled()) {
            pendingStatic.put(mmsi, new Static(name, callsign, shipType, destination));
        }
    }

    private static double angle(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    /** Every 30 seconds: what was heard goes to the database. */
    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void flush() {
        if (!enabled()) {
            return;
        }
        List<MapSqlParameterSource> rows = new ArrayList<>();
        Position p;
        while ((p = queue.poll()) != null) {
            queued.decrementAndGet();
            rows.add(new MapSqlParameterSource()
                    .addValue("mmsi", p.mmsi())
                    .addValue("at", Instant.ofEpochMilli(p.at()).atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("lat", p.lat()).addValue("lon", p.lon())
                    .addValue("sog", p.sog() == null ? null : p.sog().floatValue(), Types.REAL)
                    .addValue("cog", p.cog() == null ? null : p.cog().floatValue(), Types.REAL)
                    .addValue("status", p.navStatus() == null ? null : p.navStatus().shortValue(), Types.SMALLINT));
            if (rows.size() >= 5000) {
                write(rows);
                rows.clear();
            }
        }
        write(rows);
        if (!pendingStatic.isEmpty()) {
            List<MapSqlParameterSource> ships = new ArrayList<>();
            for (Long mmsi : List.copyOf(pendingStatic.keySet())) {
                Static s = pendingStatic.remove(mmsi);
                if (s != null) {
                    ships.add(new MapSqlParameterSource().addValue("mmsi", mmsi)
                            .addValue("name", cut(s.name(), 40)).addValue("callsign", cut(s.callsign(), 10))
                            .addValue("type", s.shipType() == null ? null : s.shipType().shortValue(), Types.SMALLINT)
                            .addValue("destination", cut(s.destination(), 40)));
                }
            }
            try {
                jdbc.batchUpdate("""
                        INSERT INTO ais_ship (mmsi, name, callsign, ship_type, destination) VALUES (:mmsi, :name, :callsign, :type, :destination)
                        ON CONFLICT (mmsi) DO UPDATE SET name = coalesce(EXCLUDED.name, ais_ship.name),
                            callsign = coalesce(EXCLUDED.callsign, ais_ship.callsign), ship_type = coalesce(EXCLUDED.ship_type, ais_ship.ship_type),
                            destination = coalesce(EXCLUDED.destination, ais_ship.destination), last_seen = now()
                        """, ships.toArray(new MapSqlParameterSource[0]));
            } catch (RuntimeException e) {
                log.warn("AIS ship details not stored: {}", e.getMessage());
            }
        }
    }

    private void write(List<MapSqlParameterSource> rows) {
        if (rows.isEmpty()) {
            return;
        }
        try {
            jdbc.batchUpdate("""
                    INSERT INTO ais_position (mmsi, at, lat, lon, sog, cog, nav_status) VALUES (:mmsi, :at, :lat, :lon, :sog, :cog, :status)
                    ON CONFLICT DO NOTHING
                    """, rows.toArray(new MapSqlParameterSource[0]));
            // Ships whose details were not heard yet still get a row, so they can be listed.
            Map<Object, Object> latest = new LinkedHashMap<>();
            for (MapSqlParameterSource r : rows) {
                latest.put(r.getValue("mmsi"), r.getValue("at"));
            }
            jdbc.batchUpdate("""
                    INSERT INTO ais_ship (mmsi, first_seen, last_seen) VALUES (:mmsi, :at, :at)
                    ON CONFLICT (mmsi) DO UPDATE SET last_seen = greatest(ais_ship.last_seen, EXCLUDED.last_seen)
                    """, latest.entrySet().stream().map(e -> new MapSqlParameterSource("mmsi", e.getKey())
                    .addValue("at", e.getValue(), Types.TIMESTAMP_WITH_TIMEZONE)).toArray(MapSqlParameterSource[]::new));
        } catch (RuntimeException e) {
            log.warn("{} AIS positions not stored: {}", rows.size(), e.getMessage());
        }
    }

    /** Once an hour: positions older than AIS_KEEP_DAYS go, and ships with none left. */
    @Scheduled(initialDelay = 300_000, fixedDelay = 3_600_000)
    public void expire() {
        if (!enabled()) {
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource("days", keepDays);
        int positions = jdbc.update("DELETE FROM ais_position WHERE at < now() - make_interval(days => :days)", params);
        jdbc.update("""
                DELETE FROM ais_ship s WHERE s.last_seen < now() - make_interval(days => :days)
                  AND NOT EXISTS (SELECT 1 FROM ais_position p WHERE p.mmsi = s.mmsi)
                """, params);
        if (positions > 0) {
            log.info("AIS history: {} positions older than {} days removed", positions, keepDays);
        }
        // Forget the thinning state of ships not heard for a day.
        long dayAgo = System.currentTimeMillis() - 86_400_000L;
        lastStored.entrySet().removeIf(e -> e.getValue()[0] < dayAgo);
        lastCog.keySet().retainAll(lastStored.keySet());
    }

    // ---- Reading ----

    /** Ships with stored positions, most recently heard first, matching a name, call sign or MMSI when given. */
    public List<Map<String, Object>> ships(String query, int limit) {
        String q = query == null ? "" : query.strip();
        MapSqlParameterSource params = new MapSqlParameterSource("limit", limit)
                .addValue("q", q.isEmpty() ? null : "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%", Types.VARCHAR)
                .addValue("mmsi", q.matches("\\d{1,9}") ? Long.parseLong(q) : null, Types.BIGINT);
        return jdbc.query("""
                SELECT s.mmsi, s.name, s.callsign, s.ship_type, s.destination, s.first_seen, s.last_seen
                FROM ais_ship s
                WHERE (CAST(:q AS TEXT) IS NULL OR s.name ILIKE :q OR s.callsign ILIKE :q OR s.mmsi = :mmsi)
                ORDER BY s.last_seen DESC LIMIT :limit
                """, params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("mmsi", rs.getLong("mmsi"));
            row.put("name", rs.getString("name"));
            row.put("callsign", rs.getString("callsign"));
            row.put("shipType", rs.getObject("ship_type"));
            row.put("destination", rs.getString("destination"));
            row.put("firstSeen", instant(rs.getTimestamp("first_seen")));
            row.put("lastSeen", instant(rs.getTimestamp("last_seen")));
            return row;
        });
    }

    /**
     * A ship's past voyages between two times: runs of positions with no gap over six hours. Each point is
     * [lat, lon, epoch seconds, speed knots or null].
     */
    public Map<String, Object> voyages(long mmsi, Instant from, Instant to) {
        List<double[]> points = new ArrayList<>();
        jdbc.query("""
                SELECT lat, lon, extract(epoch FROM at) AS t, sog FROM ais_position
                WHERE mmsi = :mmsi AND at >= :from AND at <= :to ORDER BY at LIMIT :limit
                """, new MapSqlParameterSource("mmsi", mmsi)
                .addValue("from", from.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("to", to.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("limit", MAX_POINTS + 1), rs -> {
            Object sog = rs.getObject("sog");
            points.add(new double[] {rs.getDouble("lat"), rs.getDouble("lon"), rs.getDouble("t"),
                    sog == null ? Double.NaN : ((Number) sog).doubleValue()});
        });
        boolean truncated = points.size() > MAX_POINTS;
        if (truncated) {
            points.remove(points.size() - 1);
        }
        List<Map<String, Object>> voyages = new ArrayList<>();
        List<double[]> current = new ArrayList<>();
        for (double[] p : points) {
            if (!current.isEmpty() && p[2] - current.get(current.size() - 1)[2] > VOYAGE_GAP_S) {
                voyages.add(voyage(current));
                current = new ArrayList<>();
            }
            current.add(p);
        }
        if (!current.isEmpty()) {
            voyages.add(voyage(current));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mmsi", mmsi);
        out.put("voyages", voyages);
        out.put("truncated", truncated);
        return out;
    }

    private static Map<String, Object> voyage(List<double[]> points) {
        double nm = 0;
        double maxSog = 0;
        List<Object[]> track = new ArrayList<>(points.size());
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            if (i > 0) {
                nm += distanceNm(points.get(i - 1), p);
            }
            if (!Double.isNaN(p[3])) {
                maxSog = Math.max(maxSog, p[3]);
            }
            track.add(new Object[] {p[0], p[1], (long) p[2], Double.isNaN(p[3]) ? null : Math.round(p[3] * 10) / 10.0});
        }
        double hours = (points.get(points.size() - 1)[2] - points.get(0)[2]) / 3600.0;
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("start", Instant.ofEpochSecond((long) points.get(0)[2]).toString());
        v.put("end", Instant.ofEpochSecond((long) points.get(points.size() - 1)[2]).toString());
        v.put("distanceNm", Math.round(nm * 10) / 10.0);
        v.put("hours", Math.round(hours * 10) / 10.0);
        v.put("averageKn", hours > 0 ? Math.round(nm / hours * 10) / 10.0 : null);
        v.put("maxKn", maxSog);
        v.put("points", track);
        return v;
    }

    private static double distanceNm(double[] a, double[] b) {
        double p1 = Math.toRadians(a[0]);
        double p2 = Math.toRadians(b[0]);
        double dp = p2 - p1;
        double dl = Math.toRadians(b[1] - a[1]);
        double h = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * 3440.065 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    private static String cut(String text, int max) {
        if (text == null) {
            return null;
        }
        String t = text.strip();
        return t.isEmpty() ? null : t.length() > max ? t.substring(0, max) : t;
    }

    private static String instant(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
