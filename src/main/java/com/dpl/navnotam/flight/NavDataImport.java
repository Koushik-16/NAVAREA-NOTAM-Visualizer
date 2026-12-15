package com.dpl.navnotam.flight;

import com.dpl.navnotam.parse.AerodromeDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Imports waypoints and airways for flight planning, from an administrator's files:
 * <ul>
 * <li>X-Plane earth_fix.dat and earth_awy.dat (formats 1100/1101, and the older 600/640 airway format with positions);</li>
 * <li>ARINC 424 files: enroute waypoints (EA), VHF navaids (D), NDBs (DB) and enroute airways (ER).</li>
 * </ul>
 * A file may be gzipped, or a zip holding several (fixes are read before airways). Each import replaces what came
 * before from the same kind of source.
 */
@Service
public class NavDataImport {

    private static final Logger log = LoggerFactory.getLogger(NavDataImport.class);
    static final long MAX_UNPACKED_BYTES = 2L * 1024 * 1024 * 1024;
    static final int MAX_ZIP_ENTRIES = 20;
    static final int MAX_LINE = 2000;
    static final int MAX_ROWS = 3_000_000;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final NavData nav;
    private final AerodromeDirectory aerodromes;

    public NavDataImport(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions, NavData nav, AerodromeDirectory aerodromes) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.nav = nav;
        this.aerodromes = aerodromes;
    }

    record Fix(String ident, String region, double lat, double lon) {
    }

    record Awy(String airway, String fromIdent, double fromLat, double fromLon, String toIdent, double toLat, double toLon,
               String direction, String level, Integer lowerFl, Integer upperFl) {
    }

    /** What one file held. */
    private static final class Parsed {
        final List<Fix> fixes = new ArrayList<>();
        final List<String[]> xplaneAirways = new ArrayList<>();
        final List<Awy> airways = new ArrayList<>();
        final List<String> arincRoutes = new ArrayList<>();
        final Map<String, double[]> arincPlaces = new HashMap<>();
        final List<String> notes = new ArrayList<>();
        boolean xplaneFixes;
        boolean xplaneAirwayFile;
        boolean arinc;
        int skipped;
    }

    /** Reads the upload and stores it. Returns counts and notes for the page. */
    public Map<String, Object> importFile(String filename, InputStream upload) throws IOException {
        Parsed parsed = new Parsed();
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        Limited limited = new Limited(new BufferedInputStream(upload));
        if (name.endsWith(".zip")) {
            // Entries are read as they come; airway ends are matched to waypoints only after all files are read.
            try (ZipInputStream zip = new ZipInputStream(limited)) {
                Limited unpacked = new Limited(zip);
                ZipEntry entry;
                int entries = 0;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    if (++entries > MAX_ZIP_ENTRIES) {
                        throw new IllegalArgumentException("The zip holds more than " + MAX_ZIP_ENTRIES + " files.");
                    }
                    String entryName = entry.getName().toLowerCase(Locale.ROOT);
                    if (!(entryName.endsWith(".dat") || entryName.endsWith(".txt") || entryName.endsWith(".pc") || !entryName.contains("."))) {
                        parsed.notes.add("Left out " + safe(entry.getName()) + " (not a .dat, .txt or ARINC file).");
                        continue;
                    }
                    read(unpacked, parsed);
                }
            }
        } else if (name.endsWith(".gz")) {
            read(new Limited(new GZIPInputStream(limited)), parsed);
        } else {
            read(limited, parsed);
        }
        return store(parsed);
    }

    private void read(InputStream in, Parsed parsed) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
        String line;
        int format = 0;
        int lineNo = 0;
        while ((line = reader.readLine()) != null) {
            lineNo++;
            if (line.length() > MAX_LINE) {
                throw new IllegalArgumentException("Line " + lineNo + " is too long: this is not a navigation data file.");
            }
            if (parsed.fixes.size() + parsed.xplaneAirways.size() + parsed.arincRoutes.size() + parsed.airways.size() > MAX_ROWS) {
                throw new IllegalArgumentException("The file holds more than " + MAX_ROWS + " records.");
            }
            if (lineNo <= 3 && format == 0) {
                String t = line.strip();
                if (t.equals("I") || t.equals("A")) {
                    continue;
                }
                if (t.matches("^(1100|1101|1200|600|640)\\b.*")) {
                    format = Integer.parseInt(t.split("\\s+")[0]);
                    continue;
                }
            }
            if (format == 0 && line.length() >= 100 && (line.charAt(0) == 'S' || line.charAt(0) == 'T')) {
                arinc(line, parsed);
                continue;
            }
            String t = line.strip();
            if (t.isEmpty() || t.equals("99")) {
                continue;
            }
            String[] f = t.split("\\s+");
            if (format == 0) {
                parsed.skipped++;
                continue;
            }
            if (isNumber(f[0]) && f.length >= 3 && isNumber(f[1])) {
                // earth_fix.dat: lat lon ident [terminal-area region type]
                parsed.xplaneFixes = true;
                double lat = Double.parseDouble(f[0]);
                double lon = Double.parseDouble(f[1]);
                String ident = f[2].toUpperCase(Locale.ROOT);
                if (f.length >= 5 && !f[3].equals("ENRT")) {
                    // A terminal fix of one airport: not used on airways.
                    continue;
                }
                if (valid(ident) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180) {
                    parsed.fixes.add(new Fix(ident, f.length >= 5 ? region(f[4]) : null, lat, lon));
                } else {
                    parsed.skipped++;
                }
            } else if (f.length >= 10 && isNumber(f[1]) && isNumber(f[2])) {
                // Old earth_awy.dat (640): ident lat lon ident lat lon level lower upper names
                parsed.xplaneAirwayFile = true;
                try {
                    String level = f[6].equals("1") ? "L" : f[6].equals("2") ? "H" : "B";
                    for (String airway : f[9].split("-")) {
                        if (valid(airway)) {
                            parsed.airways.add(new Awy(airway.toUpperCase(Locale.ROOT), f[0].toUpperCase(Locale.ROOT), Double.parseDouble(f[1]),
                                    Double.parseDouble(f[2]), f[3].toUpperCase(Locale.ROOT), Double.parseDouble(f[4]), Double.parseDouble(f[5]),
                                    "B", level, fl(f[7]), fl(f[8])));
                        }
                    }
                } catch (NumberFormatException e) {
                    parsed.skipped++;
                }
            } else if (f.length >= 11) {
                // earth_awy.dat 1100: ident region type ident region type direction level lower upper names
                parsed.xplaneAirwayFile = true;
                parsed.xplaneAirways.add(f);
            } else {
                parsed.skipped++;
            }
        }
    }

    private static boolean isNumber(String s) {
        return s.matches("[-+]?\\d+(\\.\\d+)?");
    }

    private static boolean valid(String ident) {
        return ident.matches("[A-Za-z0-9]{1,8}");
    }

    private static String region(String s) {
        return s.matches("[A-Za-z0-9]{1,4}") ? s.toUpperCase(Locale.ROOT) : null;
    }

    private static Integer fl(String s) {
        try {
            int v = Integer.parseInt(s.strip());
            return v >= 0 && v <= 999 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- ARINC 424 ----

    private static String col(String line, int from, int to) {
        // 1-based, inclusive, as the specification numbers the columns.
        if (line.length() < to) {
            return line.length() < from ? "" : line.substring(from - 1).strip();
        }
        return line.substring(from - 1, to).strip();
    }

    /** Latitude N/S DD MM SS ss (columns 33-41) and longitude E/W DDD MM SS ss (42-51). */
    static double[] arincPosition(String line) {
        String lat = col(line, 33, 41);
        String lon = col(line, 42, 51);
        if (!lat.matches("[NS]\\d{8}") || !lon.matches("[EW]\\d{9}")) {
            return null;
        }
        double la = Integer.parseInt(lat.substring(1, 3)) + Integer.parseInt(lat.substring(3, 5)) / 60.0
                + Integer.parseInt(lat.substring(5, 9)) / 100.0 / 3600.0;
        double lo = Integer.parseInt(lon.substring(1, 4)) + Integer.parseInt(lon.substring(4, 6)) / 60.0
                + Integer.parseInt(lon.substring(6, 10)) / 100.0 / 3600.0;
        return new double[] {lat.charAt(0) == 'S' ? -la : la, lon.charAt(0) == 'W' ? -lo : lo};
    }

    private void arinc(String line, Parsed parsed) {
        parsed.arinc = true;
        char section = line.charAt(4);
        char subsection = line.charAt(5);
        // Continuation records (column 39 not 0 or 1) carry no position.
        if (section == 'E' && subsection == 'A') {
            char continuation = line.length() > 21 ? line.charAt(21) : '0';
            if (continuation != '0' && continuation != '1') {
                return;
            }
            String ident = col(line, 14, 18);
            String region = col(line, 20, 21);
            double[] p = arincPosition(line);
            if (p != null && valid(ident)) {
                parsed.fixes.add(new Fix(ident, region(region), p[0], p[1]));
                parsed.arincPlaces.put(ident + "|" + region, p);
            }
        } else if (section == 'D' && (subsection == ' ' || subsection == 'B')) {
            String ident = col(line, 14, 17);
            String region = col(line, 20, 21);
            double[] p = arincPosition(line);
            if (p == null && subsection == ' ') {
                // A DME without VOR has its position in the DME columns (56-74).
                String lat = col(line, 56, 64);
                String lon = col(line, 65, 74);
                if (lat.matches("[NS]\\d{8}") && lon.matches("[EW]\\d{9}")) {
                    p = arincPosition(" ".repeat(32) + lat + lon);
                }
            }
            if (p != null && valid(ident)) {
                parsed.arincPlaces.put(ident + "|" + region, p);
            }
        } else if (section == 'E' && subsection == 'R') {
            parsed.arincRoutes.add(line);
        }
    }

    private void arincAirways(Parsed parsed) {
        String previousRoute = null;
        String previousIdent = null;
        double[] previous = null;
        boolean previousEnds = false;
        for (String line : parsed.arincRoutes) {
            String route = col(line, 14, 18).toUpperCase(Locale.ROOT);
            String ident = col(line, 30, 34);
            String region = col(line, 35, 36);
            double[] p = parsed.arincPlaces.get(ident + "|" + region);
            if (p == null) {
                List<NavData.Point> found = nav.candidates(ident);
                p = found.isEmpty() ? null : new double[] {found.get(0).lat(), found.get(0).lon()};
            }
            char endFlag = line.length() > 40 ? line.charAt(40) : ' ';
            if (p == null || !valid(route)) {
                parsed.skipped++;
                previousRoute = null;
                continue;
            }
            if (route.equals(previousRoute) && previous != null && !previousEnds) {
                char level = line.length() > 45 ? line.charAt(45) : 'B';
                char direction = line.length() > 46 ? line.charAt(46) : ' ';
                Integer lower = altitudeFl(col(line, 84, 88));
                Integer upper = altitudeFl(col(line, 94, 98));
                String dir = direction == 'F' ? "F" : "B";
                Awy segment = direction == 'B'
                        // Only backwards: stored the other way round, forward.
                        ? new Awy(route, ident, p[0], p[1], previousIdent, previous[0], previous[1], "F", lvl(level), lower, upper)
                        : new Awy(route, previousIdent, previous[0], previous[1], ident, p[0], p[1], dir, lvl(level), lower, upper);
                parsed.airways.add(segment);
            }
            previousRoute = route;
            previousIdent = ident;
            previous = p;
            previousEnds = endFlag == 'E';
        }
    }

    private static String lvl(char c) {
        return c == 'H' ? "H" : c == 'L' ? "L" : "B";
    }

    /** "05000" feet or "FL180" to a flight level. */
    private static Integer altitudeFl(String text) {
        if (text.matches("FL\\d{3}")) {
            return Integer.parseInt(text.substring(2));
        }
        if (text.matches("\\d{5}")) {
            return Math.min(999, Integer.parseInt(text) / 100);
        }
        return null;
    }

    // ---- X-Plane 1100 airways: ends named by ident and region ----

    private void xplaneAirways(Parsed parsed) {
        if (parsed.xplaneAirways.isEmpty()) {
            return;
        }
        Map<String, double[]> fixes = new HashMap<>();
        for (Fix f : parsed.fixes) {
            fixes.put(f.ident() + "|" + f.region(), new double[] {f.lat(), f.lon()});
        }
        if (fixes.isEmpty()) {
            // The fixes from an earlier import.
            jdbc.query("SELECT ident, region, lat, lon FROM nav_fix WHERE source = 'XPLANE'", Map.of(),
                    rs -> {
                        fixes.put(rs.getString(1) + "|" + rs.getString(2), new double[] {rs.getDouble(3), rs.getDouble(4)});
                    });
        }
        int unresolved = 0;
        for (String[] f : parsed.xplaneAirways) {
            double[] a = end(f[0], f[1], f[2], fixes);
            double[] b = end(f[3], f[4], f[5], fixes);
            if (a == null || b == null) {
                unresolved++;
                continue;
            }
            String direction = f[6].toUpperCase(Locale.ROOT);
            String level = f[7].equals("1") ? "L" : f[7].equals("2") ? "H" : "B";
            for (String airway : f[10].split("-")) {
                if (!valid(airway)) {
                    continue;
                }
                String name = airway.toUpperCase(Locale.ROOT);
                if (direction.equals("B")) {
                    parsed.airways.add(new Awy(name, f[3].toUpperCase(Locale.ROOT), b[0], b[1], f[0].toUpperCase(Locale.ROOT), a[0], a[1], "F",
                            level, fl(f[8]), fl(f[9])));
                } else {
                    parsed.airways.add(new Awy(name, f[0].toUpperCase(Locale.ROOT), a[0], a[1], f[3].toUpperCase(Locale.ROOT), b[0], b[1],
                            direction.equals("F") ? "F" : "B", level, fl(f[8]), fl(f[9])));
                }
            }
        }
        if (unresolved > 0) {
            parsed.notes.add(unresolved + " airway segments name a waypoint that is not known (import earth_fix.dat first, or with it in one zip).");
        }
    }

    /** An airway end: type 11 a fix, 2 an NDB, 3 a VOR/DME. */
    private double[] end(String ident, String region, String type, Map<String, double[]> fixes) {
        String id = ident.toUpperCase(Locale.ROOT);
        String reg = region.toUpperCase(Locale.ROOT);
        double[] p = fixes.get(id + "|" + reg);
        if (p != null || type.equals("11")) {
            return p;
        }
        String country = aerodromes.countryOf(reg).orElse(null);
        NavData.Navaid best = null;
        for (NavData.Navaid n : nav.navaids(id)) {
            boolean ndb = n.type().contains("NDB");
            if ((type.equals("2") == ndb) && (country == null || country.equals(n.country()))) {
                best = n;
                break;
            }
        }
        return best == null ? null : new double[] {best.lat(), best.lon()};
    }

    // ---- Storing ----

    private Map<String, Object> store(Parsed parsed) {
        xplaneAirways(parsed);
        if (parsed.arinc) {
            arincAirways(parsed);
        }
        String source = parsed.arinc ? "ARINC424" : "XPLANE";
        if (parsed.fixes.isEmpty() && parsed.airways.isEmpty()) {
            throw new IllegalArgumentException("No waypoints or airways were found. Send X-Plane earth_fix.dat / earth_awy.dat or an ARINC 424 file.");
        }
        boolean replaceFixes = !parsed.fixes.isEmpty();
        boolean replaceAirways = !parsed.airways.isEmpty();
        transactions.executeWithoutResult(status -> {
            MapSqlParameterSource s = new MapSqlParameterSource("source", source);
            if (replaceFixes) {
                jdbc.update("DELETE FROM nav_fix WHERE source = :source", s);
                List<MapSqlParameterSource> batch = new ArrayList<>();
                for (Fix f : parsed.fixes) {
                    batch.add(new MapSqlParameterSource().addValue("ident", f.ident().toUpperCase(Locale.ROOT)).addValue("region", f.region())
                            .addValue("lat", f.lat()).addValue("lon", f.lon()).addValue("source", source));
                    if (batch.size() == 5000) {
                        insertFixes(batch);
                    }
                }
                insertFixes(batch);
            }
            if (replaceAirways) {
                jdbc.update("DELETE FROM airway_segment WHERE source = :source", s);
                List<MapSqlParameterSource> batch = new ArrayList<>();
                for (Awy a : parsed.airways) {
                    batch.add(new MapSqlParameterSource().addValue("airway", a.airway()).addValue("fromIdent", a.fromIdent())
                            .addValue("fromLat", a.fromLat()).addValue("fromLon", a.fromLon()).addValue("toIdent", a.toIdent())
                            .addValue("toLat", a.toLat()).addValue("toLon", a.toLon()).addValue("direction", a.direction())
                            .addValue("level", a.level()).addValue("lower", a.lowerFl(), java.sql.Types.INTEGER)
                            .addValue("upper", a.upperFl(), java.sql.Types.INTEGER).addValue("source", source));
                    if (batch.size() == 5000) {
                        insertAirways(batch);
                    }
                }
                insertAirways(batch);
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        out.put("fixes", parsed.fixes.size());
        out.put("airwaySegments", parsed.airways.size());
        out.put("skipped", parsed.skipped);
        out.put("notes", parsed.notes);
        log.info("Navigation data imported ({}): {} waypoints, {} airway segments, {} lines skipped", source, parsed.fixes.size(),
                parsed.airways.size(), parsed.skipped);
        return out;
    }

    private void insertFixes(List<MapSqlParameterSource> batch) {
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO nav_fix (ident, region, lat, lon, source) VALUES (:ident, :region, :lat, :lon, :source)",
                    batch.toArray(new MapSqlParameterSource[0]));
            batch.clear();
        }
    }

    private void insertAirways(List<MapSqlParameterSource> batch) {
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO airway_segment (airway, from_ident, from_lat, from_lon, to_ident, to_lat, to_lon, direction, level, lower_fl, upper_fl, source)
                    VALUES (:airway, :fromIdent, :fromLat, :fromLon, :toIdent, :toLat, :toLon, :direction, :level, :lower, :upper, :source)
                    """, batch.toArray(new MapSqlParameterSource[0]));
            batch.clear();
        }
    }

    public void clear(String source) {
        if (!source.equals("XPLANE") && !source.equals("ARINC424")) {
            throw new IllegalArgumentException("Unknown source.");
        }
        transactions.executeWithoutResult(status -> {
            MapSqlParameterSource s = new MapSqlParameterSource("source", source);
            jdbc.update("DELETE FROM nav_fix WHERE source = :source", s);
            jdbc.update("DELETE FROM airway_segment WHERE source = :source", s);
        });
    }

    private static String safe(String name) {
        String n = name.replaceAll("[^A-Za-z0-9._/ -]", "?");
        return n.length() > 80 ? n.substring(0, 80) : n;
    }

    /** Stops reading after MAX_UNPACKED_BYTES, so a small packed file cannot unpack without end. */
    private static final class Limited extends FilterInputStream {
        private long count;

        Limited(InputStream in) {
            super(in);
        }

        private void add(long n) throws IOException {
            if (n > 0 && (count += n) > MAX_UNPACKED_BYTES) {
                throw new IOException("The file unpacks to more than 2 GB.");
            }
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                add(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            add(n);
            return n;
        }
    }
}
