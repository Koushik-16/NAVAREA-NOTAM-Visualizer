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
                    // A letter or two alone on a line, but not a word of the sentence broken there (... WI / FM / AT ...).
                    + "|(?m:^[ \\t]*(?!(?:WI|FM|AT|TO|OF|ON|IN|BY|NM|KM|FT|OR|AS|IS|UP)\\b)([A-Z]{1,2})[.):]?[ \\t]*$)"
                    + "|(?m:^[ \\t]*([A-Z]|II|III|IV|VI|VII|VIII|IX)[.)][ \\t])"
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

    /** Words that can only introduce the corners of one outline. */
    private static final Pattern OUTLINE_WORDS = Pattern.compile("(?i)\\b(BOUNDED|BOUNDARY|BOUNDARIES|ENCLOSED|POLYGON)\\b|连线");
    /** What a run of labelled positions (A. B. C.) is, by the word nearest before it. AREAS, plural, are separate places. */
    private static final Pattern RUN_WORDS = Pattern.compile(
            "(?i)\\b(?:(?<area>AREA|BOX|ZONE|SECTOR)|(?<line>JOINING|TRACK\\s?LINES?|TRACKS?|ROUTES?|CABLES?|PIPELINES?|LINE)"
                    + "|(?<things>AREAS|BUOYS?|WRECKS?|LIGHTS?|OBSTACLES?|OBSTS?|MARKS?|PLATFORMS?|RIGS?|WELLS?|BEACONS?))\\b");
    private static final Pattern THINGS = Pattern.compile("(?i)\\b(BUOYS?|WRECKS?|LIGHTS?|OBSTACLES?|OBSTS?|PLATFORMS?|RIGS?|WELLS?|BEACONS?)\\b");
    /** "IN VICINITY OF a, b, c": places worked at, in no particular order. They are not the corners of anything. */
    private static final Pattern VICINITY = Pattern.compile("(?i)\\b(VICINITY|VCY|VIC)\\b");
    /** "WI 2NM ON EITHER SIDE ALONG THE LINE JOINING": a strip along a line. */
    private static final Pattern CORRIDOR = Pattern.compile(
            "(?i)\\b(\\d+(?:\\.\\d+)?)\\s*(NM|KM|KMS|MILES?|M)\\s+(?:ON\\s+)?(?:EITHER|BOTH|EACH)\\s+SIDES?\\b");
    /** "AND ARC OF 41 NM RADIUS JOINING POINT B AND C": a side that is an arc about another corner. */
    private static final Pattern ARC_SIDE = Pattern.compile(
            "(?i)\\bARC\\s+OF\\s+(?:A\\s+)?(\\d+(?:\\.\\d+)?)\\s*(NM|KM)\\s+RADIUS\\s+JOINING\\s+(?:POINTS?\\s+)?\\(?([A-Z0-9]{1,2})\\)?\\s+(?:AND|TO)\\s+(?:POINT\\s+)?\\(?([A-Z0-9]{1,2})\\)?");
    /** The radius is for every position listed, not only the one in its own sentence. */
    private static final Pattern FOR_EACH = Pattern.compile("(?i)\\b(FLW|FLWG|FOLL|FOLLOWING|EACH|COORDS|POSITIONS|PSNS|POINTS)\\b");
    /** Words between two positions that join them, or number them. Any other word there is a name: "SAGAR UDAY 20-29N 072-17E, ABAN IV ...". */
    private static final Pattern JOINING_WORDS = Pattern.compile(
            "(?i)\\b(?:AND|TO|THEN|THENCE|THRU|THROUGH|OR|THE|IN|AT|OF|LAT|LONG|LATITUDE|LONGITUDE|DEG|DEGREES|MIN|SEC|NORTH|SOUTH|EAST|WEST|POINTS?|PT|POSN?|POSITIONS?|PSN"
                    + "|CORNERS?|WAYPOINTS?|WPT?|BACK|START|STARTING|ORIGIN|ORIGINAL|II+|IV|VI+|IX)\\b|[A-Za-z]*\\d+[A-Za-z]*|\\b[A-Za-z]\\b");
    private static final Pattern A_WORD = Pattern.compile("[A-Za-z]{2,}");
    /** An outline that follows something between two corners: words there describe its side. */
    private static final Pattern SIDE_WORDS = Pattern.compile("(?i)\\b(ALONG|ARC|COAST|COASTLINE|SHORE|SHORELINE|BOUNDARY|BORDER|FIR|CLOCKWISE|RADIUS|PARALLEL|MERIDIAN|LINE|CENTRED|CENTERED)\\b");
    /** "AREAS BOUNDED BY A. ... B. ...": the letters of several areas within one line, each before a position. */
    private static final Pattern AREAS_PLURAL = Pattern.compile("(?i)\\bAREAS\\b");
    private static final Pattern INLINE_LETTER = Pattern.compile("(?<![A-Z0-9./\\-])([A-M])[.)][ \\t]*\\n?[ \\t]*(?=\\d)");
    private static final List<String> ROMAN = List.of("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X");
    /** Text allowed between a label and its position for the label to name that corner: "A. ", "(B) ", "P3: ". */
    private static final int TIGHT_GAP = 6;

    static final String NOTE_REORDERED = "The published corners cross over, so they are joined here in the order that makes one area. Check the text.";
    static final String NOTE_HULL = "The published corners do not make a simple outline, so the area drawn is the smallest one around all of them. Check the text.";

    private record Group(String label, List<Position> positions, int textStart, int textEnd, int labelEnd) {
        /** One position, straight after its label. */
        boolean corner() {
            return label != null && distinct(positions).size() == 1 && positions.get(0).start() - labelEnd <= TIGHT_GAP;
        }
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
        String before = body.substring(0, positions.get(0).start());
        boolean onePlace = distinct(positions).size() == 1;
        Double shared = hasArc ? null : onePlace ? radiusNm(body) : radiusForEach(before);

        List<ParsedArea> areas = new ArrayList<>();
        int previousEnd = 0;
        for (int i = 0; i < groups.size(); ) {
            int to = i;
            while (to < groups.size() && groups.get(to).corner() && (to == i || follows(groups.get(to - 1).label, groups.get(to).label))) {
                to++;
            }
            List<Group> run = groups.subList(i, Math.max(to, i + 1));
            if (run.size() >= 2) {
                int last = run.get(run.size() - 1).positions.get(run.get(run.size() - 1).positions.size() - 1).end();
                int next = to < groups.size() ? groups.get(to).positions.get(0).start() : body.length();
                buildFromRun(run, body.substring(previousEnd, run.get(0).textStart), body.substring(last, next), hasArc, shared, areas);
                previousEnd = last;
                i = to;
                continue;
            }
            Group group = groups.get(i);
            String section = body.substring(group.textStart, group.textEnd);
            Double radius = hasArc ? null : radiusNm(section);
            buildFromGroup(body, section, body.substring(previousEnd, group.positions.get(0).start()), group, radius == null ? shared : radius, areas);
            previousEnd = group.positions.get(group.positions.size() - 1).end();
            i++;
        }
        return withoutRepeats(areas);
    }

    /** "WI RADIUS OF 1.6NM FM FLW COORD": a radius the text gives to all the positions that follow. */
    private static Double radiusForEach(String text) {
        for (Pattern pattern : RADIUS_PATTERNS) {
            Matcher m = pattern.matcher(text);
            while (m.find()) {
                if (FOR_EACH.matcher(text.substring(m.end(), Math.min(text.length(), m.end() + 40))).find()) {
                    double nm = toNm(Double.parseDouble(m.group(1)), m.group(2).toUpperCase(Locale.ROOT));
                    if (nm > 0) {
                        return nm;
                    }
                }
            }
        }
        return null;
    }

    /** A place named twice is one point, and the centre of a circle needs no point of its own. */
    private static List<ParsedArea> withoutRepeats(List<ParsedArea> areas) {
        List<ParsedArea> out = new ArrayList<>();
        for (ParsedArea area : areas) {
            boolean repeated = area.shape() == Shape.POINT && areas.stream().anyMatch(other -> other != area
                    && sameSpot(other.vertices().get(0), area.vertices().get(0))
                    && (other.shape() == Shape.CIRCLE || other.shape() == Shape.POINT && out.contains(other)));
            if (!repeated) {
                boolean circleAgain = area.shape() == Shape.CIRCLE && out.stream().anyMatch(other -> other.shape() == Shape.CIRCLE
                        && Math.abs(other.radiusNm() - area.radiusNm()) < 1e-6 && sameSpot(other.vertices().get(0), area.vertices().get(0)));
                if (!circleAgain) {
                    out.add(area);
                }
            }
        }
        return out;
    }

    /** Whether a label comes next after another: A then B, 1 then 2, I then II. */
    private static boolean follows(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.matches("\\d+") && b.matches("\\d+")) {
            return Integer.parseInt(b) == Integer.parseInt(a) + 1;
        }
        int roman = ROMAN.indexOf(a);
        if (roman >= 0 && roman + 1 < ROMAN.size() && ROMAN.get(roman + 1).equals(b)) {
            return true;
        }
        return a.length() == 1 && b.length() == 1 && Character.isLetter(a.charAt(0)) && b.charAt(0) == a.charAt(0) + 1;
    }

    /**
     * Positions labelled one by one (A. B. C., 1) 2) 3), I. II. III.). The words before the first say what they are:
     * the corners of an area, the points of a route, circles of one radius, or separate places.
     */
    private static void buildFromRun(List<Group> run, String intro, String trailer, boolean hasArc, Double shared, List<ParsedArea> out) {
        List<double[]> points = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Group g : run) {
            points.add(latLon(g.positions.get(0)));
            labels.add(g.label);
        }
        String kind = null;
        Matcher words = RUN_WORDS.matcher(intro);
        while (words.find()) {
            kind = words.group("area") != null ? "area" : words.group("line") != null ? "line" : "things";
        }
        boolean outline = OUTLINE_WORDS.matcher(intro).find();
        if ("area".equals(kind) && !outline && THINGS.matcher(intro).find()) {
            kind = "things";
        }
        Double radius = hasArc ? null : radiusNm(intro);
        if (radius == null && !outline && !"area".equals(kind)) {
            radius = shared;
        }
        if (radius != null && !outline) {
            for (int i = 0; i < points.size(); i++) {
                out.add(new ParsedArea(labels.get(i), Shape.CIRCLE, List.of(points.get(i)), radius, LocationSource.COORDINATES));
            }
        } else if (points.size() >= 3 && (outline || "area".equals(kind))) {
            List<double[]> ring = new ArrayList<>(points);
            Matcher arc = ARC_SIDE.matcher(trailer);
            if (arc.find()) {
                ring = withArcSide(points, labels, toNm(Double.parseDouble(arc.group(1)), arc.group(2).toUpperCase(Locale.ROOT)),
                        arc.group(3).toUpperCase(Locale.ROOT), arc.group(4).toUpperCase(Locale.ROOT));
            }
            addPolygon(null, dropClosingVertex(ring), out);
        } else if ("line".equals(kind)) {
            out.add(new ParsedArea(null, Shape.LINE, normalizeWrap(points), null, LocationSource.COORDINATES));
        } else {
            for (int i = 0; i < points.size(); i++) {
                out.add(new ParsedArea(labels.get(i), Shape.POINT, List.of(points.get(i)), null, LocationSource.COORDINATES));
            }
        }
    }

    /** The corners with the side between two of them drawn as an arc about whichever other corner is that far from both. */
    private static List<double[]> withArcSide(List<double[]> points, List<String> labels, double radiusNm, String from, String to) {
        int a = labels.indexOf(from);
        int b = labels.indexOf(to);
        if (a < 0 || b != a + 1) {
            return points;
        }
        for (int c = 0; c < points.size(); c++) {
            if (c != a && c != b && Math.abs(GeoMath.distanceNm(points.get(c), points.get(a)) - radiusNm) < radiusNm * 0.06
                    && Math.abs(GeoMath.distanceNm(points.get(c), points.get(b)) - radiusNm) < radiusNm * 0.06) {
                List<double[]> ring = new ArrayList<>(points.subList(0, a + 1));
                appendArc(ring, points.get(a), points.get(c), points.get(b), null);
                ring.addAll(points.subList(b, points.size()));
                return ring;
            }
        }
        return points;
    }

    /**
     * Adds an outline. Corners published in an order that crosses itself would make a bow-tie, which leaves part of
     * the area out: one swap that uncrosses them is made, and noted. If one is not enough the corners are not an
     * outline at all, and the smallest area round all of them is drawn instead, so nothing inside is missed.
     */
    private static void addPolygon(String label, List<double[]> corners, List<ParsedArea> out) {
        List<double[]> points = normalizeWrap(corners);
        String note = null;
        if (crossings(points) > 0) {
            List<double[]> uncrossed = uncross(points);
            note = uncrossed != null ? NOTE_REORDERED : NOTE_HULL;
            points = uncrossed != null ? uncrossed : hull(points);
        }
        out.add(new ParsedArea(label, points.size() >= 3 ? Shape.POLYGON : Shape.LINE, points, null, LocationSource.COORDINATES, false, note));
    }

    private static boolean cross(double[] a, double[] b, double[] c, double[] d) {
        double d1 = side(a, b, c);
        double d2 = side(a, b, d);
        double d3 = side(c, d, a);
        double d4 = side(c, d, b);
        return d1 * d2 < 0 && d3 * d4 < 0;
    }

    private static double side(double[] a, double[] b, double[] p) {
        double v = (b[1] - a[1]) * (p[0] - a[0]) - (b[0] - a[0]) * (p[1] - a[1]);
        return Math.abs(v) < 1e-12 ? 0 : v;
    }

    /**
     * The corners with crossings undone by turning round the shortest stretch of them that helps: once for a small
     * outline, and a few times for a long one whose close corners were listed out of turn. Null if that is not enough.
     */
    private static List<double[]> uncross(List<double[]> points) {
        int n = points.size();
        List<double[]> current = points;
        for (int move = 0; move < Math.max(1, n / 6); move++) {
            List<double[]> best = null;
            int fewest = crossings(current);
            for (int length = 2; length < n - 1; length++) {
                for (int i = 0; i + length < n; i++) {
                    if (cross(current.get(i), current.get(i + 1), current.get(i + length), current.get((i + length + 1) % n))) {
                        List<double[]> turned = new ArrayList<>(current);
                        java.util.Collections.reverse(turned.subList(i + 1, i + length + 1));
                        int left = crossings(turned);
                        if (left < fewest) {
                            fewest = left;
                            best = turned;
                        }
                    }
                }
            }
            if (best == null) {
                return null;
            }
            if (fewest == 0) {
                return best;
            }
            current = best;
        }
        return null;
    }

    private static int crossings(List<double[]> p) {
        int n = p.size();
        int count = 0;
        for (int i = 0; i < n; i++) {
            for (int j = i + 2; j < n; j++) {
                if ((i != 0 || j != n - 1) && cross(p.get(i), p.get((i + 1) % n), p.get(j), p.get((j + 1) % n))) {
                    count++;
                }
            }
        }
        return count;
    }

    private static List<double[]> hull(List<double[]> points) {
        List<double[]> sorted = new ArrayList<>(points);
        sorted.sort((a, b) -> a[1] != b[1] ? Double.compare(a[1], b[1]) : Double.compare(a[0], b[0]));
        List<double[]> out = new ArrayList<>();
        for (int pass = 0; pass < 2; pass++) {
            int base = out.size();
            for (double[] p : sorted) {
                while (out.size() >= base + 2 && side(out.get(out.size() - 2), out.get(out.size() - 1), p) <= 0) {
                    out.remove(out.size() - 1);
                }
                out.add(p);
            }
            out.remove(out.size() - 1);
            java.util.Collections.reverse(sorted);
        }
        return out;
    }

    private static void buildFromGroup(String body, String section, String intro, Group group, Double radius, List<ParsedArea> out) {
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
            Matcher strip = CORRIDOR.matcher(section);
            boolean outline = OUTLINE_WORDS.matcher(intro).find() || OUTLINE_WORDS.matcher(section).find() || wasClosed(ring);
            if (points.size() >= 2 && strip.find()) {
                out.add(new ParsedArea(label, Shape.LINE, normalizeWrap(points),
                        toNm(Double.parseDouble(strip.group(1)), strip.group(2).toUpperCase(Locale.ROOT)), LocationSource.COORDINATES));
                continue;
            }
            if (points.size() >= 3 && !outline && VICINITY.matcher(intro).find() && !LINE_WORDS.matcher(section).find()) {
                for (double[] point : points) {
                    out.add(new ParsedArea(label, radius != null ? Shape.CIRCLE : Shape.POINT, List.of(point), radius, LocationSource.COORDINATES));
                }
                continue;
            }
            if (points.size() >= 3 && !outline && !LINE_WORDS.matcher(intro).find() && namedPlaces(body, group.positions)) {
                for (double[] point : points) {
                    out.add(new ParsedArea(label, radius != null ? Shape.CIRCLE : Shape.POINT, List.of(point), radius, LocationSource.COORDINATES));
                }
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
            } else if (outline || AREA_WORDS.matcher(section).find()) {
                addPolygon(label, points, out);
            } else if (LINE_WORDS.matcher(section).find()) {
                out.add(new ParsedArea(label, Shape.LINE, normalizeWrap(points), null, LocationSource.COORDINATES));
            } else if (MULTI_POINT_WORDS.matcher(section).find()) {
                for (double[] point : points) {
                    out.add(new ParsedArea(label, Shape.POINT, List.of(point), null, LocationSource.COORDINATES));
                }
            } else {
                addPolygon(label, points, out);
            }
        }
    }

    /** Rigs, vessels or sites listed with a position each. Every position has a name of its own before it, which corners never have. */
    private static boolean namedPlaces(String body, List<Position> positions) {
        int named = 0;
        for (int i = 1; i < positions.size(); i++) {
            String gap = body.substring(positions.get(i - 1).end(), positions.get(i).start());
            if (SIDE_WORDS.matcher(gap).find()) {
                return false;
            }
            if (A_WORD.matcher(JOINING_WORDS.matcher(gap).replaceAll(" ")).find()) {
                named++;
            }
        }
        return named >= 2 && named * 4 >= (positions.size() - 1) * 3;
    }

    /**
     * Letters within a line that number whole areas: they run A, B, C, come after "AREAS", and each has three positions
     * or more before the next. Letters that number single corners are left to the corners' own rules.
     */
    private static List<int[]> inlineAreaLetters(String body, List<Position> positions) {
        List<int[]> found = new ArrayList<>();
        Matcher m = INLINE_LETTER.matcher(body);
        while (m.find()) {
            if (!insidePosition(positions, m.start()) && m.group(1).charAt(0) == 'A' + found.size()) {
                found.add(new int[] {m.start(), m.start() + 2});
            }
        }
        if (found.size() < 2 || !AREAS_PLURAL.matcher(body.substring(0, found.get(0)[0])).find()) {
            return List.of();
        }
        for (int i = 0; i < found.size(); i++) {
            int from = found.get(i)[0];
            int to = i + 1 < found.size() ? found.get(i + 1)[0] : body.length();
            if (positions.stream().filter(p -> p.start() >= from && p.start() < to).count() < 3) {
                return List.of();
            }
        }
        return found;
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
            starts.add(new int[] {m.start(), m.end()});
            labels.add(label);
        }
        for (int[] letter : inlineAreaLetters(body, positions)) {
            if (starts.stream().noneMatch(s -> s[0] <= letter[0] && s[1] > letter[0])) {
                int at = 0;
                while (at < starts.size() && starts.get(at)[0] < letter[0]) {
                    at++;
                }
                starts.add(at, letter);
                labels.add(at, body.substring(letter[0], letter[0] + 1));
            }
        }
        Matcher ends = ZH_AREA_END.matcher(body);
        while (ends.find()) {
            int at = 0;
            while (at < starts.size() && starts.get(at)[0] < ends.end()) {
                at++;
            }
            starts.add(at, new int[] {ends.end(), ends.end()});
            labels.add(at, null);
        }

        List<Group> groups = new ArrayList<>();
        List<Position> current = new ArrayList<>();
        String currentLabel = null;
        int currentStart = 0;
        int currentLabelEnd = 0;
        int markerIndex = 0;
        for (Position position : positions) {
            String nextLabel = currentLabel;
            int nextStart = currentStart;
            int nextLabelEnd = currentLabelEnd;
            boolean crossed = false;
            while (markerIndex < starts.size() && starts.get(markerIndex)[0] < position.start()) {
                nextLabel = labels.get(markerIndex);
                nextStart = starts.get(markerIndex)[0];
                nextLabelEnd = starts.get(markerIndex)[1];
                crossed = true;
                markerIndex++;
            }
            if (crossed && !current.isEmpty()) {
                groups.add(new Group(currentLabel, current, currentStart, nextStart, currentLabelEnd));
                current = new ArrayList<>();
            }
            if (crossed) {
                currentLabel = nextLabel;
                currentStart = nextStart;
                currentLabelEnd = nextLabelEnd;
            }
            current.add(position);
        }
        groups.add(new Group(currentLabel, current, currentStart, body.length(), currentLabelEnd));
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

    static List<double[]> distinct(List<Position> positions) {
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
