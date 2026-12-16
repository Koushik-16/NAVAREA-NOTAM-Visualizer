package com.dpl.navnotam.flight;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The operational flight plan as a PDF: summary, fuel, nav log, NOTAMs and the ICAO flight plan message. */
final class FlightOfp {

    private static final float MARGIN = 28;
    private static final PDRectangle PAGE = new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);

    private FlightOfp() {
    }

    /** The flight plan; a flight with stops gets a page for the journey, then the full plan of each sector. */
    @SuppressWarnings("unchecked")
    static byte[] build(String title, Map<String, Object> plan, String author) throws IOException {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Pages w = new Pages(pdf);
            List<Map<String, Object>> sectors = (List<Map<String, Object>>) plan.get("sectors");
            if (sectors == null) {
                sector(w, title, plan, author);
            } else {
                journey(w, title, plan, author);
                for (Map<String, Object> s : sectors) {
                    w.newPage();
                    sector(w, (title == null || title.isBlank() ? "" : title + ", ") + "sector " + s.get("sector") + " of " + sectors.size(), s, author);
                }
            }
            w.space(6);
            w.wrapped(regular(), 7, "Planning aid only. Performance figures are generic book values; winds come from the loaded forecast files; magnetic "
                    + "variation from the World Magnetic Model. Check against the aircraft flight manual, official AIS/NOTAM briefing and MET before flight.");
            w.finish();
            pdf.save(out);
            return out.toByteArray();
        }
    }

    /** The journey of a flight with stops: each sector's times, distance and fuel, and the ground time between them. */
    @SuppressWarnings("unchecked")
    private static void journey(Pages w, String title, Map<String, Object> plan, String author) throws IOException {
        List<Map<String, Object>> sectors = (List<Map<String, Object>>) plan.get("sectors");
        Map<String, Object> dep = (Map<String, Object>) plan.get("departure");
        Map<String, Object> dest = (Map<String, Object>) plan.get("destination");
        AircraftProfiles.Profile ac = (AircraftProfiles.Profile) plan.get("aircraft");
        w.text(bold(), 16, clean("Operational flight plan" + (title == null || title.isBlank() ? "" : ": " + title)));
        w.text(regular(), 9, clean(dep.get("ident") + "  to  " + dest.get("ident") + " with " + (sectors.size() - 1) + " stop"
                + (sectors.size() == 2 ? "" : "s") + "   Aircraft " + ac.name() + " (" + ac.typeDesignator() + "/" + ac.wake() + ")"));
        w.text(regular(), 9, clean(String.format(Locale.ROOT, "Distance %.0f NM   Flying %s   Off block to landing %s   Prepared by %s, %s",
                ((Number) plan.get("distanceNm")).doubleValue(), hhmm(((Number) plan.get("flightMinutes")).longValue()),
                hhmm(((Number) plan.get("journeyMinutes")).longValue()), author, TIME.format(Instant.now()))));
        w.space(4);
        w.text(bold(), 11, "Sectors");
        float[] cols = {40, 120, 110, 110, 60, 50, 70, 70, 80};
        w.row(bold(), 8, cols, new String[] {"Sector", "From - to", "Off block", "Landing", "Dist NM", "Time", "Trip fuel", "Block fuel", "Ground after"}, true);
        for (Map<String, Object> s : sectors) {
            Map<String, Object> fuel = (Map<String, Object>) s.get("fuel");
            Map<String, Object> a = (Map<String, Object>) s.get("departure");
            Map<String, Object> b = (Map<String, Object>) s.get("destination");
            Object ground = s.get("groundMinutesAfter");
            w.row(regular(), 8, cols, new String[] {String.valueOf(s.get("sector")), clean(a.get("ident") + " - " + b.get("ident")),
                    TIME.format(Instant.parse((String) s.get("offBlock"))), TIME.format(Instant.parse((String) s.get("landing"))),
                    num(s.get("distanceNm")), hhmm(((Number) s.get("flightMinutes")).longValue()), num(fuel.get("trip")) + " " + fuel.get("unit"),
                    num(fuel.get("block")) + " " + fuel.get("unit"), ground == null ? "" : hhmm(((Number) ground).longValue())}, false);
        }
        List<String> notes = (List<String>) plan.get("notes");
        if (notes != null && !notes.isEmpty()) {
            w.space(4);
            w.text(bold(), 11, "Notes");
            for (String n : notes) {
                w.wrapped(regular(), 8.5f, "- " + n);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void sector(Pages w, String title, Map<String, Object> plan, String author) throws IOException {
        {
            Map<String, Object> dep = (Map<String, Object>) plan.get("departure");
            Map<String, Object> dest = (Map<String, Object>) plan.get("destination");
            Map<String, Object> alt = (Map<String, Object>) plan.get("alternate");
            AircraftProfiles.Profile ac = (AircraftProfiles.Profile) plan.get("aircraft");
            Map<String, Object> fuel = (Map<String, Object>) plan.get("fuel");
            String unit = String.valueOf(fuel.get("unit"));

            w.text(bold(), 16, clean("Operational flight plan" + (title == null || title.isBlank() ? "" : ": " + title)));
            w.text(regular(), 9, clean(dep.get("ident") + " " + nz(dep.get("name")) + "  to  " + dest.get("ident") + " " + nz(dest.get("name"))
                    + (alt == null ? "" : "   Alternate " + alt.get("ident"))));
            w.text(regular(), 9, clean("Aircraft " + ac.name() + " (" + ac.typeDesignator() + "/" + ac.wake() + ")   Cruise FL"
                    + String.format(Locale.ROOT, "%03d", ((Number) plan.get("cruiseFl")).intValue()) + "   Off block "
                    + TIME.format(Instant.parse((String) plan.get("offBlock"))) + "   Landing " + TIME.format(Instant.parse((String) plan.get("landing")))));
            w.text(regular(), 9, clean(String.format(Locale.ROOT, "Distance %.0f NM (direct %.0f NM)   Flight time %s   Mean wind component %+d kn   Prepared by %s, %s",
                    ((Number) plan.get("distanceNm")).doubleValue(), ((Number) plan.get("directNm")).doubleValue(),
                    hhmm(((Number) plan.get("flightMinutes")).longValue()), ((Number) plan.get("averageWindComponentKn")).longValue(),
                    author, TIME.format(Instant.now()))));
            w.space(4);

            // Fuel.
            w.text(bold(), 11, "Fuel (" + unit + ")");
            float[] fc = {90, 60, 90, 60, 90, 60, 90, 60};
            w.row(regular(), 8.5f, fc, new String[] {"Taxi", num(fuel.get("taxi")), "Trip", num(fuel.get("trip")),
                    "Contingency " + num(fuel.get("contingencyPct")) + "%", num(fuel.get("contingency")), "Alternate", num(fuel.get("alternate"))}, false);
            w.row(regular(), 8.5f, fc, new String[] {"Final reserve " + fuel.get("finalReserveMinutes") + " min", num(fuel.get("finalReserve")),
                    "Minimum required", num(fuel.get("minimumRequired")), "Extra", num(fuel.get("extra")), "Block", num(fuel.get("block"))}, false);
            w.row(regular(), 8.5f, fc, new String[] {"Usable", num(fuel.get("usable")), "Endurance", hhmm(((Number) fuel.get("enduranceMinutes")).longValue()),
                    "Landing fuel", num(fuel.get("landing")), "", ""}, false);
            w.space(6);

            // Nav log.
            w.text(bold(), 11, "Navigation log");
            float[] cols = {62, 52, 44, 38, 30, 30, 30, 44, 30, 30, 30, 30, 30, 36, 38, 34, 40, 40, 44};
            String[] head = {"To", "Via", "Phase", "Alt ft", "TC", "Var", "MC", "Wind", "OAT", "TAS", "WCA", "MH", "GS", "Dist", "Total", "Min",
                    "ETA", "Fuel", "Used"};
            w.row(bold(), 7.5f, cols, head, true);
            for (Map<String, Object> r : (List<Map<String, Object>>) plan.get("navLog")) {
                w.row(regular(), 7.5f, cols, new String[] {
                        str(r.get("to")), str(r.get("via")), str(r.get("phase")), str(r.get("altitudeFt")), deg(r.get("trueCourse")),
                        r.get("variation") == null ? "" : variation(((Number) r.get("variation")).doubleValue()),
                        deg(r.get("magneticCourse")), deg(r.get("windFrom")) + "/" + str(r.get("windKn")), str(r.get("temperatureC")),
                        str(r.get("tasKn")), str(r.get("windCorrection")), deg(r.get("magneticHeading")), str(r.get("groundSpeedKn")),
                        num(r.get("distanceNm")), num(r.get("cumulativeNm")), num(r.get("legMinutes")),
                        HHMM.format(Instant.parse((String) r.get("eta"))), num(r.get("legFuel")), num(r.get("fuelUsed"))}, false);
            }
            w.space(6);

            // Notes.
            List<String> notes = (List<String>) plan.get("notes");
            if (notes != null && !notes.isEmpty()) {
                w.text(bold(), 11, "Notes");
                for (String n : notes) {
                    w.wrapped(regular(), 8.5f, "- " + n);
                }
                w.space(4);
            }

            // NOTAMs.
            List<Map<String, Object>> notams = (List<Map<String, Object>>) plan.get("notams");
            long affecting = notams.stream().filter(n -> Boolean.TRUE.equals(n.get("affects"))).count();
            w.text(bold(), 11, "NOTAMs and warnings (" + affecting + " affect the flight, " + notams.size() + " near it)");
            float[] nc = {70, 70, 60, 90, 80, 416};
            w.row(bold(), 7.5f, nc, new String[] {"Identifier", "Where", "Severity", "Limits", "When passed", "Text"}, true);
            int shown = 0;
            for (Map<String, Object> n : notams) {
                if (shown++ >= 150) {
                    w.text(regular(), 8, "... and " + (notams.size() - 150) + " more (see the application).");
                    break;
                }
                String where = "ROUTE".equals(n.get("reason")) ? "Route " + num(n.get("alongNm")) + " NM" : str(n.get("reason")) + " " + nz(n.get("location"));
                String limits = nz(n.get("lowerLimit")) + " - " + nz(n.get("upperLimit"));
                String flag = Boolean.TRUE.equals(n.get("affects")) ? "" : n.get("startsInHours") != null
                        ? String.format(Locale.ROOT, " (starts %.1f h after)", ((Number) n.get("startsInHours")).doubleValue())
                        : Boolean.FALSE.equals(n.get("inForceAtPass")) ? " (not in force then)" : " (not at the flight's level)";
                w.row(regular(), 7.5f, nc, new String[] {str(n.get("identifier")), where, str(n.get("severity")), limits.equals(" - ") ? "" : limits,
                        HHMM.format(Instant.parse((String) n.get("eta"))) + flag, nz(n.get("snippet")).replaceAll("\\s+", " ")},
                        false, Boolean.TRUE.equals(n.get("affects")) ? new Color(0xC0, 0x39, 0x2B) : null);
            }
            w.space(6);

            // The FPL message.
            w.text(bold(), 11, "ICAO flight plan");
            for (String line : String.valueOf(plan.get("fpl")).split("\n")) {
                w.wrapped(mono(), 8.5f, line);
            }
        }
    }

    /** Magnetic variation as on charts: 1.3E, 0.4W. */
    private static String variation(double v) {
        return String.format(Locale.ROOT, "%.1f%s", Math.abs(v), v >= 0 ? "E" : "W");
    }

    private static String num(Object v) {
        if (v == null) {
            return "";
        }
        double d = ((Number) v).doubleValue();
        return d == Math.rint(d) || Math.abs(d) >= 100 ? String.format(Locale.ROOT, "%.0f", d) : String.format(Locale.ROOT, "%.1f", d);
    }

    private static String deg(Object v) {
        return v == null ? "" : String.format(Locale.ROOT, "%03d", ((Number) v).intValue());
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String nz(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String hhmm(long minutes) {
        return String.format(Locale.ROOT, "%d:%02d", minutes / 60, minutes % 60);
    }

    /** The standard PDF fonts can only show Latin-1 (WinAnsi) characters. */
    static String clean(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (c == '\t' || c == '\n' || c == '\r') {
                out.append(' ');
            } else if (c >= 32 && c < 127 || c >= 160 && c <= 255) {
                out.append(c);
            } else if (c == '–' || c == '—') {
                out.append('-');
            } else if (c == '°') {
                out.append(c);
            } else {
                out.append('?');
            }
        }
        return out.toString();
    }

    private static PDType1Font regular() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    }

    private static PDType1Font bold() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
    }

    private static PDType1Font mono() {
        return new PDType1Font(Standard14Fonts.FontName.COURIER);
    }

    /** Landscape A4 pages written from the top down. */
    private static final class Pages {
        private final PDDocument pdf;
        private PDPageContentStream stream;
        private float y;
        private int page;

        Pages(PDDocument pdf) throws IOException {
            this.pdf = pdf;
            newPage();
        }

        float width() {
            return PAGE.getWidth() - 2 * MARGIN;
        }

        private void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage p = new PDPage(PAGE);
            pdf.addPage(p);
            stream = new PDPageContentStream(pdf, p);
            page++;
            stream.beginText();
            stream.setFont(regular(), 7);
            stream.newLineAtOffset(PAGE.getWidth() - MARGIN - 40, 14);
            stream.showText("Page " + page);
            stream.endText();
            y = PAGE.getHeight() - MARGIN;
        }

        private void need(float h) throws IOException {
            if (y - h < MARGIN) {
                newPage();
            }
        }

        void space(float points) {
            y -= points;
        }

        void text(PDType1Font font, float size, String text) throws IOException {
            need(size * 1.5f);
            y -= size * 1.25f;
            stream.beginText();
            stream.setFont(font, size);
            stream.newLineAtOffset(MARGIN, y);
            stream.showText(clean(text));
            stream.endText();
            y -= size * 0.25f;
        }

        void wrapped(PDType1Font font, float size, String text) throws IOException {
            for (String line : lines(font, size, clean(text), width())) {
                text(font, size, line);
            }
        }

        void row(PDType1Font font, float size, float[] columns, String[] cells, boolean header) throws IOException {
            row(font, size, columns, cells, header, null);
        }

        void row(PDType1Font font, float size, float[] columns, String[] cells, boolean header, Color mark) throws IOException {
            List<List<String>> wrapped = new ArrayList<>();
            int count = 1;
            for (int i = 0; i < cells.length; i++) {
                List<String> l = lines(font, size, clean(cells[i] == null ? "" : cells[i]), columns[i] - 4);
                if (l.size() > 6) {
                    l = new ArrayList<>(l.subList(0, 6));
                    l.set(5, l.get(5) + " ...");
                }
                wrapped.add(l);
                count = Math.max(count, l.size());
            }
            float h = count * size * 1.2f + 3;
            need(h);
            if (header) {
                stream.setNonStrokingColor(new Color(0xEE, 0xF2, 0xF6));
                stream.addRect(MARGIN, y - h, sum(columns), h);
                stream.fill();
            }
            if (mark != null) {
                stream.setNonStrokingColor(mark);
                stream.addRect(MARGIN - 5, y - h + 1, 2.5f, h - 2);
                stream.fill();
            }
            stream.setNonStrokingColor(Color.BLACK);
            float x = MARGIN;
            for (int i = 0; i < cells.length; i++) {
                float ly = y - size - 1;
                for (String line : wrapped.get(i)) {
                    stream.beginText();
                    stream.setFont(font, size);
                    stream.newLineAtOffset(x + 2, ly);
                    stream.showText(line);
                    stream.endText();
                    ly -= size * 1.2f;
                }
                x += columns[i];
            }
            y -= h;
            stream.setStrokingColor(new Color(0xDF, 0xE6, 0xED));
            stream.moveTo(MARGIN, y);
            stream.lineTo(MARGIN + sum(columns), y);
            stream.stroke();
        }

        private static float sum(float[] a) {
            float s = 0;
            for (float v : a) {
                s += v;
            }
            return s;
        }

        void finish() throws IOException {
            if (stream != null) {
                stream.close();
            }
        }

        private static List<String> lines(PDType1Font font, float size, String text, float width) throws IOException {
            List<String> out = new ArrayList<>();
            StringBuilder line = new StringBuilder();
            for (String word : text.split(" ")) {
                String candidate = line.length() == 0 ? word : line + " " + word;
                if (font.getStringWidth(candidate) / 1000 * size <= width || line.length() == 0) {
                    line.setLength(0);
                    line.append(candidate);
                    while (font.getStringWidth(line.toString()) / 1000 * size > width && line.length() > 1) {
                        line.setLength(line.length() - 1);
                    }
                } else {
                    out.add(line.toString());
                    line.setLength(0);
                    line.append(word);
                }
            }
            if (line.length() > 0) {
                out.add(line.toString());
            }
            return out;
        }
    }
}
