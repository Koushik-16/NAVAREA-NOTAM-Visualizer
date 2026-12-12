package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.ParsedArea.LocationSource;
import com.dpl.navnotam.parse.ParsedArea.Shape;
import com.dpl.navnotam.parse.date.DateTimeParser;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a document into individual warnings and extracts their attributes. Understands ICAO NOTAMs,
 * NOTAM summaries (AIS office listings), FAA domestic NOTAMs, NAVAREA warnings from any coordinator,
 * NGA HYDROLANT/HYDROPAC/HYDROARC, coastal and NAVTEX messages.
 */
@Component
public class WarningParser {

    public record ParsedDocument(String normalizedText, Instant documentDate, List<ParsedWarning> warnings) {
    }

    private record Header(int start, int bodyStart, String type, String identifier, String navarea,
                          String series, int number, int year, String replaces) {
    }

    private static final String ROMAN = "(XXI|XX|XIX|XVIII|XVII|XVI|XV|XIV|XIII|XII|XI|X|IX|VIII|VII|VI|V|IV|III|II|I)";

    private static final Pattern PAGE_FURNITURE = Pattern.compile(
            "(?im)^.*(?:\\bPAGE\\s+\\d+\\s+(?:OF|/)\\s+\\d+|NOTAM\\s+SUMMARY).*$\\n?");

    private static final Pattern SUMMARY_ENTRY = Pattern.compile(
            "^\\s*([A-Z]\\d{3,5}/\\d{2})\\s+(\\d{10,12})\\s*[/\\-]\\s*(\\d{10,12}(?:\\s?EST)?|PERM)\\s*$");

    private static final Pattern SUMMARY_HEADING = Pattern.compile(
            "^\\s*([A-Z][A-Z .,'()&\\-]*?)(\\s+)([A-Z]{4})\\s*$");

    private static final Pattern SUMMARY_TAIL = Pattern.compile(
            "^\\s*(?:AIP\\s+(?:AIRAC\\s+)?(?:AMDT|SUP)\\b.*(?:EFFECTIVE|CHECKLIST)|AIP\\s+SUP\\s+CHECKLIST|AIP\\s+AMDT\\s+CHECKLIST|"
                    + "AIC\\s+ISSUED|AIS\\s+PRODUCTS|CHECKLIST\\b|YEAR\\s*=|LATEST\\s+(?:AIP|PUBLICATION|AMDT)|TRIGGER\\s+NOTAM\\s+LIST).*",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SCHEDULE_LINE = Pattern.compile(
            "^(?:[\\s,]*(?:\\d{10}\\s*/\\s*\\d{10}|\\d{4}-\\d{4}|\\d{4}|H24|DLY|DAILY|EV|EVERY|SR|SS|PLUS\\d+|MINUS\\d+|SR\\s*(?:MINUS|PLUS)\\s*\\d+|SS\\s*(?:MINUS|PLUS)\\s*\\d+|"
                    + "(?:MON|TUE|WED|THU|FRI|SAT|SUN)(?:-(?:MON|TUE|WED|THU|FRI|SAT|SUN))?|(?:JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)|\\d{1,2}|AND|EXC|-)[\\s,]*)+$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ICAO_NOTAM_HEADER = Pattern.compile(
            "(?<![A-Z0-9/])([A-Z]\\d{1,5}/\\d{2})\\s*(?:NOTAM([NRC]))(?:\\s+([A-Z]\\d{1,5}/\\d{2}))?");

    private static final Pattern ICAO_FIELD_HEADER = Pattern.compile(
            "(?<![A-Z0-9/])([A-Z]\\d{1,5}/\\d{2})(?=\\s*(?:\\n|\\s)\\s*Q\\)\\s*[A-Z]{4}/)");

    private static final Pattern ICAO_FIELD = Pattern.compile("(?:^|(?<=[\\s]))([QABCDEFG])\\)\\s*", Pattern.MULTILINE);

    private static final Pattern Q_LINE = Pattern.compile(
            "^([A-Z]{4})\\s*/\\s*(Q[A-Z]{2,4})\\s*/\\s*([A-Z]*)\\s*/\\s*([A-Z]*)\\s*/\\s*([A-Z]*)\\s*/\\s*(\\d{3})\\s*/\\s*(\\d{3})\\s*/\\s*(\\d{4}[NS])\\s*(\\d{5}[EW])\\s*(\\d{3})?");

    private static final Pattern FAA_NOTAM = Pattern.compile(
            "(?m)^\\s*!([A-Z0-9]{3,4})\\s+(\\d{1,2}/\\d{1,4})\\s+(.*)$");

    private static final Pattern FAA_VALIDITY = Pattern.compile(
            "(\\d{10})\\s*-\\s*(\\d{10}|PERM)(EST)?\\s*$");

    private static final Pattern NAVAREA_HEADER = Pattern.compile(
            "(?im)\\bNAVAREA\\s+(?:" + ROMAN + "\\s+)?(?:WARNING\\s+)?(?:NR\\.?\\s*|NO\\.?\\s*|NUMBER\\s+)?(\\d{1,4})/((?:19|20)\\d{2}|\\d{2})(?![\\d/])");

    private static final Pattern HYDRO_HEADER = Pattern.compile(
            "(?im)\\b(HYDROLANT|HYDROPAC|HYDROARC)\\s+(\\d{1,4})/((?:19|20)\\d{2}|\\d{2})(?![\\d/])(?:\\s*\\(\\s*[\\d,\\s]+\\))?");

    private static final Pattern COASTAL_HEADER = Pattern.compile(
            "(?im)\\b(COASTAL\\s+WARNING|NAVTEX|NAVIGATIONAL\\s+WARNING|LOCAL\\s+WARNING|NAVWARN|WARNING)\\s+(?:[A-Z][A-Z ]{0,24}\\s)?(?:NR\\.?\\s*|NO\\.?\\s*|NUMBER\\s+)?(\\d{1,4})/((?:19|20)\\d{2}|\\d{2})(?![\\d/])");

    private static final Pattern SELF_CANCEL_NOW = Pattern.compile("(?i)\\bCANCEL\\b[^\\n]*\\bTHIS\\s+(?:MSG|MESSAGE)\\s*\\.?\\s*$");

    /** China's coastal warnings, such as 粤航警795/26, whose prefix names the issuing province. */
    private static final Pattern CHINA_HEADER = Pattern.compile("(?m)^[ \\t]*(\\p{IsHan}{1,4}航警)\\s*(\\d{1,5})/(\\d{4}|\\d{2})(?![\\d/])");

    private static final Pattern CHINA_CANCELS = Pattern.compile(
            "(?:撤销|取消|作废|注销)\\s*(\\p{IsHan}{1,4}航警)\\s*(\\d{1,5})/(\\d{4}|\\d{2})|(\\p{IsHan}{1,4}航警)\\s*(\\d{1,5})/(\\d{4}|\\d{2})\\s*(?:作废|撤销|取消|注销)");

    /** The sea area right after the number: 粤航警795/26，南海，... */
    private static final Pattern CHINA_PLACE = Pattern.compile("^\\p{IsHan}{1,4}航警\\s*\\d+/\\d+\\s*[，,]\\s*(\\p{IsHan}{2,12})[，,]");

    private static final Pattern REFERENCE_BEFORE = Pattern.compile(
            "(?i)(?:CANCEL(?:S|LED|LING)?|CNL|CXL|REF(?:ERENCE)?|SEE|IAW|SUPERSEDES?|REPLACES?|ALSO|AND)[\\s:,.\\-]*(?:THIS\\s+)?(?:MSG\\s+)?(?:THE\\s+)?(?:[A-Z]+\\s+)?$");

    private static final Pattern CANCELS = Pattern.compile(
            "(?i)\\b(?:CANCEL(?:S|LED)?|CNL|CXL|SUPERSEDES?|REPLACES?)\\s+(?:(?:THE\\s+)?(NAVAREA)\\s+(?:" + ROMAN + "\\s+)?|(HYDROLANT|HYDROPAC|HYDROARC)\\s+)?(?:MSG\\s+|WARNING\\s+|NR\\.?\\s*|NO\\.?\\s*)?((?:\\d{1,4}\\s*/\\s*(?:\\d{4}|\\d{2})(?:\\s*(?:,|AND|&)\\s*)?)+)");

    private static final Pattern NUMBER_YEAR = Pattern.compile("(\\d{1,4})\\s*/\\s*(\\d{4}|\\d{2})");

    private static final Pattern ROMAN_ANYWHERE = Pattern.compile("(?i)\\bNAVAREA\\s+" + ROMAN + "\\b");

    private static final Pattern META_FIELD = Pattern.compile(
            "(?im)^[ \\t]*(Date|Type|Place|General Area|Identifier|Status)[ \\t]+(.+?)[ \\t]*$");

    private static final Pattern META_MESSAGE = Pattern.compile("(?im)^[ \\t]*Message\\s*:[ \\t]*\\n?");

    private static final Pattern SOURCE_AFS = Pattern.compile("(?im)^\\s*AFS\\s*:\\s*([A-Z]{4})[A-Z]{0,4}\\s*$");

    private static final Pattern LIMITS_FROM_TO = Pattern.compile(
            "(?i)\\b(?:FROM\\s*:\\s*)?(SFC|GND|MSL|FL\\s*\\d{2,3}|\\d{2,6}\\s*(?:FT|M)(?:\\s*(?:AMSL|AGL|MSL))?)\\s*(?:TO\\s*:\\s*|TO\\s+)(FL\\s*\\d{2,3}|UNL|\\d{2,6}\\s*(?:FT|M)(?:\\s*(?:AMSL|AGL|MSL))?|\\d{1,3}\\s*KM)");

    private static final Pattern LIMITS_FL_PAIR = Pattern.compile("\\b(FL\\s*\\d{2,3})\\s*/\\s*(FL\\s*\\d{2,3}|GND|SFC)\\b");

    private static final Pattern INDIAN_WATERS = Pattern.compile(
            "(?i)\\b(INDIAN\\s+(?:WEST|EAST)\\s+COAST|BAY\\s+OF\\s+BENGAL|ANDAMAN|LAKSHADWEEP|INDIAN\\s+NAVAREA)\\b");

    private static final Pattern DOCUMENT_DATE = Pattern.compile(
            "(?im)^\\s*(\\d{1,2}\\s+(?:JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)[A-Z]*\\s+\\d{4})\\s*$");

    private static final Pattern SERIES_LINE = Pattern.compile("(?im)^\\s*Series\\s+([A-Z])\\s*$");

    private static final Pattern WARNING_LIKE = Pattern.compile(
            "(?i)\\b(WARNING|NAVAREA|NOTAM|HAZARD|FIRING|DANGER|EXERCISE|RESTRICTED|PROHIBITED|ADRIFT|WRECK|BUOY|SURVEY|OBSTRUCTION|OBST)\\b");

    private final AerodromeDirectory aerodromes;
    private final CountryResolver countries;

    public WarningParser(AerodromeDirectory aerodromes, CountryResolver countries) {
        this.aerodromes = aerodromes;
        this.countries = countries;
    }

    public ParsedDocument parse(String rawText) {
        String text = normalize(rawText);
        if (NavtexParser.looksLike(text)) {
            NavtexParser.Result navtex = new NavtexParser(countries, this::parseByHeaders).parse(text);
            if (!navtex.warnings().isEmpty()) {
                navtex.warnings().forEach(WarningParser::assumeEndWhenNoneStated);
                return new ParsedDocument(text, navtex.documentDate(), navtex.warnings());
            }
        }
        Instant documentDate = findDocumentDate(text);
        List<ParsedWarning> warnings = parseSummary(text);
        if (warnings.isEmpty()) {
            warnings = parseByHeaders(text);
        }
        if (warnings.isEmpty()) {
            warnings = parseFaa(text);
        }
        if (warnings.isEmpty()) {
            warnings = parseUnidentified(text);
        }
        warnings.forEach(WarningParser::assumeEndWhenNoneStated);
        return new ParsedDocument(text, documentDate, warnings);
    }

    /** Warnings from an IHO S-124 file (GML). The XML itself is kept as the document's text. */
    public ParsedDocument parseS124(String xml) {
        try {
            List<ParsedWarning> warnings = S124Reader.read(xml, countries);
            Instant newest = null;
            int offset = 0;
            for (ParsedWarning w : warnings) {
                assumeEndWhenNoneStated(w);
                w.startOffset = offset;
                w.endOffset = offset;
                if (w.issuedAt != null && (newest == null || w.issuedAt.isAfter(newest))) {
                    newest = w.issuedAt;
                }
            }
            return new ParsedDocument(xml, newest, warnings);
        } catch (Exception e) {
            throw new IllegalArgumentException("This S-124 file could not be read: " + e.getMessage());
        }
    }

    /** A warning that states no end is taken to last one month from its start, marked as an estimate. Permanent ones stay open. */
    static void assumeEndWhenNoneStated(ParsedWarning warning) {
        if (warning.validTo == null && !warning.permanent && warning.validFrom != null) {
            warning.validTo = warning.validFrom.atOffset(ZoneOffset.UTC).plusMonths(1).toInstant();
            warning.validToEstimated = true;
        }
    }

    /** Parses text without a header, used for previewing pasted coordinates. */
    public List<ParsedArea> parseAreas(String text) {
        return GeometryBuilder.build(normalize(text));
    }

    static String normalize(String raw) {
        String text = raw.replace("\r\n", "\n").replace('\r', '\n')
                .replace(' ', ' ').replace('–', '-').replace('—', '-').replace('−', '-')
                .replace("﻿", "");
        text = PAGE_FURNITURE.matcher(text).replaceAll("");
        return text.replaceAll("[ \\t]+\\n", "\n");
    }

    private Instant findDocumentDate(String text) {
        Matcher m = DOCUMENT_DATE.matcher(text);
        return m.find() ? DateTimeParser.parse(m.group(1)).orElse(null) : null;
    }

    // ---- NOTAM summary listings: "A2087/26 2607031250 / 2610021324" under an aerodrome heading ----

    private List<ParsedWarning> parseSummary(String text) {
        String office = null;
        Matcher afs = SOURCE_AFS.matcher(text);
        if (afs.find()) {
            office = afs.group(1);
        }
        String seriesLine = null;
        Matcher seriesMatcher = SERIES_LINE.matcher(text);
        if (seriesMatcher.find()) {
            seriesLine = seriesMatcher.group(1);
        }

        List<ParsedWarning> out = new ArrayList<>();
        String locationIcao = null;
        String locationName = null;
        ParsedWarning current = null;
        StringBuilder body = null;
        int offset = 0;
        int lastBodyEnd = 0;
        String[] allLines = text.split("\n", -1);
        for (int lineIndex = 0; lineIndex < allLines.length; lineIndex++) {
            String line = allLines[lineIndex];
            int lineLength = line.length() + 1;
            Matcher entry = SUMMARY_ENTRY.matcher(line);
            if (entry.matches()) {
                finishSummaryEntry(current, body, lastBodyEnd, office, out);
                current = new ParsedWarning();
                current.warningType = "NOTAM";
                current.identifier = entry.group(1);
                current.series = seriesLine != null ? seriesLine : entry.group(1).substring(0, 1);
                current.locationIcao = locationIcao;
                current.locationName = locationName;
                current.validFrom = DateTimeParser.parseNotamStamp(entry.group(2)).orElse(null);
                applyNotamEnd(current, entry.group(3));
                current.startOffset = offset;
                body = new StringBuilder();
                lastBodyEnd = offset + line.length();
            } else if (SUMMARY_TAIL.matcher(line).matches()) {
                if (current != null) {
                    finishSummaryEntry(current, body, lastBodyEnd, office, out);
                    current = null;
                }
            } else {
                Matcher heading = SUMMARY_HEADING.matcher(line);
                if (heading.matches() && isAerodromeHeading(heading, office) && entryFollows(allLines, lineIndex)) {
                    locationIcao = heading.group(3);
                    locationName = heading.group(1).trim();
                    // A long heading wraps: "RAJIV GANDHI INTERNATIONAL" / "AIRPORT, SHAMSHABAD VOHS".
                    // Its first line has already been read as body text, so take it back.
                    if (current != null && locationName.startsWith("AIRPORT")) {
                        String taken = takeLastLineIfName(body);
                        if (taken != null) {
                            locationName = taken + " " + locationName;
                            lastBodyEnd = Math.min(lastBodyEnd, offset - 1);
                        }
                    }
                    finishSummaryEntry(current, body, lastBodyEnd, office, out);
                    current = null;
                } else if (current != null) {
                    body.append(line).append('\n');
                    if (!line.isBlank()) {
                        lastBodyEnd = offset + line.length();
                    }
                }
            }
            offset += lineLength;
        }
        finishSummaryEntry(current, body, lastBodyEnd, office, out);
        return out;
    }

    /**
     * Body lines such as "RWY NOT AVBL" or "REMAIN SAME" also end in four letters, and some of those
     * are real codes elsewhere in the world. A heading's code must belong to the office's country.
     */
    private boolean isAerodromeHeading(Matcher heading, String office) {
        String code = heading.group(3);
        Optional<String> codeCountry = aerodromes.countryOf(code);
        if (codeCountry.isEmpty()) {
            return false;
        }
        Optional<String> officeCountry = aerodromes.countryOf(office);
        if (officeCountry.isPresent() && !officeCountry.equals(codeCountry)) {
            return false;
        }
        return aerodromes.contains(code) || heading.group(2).length() >= 2;
    }

    private static String takeLastLineIfName(StringBuilder body) {
        String text = body.toString().stripTrailing();
        int lineStart = text.lastIndexOf('\n') + 1;
        String last = text.substring(lineStart).trim();
        if (!last.matches("[A-Z][A-Z ]+")) {
            return null;
        }
        body.setLength(lineStart);
        return last;
    }

    /** A heading introduces entries: one comes next, or after a line naming the city. */
    private static boolean entryFollows(String[] lines, int index) {
        int textLines = 0;
        for (int i = index + 1; i < lines.length; i++) {
            if (lines[i].isBlank()) {
                continue;
            }
            if (SUMMARY_ENTRY.matcher(lines[i]).matches()) {
                return true;
            }
            if (++textLines > 1) {
                return false;
            }
        }
        return false;
    }

    private void finishSummaryEntry(ParsedWarning warning, StringBuilder body, int bodyEnd, String office, List<ParsedWarning> out) {
        if (warning == null) {
            return;
        }
        warning.endOffset = bodyEnd;
        String text = body.toString().strip();
        // A schedule can run over several lines before the text starts.
        List<String> scheduleLines = new ArrayList<>();
        while (!text.isEmpty()) {
            String[] lines = text.split("\n", 2);
            if (!SCHEDULE_LINE.matcher(lines[0].trim()).matches()) {
                break;
            }
            scheduleLines.add(lines[0].trim());
            text = lines.length > 1 ? lines[1].strip() : "";
        }
        if (!scheduleLines.isEmpty()) {
            warning.schedule = String.join(" ", scheduleLines);
        }
        warning.fir = office;
        warning.body = text.isEmpty() ? "(no text)" : text;
        finishNotam(warning, warning.fir);
        out.add(warning);
    }

    private static void applyNotamEnd(ParsedWarning warning, String raw) {
        String end = raw.trim().toUpperCase(Locale.ROOT);
        if (end.equals("PERM")) {
            warning.permanent = true;
            return;
        }
        if (end.endsWith("EST")) {
            warning.validToEstimated = true;
            end = end.substring(0, end.length() - 3).trim();
        }
        warning.validTo = DateTimeParser.parseNotamStamp(end).orElse(null);
    }

    // ---- ICAO-format NOTAMs and NAVAREA family, located by their headers ----

    private List<ParsedWarning> parseByHeaders(String text) {
        List<Header> headers = new ArrayList<>();
        findNotamHeaders(text, headers);
        findNavareaHeaders(text, headers);
        findHydroHeaders(text, headers);
        findCoastalHeaders(text, headers);
        // Translated Chinese warnings can read "NAV WARNING 786/26", which is the same warning again.
        List<Header> china = new ArrayList<>();
        Matcher chinaHeaders = CHINA_HEADER.matcher(text);
        java.util.Set<String> seenChina = new java.util.HashSet<>();
        while (chinaHeaders.find()) {
            // The message text usually opens by repeating its own number.
            if (!seenChina.add(chinaHeaders.group(1) + chinaHeaders.group(2) + "/" + chinaHeaders.group(3))) {
                continue;
            }
            china.add(new Header(chinaHeaders.start(), chinaHeaders.end(), "COASTAL", null, null, chinaHeaders.group(1),
                    Integer.parseInt(chinaHeaders.group(2)), DateTimeParser.year(chinaHeaders.group(3)), null));
        }
        if (!china.isEmpty()) {
            headers = china;
        }
        headers.sort((a, b) -> Integer.compare(a.start, b.start));

        Map<Integer, Header> unique = new LinkedHashMap<>();
        int lastEnd = -1;
        for (Header header : headers) {
            if (header.start >= lastEnd) {
                unique.put(header.start, header);
                lastEnd = header.bodyStart;
            }
        }
        List<Header> ordered = new ArrayList<>(unique.values());

        List<ParsedWarning> out = new ArrayList<>();
        for (int i = 0; i < ordered.size(); i++) {
            Header header = ordered.get(i);
            int end = i + 1 < ordered.size() ? ordered.get(i + 1).start : text.length();
            // A date-time group on the line above a NAVAREA header is its issue time, and belongs to it.
            if (i + 1 < ordered.size() && !"NOTAM".equals(ordered.get(i + 1).type)) {
                end = pullBackBeforeDateLine(text, header.bodyStart, end);
            }
            String section = text.substring(header.bodyStart, end);
            ParsedWarning warning = "NOTAM".equals(header.type)
                    ? parseIcaoNotam(header, section)
                    : parseNavarea(header, text, section);
            warning.startOffset = header.start;
            warning.endOffset = end;
            out.add(warning);
        }
        return out;
    }

    private static int pullBackBeforeDateLine(String text, int from, int end) {
        int previousNewline = text.lastIndexOf('\n', Math.max(from, end - 1));
        if (previousNewline <= from) {
            return end;
        }
        int lineStart = text.lastIndexOf('\n', previousNewline - 1) + 1;
        if (lineStart <= from) {
            return end;
        }
        String line = text.substring(lineStart, previousNewline);
        return !line.isBlank() && DateTimeParser.scan(line).size() == 1 && line.length() < 40 ? lineStart : end;
    }

    private static void findNotamHeaders(String text, List<Header> out) {
        Matcher m = ICAO_NOTAM_HEADER.matcher(text);
        while (m.find()) {
            String kind = m.group(2);
            out.add(new Header(m.start(), m.end(), "NOTAM", m.group(1), null, m.group(1).substring(0, 1), -1, -1,
                    "N".equals(kind) ? null : (m.group(3) != null ? m.group(3) : "")));
        }
        Matcher fields = ICAO_FIELD_HEADER.matcher(text);
        while (fields.find()) {
            out.add(new Header(fields.start(), fields.end(), "NOTAM", fields.group(1), null, fields.group(1).substring(0, 1), -1, -1, null));
        }
    }

    private static void findNavareaHeaders(String text, List<Header> out) {
        Matcher m = NAVAREA_HEADER.matcher(text);
        while (m.find()) {
            if (isReference(text, m.start())) {
                continue;
            }
            int number = Integer.parseInt(m.group(2));
            int year = DateTimeParser.year(m.group(3));
            String navarea = m.group(1) == null ? null : m.group(1).toUpperCase(Locale.ROOT);
            out.add(new Header(m.start(), m.end(), "NAVAREA", null, navarea, null, number, year, null));
        }
    }

    private static void findHydroHeaders(String text, List<Header> out) {
        Matcher m = HYDRO_HEADER.matcher(text);
        while (m.find()) {
            if (isReference(text, m.start())) {
                continue;
            }
            String series = m.group(1).toUpperCase(Locale.ROOT);
            out.add(new Header(m.start(), m.end(), "NAVAREA", null, null, series,
                    Integer.parseInt(m.group(2)), DateTimeParser.year(m.group(3)), null));
        }
    }

    private static void findCoastalHeaders(String text, List<Header> out) {
        Matcher m = COASTAL_HEADER.matcher(text);
        while (m.find()) {
            if (isReference(text, m.start())) {
                continue;
            }
            String series = m.group(1).toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
            out.add(new Header(m.start(), m.end(), "COASTAL", null, null, series,
                    Integer.parseInt(m.group(2)), DateTimeParser.year(m.group(3)), null));
        }
    }

    private static boolean isReference(String text, int start) {
        String before = text.substring(Math.max(0, start - 30), start);
        return REFERENCE_BEFORE.matcher(before).find();
    }

    private ParsedWarning parseIcaoNotam(Header header, String section) {
        ParsedWarning w = new ParsedWarning();
        w.warningType = "NOTAM";
        w.identifier = header.identifier;
        w.series = header.series;

        Map<String, String> fields = new HashMap<>();
        Matcher m = ICAO_FIELD.matcher(section);
        String key = null;
        int valueStart = 0;
        while (m.find()) {
            if (key != null) {
                fields.putIfAbsent(key, section.substring(valueStart, m.start()).trim());
            }
            key = m.group(1);
            valueStart = m.end();
        }
        if (key != null) {
            fields.putIfAbsent(key, section.substring(valueStart).trim());
        }

        double[] qCentre = null;
        Double qRadius = null;
        Matcher q = Q_LINE.matcher(fields.getOrDefault("Q", ""));
        if (q.find()) {
            w.fir = q.group(1);
            w.qCode = q.group(2);
            int lower = Integer.parseInt(q.group(6));
            int upper = Integer.parseInt(q.group(7));
            w.lowerLimit = lower == 0 ? "SFC" : "FL" + q.group(6);
            w.upperLimit = upper == 999 ? "UNL" : "FL" + q.group(7);
            List<ParsedArea> centre = GeometryBuilder.build(q.group(8) + " " + q.group(9));
            if (!centre.isEmpty()) {
                qCentre = centre.get(0).vertices().get(0);
            }
            if (q.group(10) != null) {
                qRadius = Double.parseDouble(q.group(10));
            }
        }

        String a = fields.get("A");
        if (a != null) {
            Matcher location = Pattern.compile("\\b[A-Z]{4}\\b").matcher(a);
            if (location.find()) {
                w.locationIcao = location.group();
            }
        }
        w.validFrom = DateTimeParser.parseNotamStamp(firstToken(fields.get("B"))).orElse(null);
        if (fields.get("C") != null) {
            applyNotamEnd(w, fields.get("C").split("\\n")[0]);
        }
        w.schedule = oneLine(fields.get("D"));
        String f = fields.get("F");
        String g = fields.get("G");
        if (f != null) {
            w.lowerLimit = oneLine(f);
        }
        if (g != null) {
            w.upperLimit = oneLine(g);
        }
        String e = fields.get("E");
        w.body = e != null && !e.isBlank() ? e : section.strip();

        if (header.replaces != null && !header.replaces.isEmpty()) {
            w.cancelKeys.add(header.replaces);
        }
        finishNotam(w, w.fir != null ? w.fir : w.locationIcao);
        // The cancelled identifier takes the same scope as this NOTAM's own key.
        String scope = keyScope(w.fir != null ? w.fir : w.locationIcao);
        w.cancelKeys.replaceAll(id -> notamKey(scope, id));

        // Q-line position is the fallback when the text has no coordinates. 999 means "whole FIR".
        if (w.areas.isEmpty() || w.areas.get(0).source() == LocationSource.AERODROME) {
            if (qCentre != null) {
                ParsedArea fromQ = qRadius != null && qRadius > 0 && qRadius < 999
                        ? new ParsedArea(null, Shape.CIRCLE, List.of(qCentre), qRadius, LocationSource.Q_LINE)
                        : new ParsedArea(null, Shape.POINT, List.of(qCentre), null, LocationSource.Q_LINE);
                w.areas = new ArrayList<>(List.of(fromQ));
            }
        }
        return w;
    }

    private void finishNotam(ParsedWarning w, String scopeSource) {
        w.areas = new ArrayList<>(GeometryBuilder.build(w.body));
        if (w.areas.isEmpty()) {
            aerodromes.find(w.locationIcao).ifPresent(aerodrome -> {
                if (w.locationName == null) {
                    w.locationName = aerodrome.name();
                }
                w.areas.add(new ParsedArea(aerodrome.icao(), Shape.POINT,
                        List.of(new double[] {aerodrome.lat(), aerodrome.lon()}), null, LocationSource.AERODROME));
            });
        }
        if (w.locationName == null) {
            aerodromes.find(w.locationIcao).ifPresent(aerodrome -> w.locationName = aerodrome.name());
        }
        applyLimits(w);
        w.place = w.locationName;
        w.issuingCountry = countries.issuingCountry(null, scopeSource != null ? scopeSource : w.locationIcao).orElse(null);
        w.countries = countries.countries(w.issuingCountry, w.locationIcao, w.body);
        applyClassification(w);
        w.naturalKey = notamKey(keyScope(scopeSource != null ? scopeSource : w.locationIcao), w.identifier);
        sanitizeValidity(w);
        w.contentHash = contentHash(w);
    }

    private static String notamKey(String scope, String identifier) {
        return "NOTAM|" + scope + "|" + identifier;
    }

    /** VOMF (FIR) and VOMM (office) share a NOTAM series, so the scope uses the first three letters. */
    private static String keyScope(String source) {
        if (source == null || source.length() < 3) {
            return "?";
        }
        return source.substring(0, 3);
    }

    private ParsedWarning parseNavarea(Header header, String wholeText, String section) {
        ParsedWarning w = new ParsedWarning();
        w.warningType = header.type;
        w.series = header.series;
        boolean china = header.series != null && header.series.endsWith("航警");

        Map<String, String> meta = new HashMap<>();
        Matcher fields = META_FIELD.matcher(section);
        while (fields.find()) {
            meta.putIfAbsent(fields.group(1).toUpperCase(Locale.ROOT), fields.group(2));
        }
        w.subject = meta.get("TYPE");
        w.place = meta.get("PLACE");
        w.generalArea = meta.get("GENERAL AREA");

        String body = section;
        Matcher message = META_MESSAGE.matcher(section);
        if (message.find()) {
            body = section.substring(message.end());
        }
        w.body = cleanNavareaBody(body);

        w.navarea = header.navarea;
        if (w.navarea == null && header.series == null) {
            Matcher roman = ROMAN_ANYWHERE.matcher(section);
            if (roman.find()) {
                w.navarea = roman.group(1).toUpperCase(Locale.ROOT);
            } else if (INDIAN_WATERS.matcher(section).find() || meta.containsKey("IDENTIFIER")) {
                // The Date/Identifier/Type/Place layout is only produced by India's NAVAREA VIII system.
                w.navarea = "VIII";
            }
        }
        if ("HYDROLANT".equals(header.series)) {
            w.navarea = "IV";
        } else if ("HYDROPAC".equals(header.series)) {
            w.navarea = "XII";
        }

        String series = header.series;
        w.identifier = (series != null ? series : "NAVAREA" + (w.navarea != null ? " " + w.navarea : ""))
                + " " + header.number + "/" + header.year;
        w.naturalKey = navareaKey(series, w.navarea, header.number, header.year);

        w.issuedAt = meta.containsKey("DATE") ? DateTimeParser.parse(meta.get("DATE")).orElse(null) : null;
        if (w.issuedAt == null) {
            w.issuedAt = issueTimeAbove(wholeText, header.start);
        }

        if (china) {
            ChinaValidity.Result validity = ChinaValidity.extract(w.body, w.issuedAt);
            w.validFrom = validity.from() != null ? validity.from() : w.issuedAt;
            w.validTo = validity.to();
            w.schedule = validity.schedule();
            Matcher place = CHINA_PLACE.matcher(w.body);
            if (w.place == null && place.find()) {
                w.place = place.group(1);
            }
            Matcher zhCancels = CHINA_CANCELS.matcher(w.body);
            while (zhCancels.find()) {
                boolean before = zhCancels.group(1) != null;
                w.cancelKeys.add(navareaKey(zhCancels.group(before ? 1 : 4), null,
                        Integer.parseInt(zhCancels.group(before ? 2 : 5)), DateTimeParser.year(zhCancels.group(before ? 3 : 6))));
            }
            if (meta.getOrDefault("STATUS", "").toLowerCase(Locale.ROOT).contains("no longer")) {
                w.endedAtSource = "No longer in force at source";
            }
        } else {
            NavareaValidity.Result validity = NavareaValidity.extract(w.body);
            w.validFrom = validity.from() != null ? validity.from() : w.issuedAt;
            w.validTo = validity.to();
            w.schedule = validity.schedule();
            // "CANCEL NAVAREA IX 373/26 AND THIS MSG" gives no time: the message ends as it is issued.
            if (w.validTo == null && SELF_CANCEL_NOW.matcher(w.body).find()) {
                w.validTo = w.validFrom;
            }
        }

        Matcher cancels = CANCELS.matcher(w.body);
        while (cancels.find()) {
            String targetNavarea = cancels.group(2) != null ? cancels.group(2).toUpperCase(Locale.ROOT) : w.navarea;
            String targetSeries = cancels.group(3) != null ? cancels.group(3).toUpperCase(Locale.ROOT)
                    : (cancels.group(1) != null ? null : series);
            Matcher numbers = NUMBER_YEAR.matcher(cancels.group(4));
            while (numbers.find()) {
                w.cancelKeys.add(navareaKey(targetSeries, targetNavarea,
                        Integer.parseInt(numbers.group(1)), DateTimeParser.year(numbers.group(2))));
            }
        }

        w.areas = new ArrayList<>(GeometryBuilder.build(w.body));
        applyLimits(w);
        w.issuingCountry = countries.issuingCountry(w.navarea, null).orElse(
                china ? "CN" : series != null && series.startsWith("HYDRO") ? "US" : null);
        String mentionText = String.join(" ", nullToEmpty(w.place), nullToEmpty(w.generalArea), w.body);
        w.countries = countries.countries(w.issuingCountry, null, mentionText);
        applyClassification(w);
        sanitizeValidity(w);
        w.contentHash = contentHash(w);
        return w;
    }

    private static String navareaKey(String series, String navarea, int number, int year) {
        return "NAVAREA|" + (series != null ? series : (navarea != null ? navarea : "?")) + "|" + number + "/" + year;
    }

    private static Instant issueTimeAbove(String text, int headerStart) {
        int lineEnd = text.lastIndexOf('\n', Math.max(0, headerStart - 1));
        if (lineEnd <= 0) {
            return null;
        }
        int lineStart = text.lastIndexOf('\n', lineEnd - 1) + 1;
        List<DateTimeParser.Found> found = DateTimeParser.scan(text.substring(lineStart, lineEnd));
        return found.isEmpty() ? null : found.get(0).instant();
    }

    private static String cleanNavareaBody(String body) {
        return body.replaceAll("[ \\t]{2,}", " ").strip();
    }

    // ---- FAA domestic NOTAMs: !JFK 01/123 JFK RWY 04L CLSD 2601011200-2601021200 ----

    private List<ParsedWarning> parseFaa(String text) {
        List<ParsedWarning> out = new ArrayList<>();
        Matcher m = FAA_NOTAM.matcher(text);
        while (m.find()) {
            ParsedWarning w = new ParsedWarning();
            w.warningType = "NOTAM";
            String station = m.group(1);
            w.identifier = station + " " + m.group(2);
            w.series = station.equals("FDC") ? "FDC" : "D";
            w.locationIcao = station.length() == 3 && !station.equals("FDC") ? "K" + station : (station.length() == 4 ? station : null);
            String rest = m.group(3).trim();
            Matcher validity = FAA_VALIDITY.matcher(rest);
            if (validity.find()) {
                w.validFrom = DateTimeParser.parseNotamStamp(validity.group(1)).orElse(null);
                if ("PERM".equals(validity.group(2))) {
                    w.permanent = true;
                } else {
                    w.validTo = DateTimeParser.parseNotamStamp(validity.group(2)).orElse(null);
                }
                w.validToEstimated = validity.group(3) != null;
                rest = rest.substring(0, validity.start()).trim();
            }
            w.body = rest;
            w.startOffset = m.start();
            w.endOffset = m.end();
            finishNotam(w, "KZZ");
            w.issuingCountry = "US";
            if (!w.countries.contains("US")) {
                w.countries.add(0, "US");
            }
            w.naturalKey = "NOTAM|US|" + w.identifier;
            w.contentHash = contentHash(w);
            out.add(w);
        }
        return out;
    }

    // ---- Anything else that clearly carries a warning: keyed by content, since it has no number ----

    private List<ParsedWarning> parseUnidentified(String text) {
        String body = text.strip();
        if (body.isEmpty() || !WARNING_LIKE.matcher(body).find()) {
            return List.of();
        }
        List<ParsedArea> areas = GeometryBuilder.build(body);
        if (areas.isEmpty()) {
            return List.of();
        }
        ParsedWarning w = new ParsedWarning();
        w.warningType = Pattern.compile("(?i)\\bNOTAM\\b").matcher(body).find() ? "NOTAM" : "NAVAREA";
        w.body = body;
        w.areas = new ArrayList<>(areas);
        w.startOffset = 0;
        w.endOffset = text.length();
        NavareaValidity.Result validity = NavareaValidity.extract(body);
        w.validFrom = validity.from();
        w.validTo = validity.to();
        w.schedule = validity.schedule();
        if (w.validFrom == null) {
            List<DateTimeParser.Found> dates = DateTimeParser.scan(body);
            if (!dates.isEmpty()) {
                w.issuedAt = dates.get(0).instant();
            }
        }
        applyLimits(w);
        w.countries = countries.countries(null, null, body);
        applyClassification(w);
        sanitizeValidity(w);
        String hash = sha256(normalizeForHash(body));
        w.identifier = "UNNUMBERED-" + hash.substring(0, 8).toUpperCase(Locale.ROOT);
        w.naturalKey = w.warningType + "|HASH|" + hash;
        w.contentHash = contentHash(w);
        return List.of(w);
    }

    // ---- Shared ----

    private static void applyLimits(ParsedWarning w) {
        if (w.lowerLimit != null || w.upperLimit != null) {
            return;
        }
        Matcher m = LIMITS_FROM_TO.matcher(w.body);
        if (m.find()) {
            w.lowerLimit = m.group(1).replaceAll("\\s+", " ").trim();
            w.upperLimit = m.group(2).replaceAll("\\s+", " ").trim();
            return;
        }
        Matcher fl = LIMITS_FL_PAIR.matcher(w.body);
        if (fl.find()) {
            // Published as either upper/lower or lower/upper, so sort by the flight level.
            String first = fl.group(1).replaceAll("\\s+", "");
            String second = fl.group(2).replaceAll("\\s+", "");
            boolean firstIsHigher = !second.startsWith("FL") || level(first) > level(second);
            w.lowerLimit = firstIsHigher ? second : first;
            w.upperLimit = firstIsHigher ? first : second;
        }
    }

    private static int level(String flightLevel) {
        return Integer.parseInt(flightLevel.substring(2));
    }

    private static void applyClassification(ParsedWarning w) {
        Classifier.Result result = Classifier.classify(w.subject, w.qCode, w.body);
        w.severity = result.severity();
        w.category = result.category();
    }

    /** The schema forbids an inverted range, and a malformed end date should not lose the warning. */
    private static void sanitizeValidity(ParsedWarning w) {
        if (w.validFrom != null && w.validTo != null && w.validFrom.isAfter(w.validTo)) {
            if (w.issuedAt != null && !w.issuedAt.isAfter(w.validTo)) {
                w.validFrom = w.issuedAt;
            } else {
                w.validFrom = null;
            }
        }
    }

    static String contentHash(ParsedWarning w) {
        return sha256(String.join("|", w.naturalKey == null ? "" : w.naturalKey, normalizeForHash(w.body),
                String.valueOf(w.validFrom), String.valueOf(w.validTo), String.valueOf(w.permanent)));
    }

    /** Publishers retype listings between months, so spacing and punctuation are not real changes. */
    private static String normalizeForHash(String text) {
        return text.toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    public static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String firstToken(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.trim().split("\\s+");
        return parts.length == 0 ? null : parts[0];
    }

    private static String oneLine(String value) {
        return value == null ? null : value.replaceAll("\\s+", " ").trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
