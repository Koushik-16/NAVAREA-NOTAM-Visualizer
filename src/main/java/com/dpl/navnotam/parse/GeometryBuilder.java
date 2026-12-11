package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.ParsedArea.LocationSource;
import com.dpl.navnotam.parse.ParsedArea.Shape;
import com.dpl.navnotam.parse.coord.CoordinateParser;
import com.dpl.navnotam.parse.coord.CoordinateParser.Position;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the positions in a warning body into shapes, keeping the published vertex order so concave
 * areas stay concave. Handles labelled sub-areas, radius circles, arcs and several rings in a row.
 */
public final class GeometryBuilder {

    private static final Pattern MARKER = Pattern.compile(
            "\\(([A-Z]{1,2}|\\d{1,2})\\)"
                    + "|(?m:^[ \\t]*([A-Z]{1,2})[ \\t]*$)"
                    + "|(?m:^[ \\t]*([A-Z])[.)][ \\t])"
                    + "|\\bAREA[ \\t]+([A-Z0-9]{1,2})[ \\t]*[:\\-]"
                    + "|(?<![\\d./\\-A-Z])(\\d{1,2})[.)/](?=[ \\t\\n]*[A-Z(\\d]|[ \\t])");

    /** Chinese text separates areas with "诸点连线范围内，", where the words come after each area's points. */
    private static final Pattern ZH_AREA_END = Pattern.compile("[诸各]?点?连线[^，。；;、]{0,12}[，。；;]");

    private static final Pattern ARC = Pattern.compile(
            "(?i)(ANTI[\\s\\-]?|COUNTER[\\s\\-]?)?CLOCK\\s?WISE\\s+ARC\\b.*?"
                    + "CENT(?:ERED|RED|ER|RE)\\s*(?:AT|ON|:)?[\\s(]*$|"
                    + "(?i)\\bARC\\b.*?CENT(?:ERED|RED|ER|RE)\\s*(?:AT|ON|:)?[\\s(]*$",
            Pattern.DOTALL);

    private static final Pattern HAS_ARC = Pattern.compile("(?i)\\bARC\\b");

    private static final List<Pattern> RADIUS_PATTERNS = List.of(
            Pattern.compile("(?i)\\b(?:RADIUS|RAD|RADIAL\\s+AREA|FLOATING\\s+AREA|CIRCLE)\\b[^0-9\\n]{0,40}?(\\d+(?:\\.\\d+)?)\\s*(NM|KM|KMS|MILES?|MI|M|FT)\\b"),
            Pattern.compile("(?i)\\b(\\d+(?:\\.\\d+)?)\\s*(NM|KM|KMS|MILES?|MI|M)\\s*(?:RADIUS|RAD|RADIAL|CIRCLE|AROUND)\\b"),
            Pattern.compile("(?i)\\bWITHIN\\s+(\\d+(?:\\.\\d+)?)\\s*(NM|KM|KMS|MILES?|MI|M)\\s+(?:OF|FROM|FM)\\b"),
            Pattern.compile("半径\\D{0,8}?(\\d+(?:\\.\\d+)?)\\s*(海里|千米|公里|米|NM|M)"),
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(海里|千米|公里|米)\\s*(?:为半径|范围)"));

    private static final Pattern AREA_WORDS = Pattern.compile(
            "(?i)\\b(AREAS?|BOUNDED|BOUNDARY|WITHIN|WI|ENCLOSED|POLYGON|BOX|ZONE|SECTOR)\\b|连线|范围|区域|海域|水域");
    private static final Pattern LINE_WORDS = Pattern.compile(
            "(?i)\\b(JOINING|TRACK\\s?LINE|TRACK|ROUTE|CABLE|PIPELINE|LINE|BETWEEN|BTN|TOWING|TOW|TUG|VIA)\\b|拖带|拖轮|航经|转向点|前往|驶往|航线|航路");
    private static final Pattern MULTI_POINT_WORDS = Pattern.compile(
            "(?i)\\b(POSITIONS|PSNS|BUOYS|WRECKS|LIGHTS|OBSTACLES|OBSTS)\\b");

    private record Group(String label, List<Position> positions, int textStart, int textEnd) {
    }

    private GeometryBuilder() {
    }

    public static List<ParsedArea> build(String body) {
        List<Position> positions = CoordinateParser.extract(body);
        if (positions.isEmpty()) {
            return List.of();
        }
        List<Group> groups = group(body, positions);
        boolean hasArc = HAS_ARC.matcher(body).find();

        List<ParsedArea> areas = new ArrayList<>();
        boolean allSingles = groups.stream().allMatch(g -> distinct(g.positions).size() == 1);
        Double globalRadius = hasArc ? null : radiusNm(body);

        if (allSingles) {
            buildFromSingles(body, groups, globalRadius, areas);
        } else {
            for (Group group : groups) {
                String section = body.substring(group.textStart, group.textEnd);
                Double radius = hasArc ? null : radiusNm(section);
                buildFromGroup(body, section, group, radius == null ? globalRadius : radius, areas);
            }
        }
        return areas;
    }

    /** Every section has one distinct position: separate circles, one list polygon, or points. */
    private static void buildFromSingles(String body, List<Group> groups, Double radius, List<ParsedArea> out) {
        List<double[]> unique = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Group group : groups) {
            double[] point = latLon(group.positions.get(0));
            if (unique.stream().noneMatch(u -> sameSpot(u, point))) {
                unique.add(point);
                labels.add(group.label);
            }
        }
        if (radius != null) {
            for (int i = 0; i < unique.size(); i++) {
                out.add(new ParsedArea(labels.get(i), Shape.CIRCLE, List.of(unique.get(i)), radius, LocationSource.COORDINATES));
            }
            return;
        }
        boolean numericOnly = groups.size() > 2 && labels.stream().allMatch(l -> l == null || l.matches("\\d+"));
        if (numericOnly && unique.size() >= 3 && AREA_WORDS.matcher(body).find()
                && !MULTI_POINT_WORDS.matcher(body).find()) {
            out.add(new ParsedArea(null, Shape.POLYGON, normalizeWrap(unique), null, LocationSource.COORDINATES));
            return;
        }
        if (numericOnly && LINE_WORDS.matcher(body).find()) {
            out.add(new ParsedArea(null, Shape.LINE, normalizeWrap(unique), null, LocationSource.COORDINATES));
            return;
        }
        for (int i = 0; i < unique.size(); i++) {
            out.add(new ParsedArea(labels.get(i), Shape.POINT, List.of(unique.get(i)), null, LocationSource.COORDINATES));
        }
    }

    private static void buildFromGroup(String body, String section, Group group, Double radius, List<ParsedArea> out) {
        // A band of latitudes and longitudes: its north and south edges are parallels, not great circles.
        boolean band = group.positions.size() == 4 && group.positions.stream().allMatch(Position::boxCorner);
        if (band) {
            List<double[]> corners = new ArrayList<>();
            group.positions.forEach(p -> corners.add(latLon(p)));
            out.add(new ParsedArea(group.label, Shape.POLYGON, normalizeWrap(corners), null, LocationSource.COORDINATES, true));
            return;
        }
        for (List<double[]> ring : splitRings(body, group.positions)) {
            String label = group.label;
            List<double[]> points = dropClosingVertex(ring);
            if (points.isEmpty()) {
                continue;
            }
            if (points.size() == 1) {
                Shape shape = radius != null ? Shape.CIRCLE : Shape.POINT;
                out.add(new ParsedArea(label, shape, points, radius, LocationSource.COORDINATES));
            } else if (points.size() == 2) {
                // Two positions are only a line when the text joins them. Otherwise they are two places.
                if (LINE_WORDS.matcher(section).find()) {
                    out.add(new ParsedArea(label, Shape.LINE, normalizeWrap(points), null, LocationSource.COORDINATES));
                } else {
                    for (double[] point : points) {
                        out.add(new ParsedArea(label, radius != null ? Shape.CIRCLE : Shape.POINT, List.of(point), radius, LocationSource.COORDINATES));
                    }
                }
            } else if (AREA_WORDS.matcher(section).find() || wasClosed(ring)) {
                out.add(new ParsedArea(label, Shape.POLYGON, normalizeWrap(points), null, LocationSource.COORDINATES));
            } else if (LINE_WORDS.matcher(section).find()) {
                out.add(new ParsedArea(label, Shape.LINE, normalizeWrap(points), null, LocationSource.COORDINATES));
            } else if (MULTI_POINT_WORDS.matcher(section).find()) {
                for (double[] point : points) {
                    out.add(new ParsedArea(label, Shape.POINT, List.of(point), null, LocationSource.COORDINATES));
                }
            } else {
                out.add(new ParsedArea(label, Shape.POLYGON, normalizeWrap(points), null, LocationSource.COORDINATES));
            }
        }
    }

    private static List<Group> group(String body, List<Position> positions) {
        List<int[]> starts = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        Matcher m = MARKER.matcher(body);
        while (m.find()) {
            if (insidePosition(positions, m.start())) {
                continue;
            }
            String label = firstNonNull(m.group(1), m.group(2), m.group(3), m.group(4), m.group(5));
            starts.add(new int[] {m.start()});
            labels.add(label);
        }
        Matcher ends = ZH_AREA_END.matcher(body);
        while (ends.find()) {
            int at = 0;
            while (at < starts.size() && starts.get(at)[0] < ends.end()) {
                at++;
            }
            starts.add(at, new int[] {ends.end()});
            labels.add(at, null);
        }

        List<Group> groups = new ArrayList<>();
        List<Position> current = new ArrayList<>();
        String currentLabel = null;
        int currentStart = 0;
        int markerIndex = 0;
        for (Position position : positions) {
            String nextLabel = currentLabel;
            int nextStart = currentStart;
            boolean crossed = false;
            while (markerIndex < starts.size() && starts.get(markerIndex)[0] < position.start()) {
                nextLabel = labels.get(markerIndex);
                nextStart = starts.get(markerIndex)[0];
                crossed = true;
                markerIndex++;
            }
            if (crossed && !current.isEmpty()) {
                groups.add(new Group(currentLabel, current, currentStart, nextStart));
                current = new ArrayList<>();
            }
            if (crossed) {
                currentLabel = nextLabel;
                currentStart = nextStart;
            }
            current.add(position);
        }
        groups.add(new Group(currentLabel, current, currentStart, body.length()));
        return groups;
    }

    /** Splits a position run into rings, expanding arcs, and starts anew when a ring closes. */
    private static List<List<double[]>> splitRings(String body, List<Position> positions) {
        List<List<double[]>> rings = new ArrayList<>();
        List<double[]> ring = new ArrayList<>();
        int i = 0;
        while (i < positions.size()) {
            Position current = positions.get(i);
            double[] point = latLon(current);
            if (ring.isEmpty() || !sameSpot(ring.get(ring.size() - 1), point)) {
                ring.add(point);
            }
            if (ring.size() >= 4 && sameSpot(ring.get(0), point)) {
                rings.add(ring);
                ring = new ArrayList<>();
                i++;
                continue;
            }
            if (i + 2 < positions.size()) {
                Position candidateCentre = positions.get(i + 1);
                String gap = body.substring(current.end(), candidateCentre.start());
                Matcher arc = ARC.matcher(gap);
                if (arc.find()) {
                    Position end = positions.get(i + 2);
                    appendArc(ring, point, latLon(candidateCentre), latLon(end), direction(gap));
                    i += 2;
                    continue;
                }
            }
            i++;
        }
        if (!ring.isEmpty()) {
            rings.add(ring);
        }
        return rings;
    }

    private static Boolean direction(String gap) {
        String upper = gap.toUpperCase(Locale.ROOT);
        if (upper.contains("ANTI") || upper.contains("COUNTER")) {
            return false;
        }
        return upper.contains("CLOCK") ? Boolean.TRUE : null;
    }

    private static void appendArc(List<double[]> ring, double[] start, double[] centre, double[] end, Boolean clockwise) {
        double startBearing = GeoMath.bearing(centre, start);
        double endBearing = GeoMath.bearing(centre, end);
        double startRadius = GeoMath.distanceNm(centre, start);
        double endRadius = GeoMath.distanceNm(centre, end);
        double sweep = (endBearing - startBearing + 360) % 360;
        boolean goClockwise = clockwise != null ? clockwise : sweep <= 180;
        double signedSweep = goClockwise ? sweep : sweep - 360;
        int steps = Math.max(2, (int) Math.ceil(Math.abs(signedSweep) / 5.0));
        for (int s = 1; s < steps; s++) {
            double fraction = (double) s / steps;
            double radius = startRadius + (endRadius - startRadius) * fraction;
            ring.add(GeoMath.destination(centre, radius, startBearing + signedSweep * fraction));
        }
    }

    private static Double radiusNm(String text) {
        for (Pattern pattern : RADIUS_PATTERNS) {
            Matcher m = pattern.matcher(text);
            if (m.find()) {
                double value = Double.parseDouble(m.group(1));
                double nm = toNm(value, m.group(2).toUpperCase(Locale.ROOT));
                if (nm > 0) {
                    return nm;
                }
            }
        }
        return null;
    }

    private static double toNm(double value, String unit) {
        return switch (unit) {
            case "NM", "海里" -> value;
            case "千米", "公里" -> value / 1.852;
            case "米" -> value / 1852.0;
            case "KM", "KMS" -> value / 1.852;
            case "M" -> value / 1852.0;
            case "FT" -> value * 0.3048 / 1852.0;
            default -> value * 1.609344 / 1.852;
        };
    }

    private static List<double[]> dropClosingVertex(List<double[]> ring) {
        if (ring.size() >= 2 && sameSpot(ring.get(0), ring.get(ring.size() - 1))) {
            return new ArrayList<>(ring.subList(0, ring.size() - 1));
        }
        return ring;
    }

    private static boolean wasClosed(List<double[]> ring) {
        return ring.size() >= 4 && sameSpot(ring.get(0), ring.get(ring.size() - 1));
    }

    /** A shape spanning more than 180 degrees of longitude crosses the antimeridian. */
    private static List<double[]> normalizeWrap(List<double[]> points) {
        double min = points.stream().mapToDouble(p -> p[1]).min().orElse(0);
        double max = points.stream().mapToDouble(p -> p[1]).max().orElse(0);
        if (max - min <= 180) {
            return points;
        }
        List<double[]> shifted = new ArrayList<>(points.size());
        for (double[] point : points) {
            shifted.add(new double[] {point[0], point[1] < 0 ? point[1] + 360 : point[1]});
        }
        return shifted;
    }

    private static List<double[]> distinct(List<Position> positions) {
        List<double[]> unique = new ArrayList<>();
        for (Position position : positions) {
            double[] point = latLon(position);
            if (unique.stream().noneMatch(u -> sameSpot(u, point))) {
                unique.add(point);
            }
        }
        return unique;
    }

    private static boolean insidePosition(List<Position> positions, int offset) {
        for (Position position : positions) {
            if (offset >= position.start() && offset < position.end()) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameSpot(double[] a, double[] b) {
        return Math.abs(a[0] - b[0]) < 1e-7 && Math.abs(a[1] - b[1]) < 1e-7;
    }

    private static double[] latLon(Position position) {
        return new double[] {position.lat(), position.lon()};
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }
}
