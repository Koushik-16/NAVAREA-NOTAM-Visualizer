package com.dpl.navnotam.search;

import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * What the viewer has switched off on the map. This is separate from the filters, because a hidden
 * warning must stay in the result list so it can be switched back on. Ids are parsed to numbers, so
 * they are safe to place directly in SQL and CQL text.
 */
public record MapExclusions(List<Long> hiddenWarnings, List<Long> hiddenAreas, Long onlyWarning, double[] mapBounds, List<Long> onlyWarnings) {

    public static final MapExclusions NONE = new MapExclusions(List.of(), List.of(), null, null, List.of());

    private static final int MAX_IDS = 2000;

    public static MapExclusions from(HttpServletRequest request) {
        String only = request.getParameter("onlyWarning");
        return new MapExclusions(ids(request.getParameter("hideWarnings")), ids(request.getParameter("hideAreas")),
                only == null || only.isBlank() ? null : number(only), bounds(request.getParameter("mapBounds")), ids(request.getParameter("onlyWarnings")));
    }

    /** Extra SQL conditions, given the aliases of the warning and warning_area tables. */
    public String sql(String warning, String area) {
        StringBuilder out = new StringBuilder();
        if (mapBounds != null) {
            out.append(String.format(Locale.ROOT, " AND %s.geom && ST_MakeEnvelope(%f, %f, %f, %f, 4326)", area,
                    mapBounds[0], mapBounds[1], mapBounds[2], mapBounds[3]));
        }
        if (!onlyWarnings.isEmpty()) {
            out.append(" AND ").append(warning).append(".id IN (").append(list(onlyWarnings)).append(")");
        }
        if (onlyWarning != null) {
            out.append(" AND ").append(warning).append(".id = ").append(onlyWarning);
        }
        if (!hiddenWarnings.isEmpty()) {
            out.append(" AND ").append(warning).append(".id NOT IN (").append(list(hiddenWarnings)).append(")");
        }
        if (!hiddenAreas.isEmpty()) {
            out.append(" AND ").append(area).append(".id NOT IN (").append(list(hiddenAreas)).append(")");
        }
        return out.toString();
    }

    /** The given CQL filter narrowed by these exclusions. */
    public String narrow(String cql) {
        List<String> parts = new ArrayList<>();
        if (!"INCLUDE".equals(cql)) {
            parts.add(cql);
        }
        if (mapBounds != null) {
            parts.add(String.format(Locale.ROOT, "BBOX(geom,%f,%f,%f,%f)", mapBounds[0], mapBounds[1], mapBounds[2], mapBounds[3]));
        }
        if (!onlyWarnings.isEmpty()) {
            parts.add("warning_id IN (" + list(onlyWarnings) + ")");
        }
        if (onlyWarning != null) {
            parts.add("warning_id = " + onlyWarning);
        }
        if (!hiddenWarnings.isEmpty()) {
            parts.add("warning_id NOT IN (" + list(hiddenWarnings) + ")");
        }
        if (!hiddenAreas.isEmpty()) {
            parts.add("area_id NOT IN (" + list(hiddenAreas) + ")");
        }
        return parts.isEmpty() ? "INCLUDE" : String.join(" AND ", parts);
    }

    /** The loaded map's area as west,south,east,north. Only warnings inside it belong on the map. */
    private static double[] bounds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("'mapBounds' must be west,south,east,north.");
        }
        try {
            return WarningFilter.checkedBounds(new double[] {Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                    Double.parseDouble(parts[2]), Double.parseDouble(parts[3])}, "mapBounds");
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'mapBounds' must contain numbers.");
        }
    }

    private static String list(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static List<Long> ids(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            if (!part.isBlank()) {
                out.add(number(part));
            }
        }
        if (out.size() > MAX_IDS) {
            throw new IllegalArgumentException("Too many items are switched off at once.");
        }
        return out;
    }

    private static long number(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid warning or area id.");
        }
    }
}
