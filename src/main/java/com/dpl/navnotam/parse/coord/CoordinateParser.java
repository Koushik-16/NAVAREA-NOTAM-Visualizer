package com.dpl.navnotam.parse.coord;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds every position in free text, whichever notation it uses.
 * Lone latitudes and longitudes only count once paired, which keeps numbers like "RWY 22 E" out.
 */
public final class CoordinateParser {

    /**
     * A resolved position and where it was found in the text. {@code boxCorner} marks the four corners made
     * from a band of latitudes and longitudes, whose edges run along parallels and meridians.
     */
    public record Position(int start, int end, double lat, double lon, String notation, boolean boxCorner) {
        public Position(int start, int end, double lat, double lon, String notation) {
            this(start, end, lat, lon, notation, false);
        }
    }

    private record Component(int start, int end, double value, boolean isLat, String notation) {
    }

    private static final Pattern PREFIXED_PAIR = Pattern.compile(
            "(?<![A-Za-z0-9])([NS])\\s?(\\d{2}(?:\\.\\d+)?)(?:[°º\\s:\\-]\\s*|(?=\\d{2}))?(\\d{2}(?:\\.\\d+)?)?(?:['′’\\s:\\-]\\s*)?(\\d{2}(?:\\.\\d+)?)?[\"″”]?"
                    + "[\\s,/;\\-]*"
                    + "([EW])\\s?(\\d{3}(?:\\.\\d+)?)(?:[°º\\s:\\-]\\s*|(?=\\d{2}))?(\\d{2}(?:\\.\\d+)?)?(?:['′’\\s:\\-]\\s*)?(\\d{2}(?:\\.\\d+)?)?[\"″”]?"
                    + "(?![A-Za-z0-9])");

    private static final Pattern MGRS_KEYWORD = Pattern.compile(
            "(?i:\\b(?:MGRS|USNG|MIL(?:ITARY)?\\s+GRID|GRID(?:\\s+REF(?:ERENCE)?)?|GR)\\b)[\\s:=.\\-]*"
                    + "((?:\\d{1,2}\\s?[C-HJ-NP-X]|[ABYZ])\\s?[A-HJ-NP-Z]\\s?[A-HJ-NP-Z]\\s?(?:\\d\\s?)*\\d?)(?![A-Za-z0-9])");

    private static final Pattern MGRS_BARE = Pattern.compile(
            "(?<![A-Za-z0-9/.\\-])(\\d{1,2}[C-HJ-NP-X]\\s?[A-HJ-NP-Z][A-HJ-NP-V]\\s?(?:\\d{3}\\s?\\d{3}|\\d{4}\\s?\\d{4}|\\d{5}\\s?\\d{5}))(?![A-Za-z0-9])");

    private static final Pattern UTM = Pattern.compile(
            "(?<![A-Za-z0-9/.\\-])(?i:UTM[\\s:=]*)?(\\d{1,2})\\s?([C-HJ-NP-X])\\s+(\\d{5,6})(?:\\.\\d+)?\\s?(?:M?E)?[\\s,/]+(\\d{6,7})(?:\\.\\d+)?\\s?(?:M?N)?(?![A-Za-z0-9])");

    private static final Pattern GEOREF = Pattern.compile(
            "(?i:\\bGEOREF\\b)[\\s:=.\\-]*([A-HJ-NP-Z]{4}(?:\\s?\\d{2,5}\\s?\\d{2,5})?)(?![A-Za-z0-9])");

    private static final Pattern GARS = Pattern.compile(
            "(?i:\\bGARS\\b)[\\s:=.\\-]*(\\d{3}[A-HJ-NP-Z]{2}[1-4]?[1-9]?)(?![A-Za-z0-9])");

    private static final Pattern LABELLED_DECIMAL = Pattern.compile(
            "(?i)\\bLAT(?:ITUDE)?\\s*[:=]?\\s*(-?\\d{1,2}(?:\\.\\d+)?)\\s*[,;/\\s]\\s*LON(?:G|GITUDE)?\\s*[:=]?\\s*(-?\\d{1,3}(?:\\.\\d+)?)(?![\\d.]*[A-Za-z])");

    private static final Pattern SIGNED_DECIMAL_PAIR = Pattern.compile(
            "(?<![\\d.\\-/])(-?\\d{1,2}\\.\\d{3,})\\s*,\\s*(-?\\d{1,3}\\.\\d{3,})(?![\\d.]|\\s*[A-Za-z])");

    private static final Pattern DEGREES_ONLY_PAIR = Pattern.compile(
            "(?<![\\d.\\-/])(\\d{2})\\s?([NS])[\\s,/]+(\\d{3})\\s?([EW])(?![A-Za-z0-9])");

    /** DMS or DM with any mix of symbols, words, hyphens, colons or spaces, then a hemisphere. */
    private static final Pattern SEPARATED = Pattern.compile(
            "(?<![\\d.])(?<!\\d-)(?<!\\d/)(\\d{1,3})\\s*(?:°|º|˚|(?i:DEG(?:REES?)?\\.?)|(?i:D)(?=\\s*\\d)|[\\-:]|\\s)\\s*"
                    + "(\\d{1,2}(?:\\.\\d+)?)\\s*(?:'|′|’|`|(?i:MIN(?:UTES?)?\\.?)|(?i:M)(?=\\s*\\d)|[\\-:]|\\s)?\\s*"
                    + "(?:(\\d{1,2}(?:\\.\\d+)?)\\s*(?:\"|″|”|''|(?i:SEC(?:ONDS?)?\\.?)|(?i:S)(?=\\s*[NSEW]))?\\s*)?"
                    + "([NSEWnsew])(?![A-Za-z])");

    /** DDMM[SS[.ss]]H and DDDMM[SS[.ss]]H, including the run-together form 152231N0734947E. */
    private static final Pattern COMPACT = Pattern.compile(
            "(?<![\\d.])(?<!\\d-)(?<!\\d/)(\\d{4,7}(?:\\.\\d+)?)\\s*([NSEWnsew])(?![A-Za-z])");

    private static final Pattern DECIMAL = Pattern.compile(
            "(?<![\\d.])(?<!\\d-)(?<!\\d/)(\\d{1,3}\\.\\d+)\\s*[°º]?\\s*([NSEWnsew])(?![A-Za-z])");

    private static final Pattern PAIR_GAP = Pattern.compile(
            "^[\\s,/;:\\-]*(?:(?i:AND|LONG?|LONGITUDE|LAT|LATITUDE)\\b)?[\\s,/;:\\-.=]*$");

    private static final Pattern RANGE_GAP = Pattern.compile("^\\s*(?i:TO|AND|-|&|THRU|THROUGH|,)\\s*$");

    private static final Pattern BOX_MIDDLE = Pattern.compile(
            "^[\\s,;]*(?i:AND|,|;|&|LONG?|LONGITUDE|BTN|BETWEEN|\\s)*\\s*$");

    private static final Set<String> MONTH_LETTERS = Set.of(
            "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");

    /** "1.151919N 0735352E": a list number run into a compact latitude, not latitude 1.15. The longitude shows the notation. */
    private static final Pattern GLUED_NUMBER = Pattern.compile(
            "(?<![\\d.A-Za-z])(\\d{1,2}[.)])(?=(?:\\d{6}(?:\\.\\d+)?|\\d{4})\\s?[NS][\\s,/\\-]*(?:\\d{7}(?:\\.\\d+)?|\\d{5})\\s?[EW](?![A-Za-z]))");

    /** "P1 24-03.945N", "BUOY NO 1 25-06.98N": the number before a hyphenated position names it, and is not its degrees. */
    private static final Pattern NUMBER_BEFORE = Pattern.compile(
            "(?<![\\d.\\-])(\\d{1,3})(?=[ \\t\\n]+\\d{2,3}-\\d{2}(?:\\.\\d+)?(?:[-'’]\\s?\\d{2}(?:\\.\\d+)?)?\\s*[\"”]?[NSEW](?![A-Za-z]))");

    /** "PJS01 25 02 37.67N": letters and a number in front of a position, unless they are its hemisphere (N25 02 37). */
    private static final Pattern LABEL_BEFORE = Pattern.compile(
            "(?<![A-Za-z0-9])(?![NSEW]\\d)([A-Z]{1,4}-?\\d{1,3})(?=[ \\t:.)]+\\d{2}[ \\-]\\d{2})");

    /** A compact position broken over two lines: "130313N0794823E-1308\n29N0795024E". */
    private static final Pattern BROKEN = Pattern.compile(
            "(?<![\\d.])([\\s\\S]|^)(\\d{1,6})\\n(\\d{0,6})((?:\\.\\d+)?)([NSEW])(?![A-Za-z])");

    private CoordinateParser() {
    }

    /**
     * The text as the patterns should see it, of the same length so every offset still fits the original: numbers
     * that only name a position are masked, and a position broken over two lines is put back together (its line
     * break moves in front of it).
     */
    static String prepare(String text) {
        String out = text;
        for (Pattern pattern : List.of(GLUED_NUMBER, NUMBER_BEFORE, LABEL_BEFORE)) {
            Matcher m = pattern.matcher(out);
            StringBuilder masked = null;
            while (m.find()) {
                if (masked == null) {
                    masked = new StringBuilder(out);
                }
                for (int i = m.start(1); i < m.end(1); i++) {
                    if (Character.isDigit(masked.charAt(i)) || masked.charAt(i) == '.') {
                        masked.setCharAt(i, '#');
                    }
                }
            }
            if (masked != null) {
                out = masked.toString();
            }
        }
        Matcher m = BROKEN.matcher(out);
        StringBuilder joined = null;
        while (m.find()) {
            String first = m.group(2);
            String second = m.group(3);
            boolean lat = m.group(5).equals("N") || m.group(5).equals("S");
            char before = m.group(1).isEmpty() ? ' ' : m.group(1).charAt(0);
            boolean whole = compactLength(first.length() + second.length(), lat);
            // Joined only when the second line cannot stand alone, or the first is plainly the start of a position.
            if (whole && (!compactLength(second.length(), lat) || before == '-' || "NSEW".indexOf(before) >= 0)) {
                if (joined == null) {
                    joined = new StringBuilder(out);
                }
                joined.replace(m.start(2), m.end(3), "\n" + first + second);
            }
        }
        return joined == null ? out : joined.toString();
    }

    private static boolean compactLength(int digits, boolean lat) {
        return lat ? digits == 4 || digits == 6 : digits == 5 || digits == 7;
    }

    public static List<Position> extract(String original) {
        String text = prepare(original);
        List<Position> positions = new ArrayList<>();
        List<int[]> used = new ArrayList<>();

        findPrefixedPairs(text, positions, used);
        findMgrs(text, positions, used);
        findUtm(text, positions, used);
        findGeoref(text, positions, used);
        findGars(text, positions, used);
        findDecimalPairs(text, positions, used);
        findDegreesOnlyPairs(text, positions, used);

        List<Component> components = new ArrayList<>();
        findSeparated(text, components, used);
        findCompact(text, components, used);
        findDecimal(text, components, used);
        components.sort(Comparator.comparingInt(Component::start));
        pair(text, components, positions);

        positions.sort(Comparator.comparingInt(Position::start));
        return positions;
    }

    private static void findPrefixedPairs(String text, List<Position> out, List<int[]> used) {
        Matcher m = PREFIXED_PAIR.matcher(text);
        while (m.find()) {
            Double lat = sexagesimal(m.group(2), m.group(3), m.group(4), m.group(1));
            Double lon = sexagesimal(m.group(6), m.group(7), m.group(8), m.group(5));
            if (lat != null && lon != null && inRange(lat, true) && inRange(lon, false)) {
                add(out, used, m.start(), m.end(), lat, lon, "HEMISPHERE_PREFIX");
            }
        }
    }

    private static void findMgrs(String text, List<Position> out, List<int[]> used) {
        Matcher keyed = MGRS_KEYWORD.matcher(text);
        while (keyed.find()) {
            if (overlaps(used, keyed.start(), keyed.end())) {
                continue;
            }
            Optional<double[]> decoded = MilitaryGrid.mgrsToLatLon(keyed.group(1));
            decoded.ifPresent(p -> add(out, used, keyed.start(), keyed.end(), p[0], p[1], "MGRS"));
        }
        Matcher bare = MGRS_BARE.matcher(text);
        while (bare.find()) {
            if (overlaps(used, bare.start(), bare.end())) {
                continue;
            }
            String reference = bare.group(1).replaceAll("\\s+", "");
            int letters = Character.isDigit(reference.charAt(1)) ? 2 : 1;
            if (MONTH_LETTERS.contains(reference.substring(letters, letters + 3))) {
                continue;
            }
            Optional<double[]> decoded = MilitaryGrid.mgrsToLatLon(reference);
            decoded.ifPresent(p -> add(out, used, bare.start(), bare.end(), p[0], p[1], "MGRS"));
        }
    }

    private static void findUtm(String text, List<Position> out, List<int[]> used) {
        Matcher m = UTM.matcher(text);
        while (m.find()) {
            if (overlaps(used, m.start(), m.end())) {
                continue;
            }
            Optional<double[]> decoded = MilitaryGrid.utmToLatLon(
                    Integer.parseInt(m.group(1)), m.group(2).charAt(0),
                    Double.parseDouble(m.group(3)), Double.parseDouble(m.group(4)));
            decoded.ifPresent(p -> add(out, used, m.start(), m.end(), p[0], p[1], "UTM"));
        }
    }

    private static void findGeoref(String text, List<Position> out, List<int[]> used) {
        Matcher m = GEOREF.matcher(text);
        while (m.find()) {
            Optional<double[]> decoded = MilitaryGrid.georefToLatLon(m.group(1));
            decoded.ifPresent(p -> add(out, used, m.start(), m.end(), p[0], p[1], "GEOREF"));
        }
    }

    private static void findGars(String text, List<Position> out, List<int[]> used) {
        Matcher m = GARS.matcher(text);
        while (m.find()) {
            Optional<double[]> decoded = MilitaryGrid.garsToLatLon(m.group(1));
            decoded.ifPresent(p -> add(out, used, m.start(), m.end(), p[0], p[1], "GARS"));
        }
    }

    private static void findDecimalPairs(String text, List<Position> out, List<int[]> used) {
        for (Pattern pattern : List.of(LABELLED_DECIMAL, SIGNED_DECIMAL_PAIR)) {
            Matcher m = pattern.matcher(text);
            while (m.find()) {
                if (overlaps(used, m.start(), m.end())) {
                    continue;
                }
                double lat = Double.parseDouble(m.group(1));
                double lon = Double.parseDouble(m.group(2));
                if (inRange(lat, true) && inRange(lon, false)) {
                    add(out, used, m.start(), m.end(), lat, lon, "DECIMAL");
                }
            }
        }
    }

    private static void findDegreesOnlyPairs(String text, List<Position> out, List<int[]> used) {
        Matcher m = DEGREES_ONLY_PAIR.matcher(text);
        while (m.find()) {
            if (overlaps(used, m.start(), m.end())) {
                continue;
            }
            double lat = signed(Double.parseDouble(m.group(1)), m.group(2));
            double lon = signed(Double.parseDouble(m.group(3)), m.group(4));
            if (inRange(lat, true) && inRange(lon, false)) {
                add(out, used, m.start(), m.end(), lat, lon, "DEGREES");
            }
        }
    }

    private static void findSeparated(String text, List<Component> out, List<int[]> used) {
        Matcher m = SEPARATED.matcher(text);
        while (m.find()) {
            if (overlaps(used, m.start(), m.end())) {
                continue;
            }
            Double value = sexagesimal(m.group(1), m.group(2), m.group(3), m.group(4));
            addComponent(out, used, m.start(), m.end(), value, m.group(4), "DMS");
        }
    }

    private static void findCompact(String text, List<Component> out, List<int[]> used) {
        Matcher m = COMPACT.matcher(text);
        while (m.find()) {
            if (overlaps(used, m.start(), m.end())) {
                continue;
            }
            Double value = compact(m.group(1), m.group(2));
            addComponent(out, used, m.start(), m.end(), value, m.group(2), "COMPACT");
        }
    }

    private static void findDecimal(String text, List<Component> out, List<int[]> used) {
        Matcher m = DECIMAL.matcher(text);
        while (m.find()) {
            if (overlaps(used, m.start(), m.end())) {
                continue;
            }
            addComponent(out, used, m.start(), m.end(),
                    signed(Double.parseDouble(m.group(1)), m.group(2)), m.group(2), "DECIMAL");
        }
    }

    private static void addComponent(List<Component> out, List<int[]> used, int start, int end,
                                     Double value, String hemisphere, String notation) {
        if (value == null) {
            return;
        }
        boolean isLat = hemisphere.equalsIgnoreCase("N") || hemisphere.equalsIgnoreCase("S");
        if (inRange(value, isLat)) {
            out.add(new Component(start, end, value, isLat, notation));
            used.add(new int[] {start, end});
        }
    }

    private static boolean pairs(String text, List<Component> components, int i) {
        return i + 1 < components.size() && components.get(i).isLat != components.get(i + 1).isLat
                && PAIR_GAP.matcher(text.substring(components.get(i).end, components.get(i + 1).start)).matches();
    }

    private static void pair(String text, List<Component> components, List<Position> out) {
        // The order this text writes positions in. A component left without its partner (an unreadable half) must not
        // shift every pair after it by one, which would join each longitude to the next position's latitude.
        int latFirst = 0;
        int lonFirst = 0;
        for (int k = 0; k + 1 < components.size(); k++) {
            if (pairs(text, components, k)) {
                if (components.get(k).isLat) {
                    latFirst++;
                } else {
                    lonFirst++;
                }
            }
        }
        boolean startsWithLat = latFirst >= lonFirst;
        int i = 0;
        while (i < components.size()) {
            if (isBox(text, components, i)) {
                Component a = components.get(i);
                Component b = components.get(i + 1);
                Component c = components.get(i + 2);
                Component d = components.get(i + 3);
                double lat1 = a.isLat ? a.value : c.value;
                double lat2 = a.isLat ? b.value : d.value;
                double lon1 = a.isLat ? c.value : a.value;
                double lon2 = a.isLat ? d.value : b.value;
                out.add(new Position(a.start, a.end, lat1, lon1, a.notation, true));
                out.add(new Position(b.start, b.end, lat2, lon1, a.notation, true));
                out.add(new Position(c.start, c.end, lat2, lon2, a.notation, true));
                out.add(new Position(d.start, d.end, lat1, lon2, a.notation, true));
                i += 4;
                continue;
            }
            if (i + 1 < components.size()) {
                Component a = components.get(i);
                Component b = components.get(i + 1);
                if (pairs(text, components, i)) {
                    if (a.isLat != startsWithLat && pairs(text, components, i + 1)) {
                        i++;
                        continue;
                    }
                    double lat = a.isLat ? a.value : b.value;
                    double lon = a.isLat ? b.value : a.value;
                    out.add(new Position(a.start, b.end, lat, lon, a.notation));
                    i += 2;
                    continue;
                }
            }
            i++;
        }
    }

    /** "16-44N TO 16-54N AND 070-41E TO 070-56E" describes a rectangle, not four positions. */
    private static boolean isBox(String text, List<Component> components, int i) {
        if (i + 3 >= components.size()) {
            return false;
        }
        Component a = components.get(i);
        Component b = components.get(i + 1);
        Component c = components.get(i + 2);
        Component d = components.get(i + 3);
        return a.isLat == b.isLat && c.isLat == d.isLat && a.isLat != c.isLat
                && RANGE_GAP.matcher(text.substring(a.end, b.start)).matches()
                && BOX_MIDDLE.matcher(text.substring(b.end, c.start)).matches()
                && RANGE_GAP.matcher(text.substring(c.end, d.start)).matches();
    }

    private static Double compact(String raw, String hemisphere) {
        boolean isLat = hemisphere.equalsIgnoreCase("N") || hemisphere.equalsIgnoreCase("S");
        int dot = raw.indexOf('.');
        String whole = dot >= 0 ? raw.substring(0, dot) : raw;
        String fraction = dot >= 0 ? raw.substring(dot) : "";
        int length = whole.length();
        int degreeDigits;
        if (isLat) {
            if (length != 4 && length != 6) {
                return null;
            }
            degreeDigits = 2;
        } else if (length == 5 || length == 7) {
            degreeDigits = 3;
        } else if (length == 4 || length == 6) {
            degreeDigits = 2;
        } else {
            return null;
        }
        String degrees = whole.substring(0, degreeDigits);
        String minutes = whole.substring(degreeDigits, degreeDigits + 2);
        String seconds = whole.length() > degreeDigits + 2 ? whole.substring(degreeDigits + 2) : null;
        if (seconds != null) {
            seconds += fraction;
        } else {
            minutes += fraction;
        }
        return sexagesimal(degrees, minutes, seconds, hemisphere);
    }

    private static Double sexagesimal(String degrees, String minutes, String seconds, String hemisphere) {
        double d = Double.parseDouble(degrees);
        double m = minutes == null ? 0 : Double.parseDouble(minutes);
        double s = seconds == null ? 0 : Double.parseDouble(seconds);
        if (m >= 60 || s >= 60) {
            return null;
        }
        return signed(d + m / 60.0 + s / 3600.0, hemisphere);
    }

    private static double signed(double value, String hemisphere) {
        return hemisphere.equalsIgnoreCase("S") || hemisphere.equalsIgnoreCase("W") ? -value : value;
    }

    private static boolean inRange(double value, boolean isLat) {
        return Math.abs(value) <= (isLat ? 90 : 180);
    }

    private static void add(List<Position> out, List<int[]> used, int start, int end,
                            double lat, double lon, String notation) {
        if (!overlaps(used, start, end) && inRange(lat, true) && inRange(lon, false)) {
            out.add(new Position(start, end, lat, lon, notation));
            used.add(new int[] {start, end});
        }
    }

    private static boolean overlaps(List<int[]> used, int start, int end) {
        for (int[] range : used) {
            if (start < range[1] && end > range[0]) {
                return true;
            }
        }
        return false;
    }
}
