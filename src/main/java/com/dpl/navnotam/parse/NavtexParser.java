package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.date.DateTimeParser;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NAVTEX messages, in the two forms they reach a shore office:
 *
 * <ul>
 *   <li>a receiver log, one message per {@code ZCZC B1B2B3B4} ... {@code NNNN} block, the first line after the
 *       header usually a date-time group such as {@code 031200 UTC JUL 25};</li>
 *   <li>a "NAVTEX warnings in force" listing as the Indian National Hydrographic Office publishes it: per message
 *       a date line, the message identifiers ({@code HA16,JA57}), {@code INDIAN NAV WARNING (INW) 504.}, the sea
 *       area, {@code CHARTS IN 21 203} and the text, messages separated by a line of dashes.</li>
 * </ul>
 *
 * <p>B1B2B3B4 is the transmitter letter, the subject letter and a serial number that runs from 01 to 99 and
 * starts again, so it identifies a message only near its date. An Indian navigational warning (INW) number,
 * which runs through the year, identifies the warning however many stations broadcast it. A NAVTEX message
 * that carries a NAVAREA or coastal warning with its own number is stored as that warning, with the NAVTEX
 * identifiers added, so it is not counted twice.
 */
public final class NavtexParser {

    private static final String MONTHS = "(?:JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)[A-Z]*";
    private static final String ID = "[A-Z][ \\t]?[A-Z][ \\t]?\\d{2}";

    private static final Pattern ZCZC = Pattern.compile("(?m)^[ \\t]*ZCZC[ \\t]+(" + ID + ")\\b[^\\n]*$");
    private static final Pattern END = Pattern.compile("(?m)^[ \\t]*NNNN[ \\t]*$");
    private static final Pattern ID_LINE = Pattern.compile("^[ \\t]*(" + ID + "(?:[ \\t]*,[ \\t]*" + ID + ")*)[ \\t]*$");
    private static final Pattern ONE_ID = Pattern.compile(ID);
    private static final Pattern DATE_LINE = Pattern.compile("^[ \\t]*(\\d{1,2}[ \\t]+" + MONTHS + "[ \\t]+\\d{2,4})[ \\t]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern INW = Pattern.compile(
            "^[ \\t]*(?:INDIAN[ \\t]+NAV(?:IGATIONAL)?[ \\t]+WARNING[ \\t]*\\([ \\t]*INW[ \\t]*\\)|INW)[ \\t]*(?:NO\\.?[ \\t]*)?(\\d{1,4})"
                    + "(?:[ \\t]*/[ \\t]*(\\d{2}|\\d{4}))?[ \\t]*\\.?[ \\t]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHARTS = Pattern.compile("^[ \\t]*CHARTS?[ \\t]+(?:IN[ \\t]+)?([0-9][0-9A-Z ,/&.\\-]*?)[ \\t]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IN_FORCE = Pattern.compile(
            "(?i)NAVTEX[ \\t]+WARNINGS[ \\t]+IN[ \\t]+FORCE[ \\t]+AS[ \\t]+ON[ \\t]+(\\d{1,2}[ \\t]+" + MONTHS + "[ \\t]+\\d{2,4})");
    private static final Pattern SEPARATOR = Pattern.compile("^[ \\t]*[-_=*]{10,}[ \\t]*$");
    private static final Pattern CANCEL_INW = Pattern.compile(
            "(?i)\\bCANCEL(?:S|LED)?[ \\t]+(?:INDIAN[ \\t]+NAV(?:IGATIONAL)?[ \\t]+WARNING[ \\t]*\\(?[ \\t]*INW[ \\t]*\\)?|INW)[ \\t]*"
                    + "((?:\\d{1,4}(?:[ \\t]*/[ \\t]*(?:\\d{4}|\\d{2}))?(?:[ \\t]*(?:,|AND|&)[ \\t]*)?)+)");
    private static final Pattern NUMBER_YEAR = Pattern.compile("(\\d{1,4})(?:\\s*/\\s*(\\d{4}|\\d{2}))?");
    /** A coordinate broken over two lines, as in "072-" followed by "53.16E". */
    private static final Pattern WRAPPED_COORDINATE = Pattern.compile("(\\d)-[ \\t]*\\n[ \\t]*(\\d)");
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd MMM yy", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    /** The subject indicator B2, as the IMO NAVTEX Manual lists it. */
    static final Map<Character, String> SUBJECTS = Map.ofEntries(
            Map.entry('A', "Navigational warning"), Map.entry('B', "Meteorological warning"), Map.entry('C', "Ice report"),
            Map.entry('D', "Search and rescue information"), Map.entry('E', "Meteorological forecast"),
            Map.entry('F', "Pilot and VTS service message"), Map.entry('G', "AIS service message"), Map.entry('H', "LORAN message"),
            Map.entry('J', "Satellite navigation message"), Map.entry('K', "Other electronic navaid message"),
            Map.entry('L', "Navigational warning (additional)"), Map.entry('T', "Test transmission"),
            Map.entry('V', "Special service"), Map.entry('W', "Special service"), Map.entry('X', "Special service"),
            Map.entry('Y', "Special service"), Map.entry('Z', "No message on hand"));

    /** What a subject letter means, or null for one the manual does not list. */
    public static String subjectName(char subject) {
        return SUBJECTS.get(Character.toUpperCase(subject));
    }

    record Result(List<ParsedWarning> warnings, Instant documentDate) {
    }

    /** One message as read, before it becomes a warning. */
    private record Message(List<String> ids, Instant issued, String text, int start, int end) {
    }

    private final CountryResolver countries;
    /** Reads a NAVAREA or coastal warning that a NAVTEX message carries, with the ordinary header rules. */
    private final Function<String, List<ParsedWarning>> relayed;

    NavtexParser(CountryResolver countries, Function<String, List<ParsedWarning>> relayed) {
        this.countries = countries;
        this.relayed = relayed;
    }

    /** Whether the text is NAVTEX at all: a receiver log, or a listing of identifiers each followed by an INW number. */
    static boolean looksLike(String text) {
        if (ZCZC.matcher(text).find()) {
            return true;
        }
        String[] lines = text.split("\n", -1);
        for (int i = 0; i + 1 < lines.length; i++) {
            if (ID_LINE.matcher(lines[i]).matches() && INW.matcher(lines[i + 1]).matches()) {
                return true;
            }
        }
        return false;
    }

    Result parse(String text) {
        Instant inForceOn = null;
        Matcher heading = IN_FORCE.matcher(text);
        if (heading.find()) {
            inForceOn = DateTimeParser.parse(heading.group(1)).orElse(null);
        }
        List<Message> messages = ZCZC.matcher(text).find() ? receiverLog(text) : listing(text, heading);
        Map<String, ParsedWarning> byKey = new LinkedHashMap<>();
        Instant latest = null;
        for (Message message : messages) {
            for (ParsedWarning warning : toWarnings(message)) {
                // The same warning broadcast by several stations is one warning with all their identifiers.
                ParsedWarning known = byKey.get(warning.naturalKey);
                if (known == null) {
                    byKey.put(warning.naturalKey, warning);
                } else {
                    known.navtexIds = joinIds(known.navtexIds, warning.navtexIds);
                }
            }
            if (message.issued() != null && (latest == null || message.issued().isAfter(latest))) {
                latest = message.issued();
            }
        }
        List<ParsedWarning> warnings = new ArrayList<>(byKey.values());
        for (ParsedWarning warning : warnings) {
            // A listing of warnings in force confirms that each is still in force on its date. One that states no end
            // is taken to last a month from then, the same estimate as a month from the start of any other warning.
            // So is one whose text gave an earlier end: that date was an event, such as "REPORTED SUNK ON 13 MAY 23".
            boolean endedBeforeListing = inForceOn != null && warning.validTo != null && warning.validTo.isBefore(inForceOn)
                    && warning.cancelKeys.isEmpty();
            if (endedBeforeListing) {
                warning.validTo = null;
            }
            if (inForceOn != null && warning.validTo == null && !warning.permanent && warning.endedAtSource == null) {
                warning.validTo = inForceOn.atOffset(ZoneOffset.UTC).plusMonths(1).toInstant();
                warning.validToEstimated = true;
            }
        }
        return new Result(warnings, inForceOn != null ? inForceOn : latest);
    }

    private static List<Message> receiverLog(String text) {
        List<Message> out = new ArrayList<>();
        Matcher header = ZCZC.matcher(text);
        List<int[]> starts = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        while (header.find()) {
            starts.add(new int[] {header.start(), header.end()});
            ids.add(header.group(1).replaceAll("\\s", "").toUpperCase(Locale.ROOT));
        }
        for (int i = 0; i < starts.size(); i++) {
            int bodyStart = starts.get(i)[1];
            int limit = i + 1 < starts.size() ? starts.get(i + 1)[0] : text.length();
            Matcher end = END.matcher(text).region(bodyStart, limit);
            boolean closed = end.find();
            int bodyEnd = closed ? end.start() : limit;
            int messageEnd = closed ? end.end() : limit;
            String body = text.substring(bodyStart, bodyEnd).strip();
            Instant issued = null;
            int firstBreak = body.indexOf('\n');
            String firstLine = firstBreak < 0 ? body : body.substring(0, firstBreak);
            List<DateTimeParser.Found> dates = DateTimeParser.scan(firstLine);
            // The date-time group stands on its own line straight after the header.
            if (!dates.isEmpty() && firstLine.strip().length() < 40) {
                issued = dates.get(0).instant();
                body = firstBreak < 0 ? "" : body.substring(firstBreak + 1).strip();
            }
            out.add(new Message(List.of(ids.get(i)), issued, body, starts.get(i)[0], messageEnd));
        }
        return out;
    }

    private static List<Message> listing(String text, Matcher heading) {
        String pageHeading = heading.find(0) ? text.substring(lineStart(text, heading.start()), lineEnd(text, heading.end())).strip() : null;
        String[] lines = text.split("\n", -1);
        int[] offsets = new int[lines.length + 1];
        for (int i = 0; i < lines.length; i++) {
            offsets[i + 1] = offsets[i] + lines[i].length() + 1;
        }
        List<Message> out = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            int idLine = entryStart(lines, i);
            if (idLine < 0) {
                i++;
                continue;
            }
            Instant issued = null;
            int first = idLine;
            Matcher date = i < idLine ? DATE_LINE.matcher(lines[idLine - 1]) : null;
            if (date != null && date.matches()) {
                issued = DateTimeParser.parse(date.group(1)).orElse(null);
                first = idLine - 1;
            }
            List<String> ids = new ArrayList<>();
            Matcher one = ONE_ID.matcher(lines[idLine]);
            while (one.find()) {
                ids.add(one.group().replaceAll("\\s", "").toUpperCase(Locale.ROOT));
            }
            int j = idLine + 1;
            StringBuilder body = new StringBuilder();
            while (j < lines.length && !SEPARATOR.matcher(lines[j]).matches() && !lines[j].strip().equals(pageHeading)
                    && entryStart(lines, j) < 0) {
                body.append(lines[j]).append('\n');
                j++;
            }
            out.add(new Message(ids, issued, body.toString().strip(), offsets[first], offsets[Math.min(j, lines.length)]));
            i = j;
        }
        return out;
    }

    /** The identifier line of a listing entry starting at line i or i+1 (after its date line), or -1. */
    private static int entryStart(String[] lines, int i) {
        for (int k = i; k <= i + 1 && k + 1 < lines.length; k++) {
            if (ID_LINE.matcher(lines[k]).matches() && INW.matcher(lines[k + 1]).matches()
                    && (k == i || DATE_LINE.matcher(lines[i]).matches())) {
                return k;
            }
        }
        return -1;
    }

    private List<ParsedWarning> toWarnings(Message message) {
        String[] lines = message.text().split("\n", -1);
        int at = 0;
        Integer number = null;
        Integer year = null;
        Matcher inw = lines.length > 0 ? INW.matcher(lines[0]) : null;
        if (inw != null && inw.matches()) {
            number = Integer.parseInt(inw.group(1));
            year = inw.group(2) != null ? DateTimeParser.year(inw.group(2)) : null;
            at = 1;
        } else {
            // A message that carries a numbered NAVAREA or coastal warning is stored as that warning.
            List<ParsedWarning> carried = relayed.apply(message.text());
            if (!carried.isEmpty() && carried.get(0).startOffset < 120) {
                for (ParsedWarning warning : carried) {
                    warning.navtexIds = String.join(" ", message.ids());
                    if (warning.issuedAt == null && message.issued() != null) {
                        // The broadcast time is the issue time when the carried text gives none.
                        warning.issuedAt = message.issued();
                        if (warning.validFrom == null) {
                            warning.validFrom = message.issued();
                        }
                        warning.contentHash = WarningParser.contentHash(warning);
                    }
                    warning.startOffset = message.start();
                    warning.endOffset = message.end();
                }
                return carried;
            }
        }

        // The sea area and the charts come before the text, each on a line of its own.
        String place = null;
        String charts = null;
        int chartsLine = -1;
        for (int k = at; k < Math.min(lines.length, at + 4); k++) {
            Matcher m = CHARTS.matcher(lines[k]);
            if (m.matches()) {
                charts = m.group(1).replaceAll("[ \\t]+", " ");
                chartsLine = k;
                break;
            }
        }
        if (chartsLine >= 0) {
            String between = String.join(" ", java.util.Arrays.copyOfRange(lines, at, chartsLine)).strip();
            place = between.isEmpty() ? null : between;
            at = chartsLine + 1;
        } else if (number != null && lines.length > at + 1 && isPlaceLine(lines[at])) {
            place = lines[at].strip();
            at++;
        }
        String body = String.join("\n", java.util.Arrays.copyOfRange(lines, Math.min(at, lines.length), lines.length)).strip();
        body = WRAPPED_COORDINATE.matcher(body).replaceAll("$1-$2").replaceAll("[ \\t]{2,}", " ");
        if (body.isEmpty()) {
            body = message.text().strip();
        }

        ParsedWarning w = new ParsedWarning();
        w.warningType = "NAVTEX";
        w.navtexIds = String.join(" ", message.ids());
        w.charts = charts;
        w.place = place;
        w.body = body;
        w.issuedAt = message.issued();
        w.startOffset = message.start();
        w.endOffset = message.end();

        NavareaValidity.Result validity = NavareaValidity.extract(body);
        w.validFrom = validity.from() != null ? validity.from() : w.issuedAt;
        w.validTo = validity.to();
        w.schedule = validity.schedule();

        int issueYear = w.issuedAt != null ? w.issuedAt.atOffset(ZoneOffset.UTC).getYear() : -1;
        if (number != null) {
            int warningYear = year != null ? year : issueYear;
            w.series = "INW";
            w.navarea = "VIII";
            w.issuingCountry = "IN";
            w.identifier = "INW " + String.format(Locale.ROOT, "%03d", number) + (warningYear > 0 ? "/" + String.format(Locale.ROOT, "%02d", warningYear % 100) : "");
            w.naturalKey = "NAVTEX|INW|" + number + "/" + (warningYear > 0 ? warningYear : "?");
            Matcher cancels = CANCEL_INW.matcher(body);
            while (cancels.find()) {
                Matcher numbers = NUMBER_YEAR.matcher(cancels.group(1));
                while (numbers.find()) {
                    int cancelYear = numbers.group(2) != null ? DateTimeParser.year(numbers.group(2)) : warningYear;
                    w.cancelKeys.add("NAVTEX|INW|" + Integer.parseInt(numbers.group(1)) + "/" + (cancelYear > 0 ? cancelYear : "?"));
                }
            }
        } else {
            String first = message.ids().get(0);
            w.series = first.substring(0, 1);
            w.identifier = "NAVTEX " + first + (w.issuedAt != null ? " " + SHORT_DATE.format(w.issuedAt).toUpperCase(Locale.ROOT) : "");
            // The serial number repeats every 99 messages, so the date (or, without one, the text) completes the key.
            w.naturalKey = "NAVTEX|" + first + "|" + (w.issuedAt != null ? w.issuedAt.atOffset(ZoneOffset.UTC).toLocalDate()
                    : WarningParser.sha256(body).substring(0, 16));
        }
        if (SELF_CANCELS.matcher(body).find() && w.validTo == null) {
            w.validTo = w.validFrom;
        }

        w.areas = new ArrayList<>(GeometryBuilder.build(body));
        w.countries = countries.countries(w.issuingCountry, null, String.join(" ", place == null ? "" : place, body));
        Classifier.Result classified = Classifier.classify(null, null, body);
        w.severity = classified.severity();
        w.category = classified.category();
        // The subject letter of the first identifier, shown with the warning. It is not used to classify, because the
        // names of some subjects ("pirate attack") would otherwise rate every such message as critical.
        w.subject = SUBJECTS.get(message.ids().get(0).charAt(1));
        if (w.validFrom != null && w.validTo != null && w.validFrom.isAfter(w.validTo)) {
            w.validFrom = w.issuedAt != null && !w.issuedAt.isAfter(w.validTo) ? w.issuedAt : null;
        }
        w.contentHash = WarningParser.contentHash(w);
        return List.of(w);
    }

    /** "CANCEL THIS MSG", "CANCEL INW 501/25 AND THIS MSG": the message ends as it is issued. */
    private static final Pattern SELF_CANCELS = Pattern.compile("(?im)\\bCANCEL\\b[^\\n]*\\bTHIS\\s+(?:MSG|MESSAGE)\\s*(?:\\(\\.\\)|\\.)?\\s*$");

    /** A short line of words without a position or a number: the sea area, such as "OFF MUMBAI". */
    private static boolean isPlaceLine(String line) {
        String value = line.strip();
        return !value.isEmpty() && value.length() <= 40 && !value.matches(".*\\d.*");
    }

    private static String joinIds(String a, String b) {
        Set<String> all = new LinkedHashSet<>();
        for (String value : (a + " " + b).trim().split("\\s+")) {
            if (!value.isEmpty()) {
                all.add(value);
            }
        }
        return String.join(" ", all);
    }

    private static int lineStart(String text, int at) {
        return text.lastIndexOf('\n', Math.max(0, at - 1)) + 1;
    }

    private static int lineEnd(String text, int at) {
        int end = text.indexOf('\n', at);
        return end < 0 ? text.length() : end;
    }
}
