package com.dpl.navnotam.search;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.OutputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes warnings as IHO S-124 navigational warnings (GML, laid out as edition 2.0): one NAVWARNPreamble per
 * warning (series, number, year, area, locality, dates) and one NAVWARNPart with its text, dates and geometry.
 * Positions are latitude then longitude, as S-100 GML has them. NOTAMs are aviation notices, which S-124 does not
 * cover, so only NAVAREA, coastal and NAVTEX warnings are written. The same filters as the list apply.
 */
@Service
public class S124Writer {

    static final String S124 = "http://www.iho.int/S124/2.0";
    static final String S100 = "http://www.iho.int/s100gml/5.0";
    static final String GML = "http://www.opengis.net/gml/3.2";
    static final String XLINK = "http://www.w3.org/1999/xlink";
    private static final Pattern NUMBER_YEAR = Pattern.compile("(\\d{1,5})/(\\d{4})");
    private static final int MAX_WARNINGS = 20_000;

    private final NamedParameterJdbcTemplate jdbc;

    public S124Writer(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void write(WarningFilter filter, OutputStream out) throws XMLStreamException {
        MapSqlParameterSource params = new MapSqlParameterSource("limit", MAX_WARNINGS);
        String where = filter.toSql(params);
        List<Map<String, Object>> warnings = jdbc.queryForList("""
                SELECT w.id, w.natural_key, w.warning_type, w.identifier, w.navarea, w.series, w.issuing_country, w.subject,
                       w.place, w.general_area, w.body, w.issued_at, w.valid_from, w.valid_to, w.source_date
                FROM warning w WHERE w.warning_type IN ('NAVAREA', 'COASTAL', 'NAVTEX') AND
                """ + " " + where + " ORDER BY w.id LIMIT :limit", params);
        Map<Long, List<Map<String, Object>>> areas = new LinkedHashMap<>();
        if (!warnings.isEmpty()) {
            List<Long> ids = warnings.stream().map(w -> ((Number) w.get("id")).longValue()).toList();
            jdbc.query("SELECT warning_id, shape, ST_AsGeoJSON(geom, 7) AS geometry FROM warning_area WHERE warning_id IN (:ids) ORDER BY warning_id, seq",
                    new MapSqlParameterSource("ids", ids), rs -> {
                        Map<String, Object> area = new LinkedHashMap<>();
                        area.put("shape", rs.getString("shape"));
                        area.put("geometry", rs.getString("geometry"));
                        areas.computeIfAbsent(rs.getLong("warning_id"), k -> new ArrayList<>()).add(area);
                    });
        }

        XMLStreamWriter x = XMLOutputFactory.newFactory().createXMLStreamWriter(out, "UTF-8");
        x.writeStartDocument("UTF-8", "1.0");
        x.writeStartElement("S124", "Dataset", S124);
        x.writeNamespace("S124", S124);
        x.writeNamespace("S100", S100);
        x.writeNamespace("gml", GML);
        x.writeNamespace("xlink", XLINK);
        x.writeAttribute("gml", GML, "id", "NAVNOTAM.DS");
        x.writeStartElement("S100", "DatasetIdentificationInformation", S100);
        element(x, "S100", S100, "encodingSpecification", "S-100 Part 10b");
        element(x, "S100", S100, "encodingSpecificationEdition", "1.0");
        element(x, "S100", S100, "productIdentifier", "S-124");
        element(x, "S100", S100, "productEdition", "2.0.0");
        element(x, "S100", S100, "applicationProfile", "1");
        element(x, "S100", S100, "datasetFileIdentifier", "NAVNOTAM_" + Instant.now().getEpochSecond());
        element(x, "S100", S100, "datasetTitle", "Navigational warnings exported from the NAVAREA / NOTAM Visualizer");
        element(x, "S100", S100, "datasetReferenceDate", Instant.now().atOffset(ZoneOffset.UTC).toLocalDate().toString());
        element(x, "S100", S100, "datasetLanguage", "eng");
        x.writeEndElement();

        x.writeStartElement("members");
        for (Map<String, Object> w : warnings) {
            long id = ((Number) w.get("id")).longValue();
            String key = String.valueOf(w.get("natural_key"));
            String[] series = series(w, key);
            String preambleId = "P" + id;
            String partId = "W" + id;

            x.writeStartElement("S124", "NAVWARNPreamble", S124);
            x.writeAttribute("gml", GML, "id", preambleId);
            x.writeStartElement("messageSeriesIdentifier");
            element(x, null, null, "NameOfSeries", series[0]);
            element(x, null, null, "typeOfWarning", "NAVAREA".equals(w.get("warning_type")) ? "NAVAREA warning" : "coastal warning");
            element(x, null, null, "warningNumber", series[1]);
            element(x, null, null, "year", series[2]);
            if (w.get("issuing_country") != null) {
                element(x, null, null, "country", String.valueOf(w.get("issuing_country")));
            }
            x.writeEndElement();
            Instant source = instant(w.get("issued_at")) != null ? instant(w.get("issued_at")) : instant(w.get("source_date"));
            if (source != null) {
                element(x, null, null, "sourceDate", source.atOffset(ZoneOffset.UTC).toLocalDate().toString());
            }
            if (w.get("general_area") != null) {
                element(x, null, null, "generalArea", String.valueOf(w.get("general_area")));
            }
            if (w.get("place") != null) {
                x.writeStartElement("locality");
                element(x, null, null, "text", String.valueOf(w.get("place")));
                x.writeEndElement();
            }
            x.writeStartElement("title");
            element(x, null, null, "text", w.get("subject") != null ? String.valueOf(w.get("subject")) : String.valueOf(w.get("identifier")));
            x.writeEndElement();
            x.writeEmptyElement("theWarningPart");
            x.writeAttribute("xlink", XLINK, "href", "#" + partId);
            x.writeEndElement();

            x.writeStartElement("S124", "NAVWARNPart", S124);
            x.writeAttribute("gml", GML, "id", partId);
            x.writeStartElement("warningInformation");
            x.writeStartElement("information");
            element(x, null, null, "text", String.valueOf(w.get("body")));
            x.writeEndElement();
            x.writeEndElement();
            Instant from = instant(w.get("valid_from"));
            Instant to = instant(w.get("valid_to"));
            if (from != null || to != null) {
                x.writeStartElement("fixedDateRange");
                if (from != null) {
                    x.writeStartElement("dateStart");
                    element(x, null, null, "date", from.toString());
                    x.writeEndElement();
                }
                if (to != null) {
                    x.writeStartElement("dateEnd");
                    element(x, null, null, "date", to.toString());
                    x.writeEndElement();
                }
                x.writeEndElement();
            }
            int geometryNumber = 0;
            for (Map<String, Object> area : areas.getOrDefault(id, List.of())) {
                geometry(x, String.valueOf(area.get("geometry")), partId + "G" + (geometryNumber++));
            }
            x.writeEmptyElement("header");
            x.writeAttribute("xlink", XLINK, "href", "#" + preambleId);
            x.writeEndElement();
        }
        x.writeEndElement();
        x.writeEndElement();
        x.writeEndDocument();
        x.flush();
        x.close();
    }

    /** NameOfSeries, warning number and year, from the warning's own key, as the S-124 reader keys it back. */
    static String[] series(Map<String, Object> w, String key) {
        // Keys look like NAVAREA|VIII|245/2025, NAVAREA|HYDROLANT|12/2026, NAVTEX|INW|504/2025 or NAVTEX|HA16|2025-07-09.
        String[] parts = key.split("\\|", 3);
        Matcher m = parts.length == 3 ? NUMBER_YEAR.matcher(parts[2]) : null;
        boolean numbered = m != null && m.matches();
        Instant issued = instant(w.get("issued_at"));
        String series = parts.length >= 2 ? parts[1] : String.valueOf(w.get("identifier"));
        // A NAVTEX message without a warning number: its serial (B3B4) stands in, with the year it was sent.
        String number = numbered ? m.group(1) : series.matches("[A-Z]{2}\\d{2}") ? String.valueOf(Integer.parseInt(series.substring(2))) : "0";
        String year = numbered ? m.group(2) : String.valueOf(issued != null ? issued.atOffset(ZoneOffset.UTC).getYear() : 0);
        String name;
        if ("NAVAREA".equals(parts[0]) && "NAVAREA".equals(w.get("warning_type")) && w.get("series") == null) {
            name = "?".equals(series) ? "NAVAREA" : "NAVAREA " + series;
        } else if ("HASH".equals(series)) {
            name = String.valueOf(w.get("identifier"));
        } else {
            name = series;
        }
        return new String[] {name.toUpperCase(Locale.ROOT), number, year};
    }

    /** One shape from its GeoJSON (longitude, latitude) as S-100 GML (latitude, longitude). */
    private static void geometry(XMLStreamWriter x, String geojson, String id) throws XMLStreamException {
        String type = geojson.replaceAll("(?s).*?\"type\"\\s*:\\s*\"(\\w+)\".*", "$1");
        List<double[]> points = new ArrayList<>();
        Matcher pair = Pattern.compile("\\[\\s*(-?[0-9.eE+-]+)\\s*,\\s*(-?[0-9.eE+-]+)\\s*\\]").matcher(geojson);
        while (pair.find()) {
            points.add(new double[] {Double.parseDouble(pair.group(2)), Double.parseDouble(pair.group(1))});
        }
        if (points.isEmpty()) {
            return;
        }
        x.writeStartElement("geometry");
        switch (type) {
            case "Point" -> {
                x.writeStartElement("S100", "pointProperty", S100);
                x.writeStartElement("S100", "Point", S100);
                x.writeAttribute("gml", GML, "id", id);
                x.writeAttribute("srsName", "urn:ogc:def:crs:EPSG::4326");
                element(x, "gml", GML, "pos", positions(points.subList(0, 1)));
                x.writeEndElement();
                x.writeEndElement();
            }
            case "LineString", "MultiLineString" -> {
                x.writeStartElement("S100", "curveProperty", S100);
                x.writeStartElement("S100", "Curve", S100);
                x.writeAttribute("gml", GML, "id", id);
                x.writeAttribute("srsName", "urn:ogc:def:crs:EPSG::4326");
                x.writeStartElement("gml", "segments", GML);
                x.writeStartElement("gml", "LineStringSegment", GML);
                element(x, "gml", GML, "posList", positions(points));
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
            }
            default -> {
                // Polygons (a multipolygon's first ring is written; warning areas are single polygons).
                List<double[]> ring = firstRing(geojson);
                x.writeStartElement("S100", "surfaceProperty", S100);
                x.writeStartElement("S100", "Surface", S100);
                x.writeAttribute("gml", GML, "id", id);
                x.writeAttribute("srsName", "urn:ogc:def:crs:EPSG::4326");
                x.writeStartElement("gml", "patches", GML);
                x.writeStartElement("gml", "PolygonPatch", GML);
                x.writeStartElement("gml", "exterior", GML);
                x.writeStartElement("gml", "LinearRing", GML);
                element(x, "gml", GML, "posList", positions(ring.isEmpty() ? points : ring));
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
                x.writeEndElement();
            }
        }
        x.writeEndElement();
    }

    /** The first ring of a polygon's GeoJSON coordinates. */
    private static List<double[]> firstRing(String geojson) {
        int start = geojson.indexOf("[[[");
        if (start < 0) {
            return List.of();
        }
        int end = geojson.indexOf("]]", start);
        String ring = geojson.substring(start + 2, end + 1);
        List<double[]> out = new ArrayList<>();
        Matcher pair = Pattern.compile("\\[\\s*(-?[0-9.eE+-]+)\\s*,\\s*(-?[0-9.eE+-]+)\\s*\\]").matcher(ring);
        while (pair.find()) {
            out.add(new double[] {Double.parseDouble(pair.group(2)), Double.parseDouble(pair.group(1))});
        }
        return out;
    }

    private static String positions(List<double[]> points) {
        StringBuilder out = new StringBuilder();
        for (double[] p : points) {
            out.append(out.length() > 0 ? " " : "").append(String.format(Locale.ROOT, "%.7f %.7f", p[0], p[1]));
        }
        return out.toString();
    }

    private static void element(XMLStreamWriter x, String prefix, String namespace, String name, String text) throws XMLStreamException {
        if (prefix == null) {
            x.writeStartElement(name);
        } else {
            x.writeStartElement(prefix, name, namespace);
        }
        // Only characters XML allows: stored text may hold control characters from badly extracted documents.
        x.writeCharacters(text == null ? "" : text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", " "));
        x.writeEndElement();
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
}
