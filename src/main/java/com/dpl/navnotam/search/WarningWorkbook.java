package com.dpl.navnotam.search;

import com.dpl.navnotam.config.AppProperties;
import com.dpl.navnotam.parse.CountryResolver;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The filtered warnings as an Excel workbook: one sheet of warnings and one of their shapes. Rows are
 * streamed to temporary files by POI, so a large export does not sit in memory. Text is always written
 * as text, so a value starting with "=" stays a value and is never run as a formula.
 */
@Service
public class WarningWorkbook {

    /** Excel refuses a cell longer than this. */
    private static final int MAX_CELL = 32_767;

    private static final String[] WARNING_HEADERS = {
        "Identifier", "Warning type", "Status", "Severity (derived)", "Category (derived)", "Subject", "Countries", "Issuing country",
        "NAVAREA", "Series", "FIR / office", "Location code", "Location name", "Place", "General area", "Q code",
        "Issued (UTC)", "Valid from (UTC)", "Valid to (UTC)", "End is estimated", "Permanent", "Schedule", "Lower limit", "Upper limit",
        "Shapes", "Shape types", "Total area (km²)", "Cancelled by", "Cancelled at (UTC)", "Revision",
        "First seen (UTC)", "Last seen (UTC)", "Source files", "Source pages", "Warning text"
    };
    private static final int[] WARNING_WIDTHS = {24, 12, 11, 11, 13, 16, 24, 16, 9, 12, 10, 10, 26, 22, 24, 9,
        17, 17, 17, 9, 9, 22, 12, 12, 7, 16, 12, 22, 17, 8, 17, 17, 40, 40, 90};

    private static final String[] AREA_HEADERS = {
        "Identifier", "Warning type", "Severity (derived)", "Area label", "Shape", "Radius (NM)", "Area (km²)", "Position from",
        "Centre latitude", "Centre longitude", "Vertices (lat, lon)"
    };
    private static final int[] AREA_WIDTHS = {24, 12, 11, 8, 10, 10, 12, 14, 12, 12, 90};

    private final NamedParameterJdbcTemplate jdbc;
    private final CountryResolver countries;
    private final AppProperties properties;

    public WarningWorkbook(NamedParameterJdbcTemplate jdbc, CountryResolver countries, AppProperties properties) {
        this.jdbc = jdbc;
        this.countries = countries;
        this.properties = properties;
    }

    public void write(WarningFilter filter, OutputStream out) throws IOException {
        try (SXSSFWorkbook book = new SXSSFWorkbook(200)) {
            book.setCompressTempFiles(true);
            Styles styles = new Styles(book);
            writeWarnings(book, filter, styles);
            writeAreas(book, filter, styles);
            book.write(out);
            book.dispose();
        }
    }

    private void writeWarnings(SXSSFWorkbook book, WarningFilter filter, Styles styles) {
        SXSSFSheet sheet = startSheet(book, "Warnings", WARNING_HEADERS, WARNING_WIDTHS, styles);
        MapSqlParameterSource params = new MapSqlParameterSource("limit", properties.query().maxExportFeatures());
        String where = filter.toSql(params);
        int[] rowNumber = {1};
        jdbc.query("SELECT w.*, (" + WarningFilter.STATUS_SQL + """
                ) AS status,
                (SELECT count(*) FROM warning_area a WHERE a.warning_id = w.id) AS shape_count,
                (SELECT string_agg(DISTINCT a.shape, ', ') FROM warning_area a WHERE a.warning_id = w.id) AS shape_types,
                (SELECT SUM(ST_Area(a.geom::geography)) / 1000000 FROM warning_area a WHERE a.warning_id = w.id AND a.shape IN ('POLYGON', 'CIRCLE')) AS area_km2,
                (SELECT string_agg(d.filename, ', ' ORDER BY d.id) FROM warning_source s JOIN source_document d ON d.id = s.document_id WHERE s.warning_id = w.id) AS source_files,
                (SELECT string_agg(DISTINCT d.source_url, ', ') FROM warning_source s JOIN source_document d ON d.id = s.document_id WHERE s.warning_id = w.id) AS source_pages
                FROM warning w WHERE
                """ + " " + where + " ORDER BY w.sort_time DESC NULLS LAST, w.id DESC LIMIT :limit", params, (RowCallbackHandler) rs -> {
            Row row = sheet.createRow(rowNumber[0]++);
            Writer cells = new Writer(row, styles);
            cells.text(rs.getString("identifier"));
            cells.text(rs.getString("warning_type"));
            cells.text(rs.getString("status"));
            cells.text(rs.getString("severity"));
            cells.text(rs.getString("category"));
            cells.text(rs.getString("subject"));
            cells.text(countryNames(rs));
            String issuing = rs.getString("issuing_country");
            cells.text(issuing == null ? null : countries.displayName(issuing.trim()));
            cells.text(rs.getString("navarea"));
            cells.text(rs.getString("series"));
            cells.text(rs.getString("fir"));
            cells.text(rs.getString("location_icao"));
            cells.text(rs.getString("location_name"));
            cells.text(rs.getString("place"));
            cells.text(rs.getString("general_area"));
            cells.text(rs.getString("q_code"));
            cells.time(rs.getTimestamp("issued_at"));
            cells.time(rs.getTimestamp("valid_from"));
            cells.time(rs.getTimestamp("valid_to"));
            cells.yesNo(rs.getBoolean("valid_to_estimated"));
            cells.yesNo(rs.getBoolean("permanent"));
            cells.text(rs.getString("schedule"));
            cells.text(rs.getString("lower_limit"));
            cells.text(rs.getString("upper_limit"));
            cells.number(rs.getInt("shape_count"), false);
            cells.text(rs.getString("shape_types"));
            cells.decimal(rs, "area_km2");
            cells.text(rs.getString("cancelled_by"));
            cells.time(rs.getTimestamp("cancelled_at"));
            cells.number(rs.getInt("revision"), false);
            cells.time(rs.getTimestamp("first_seen"));
            cells.time(rs.getTimestamp("last_seen"));
            cells.text(rs.getString("source_files"));
            cells.text(rs.getString("source_pages"));
            cells.text(rs.getString("body"));
        });
        sheet.setAutoFilter(new CellRangeAddress(0, Math.max(rowNumber[0] - 1, 0), 0, WARNING_HEADERS.length - 1));
    }

    private void writeAreas(SXSSFWorkbook book, WarningFilter filter, Styles styles) {
        SXSSFSheet sheet = startSheet(book, "Areas", AREA_HEADERS, AREA_WIDTHS, styles);
        MapSqlParameterSource params = new MapSqlParameterSource("limit", properties.query().maxExportFeatures());
        String where = filter.toSql(params);
        int[] rowNumber = {1};
        jdbc.query("""
                SELECT w.identifier, w.warning_type, w.severity, a.label, a.shape, a.radius_nm, a.location_source, a.vertices::text AS vertices,
                       CASE WHEN a.shape IN ('POLYGON', 'CIRCLE') THEN ST_Area(a.geom::geography) / 1000000 END AS area_km2,
                       ST_Y(ST_PointOnSurface(a.geom)) AS centre_lat, ST_X(ST_PointOnSurface(a.geom)) AS centre_lon
                FROM warning w JOIN warning_area a ON a.warning_id = w.id WHERE
                """ + " " + where + " ORDER BY w.sort_time DESC NULLS LAST, w.id DESC, a.seq LIMIT :limit", params, (RowCallbackHandler) rs -> {
            Row row = sheet.createRow(rowNumber[0]++);
            Writer cells = new Writer(row, styles);
            cells.text(rs.getString("identifier"));
            cells.text(rs.getString("warning_type"));
            cells.text(rs.getString("severity"));
            cells.text(rs.getString("label"));
            cells.text(rs.getString("shape"));
            cells.decimal(rs, "radius_nm");
            cells.decimal(rs, "area_km2");
            cells.text(rs.getString("location_source"));
            cells.decimal(rs, "centre_lat");
            cells.decimal(rs, "centre_lon");
            cells.text(rs.getString("vertices"));
        });
        sheet.setAutoFilter(new CellRangeAddress(0, Math.max(rowNumber[0] - 1, 0), 0, AREA_HEADERS.length - 1));
    }

    private String countryNames(ResultSet rs) throws SQLException {
        Array codes = rs.getArray("countries");
        if (codes == null) {
            return "";
        }
        return Arrays.stream((Object[]) codes.getArray()).map(c -> countries.displayName(String.valueOf(c))).collect(Collectors.joining(", "));
    }

    private static SXSSFSheet startSheet(SXSSFWorkbook book, String name, String[] headers, int[] widths, Styles styles) {
        SXSSFSheet sheet = book.createSheet(name);
        Row header = sheet.createRow(0);
        for (int i = 0; i < headers.length; i++) {
            Cell cell = header.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(styles.header);
            sheet.setColumnWidth(i, widths[i] * 256);
        }
        sheet.createFreezePane(1, 1);
        return sheet;
    }

    private static final class Styles {
        final CellStyle header;
        final CellStyle date;
        final CellStyle decimal;

        Styles(SXSSFWorkbook book) {
            Font bold = book.createFont();
            bold.setBold(true);
            header = book.createCellStyle();
            header.setFont(bold);
            header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setWrapText(true);
            date = book.createCellStyle();
            date.setDataFormat(book.getCreationHelper().createDataFormat().getFormat("yyyy-mm-dd hh:mm"));
            decimal = book.createCellStyle();
            decimal.setDataFormat(book.getCreationHelper().createDataFormat().getFormat("#,##0.00"));
        }
    }

    /** Fills a row from left to right. */
    private static final class Writer {
        private final Row row;
        private final Styles styles;
        private int column;

        Writer(Row row, Styles styles) {
            this.row = row;
            this.styles = styles;
        }

        void text(String value) {
            Cell cell = row.createCell(column++);
            if (value != null) {
                cell.setCellValue(value.length() > MAX_CELL ? value.substring(0, MAX_CELL) : value);
            }
        }

        void time(Timestamp value) {
            Cell cell = row.createCell(column++);
            if (value != null) {
                cell.setCellValue(value.toInstant().atOffset(ZoneOffset.UTC).toLocalDateTime());
                cell.setCellStyle(styles.date);
            }
        }

        void yesNo(boolean value) {
            row.createCell(column++).setCellValue(value ? "Yes" : "No");
        }

        void number(double value, boolean decimal) {
            Cell cell = row.createCell(column++);
            cell.setCellValue(value);
            if (decimal) {
                cell.setCellStyle(styles.decimal);
            }
        }

        void decimal(ResultSet rs, String columnName) throws SQLException {
            double value = rs.getDouble(columnName);
            if (rs.wasNull()) {
                column++;
            } else {
                number(value, true);
            }
        }
    }
}
