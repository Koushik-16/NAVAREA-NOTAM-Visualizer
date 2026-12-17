package com.dpl.navnotam.search;

import com.dpl.navnotam.parse.date.DateTimeParser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The filters shared by the list, facets, GeoJSON, export and WMS endpoints. One definition renders
 * to both SQL and GeoServer CQL so the map and the result list always show the same warnings.
 */
public record WarningFilter(
        List<String> types,
        List<String> countries,
        List<String> severities,
        List<String> categories,
        List<String> statuses,
        Instant from,
        Instant to,
        // The time slider: in force at this moment (and not cancelled by then), or null.
        Instant at,
        List<String> terms,
        double[] within,
        Boolean mapped) {

    private static final Set<String> TYPES = Set.of("NAVAREA", "NOTAM", "COASTAL", "NAVTEX");
    /** Each search word is a scan of every warning's text, so their number and length are bounded. */
    private static final int MAX_TERMS = 12;
    private static final int MAX_TERM_CHARS = 64;
    private static final Set<String> SEVERITIES = Set.of("CRITICAL", "HIGH", "MEDIUM", "LOW", "INFO");
    private static final Set<String> STATUSES = Set.of("ACTIVE", "UPCOMING", "EXPIRED", "CANCELLED", "PERMANENT", "UNDATED");
    private static final Set<String> CATEGORIES = Set.of(
            "MILITARY", "HAZARD", "OFFSHORE", "PORT_SAR", "NAV_AID", "AIRSPACE", "AERODROME", "GENERAL");

    /** Computes a warning's status. The first matching rule wins. */
    public static final String STATUS_SQL = """
            CASE
                WHEN w.cancelled_at IS NOT NULL THEN 'CANCELLED'
                WHEN w.valid_from IS NOT NULL AND w.valid_from > now() THEN 'UPCOMING'
                WHEN w.permanent THEN 'PERMANENT'
                WHEN w.valid_to IS NOT NULL AND w.valid_to < now() THEN 'EXPIRED'
                WHEN w.valid_from IS NULL AND w.valid_to IS NULL THEN 'UNDATED'
                ELSE 'ACTIVE'
            END
            """;


    public static WarningFilter from(HttpServletRequest request) {
        Instant from = instant(request, "from", false);
        Instant to = instant(request, "to", true);
        String date = request.getParameter("date");
        if (date != null && !date.isBlank()) {
            Instant day = parseDate(date, "date");
            Instant start = day.atOffset(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC);
            from = start;
            to = start.plusSeconds(86_399);
        }
        Instant at = instant(request, "at", false);
        if (at != null) {
            from = at;
            to = at;
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("The 'from' date must not be after the 'to' date.");
        }
        return new WarningFilter(
                allowed(request, "type", TYPES),
                countryCodes(request),
                allowed(request, "severity", SEVERITIES),
                allowed(request, "category", CATEGORIES),
                allowed(request, "status", STATUSES),
                from,
                to,
                at,
                terms(request.getParameter("q")),
                bounds(request.getParameter("within")),
                mapped(request.getParameter("mapped")));
    }

    /** Everything this filter asks for, as text: two filters with the same text give the same answer. */
    public String key() {
        return types + "|" + countries + "|" + severities + "|" + categories + "|" + statuses + "|" + from + "|" + to + "|" + at + "|" + terms + "|"
                + java.util.Arrays.toString(within) + "|" + mapped;
    }

    /** This filter with one multi-choice dimension switched off, for counting that dimension's options. */
    public WarningFilter without(String facet) {
        return new WarningFilter(
                facet.equals("type") ? List.of() : types,
                facet.equals("country") ? List.of() : countries,
                facet.equals("severity") ? List.of() : severities,
                facet.equals("category") ? List.of() : categories,
                facet.equals("status") ? List.of() : statuses,
                from, to, at, terms, within, mapped);
    }

    /** Appends SQL conditions over alias w. Every value is bound as a parameter. */
    public String toSql(MapSqlParameterSource params) {
        List<String> conditions = new ArrayList<>();
        if (!types.isEmpty()) {
            conditions.add("w.warning_type IN (:types)");
            params.addValue("types", types);
        }
        if (!countries.isEmpty()) {
            conditions.add("w.countries && ARRAY[:countries]::text[]");
            params.addValue("countries", countries);
        }
        if (!severities.isEmpty()) {
            conditions.add("w.severity IN (:severities)");
            params.addValue("severities", severities);
        }
        if (!categories.isEmpty()) {
            conditions.add("w.category IN (:categories)");
            params.addValue("categories", categories);
        }
        if (!statuses.isEmpty()) {
            conditions.add("(" + STATUS_SQL + ") IN (:statuses)");
            params.addValue("statuses", statuses);
        }
        if (from != null || to != null) {
            conditions.add("w.validity && tstzrange(:from, :to, '[]')");
            conditions.add("(w.valid_from IS NOT NULL OR w.valid_to IS NOT NULL)");
            params.addValue("from", offset(from), Types.TIMESTAMP_WITH_TIMEZONE);
            params.addValue("to", offset(to), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        if (at != null) {
            conditions.add("(w.cancelled_at IS NULL OR w.cancelled_at > :at)");
            params.addValue("at", offset(at), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        for (int i = 0; i < terms.size(); i++) {
            conditions.add("w.search_text ILIKE :term" + i);
            params.addValue("term" + i, "%" + terms.get(i) + "%");
        }
        if (within != null) {
            conditions.add("""
                    EXISTS (SELECT 1 FROM warning_area wa WHERE wa.warning_id = w.id
                            AND wa.geom && ST_MakeEnvelope(:west, :south, :east, :north, 4326))
                    """);
            params.addValue("west", within[0]).addValue("south", within[1])
                    .addValue("east", within[2]).addValue("north", within[3]);
        }
        if (mapped != null) {
            conditions.add(mapped ? "w.area_count > 0" : "w.area_count = 0");
        }
        return conditions.isEmpty() ? "TRUE" : String.join(" AND ", conditions);
    }

    /**
     * The same conditions as ECQL over the v_warning_area view. Every value has already been checked
     * against a closed list or reduced to safe characters, so this text cannot break out of a literal.
     */
    public String toCql() {
        List<String> conditions = new ArrayList<>();
        if (!types.isEmpty()) {
            conditions.add("warning_type IN (" + quotedList(types) + ")");
        }
        if (!countries.isEmpty()) {
            List<String> likes = new ArrayList<>();
            for (String country : countries) {
                likes.add("countries_text LIKE '%|" + country + "|%'");
            }
            conditions.add("(" + String.join(" OR ", likes) + ")");
        }
        if (!severities.isEmpty()) {
            conditions.add("severity IN (" + quotedList(severities) + ")");
        }
        if (!categories.isEmpty()) {
            conditions.add("category IN (" + quotedList(categories) + ")");
        }
        if (!statuses.isEmpty()) {
            List<String> parts = new ArrayList<>();
            String now = cqlTime(Instant.now());
            for (String status : statuses) {
                parts.add(statusCql(status, now));
            }
            conditions.add("(" + String.join(" OR ", parts) + ")");
        }
        if (from != null || to != null) {
            if (to != null) {
                conditions.add("(valid_from IS NULL OR valid_from <= " + cqlTime(to) + ")");
            }
            if (from != null) {
                conditions.add("(valid_to IS NULL OR valid_to >= " + cqlTime(from) + ")");
            }
            conditions.add("(valid_from IS NOT NULL OR valid_to IS NOT NULL)");
        }
        if (at != null) {
            conditions.add("(cancelled_at IS NULL OR cancelled_at > " + cqlTime(at) + ")");
        }
        for (String term : terms) {
            conditions.add("search_text ILIKE '%" + term + "%'");
        }
        if (within != null) {
            conditions.add(String.format(Locale.ROOT, "BBOX(geom,%f,%f,%f,%f)", within[0], within[1], within[2], within[3]));
        }
        return conditions.isEmpty() ? "INCLUDE" : String.join(" AND ", conditions);
    }

    /** Mirrors STATUS_SQL in CQL. The earlier rules are excluded in each branch to keep the order. */
    private static String statusCql(String status, String now) {
        String notCancelled = "cancelled_at IS NULL";
        String notUpcoming = "(valid_from IS NULL OR valid_from <= " + now + ")";
        String notExpired = "(valid_to IS NULL OR valid_to >= " + now + ")";
        return switch (status) {
            case "CANCELLED" -> "cancelled_at IS NOT NULL";
            case "UPCOMING" -> "(" + notCancelled + " AND valid_from > " + now + ")";
            case "PERMANENT" -> "(" + notCancelled + " AND " + notUpcoming + " AND permanent = true)";
            case "EXPIRED" -> "(" + notCancelled + " AND " + notUpcoming + " AND permanent = false AND valid_to < " + now + ")";
            case "UNDATED" -> "(" + notCancelled + " AND permanent = false AND valid_from IS NULL AND valid_to IS NULL)";
            default -> "(" + notCancelled + " AND " + notUpcoming + " AND " + notExpired + " AND permanent = false"
                    + " AND (valid_from IS NOT NULL OR valid_to IS NOT NULL))";
        };
    }

    private static String quotedList(List<String> values) {
        return String.join(",", values.stream().map(v -> "'" + v + "'").toList());
    }

    private static String cqlTime(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atOffset(ZoneOffset.UTC).withNano(0));
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static List<String> allowed(HttpServletRequest request, String name, Set<String> permitted) {
        List<String> values = new ArrayList<>();
        for (String value : csv(request, name)) {
            String upper = value.toUpperCase(Locale.ROOT);
            if (!permitted.contains(upper)) {
                throw new IllegalArgumentException("Unknown " + name + ": " + value);
            }
            values.add(upper);
        }
        return values;
    }

    private static List<String> countryCodes(HttpServletRequest request) {
        List<String> values = new ArrayList<>();
        for (String value : csv(request, "country")) {
            String upper = value.toUpperCase(Locale.ROOT);
            if (!upper.matches("[A-Z]{2}")) {
                throw new IllegalArgumentException("Country must be a 2-letter ISO code: " + value);
            }
            values.add(upper);
        }
        return values;
    }

    private static List<String> csv(HttpServletRequest request, String name) {
        String[] raw = request.getParameterValues(name);
        if (raw == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String part : raw) {
            Arrays.stream(part.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(values::add);
        }
        return values;
    }

    /**
     * Search words, reduced to letters, digits and / . - so they mean the same in SQL and CQL
     * and cannot act as wildcards or end a string literal.
     */
    static List<String> terms(String q) {
        if (q == null || q.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        for (String word : q.split("\\s+")) {
            String clean = word.replaceAll("[^\\p{L}\\p{N}/.\\-]", "");
            if (clean.length() > MAX_TERM_CHARS) {
                clean = clean.substring(0, MAX_TERM_CHARS);
            }
            if (!clean.isEmpty()) {
                terms.add(clean);
            }
        }
        if (terms.size() > MAX_TERMS) {
            throw new IllegalArgumentException("Search for at most " + MAX_TERMS + " words at a time.");
        }
        return terms;
    }

    private static double[] bounds(String within) {
        if (within == null || within.isBlank()) {
            return null;
        }
        String[] parts = within.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("'within' must be west,south,east,north.");
        }
        try {
            return checkedBounds(new double[] {Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                    Double.parseDouble(parts[2]), Double.parseDouble(parts[3])}, "within");
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'within' must contain numbers.");
        }
    }

    /** Longitude may run past Â±180 for a view that crosses the date line, but not without limit. */
    static double[] checkedBounds(double[] b, String name) {
        for (double value : b) {
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("'" + name + "' must contain ordinary numbers.");
            }
        }
        if (Math.abs(b[0]) > 540 || Math.abs(b[2]) > 540 || Math.abs(b[1]) > 90 || Math.abs(b[3]) > 90) {
            throw new IllegalArgumentException("'" + name + "' is outside the world.");
        }
        return b;
    }

    private static Boolean mapped(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Boolean.parseBoolean(value);
    }

    private static Instant instant(HttpServletRequest request, String name, boolean endOfDay) {
        String value = request.getParameter(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        Instant parsed = parseDate(value, name);
        // A bare date in the "to" field covers that whole day.
        boolean dateOnly = value.trim().matches("\\d{4}-\\d{2}-\\d{2}");
        return endOfDay && dateOnly ? parsed.plusSeconds(86_399) : parsed;
    }

    private static Instant parseDate(String value, String name) {
        return DateTimeParser.parse(value).orElseThrow(
                () -> new IllegalArgumentException("Cannot read '" + name + "' as a date: " + value));
    }
}
