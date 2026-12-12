package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.date.DateTimeParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads IHO S-124 navigational warnings (GML): each NAVWARNPreamble (series, number, year, area, dates) with its
 * NAVWARNPart features (text, dates, geometry), linked by xlink:href. Namespaces and editions are not checked by
 * prefix, only by the element names, so editions 1.0 and 2.0 both read. Positions in gml:pos and gml:posList are
 * latitude then longitude, as S-100 lays them out. DTDs and external entities are refused (no XXE).
 * A warning is keyed exactly as the text parser keys the same warning, so an S-124 copy of a stored warning updates
 * it instead of adding a second.
 */
final class S124Reader {

    private S124Reader() {
    }

    static List<ParsedWarning> read(String xml, CountryResolver countries) throws Exception {
        Document doc = parse(xml);
        Map<String, Element> byId = new HashMap<>();
        collectIds(doc.getDocumentElement(), byId);
        List<ParsedWarning> out = new ArrayList<>();
        NodeList preambles = doc.getElementsByTagNameNS("*", "NAVWARNPreamble");
        for (int i = 0; i < preambles.getLength(); i++) {
            Element preamble = (Element) preambles.item(i);
            List<Element> parts = new ArrayList<>();
            for (Element ref : children(preamble, "theWarningPart")) {
                Element part = byId.get(href(ref));
                if (part != null) {
                    parts.add(part);
                }
            }
            // Parts that point back to this preamble, for files that link only that way.
            NodeList allParts = doc.getElementsByTagNameNS("*", "NAVWARNPart");
            String preambleId = id(preamble);
            for (int k = 0; k < allParts.getLength(); k++) {
                Element part = (Element) allParts.item(k);
                for (Element header : children(part, "header")) {
                    if (preambleId != null && preambleId.equals(href(header)) && !parts.contains(part)) {
                        parts.add(part);
                    }
                }
            }
            ParsedWarning w = warning(preamble, parts, countries);
            if (w != null) {
                out.add(w);
            }
        }
        return out;
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(null);
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    private static ParsedWarning warning(Element preamble, List<Element> parts, CountryResolver countries) {
        Element series = first(preamble, "messageSeriesIdentifier");
        if (series == null) {
            return null;
        }
        String seriesName = textOf(first(series, "NameOfSeries", "nameOfSeries"));
        String type = textOf(first(series, "typeOfWarning"));
        Integer number = integer(textOf(first(series, "warningNumber")));
        Integer year = integer(textOf(first(series, "year")));
        if (seriesName == null || number == null || year == null) {
            return null;
        }
        if (year < 100) {
            year += 2000;
        }
        ParsedWarning w = new ParsedWarning();
        String seriesUpper = seriesName.strip().toUpperCase(Locale.ROOT);
        String country = textOf(first(series, "country"));
        if (seriesUpper.startsWith("NAVAREA")) {
            String navarea = seriesUpper.substring("NAVAREA".length()).strip();
            w.warningType = "NAVAREA";
            w.navarea = navarea.isEmpty() ? null : navarea;
            w.identifier = "NAVAREA" + (w.navarea != null ? " " + w.navarea : "") + " " + number + "/" + year;
            w.naturalKey = "NAVAREA|" + (w.navarea != null ? w.navarea : "?") + "|" + number + "/" + year;
        } else if (seriesUpper.matches("[A-Z]{2}\\d{2}")) {
            // A NAVTEX message identifier (B1B2B3B4) without a warning number: keyed by its date, as the NAVTEX reader does.
            Instant sent = date(textOf(first(preamble, "sourceDate", "publicationTime")));
            w.warningType = "NAVTEX";
            w.series = seriesUpper.substring(0, 1);
            w.navtexIds = seriesUpper;
            w.identifier = "NAVTEX " + seriesUpper;
            w.naturalKey = "NAVTEX|" + seriesUpper + "|" + (sent != null ? sent.atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString() : year);
        } else if (seriesUpper.equals("INW")) {
            w.warningType = "NAVTEX";
            w.series = "INW";
            w.navarea = "VIII";
            w.identifier = String.format(Locale.ROOT, "INW %03d/%02d", number, year % 100);
            w.naturalKey = "NAVTEX|INW|" + number + "/" + year;
        } else {
            w.warningType = "COASTAL";
            w.series = seriesUpper;
            w.identifier = seriesUpper + " " + number + "/" + year;
            w.naturalKey = "NAVAREA|" + seriesUpper + "|" + number + "/" + year;
        }
        if (type != null && type.toLowerCase(Locale.ROOT).contains("navarea") && !"NAVAREA".equals(w.warningType)) {
            w.warningType = "NAVAREA";
        }
        w.generalArea = textOf(first(preamble, "generalArea"));
        w.place = textOf(first(preamble, "locality"));
        w.subject = textOf(first(preamble, "title"));
        w.issuedAt = date(textOf(first(preamble, "sourceDate", "publicationTime")));

        StringBuilder body = new StringBuilder();
        Instant from = null;
        Instant to = null;
        for (Element part : parts) {
            String text = textOf(first(part, "warningInformation"));
            if (text != null) {
                body.append(body.length() > 0 ? "\n" : "").append(text);
            }
            Element range = first(part, "fixedDateRange");
            if (range != null) {
                Instant start = date(textOf(first(range, "dateStart")));
                Instant end = date(textOf(first(range, "dateEnd")));
                from = start != null && (from == null || start.isBefore(from)) ? start : from;
                to = end != null && (to == null || end.isAfter(to)) ? end : to;
            }
            // A part may hold several geometries (one per area); every one is kept.
            for (Element geometry : descendants(part, "geometry")) {
                w.areas.addAll(areas(geometry));
            }
        }
        if (body.length() == 0) {
            body.append(w.subject != null ? w.subject : w.identifier);
        }
        w.body = body.toString().strip();
        w.validFrom = from != null ? from : w.issuedAt;
        w.validTo = to;
        String countryCode = country != null && country.strip().length() == 2 ? country.strip().toUpperCase(Locale.ROOT) : null;
        w.issuingCountry = countryCode != null ? countryCode : countries.issuingCountry(w.navarea, null).orElse(null);
        w.countries = countries.countries(w.issuingCountry, null, String.join(" ", w.place == null ? "" : w.place, w.body));
        Classifier.Result classified = Classifier.classify(w.subject, null, w.body);
        w.severity = classified.severity();
        w.category = classified.category();
        if (w.validFrom != null && w.validTo != null && w.validFrom.isAfter(w.validTo)) {
            w.validFrom = null;
        }
        w.contentHash = WarningParser.contentHash(w);
        return w;
    }

    /** Points, curves and surfaces in a part's geometry, each a shape of [lat, lon] vertices. */
    private static List<ParsedArea> areas(Element geometry) {
        List<ParsedArea> out = new ArrayList<>();
        for (Element node : descendants(geometry, "Point")) {
            List<double[]> p = positions(node);
            if (!p.isEmpty()) {
                out.add(new ParsedArea(null, ParsedArea.Shape.POINT, List.of(p.get(0)), null, ParsedArea.LocationSource.COORDINATES));
            }
        }
        for (String curve : new String[] {"LineStringSegment", "LineString"}) {
            for (Element node : descendants(geometry, curve)) {
                List<double[]> p = positions(node);
                if (p.size() >= 2) {
                    out.add(new ParsedArea(null, ParsedArea.Shape.LINE, p, null, ParsedArea.LocationSource.COORDINATES));
                }
            }
        }
        for (Element exterior : descendants(geometry, "exterior")) {
            List<double[]> p = positions(exterior);
            if (p.size() >= 4) {
                // The ring's closing point repeats its first; shapes here keep each corner once.
                double[] first = p.get(0);
                double[] last = p.get(p.size() - 1);
                if (first[0] == last[0] && first[1] == last[1]) {
                    p = p.subList(0, p.size() - 1);
                }
                out.add(new ParsedArea(null, ParsedArea.Shape.POLYGON, new ArrayList<>(p), null, ParsedArea.LocationSource.COORDINATES));
            }
        }
        return out;
    }

    private static List<double[]> positions(Element node) {
        List<double[]> out = new ArrayList<>();
        StringBuilder numbers = new StringBuilder();
        for (Element e : descendants(node, "posList")) {
            numbers.append(' ').append(e.getTextContent());
        }
        for (Element e : descendants(node, "pos")) {
            numbers.append(' ').append(e.getTextContent());
        }
        String[] values = numbers.toString().strip().split("\\s+");
        for (int i = 0; i + 1 < values.length; i += 2) {
            try {
                double lat = Double.parseDouble(values[i]);
                double lon = Double.parseDouble(values[i + 1]);
                if (Math.abs(lat) <= 90 && Math.abs(lon) <= 180) {
                    out.add(new double[] {lat, lon});
                }
            } catch (NumberFormatException e) {
                // Skipped.
            }
        }
        return out;
    }

    private static Instant date(String text) {
        if (text == null) {
            return null;
        }
        return DateTimeParser.parse(text.strip()).orElse(null);
    }

    private static Integer integer(String text) {
        try {
            return text == null ? null : Integer.valueOf(text.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void collectIds(Element element, Map<String, Element> byId) {
        String id = id(element);
        if (id != null) {
            byId.put(id, element);
        }
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element e) {
                collectIds(e, byId);
            }
        }
    }

    private static String id(Element element) {
        String id = element.getAttributeNS("http://www.opengis.net/gml/3.2", "id");
        if (id == null || id.isEmpty()) {
            id = element.getAttribute("gml:id");
        }
        return id == null || id.isEmpty() ? null : id;
    }

    private static String href(Element element) {
        String href = element.getAttributeNS("http://www.w3.org/1999/xlink", "href");
        if (href == null || href.isEmpty()) {
            href = element.getAttribute("xlink:href");
        }
        return href == null ? null : href.replaceFirst("^#", "");
    }

    private static List<Element> children(Element parent, String localName) {
        List<Element> out = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element e && localName.equals(e.getLocalName())) {
                out.add(e);
            }
        }
        return out;
    }

    private static List<Element> descendants(Element parent, String localName) {
        List<Element> out = new ArrayList<>();
        NodeList list = parent.getElementsByTagNameNS("*", localName);
        for (int i = 0; i < list.getLength(); i++) {
            out.add((Element) list.item(i));
        }
        return out;
    }

    private static Element first(Element parent, String... localNames) {
        if (parent == null) {
            return null;
        }
        for (String name : localNames) {
            List<Element> found = descendants(parent, name);
            if (!found.isEmpty()) {
                return found.get(0);
            }
        }
        return null;
    }

    /** The element's text with runs of white space collapsed, or null when empty. */
    private static String textOf(Element element) {
        if (element == null) {
            return null;
        }
        String text = element.getTextContent();
        if (text == null) {
            return null;
        }
        String clean = text.replaceAll("[ \\t]+", " ").replaceAll("\\s*\\n\\s*", "\n").strip();
        return clean.isEmpty() ? null : clean;
    }
}
