package com.dpl.navnotam.flight;

import com.dpl.navnotam.parse.AerodromeDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Places a flight can go by: aerodromes (OurAirports), radio navaids (OurAirports), waypoints and airways imported by
 * an administrator (X-Plane or ARINC 424 files), and positions written out.
 */
@Component
public class NavData {

    private static final Logger log = LoggerFactory.getLogger(NavData.class);

    /** A place on a flight. kind: AERODROME, NAVAID, FIX or POSITION. */
    public record Point(String ident, String name, String kind, double lat, double lon, Double elevationFt, String detail) {
    }

    public record Navaid(String ident, String name, String type, String frequency, double lat, double lon, Double elevationFt,
                         String country, Double magVar) {
    }

    /** One airway segment as stored. */
    public record Segment(String airway, String fromIdent, double fromLat, double fromLon, String toIdent, double toLat,
                          double toLon, String direction, String level, Integer lowerFl, Integer upperFl) {
    }

    private final AerodromeDirectory aerodromes;
    private final NamedParameterJdbcTemplate jdbc;
    private final Map<String, List<Navaid>> navaids = new HashMap<>();
    private final List<Navaid> allNavaids = new ArrayList<>();

    public NavData(AerodromeDirectory aerodromes, NamedParameterJdbcTemplate jdbc) {
        this.aerodromes = aerodromes;
        this.jdbc = jdbc;
        ClassPathResource resource = new ClassPathResource("data/navaids.tsv.gz");
        if (!resource.exists()) {
            log.warn("No navaid list (data/navaids.tsv.gz); scripts/get-route-data.py makes it.");
            return;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(resource.getInputStream()),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 9) {
                    continue;
                }
                try {
                    Navaid n = new Navaid(f[0], f[1], f[2], frequency(f[2], f[3]), Double.parseDouble(f[4]), Double.parseDouble(f[5]),
                            number(f[6]), f[7], number(f[8]));
                    navaids.computeIfAbsent(n.ident(), k -> new ArrayList<>()).add(n);
                    allNavaids.add(n);
                } catch (NumberFormatException ignored) {
                    // A broken row is left out.
                }
            }
        } catch (IOException e) {
            log.warn("Cannot read the navaid list: {}", e.getMessage());
        }
    }

    private static Double number(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(text.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** VOR, DME and TACAN frequencies are in kHz in the source: shown in MHz. */
    private static String frequency(String type, String khz) {
        Double f = number(khz);
        if (f == null) {
            return null;
        }
        if (type.contains("NDB")) {
            return String.format(Locale.ROOT, "%.0f kHz", f);
        }
        return String.format(Locale.ROOT, "%.2f MHz", f / 1000.0);
    }

    public int navaidCount() {
        return allNavaids.size();
    }

    public AerodromeDirectory aerodromes() {
        return aerodromes;
    }

    // ---- Positions written out ----

    private static final Pattern ICAO_POSITION = Pattern.compile(
            "^(\\d{2})(\\d{2})?(\\d{2})?([NS])(\\d{3})(\\d{2})?(\\d{2})?([EW])$");
    private static final Pattern DECIMAL_POSITION = Pattern.compile(
            "^([-+]?\\d{1,2}(?:\\.\\d+)?)\\s*[,/ ]\\s*([-+]?\\d{1,3}(?:\\.\\d+)?)$");
    private static final Pattern HEMISPHERE_POSITION = Pattern.compile(
            "^([NS])\\s*(\\d{1,2}(?:\\.\\d+)?)\\s*[, ]?\\s*([EW])\\s*(\\d{1,3}(?:\\.\\d+)?)$");

    /** A position written as in ICAO flight plans (2830N07712E, 28N077E, 283015N0771230E) or as decimal degrees. */
    public static Point position(String text) {
        if (text == null) {
            return null;
        }
        String t = text.strip().toUpperCase(Locale.ROOT);
        Matcher m = ICAO_POSITION.matcher(t);
        double lat;
        double lon;
        if (m.matches()) {
            lat = Integer.parseInt(m.group(1)) + (m.group(2) == null ? 0 : Integer.parseInt(m.group(2)) / 60.0)
                    + (m.group(3) == null ? 0 : Integer.parseInt(m.group(3)) / 3600.0);
            lon = Integer.parseInt(m.group(5)) + (m.group(6) == null ? 0 : Integer.parseInt(m.group(6)) / 60.0)
                    + (m.group(7) == null ? 0 : Integer.parseInt(m.group(7)) / 3600.0);
            // Minutes and seconds go together: 2830N07712E has both, 28N077E neither.
            if ((m.group(2) == null) != (m.group(6) == null) || (m.group(3) == null) != (m.group(7) == null)) {
                return null;
            }
            if (m.group(4).equals("S")) {
                lat = -lat;
            }
            if (m.group(8).equals("W")) {
                lon = -lon;
            }
        } else if ((m = DECIMAL_POSITION.matcher(t)).matches()) {
            lat = Double.parseDouble(m.group(1));
            lon = Double.parseDouble(m.group(2));
        } else if ((m = HEMISPHERE_POSITION.matcher(t)).matches()) {
            lat = Double.parseDouble(m.group(2)) * (m.group(1).equals("S") ? -1 : 1);
            lon = Double.parseDouble(m.group(4)) * (m.group(3).equals("W") ? -1 : 1);
        } else {
            return null;
        }
        if (Math.abs(lat) > 90 || Math.abs(lon) > 180) {
            return null;
        }
        return new Point(icaoPosition(lat, lon), null, "POSITION", lat, lon, null, null);
    }

    /** A position as an ICAO flight plan writes it: 2830N07712E. */
    public static String icaoPosition(double lat, double lon) {
        int latMin = (int) Math.round(Math.abs(lat) * 60);
        int lonMin = (int) Math.round(Math.abs(lon) * 60);
        return String.format(Locale.ROOT, "%02d%02d%s%03d%02d%s", latMin / 60, latMin % 60, lat < 0 ? "S" : "N",
                lonMin / 60, lonMin % 60, lon < 0 ? "W" : "E");
    }

    // ---- Looking up names ----

    /** Every place with this identifier: an aerodrome, navaids, imported waypoints. */
    public List<Point> candidates(String ident) {
        String id = ident == null ? "" : ident.strip().toUpperCase(Locale.ROOT);
        List<Point> out = new ArrayList<>();
        if (id.isEmpty() || id.length() > 8) {
            return out;
        }
        aerodromes.find(id).ifPresent(a -> out.add(aerodrome(a)));
        for (Navaid n : navaids.getOrDefault(id, List.of())) {
            out.add(navaid(n));
        }
        jdbc.query("SELECT ident, region, lat, lon FROM nav_fix WHERE ident = :ident LIMIT 200", new MapSqlParameterSource("ident", id),
                rs -> {
                    out.add(new Point(rs.getString("ident"), null, "FIX", rs.getDouble("lat"), rs.getDouble("lon"), null,
                            rs.getString("region")));
                });
        return out;
    }

    public static Point aerodrome(AerodromeDirectory.Aerodrome a) {
        return new Point(a.icao(), a.name(), "AERODROME", a.lat(), a.lon(), a.elevationFt(), a.iata());
    }

    public static Point navaid(Navaid n) {
        return new Point(n.ident(), n.name(), "NAVAID", n.lat(), n.lon(), n.elevationFt(),
                n.type() + (n.frequency() == null ? "" : " " + n.frequency()));
    }

    /** Places matching a search, for the page's pickers. */
    public List<Point> search(String query, int max) {
        String q = query == null ? "" : query.strip().toUpperCase(Locale.ROOT);
        List<Point> out = new ArrayList<>();
        Point position = position(q);
        if (position != null) {
            out.add(position);
        }
        if (q.length() < 2) {
            return out;
        }
        for (AerodromeDirectory.Aerodrome a : aerodromes.search(q, max)) {
            out.add(aerodrome(a));
        }
        for (Navaid n : navaids.getOrDefault(q, List.of())) {
            out.add(navaid(n));
        }
        if (q.length() >= 3) {
            for (Navaid n : allNavaids) {
                if (out.size() >= max * 2) {
                    break;
                }
                if (!n.ident().equals(q) && n.name().toUpperCase(Locale.ROOT).contains(q)) {
                    out.add(navaid(n));
                }
            }
        }
        if (q.matches("[A-Z0-9]{2,8}")) {
            jdbc.query("SELECT ident, region, lat, lon FROM nav_fix WHERE ident LIKE :prefix ORDER BY ident LIMIT 30",
                    new MapSqlParameterSource("prefix", q + "%"), rs -> {
                        out.add(new Point(rs.getString("ident"), null, "FIX", rs.getDouble("lat"), rs.getDouble("lon"), null,
                                rs.getString("region")));
                    });
        }
        return out.size() > max ? out.subList(0, max) : out;
    }

    /** The segments of an airway, as imported. */
    public List<Segment> airway(String name) {
        return jdbc.query("""
                SELECT airway, from_ident, from_lat, from_lon, to_ident, to_lat, to_lon, direction, level, lower_fl, upper_fl
                FROM airway_segment WHERE airway = :name LIMIT 5000
                """, new MapSqlParameterSource("name", name.toUpperCase(Locale.ROOT)), (rs, n) -> new Segment(
                rs.getString("airway"), rs.getString("from_ident"), rs.getDouble("from_lat"), rs.getDouble("from_lon"),
                rs.getString("to_ident"), rs.getDouble("to_lat"), rs.getDouble("to_lon"), rs.getString("direction"),
                rs.getString("level"), (Integer) rs.getObject("lower_fl"), (Integer) rs.getObject("upper_fl")));
    }

    /** Airway segments starting or ending inside a box (west may exceed east across the 180th meridian), at most max. */
    public List<Segment> airwaysIn(double west, double south, double east, double north, int max) {
        String lonTest = west <= east ? "BETWEEN :west AND :east" : "NOT BETWEEN :east AND :west";
        // lonTest is one of two fixed strings; every value is a bound parameter.
        String sql = "SELECT airway, from_ident, from_lat, from_lon, to_ident, to_lat, to_lon, direction, level, lower_fl, upper_fl "
                + "FROM airway_segment "
                + "WHERE (from_lat BETWEEN :south AND :north AND from_lon " + lonTest + ") "
                + "OR (to_lat BETWEEN :south AND :north AND to_lon " + lonTest + ") "
                + "LIMIT :max";
        return jdbc.query(sql, new MapSqlParameterSource("west", west).addValue("east", east).addValue("south", south).addValue("north", north)
                .addValue("max", max), (rs, n) -> new Segment(
                rs.getString("airway"), rs.getString("from_ident"), rs.getDouble("from_lat"), rs.getDouble("from_lon"),
                rs.getString("to_ident"), rs.getDouble("to_lat"), rs.getDouble("to_lon"), rs.getString("direction"),
                rs.getString("level"), (Integer) rs.getObject("lower_fl"), (Integer) rs.getObject("upper_fl")));
    }

    public boolean airwayExists(String name) {
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM airway_segment WHERE airway = :name)",
                new MapSqlParameterSource("name", name.toUpperCase(Locale.ROOT)), Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    public Map<String, Object> counts() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("navaids", allNavaids.size());
        out.put("fixes", jdbc.queryForList("SELECT source, count(*) AS n FROM nav_fix GROUP BY source", Map.of()));
        out.put("airwaySegments", jdbc.queryForList("SELECT source, count(*) AS n, count(DISTINCT airway) AS airways FROM airway_segment GROUP BY source", Map.of()));
        return out;
    }

    /** Navaids with an identifier, for resolving airway ends that name a navaid. */
    List<Navaid> navaids(String ident) {
        return navaids.getOrDefault(ident, List.of());
    }
}
