package com.dpl.navnotam.parse.date;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Map.entry;

/**
 * Date and time parsing for every notation used by warning publishers: NOTAM stamps, naval and
 * military date-time groups, ISO 8601, Java/RFC date strings, numeric and written dates, ordinal
 * dates and named time zones. All results are UTC instants.
 */
public final class DateTimeParser {

    /** A date found in text. {@code dateOnly} means no time of day was stated. */
    public record Found(int start, int end, Instant instant, boolean dateOnly) {
    }

    private static final String MONTH =
            "(JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUNE?|JULY?|AUG(?:UST)?|SEP(?:T(?:EMBER)?)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?)";
    private static final String ZONE_NAMES =
            "UTC|GMT|Z|IST|PKT|SGT|HKT|JST|KST|AEST|AEDT|ACST|AWST|NZST|NZDT|CET|CEST|EET|EEST|WET|WEST|BST|MSK|EST|EDT|CST|CDT|MST|MDT|PST|PDT|AKST|AKDT|HST";

    private static final Map<String, ZoneOffset> ZONES = Map.ofEntries(
            entry("UTC", ZoneOffset.UTC), entry("GMT", ZoneOffset.UTC), entry("Z", ZoneOffset.UTC),
            entry("IST", ZoneOffset.ofHoursMinutes(5, 30)), entry("PKT", ZoneOffset.ofHours(5)),
            entry("SGT", ZoneOffset.ofHours(8)), entry("HKT", ZoneOffset.ofHours(8)),
            entry("JST", ZoneOffset.ofHours(9)), entry("KST", ZoneOffset.ofHours(9)),
            entry("AEST", ZoneOffset.ofHours(10)), entry("AEDT", ZoneOffset.ofHours(11)),
            entry("ACST", ZoneOffset.ofHoursMinutes(9, 30)), entry("AWST", ZoneOffset.ofHours(8)),
            entry("NZST", ZoneOffset.ofHours(12)), entry("NZDT", ZoneOffset.ofHours(13)),
            entry("CET", ZoneOffset.ofHours(1)), entry("CEST", ZoneOffset.ofHours(2)),
            entry("EET", ZoneOffset.ofHours(2)), entry("EEST", ZoneOffset.ofHours(3)),
            entry("WET", ZoneOffset.UTC), entry("WEST", ZoneOffset.ofHours(1)),
            entry("BST", ZoneOffset.ofHours(1)), entry("MSK", ZoneOffset.ofHours(3)),
            entry("EST", ZoneOffset.ofHours(-5)), entry("EDT", ZoneOffset.ofHours(-4)),
            entry("CST", ZoneOffset.ofHours(-6)), entry("CDT", ZoneOffset.ofHours(-5)),
            entry("MST", ZoneOffset.ofHours(-7)), entry("MDT", ZoneOffset.ofHours(-6)),
            entry("PST", ZoneOffset.ofHours(-8)), entry("PDT", ZoneOffset.ofHours(-7)),
            entry("AKST", ZoneOffset.ofHours(-9)), entry("AKDT", ZoneOffset.ofHours(-8)),
            entry("HST", ZoneOffset.ofHours(-10)));

    /** 291030Z SEP 26, 291030A SEP 2026, 241500 UTC AUG 2026. The letter is the military zone. */
    private static final Pattern DTG = Pattern.compile(
            "(?<![\\d/.\\-])(\\d{2})(\\d{2})(\\d{2})\\s?([A-IK-Z]|UTC|GMT)?\\s+" + MONTH + "\\.?\\s+(\\d{4}|\\d{2})(?!\\d)",
            Pattern.CASE_INSENSITIVE);

    /** 2026-09-28T12:30:00Z, 2026-09-28 12:30, 2026-09-28 12:30 +05:30, 2026/09/28. */
    private static final Pattern ISO = Pattern.compile(
            "(?<![\\d/.\\-])(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})(?:[T\\s]+(\\d{1,2}):?(\\d{2})(?::?(\\d{2})(?:\\.\\d+)?)?\\s*(" + ZONE_NAMES + "|[+\\-]\\d{2}(?::?\\d{2})?)?)?(?![\\d/\\-])",
            Pattern.CASE_INSENSITIVE);

    /** Mon Sep 28 00:00:00 GMT 2026 */
    private static final Pattern JAVA_DATE = Pattern.compile(
            "\\b(?:MON|TUE|WED|THU|FRI|SAT|SUN)[A-Z]*\\s+" + MONTH + "\\s+(\\d{1,2})\\s+(\\d{2}):(\\d{2}):(\\d{2})\\s+(" + ZONE_NAMES + ")\\s+(\\d{4})\\b",
            Pattern.CASE_INSENSITIVE);

    /** 28 SEP 2026 1030 UTC, 28TH SEPTEMBER 2026, 28-SEP-26, 28/Sep/2026 10:30, Mon, 28 Sep 2026 10:30:00 GMT. */
    private static final Pattern DAY_MONTH_YEAR = Pattern.compile(
            "(?<![\\d/.\\-])(\\d{1,2})(?:ST|ND|RD|TH)?[\\s\\-/.]*" + MONTH + "\\.?,?[\\s\\-/.]*(\\d{4}|\\d{2})(?!\\d)"
                    + "(?:[,\\s]+(?:AT\\s+)?(\\d{2}):?(\\d{2})(?::(\\d{2}))?\\s*(?:HRS?|H)?\\s*(" + ZONE_NAMES + "|[+\\-]\\d{2}:?\\d{2})?(?![\\dA-Za-z]))?",
            Pattern.CASE_INSENSITIVE);

    /** SEP 28, 2026 and September 28 2026 10:30 UTC. */
    private static final Pattern MONTH_DAY_YEAR = Pattern.compile(
            "\\b" + MONTH + "\\.?\\s+(\\d{1,2})(?:ST|ND|RD|TH)?,?\\s+(\\d{4})(?!\\d)"
                    + "(?:[,\\s]+(?:AT\\s+)?(\\d{2}):?(\\d{2})(?::(\\d{2}))?\\s*(" + ZONE_NAMES + "|[+\\-]\\d{2}:?\\d{2})?(?![\\dA-Za-z]))?",
            Pattern.CASE_INSENSITIVE);

    /** 28/09/2026 and 09/28/26 with an optional time. Day comes first unless that is impossible. */
    private static final Pattern NUMERIC = Pattern.compile(
            "(?<![\\d/.\\-])(\\d{1,2})[/.\\-](\\d{1,2})[/.\\-](\\d{4}|\\d{2})(?![\\d/.\\-])"
                    + "(?:[,\\s]+(\\d{1,2}):?(\\d{2})(?::(\\d{2}))?\\s*(" + ZONE_NAMES + "|[+\\-]\\d{2}:?\\d{2})?(?![\\dA-Za-z]))?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern NOTAM_STAMP = Pattern.compile("^(\\d{2}|\\d{4})(\\d{2})(\\d{2})(\\d{2})(\\d{2})$");
    private static final Pattern ORDINAL_DATE = Pattern.compile("^(\\d{4})[-/]?(\\d{3})$");
    private static final Pattern EPOCH_COMPACT_DATE = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})(?:T?(\\d{2})(\\d{2})(\\d{2})?Z?)?$");

    private DateTimeParser() {
    }

    /** NOTAM B)/C) stamp: YYMMDDHHMM or YYYYMMDDHHMM. A 2400 time rolls to the next day. */
    public static Optional<Instant> parseNotamStamp(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        Matcher m = NOTAM_STAMP.matcher(raw.trim());
        if (!m.matches()) {
            return Optional.empty();
        }
        return build(year(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), 0, ZoneOffset.UTC);
    }

    /** Parses a string that is, in its entirety, one date or date-time in any supported notation. */
    public static Optional<Instant> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String s = raw.trim();
        Optional<Instant> stamp = parseNotamStamp(s);
        if (stamp.isPresent()) {
            return stamp;
        }
        Matcher ordinal = ORDINAL_DATE.matcher(s);
        if (ordinal.matches()) {
            int dayOfYear = Integer.parseInt(ordinal.group(2));
            int year = Integer.parseInt(ordinal.group(1));
            if (dayOfYear >= 1 && dayOfYear <= Year.of(year).length()) {
                return Optional.of(LocalDate.ofYearDay(year, dayOfYear).atStartOfDay().toInstant(ZoneOffset.UTC));
            }
            return Optional.empty();
        }
        Matcher compact = EPOCH_COMPACT_DATE.matcher(s);
        if (compact.matches()) {
            return build(Integer.parseInt(compact.group(1)), Integer.parseInt(compact.group(2)), Integer.parseInt(compact.group(3)),
                    intOr(compact.group(4), 0), intOr(compact.group(5), 0), intOr(compact.group(6), 0), ZoneOffset.UTC);
        }
        List<Found> found = scan(s);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0).instant());
    }

    /** Every date in the text, in reading order, with overlapping weaker matches removed. */
    public static List<Found> scan(String text) {
        List<Found> all = new ArrayList<>();
        scanJavaDates(text, all);
        scanDtg(text, all);
        scanIso(text, all);
        scanDayMonthYear(text, all);
        scanMonthDayYear(text, all);
        scanNumeric(text, all);
        all.sort(Comparator.comparingInt(Found::start));
        return all;
    }

    private static void scanJavaDates(String text, List<Found> out) {
        Matcher m = JAVA_DATE.matcher(text);
        while (m.find()) {
            build(Integer.parseInt(m.group(7)), month(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), zone(m.group(6)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, false));
        }
    }

    private static void scanDtg(String text, List<Found> out) {
        Matcher m = DTG.matcher(text);
        while (m.find()) {
            build(year(m.group(6)), month(m.group(5)), Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), 0, militaryZone(m.group(4)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, false));
        }
    }

    private static void scanIso(String text, List<Found> out) {
        Matcher m = ISO.matcher(text);
        while (m.find()) {
            boolean dateOnly = m.group(4) == null;
            build(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                    intOr(m.group(4), 0), intOr(m.group(5), 0), intOr(m.group(6), 0), zone(m.group(7)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, dateOnly));
        }
    }

    private static void scanDayMonthYear(String text, List<Found> out) {
        Matcher m = DAY_MONTH_YEAR.matcher(text);
        while (m.find()) {
            boolean dateOnly = m.group(4) == null;
            build(year(m.group(3)), month(m.group(2)), Integer.parseInt(m.group(1)),
                    intOr(m.group(4), 0), intOr(m.group(5), 0), intOr(m.group(6), 0), zone(m.group(7)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, dateOnly));
        }
    }

    private static void scanMonthDayYear(String text, List<Found> out) {
        Matcher m = MONTH_DAY_YEAR.matcher(text);
        while (m.find()) {
            boolean dateOnly = m.group(4) == null;
            build(Integer.parseInt(m.group(3)), month(m.group(1)), Integer.parseInt(m.group(2)),
                    intOr(m.group(4), 0), intOr(m.group(5), 0), intOr(m.group(6), 0), zone(m.group(7)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, dateOnly));
        }
    }

    private static void scanNumeric(String text, List<Found> out) {
        Matcher m = NUMERIC.matcher(text);
        while (m.find()) {
            int first = Integer.parseInt(m.group(1));
            int second = Integer.parseInt(m.group(2));
            int day = second > 12 ? second : first;
            int month = second > 12 ? first : second;
            boolean dateOnly = m.group(4) == null;
            build(year(m.group(3)), month, day,
                    intOr(m.group(4), 0), intOr(m.group(5), 0), intOr(m.group(6), 0), zone(m.group(7)))
                    .ifPresent(i -> addFound(out, m.start(), m.end(), i, dateOnly));
        }
    }

    private static void addFound(List<Found> out, int start, int end, Instant instant, boolean dateOnly) {
        for (Found existing : out) {
            if (start < existing.end() && end > existing.start()) {
                return;
            }
        }
        out.add(new Found(start, end, instant, dateOnly));
    }

    public static int month(String name) {
        String key = name.toUpperCase(Locale.ROOT).substring(0, 3);
        return switch (key) {
            case "JAN" -> 1;
            case "FEB" -> 2;
            case "MAR" -> 3;
            case "APR" -> 4;
            case "MAY" -> 5;
            case "JUN" -> 6;
            case "JUL" -> 7;
            case "AUG" -> 8;
            case "SEP" -> 9;
            case "OCT" -> 10;
            case "NOV" -> 11;
            case "DEC" -> 12;
            default -> throw new IllegalArgumentException("Unknown month: " + name);
        };
    }

    public static int year(String raw) {
        int value = Integer.parseInt(raw);
        if (raw.length() >= 4) {
            return value;
        }
        return value >= 70 ? 1900 + value : 2000 + value;
    }

    /** Builds a UTC instant. Hour 24:00 rolls forward; any invalid field gives empty. */
    public static Optional<Instant> build(int year, int month, int day, int hour, int minute, int second, ZoneOffset zone) {
        try {
            boolean roll = hour == 24 && minute == 0 && second == 0;
            LocalDate date = LocalDate.of(year, month, day);
            LocalDateTime time = LocalDateTime.of(date, LocalTime.of(roll ? 0 : hour, minute, second));
            OffsetDateTime offset = (roll ? time.plusDays(1) : time).atOffset(zone == null ? ZoneOffset.UTC : zone);
            return Optional.of(offset.toInstant());
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

    /** A=+1 to I=+9 (no J), K=+10 to M=+12, N=-1 to Y=-12, Z=UTC. */
    static ZoneOffset militaryZone(String raw) {
        if (raw == null || raw.length() != 1) {
            return ZoneOffset.UTC;
        }
        char c = Character.toUpperCase(raw.charAt(0));
        if (c == 'Z') {
            return ZoneOffset.UTC;
        }
        if (c >= 'A' && c <= 'I') {
            return ZoneOffset.ofHours(c - 'A' + 1);
        }
        if (c >= 'K' && c <= 'M') {
            return ZoneOffset.ofHours(c - 'K' + 10);
        }
        if (c >= 'N' && c <= 'Y') {
            return ZoneOffset.ofHours(-(c - 'N' + 1));
        }
        return ZoneOffset.UTC;
    }

    private static ZoneOffset zone(String raw) {
        if (raw == null || raw.isBlank()) {
            return ZoneOffset.UTC;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        ZoneOffset named = ZONES.get(upper);
        if (named != null) {
            return named;
        }
        try {
            String digits = upper.replace(":", "");
            int hours = Integer.parseInt(digits.substring(0, 3));
            int minutes = digits.length() > 3 ? Integer.parseInt(digits.substring(3)) : 0;
            return ZoneOffset.ofHoursMinutes(hours, hours < 0 ? -minutes : minutes);
        } catch (RuntimeException e) {
            return ZoneOffset.UTC;
        }
    }

    private static int intOr(String raw, int fallback) {
        return raw == null ? fallback : Integer.parseInt(raw);
    }
}
