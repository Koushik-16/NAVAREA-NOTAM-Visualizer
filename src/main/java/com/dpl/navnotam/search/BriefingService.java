package com.dpl.navnotam.search;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The briefing: a printable PDF of the warnings that match the filters (in force on a date, in an area, on a
 * route's corridor), with the chart as the person sees it, counts by severity and type, and a table giving each
 * warning's identifier, type, severity, place, validity and the start of its text. Made on request, nothing stored.
 */
@Service
public class BriefingService {

    static final int MAX_WARNINGS = 400;
    private static final float MARGIN = 40;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM yyyy HHmm'Z'", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    private static final Map<String, Color> SEVERITY_COLORS = Map.of(
            "CRITICAL", new Color(0xE5, 0x48, 0x4D), "HIGH", new Color(0xF5, 0x82, 0x0B), "MEDIUM", new Color(0xC9, 0xA2, 0x27),
            "LOW", new Color(0x35, 0xB6, 0xC9), "INFO", new Color(0x8A, 0xA0, 0xB8));

    private final NamedParameterJdbcTemplate jdbc;

    public BriefingService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public byte[] build(WarningFilter filter, String title, String filterText, BufferedImage chart, String author) throws IOException {
        MapSqlParameterSource params = new MapSqlParameterSource("limit", MAX_WARNINGS + 1);
        String where = filter.toSql(params);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT w.identifier, w.warning_type, w.severity, w.place, w.general_area, w.location_icao, w.valid_from, w.valid_to,
                       w.valid_to_estimated, w.permanent, w.navtex_ids, left(w.body, 400) AS body,
                """ + WarningFilter.STATUS_SQL + """
                 AS status
                FROM warning w WHERE
                """ + " " + where + " ORDER BY w.severity_rank DESC, w.sort_time DESC NULLS LAST, w.id DESC LIMIT :limit", params);
        boolean truncated = rows.size() > MAX_WARNINGS;
        if (truncated) {
            rows = rows.subList(0, MAX_WARNINGS);
        }

        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Writer w = new Writer(pdf);
            w.text(PDType1Font_BOLD(), 18, clean(title == null || title.isBlank() ? "Navigational warnings briefing" : title));
            w.space(4);
            w.text(regular(), 9, "Made " + TIME.format(Instant.now()) + (author != null ? " by " + clean(author) : "")
                    + " with the NAVAREA / NOTAM Visualizer. Not for navigation: check the original warnings.");
            if (filterText != null && !filterText.isBlank()) {
                w.wrapped(regular(), 9, "Showing: " + clean(filterText), 2000);
            }
            w.space(8);

            if (chart != null) {
                PDImageXObject image = LosslessFactory.createFromImage(pdf, chart);
                float width = w.width();
                float height = Math.min(330, width * chart.getHeight() / chart.getWidth());
                width = height * chart.getWidth() / chart.getHeight();
                w.image(image, width, height);
                w.space(8);
            }

            Map<String, Integer> bySeverity = new LinkedHashMap<>();
            for (String s : List.of("CRITICAL", "HIGH", "MEDIUM", "LOW", "INFO")) {
                bySeverity.put(s, 0);
            }
            Map<String, Integer> byType = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                bySeverity.merge(String.valueOf(r.get("severity")), 1, Integer::sum);
                byType.merge(String.valueOf(r.get("warning_type")), 1, Integer::sum);
            }
            StringBuilder summary = new StringBuilder(rows.size() + " warning" + (rows.size() == 1 ? "" : "s") + (truncated ? " (the first " + MAX_WARNINGS + ")" : "") + ".  ");
            bySeverity.forEach((k, v) -> { if (v > 0) summary.append(k.charAt(0)).append(k.substring(1).toLowerCase(Locale.ROOT)).append(' ').append(v).append("   "); });
            summary.append("  ");
            byType.forEach((k, v) -> summary.append(k).append(' ').append(v).append("   "));
            w.wrapped(PDType1Font_BOLD(), 10, summary.toString().strip(), 2000);
            w.space(8);

            float[] columns = {95, 58, 60, 140, w.width() - 95 - 58 - 60 - 140};
            String[] headers = {"Warning", "Type", "Severity", "Place", "In force"};
            w.tableRow(PDType1Font_BOLD(), 8.5f, columns, headers, null, true);
            for (Map<String, Object> r : rows) {
                String place = firstNonNull(r.get("place"), r.get("general_area"), r.get("location_icao"));
                String severity = String.valueOf(r.get("severity"));
                String[] cells = {
                        String.valueOf(r.get("identifier")) + (r.get("navtex_ids") != null ? "\nNAVTEX " + r.get("navtex_ids") : ""),
                        String.valueOf(r.get("warning_type")),
                        severity.charAt(0) + severity.substring(1).toLowerCase(Locale.ROOT),
                        place == null ? "" : place,
                        validity(r) + "\n" + String.valueOf(r.get("status")).toLowerCase(Locale.ROOT)
                };
                w.tableRow(regular(), 8.5f, columns, cells, SEVERITY_COLORS.get(severity), false);
                String body = clean(String.valueOf(r.get("body"))).replaceAll("\\s+", " ");
                w.wrapped(regular(), 7.5f, body.length() > 330 ? body.substring(0, 330) + "..." : body, 3);
                w.rule();
            }
            if (rows.isEmpty()) {
                w.text(regular(), 10, "No warning matches these filters.");
            }
            w.finish();
            int total = pdf.getNumberOfPages();
            for (int i = 0; i < total; i++) {
                PDPage page = pdf.getPage(i);
                try (PDPageContentStream s = new PDPageContentStream(pdf, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    s.beginText();
                    s.setFont(regular(), 8);
                    s.newLineAtOffset(MARGIN, 20);
                    s.showText("Page " + (i + 1) + " of " + total);
                    s.endText();
                }
            }
            pdf.save(out);
            return out.toByteArray();
        }
    }

    private static String validity(Map<String, Object> r) {
        if (Boolean.TRUE.equals(r.get("permanent"))) {
            return "Permanent";
        }
        Instant from = instant(r.get("valid_from"));
        Instant to = instant(r.get("valid_to"));
        String text = (from != null ? TIME.format(from) : "?") + " to " + (to != null ? TIME.format(to) : "?");
        return Boolean.TRUE.equals(r.get("valid_to_estimated")) ? text + " (est.)" : text;
    }

    private static Instant instant(Object value) {
        if (value instanceof Timestamp t) {
            return t.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime o) {
            return o.toInstant();
        }
        return null;
    }

    private static String firstNonNull(Object... values) {
        for (Object v : values) {
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        return null;
    }

    /** Only characters the standard PDF fonts can draw; others (Chinese text, for one) become '?'. */
    static String clean(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (c == '\n') {
                out.append('\n');
            } else if (c == '\t' || c == '\r') {
                out.append(' ');
            } else if (c >= 32 && c < 127 || c >= 160 && c <= 255) {
                out.append(c);
            } else if (c == '–' || c == '—') {
                out.append('-');
            } else if (c == '‘' || c == '’') {
                out.append('\'');
            } else if (c == '“' || c == '”') {
                out.append('"');
            } else {
                out.append('?');
            }
        }
        return out.toString();
    }

    private static PDType1Font regular() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    }

    private static PDType1Font PDType1Font_BOLD() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
    }

    /** Writes from the top of A4 pages down, starting a new page when the next block does not fit. */
    private static final class Writer {
        private final PDDocument pdf;
        private PDPageContentStream stream;
        private float y;

        Writer(PDDocument pdf) throws IOException {
            this.pdf = pdf;
            newPage();
        }

        float width() {
            return PDRectangle.A4.getWidth() - 2 * MARGIN;
        }

        private void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            pdf.addPage(page);
            stream = new PDPageContentStream(pdf, page);
            y = PDRectangle.A4.getHeight() - MARGIN;
        }

        private void need(float height) throws IOException {
            if (y - height < MARGIN + 14) {
                newPage();
            }
        }

        void space(float points) {
            y -= points;
        }

        void text(PDType1Font font, float size, String text) throws IOException {
            need(size * 1.4f);
            y -= size * 1.2f;
            stream.beginText();
            stream.setFont(font, size);
            stream.newLineAtOffset(MARGIN, y);
            stream.showText(text);
            stream.endText();
            y -= size * 0.25f;
        }

        void wrapped(PDType1Font font, float size, String text, int maxLines) throws IOException {
            int count = 0;
            for (String line : lines(font, size, text, width())) {
                if (count++ >= maxLines) {
                    break;
                }
                text(font, size, line);
            }
        }

        void image(PDImageXObject image, float width, float height) throws IOException {
            need(height);
            y -= height;
            stream.drawImage(image, MARGIN, y, width, height);
            stream.setStrokingColor(new Color(0xCB, 0xD5, 0xDF));
            stream.addRect(MARGIN, y, width, height);
            stream.stroke();
        }

        void tableRow(PDType1Font font, float size, float[] columns, String[] cells, Color mark, boolean header) throws IOException {
            List<List<String>> wrappedCells = new ArrayList<>();
            int lines = 1;
            for (int i = 0; i < cells.length; i++) {
                List<String> cellLines = new ArrayList<>();
                for (String part : clean(cells[i]).split("\n")) {
                    cellLines.addAll(lines(font, size, part, columns[i] - 6));
                }
                wrappedCells.add(cellLines);
                lines = Math.max(lines, cellLines.size());
            }
            float height = lines * size * 1.25f + 4;
            need(height + 30);
            if (header) {
                stream.setNonStrokingColor(new Color(0xEE, 0xF2, 0xF6));
                stream.addRect(MARGIN, y - height, width(), height);
                stream.fill();
            }
            if (mark != null) {
                stream.setNonStrokingColor(mark);
                stream.addRect(MARGIN - 6, y - height + 2, 3, height - 2);
                stream.fill();
            }
            stream.setNonStrokingColor(Color.BLACK);
            float x = MARGIN;
            for (int i = 0; i < cells.length; i++) {
                float lineY = y - size * 1.1f - 1;
                for (String line : wrappedCells.get(i)) {
                    stream.beginText();
                    stream.setFont(font, size);
                    stream.newLineAtOffset(x + 2, lineY);
                    stream.showText(line);
                    stream.endText();
                    lineY -= size * 1.25f;
                }
                x += columns[i];
            }
            y -= height;
        }

        void rule() throws IOException {
            y -= 3;
            stream.setStrokingColor(new Color(0xDF, 0xE6, 0xED));
            stream.moveTo(MARGIN, y);
            stream.lineTo(MARGIN + width(), y);
            stream.stroke();
            y -= 3;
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
                    // A single word wider than the column is cut.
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
