package com.dpl.navnotam.flight;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Flown tracks from files: GPX (track or route points), KML (gx:Track or LineString), CSV with latitude/longitude
 * columns (or a "lat,lon" Position column, as flight tracking sites export) and IGC logger files. Each point is
 * [lat, lon, altitude ft or NaN, epoch seconds or NaN].
 */
final class TrackImport {

    static final int MAX_POINTS = 50_000;

    record Track(String name, String format, List<double[]> points) {
    }

    private TrackImport() {
    }

    static Track read(String filename, byte[] bytes) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        Track track;
        if (name.endsWith(".gpx") || (text.contains("<gpx") && !name.endsWith(".kml"))) {
            track = gpx(bytes);
        } else if (name.endsWith(".kml") || text.contains("<kml")) {
            track = kml(bytes);
        } else if (name.endsWith(".igc") || text.startsWith("A") && text.contains("\nB")) {
            track = igc(text);
        } else {
            track = csv(text);
        }
        if (track.points().size() < 2) {
            throw new IllegalArgumentException("The file has fewer than two positions.");
        }
        return new Track(track.name(), track.format(), thin(track.points()));
    }

    /** At most MAX_POINTS, keeping the first and last. */
    private static List<double[]> thin(List<double[]> points) {
        if (points.size() <= MAX_POINTS) {
            return points;
        }
        List<double[]> out = new ArrayList<>(MAX_POINTS);
        double step = (points.size() - 1) / (double) (MAX_POINTS - 1);
        for (int i = 0; i < MAX_POINTS; i++) {
            out.add(points.get((int) Math.round(i * step)));
        }
        return out;
    }

    private static XMLStreamReader xml(byte[] bytes) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        // No DTDs and no external entities: the file cannot make the server read other files or the network.
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        // GPX and KML never need a DOCTYPE: a file with one is refused rather than read with it ignored.
        return new javax.xml.stream.util.StreamReaderDelegate(factory.createXMLStreamReader(new ByteArrayInputStream(bytes))) {
            @Override
            public int next() throws XMLStreamException {
                int event = super.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw new IllegalArgumentException("Track files with a DOCTYPE or entities are not accepted.");
                }
                return event;
            }
        };
    }

    // ---- GPX ----

    private static Track gpx(byte[] bytes) {
        List<double[]> track = new ArrayList<>();
        List<double[]> route = new ArrayList<>();
        String name = null;
        try {
            XMLStreamReader r = xml(bytes);
            double[] current = null;
            boolean inTrk = false;
            String element = null;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    element = r.getLocalName();
                    if (element.equals("trk") || element.equals("rte")) {
                        inTrk = true;
                    } else if (element.equals("trkpt") || element.equals("rtept")) {
                        current = new double[] {num(r.getAttributeValue(null, "lat")), num(r.getAttributeValue(null, "lon")), Double.NaN, Double.NaN};
                        (element.equals("trkpt") ? track : route).add(current);
                        if (track.size() + route.size() > MAX_POINTS * 20) {
                            throw new IllegalArgumentException("The file has too many points.");
                        }
                    }
                } else if (event == XMLStreamConstants.CHARACTERS && element != null) {
                    String value = r.getText().strip();
                    if (value.isEmpty()) {
                        continue;
                    }
                    if (current != null && element.equals("ele")) {
                        current[2] = num(value) * 3.28084;
                    } else if (current != null && element.equals("time")) {
                        current[3] = epoch(value);
                    } else if (inTrk && name == null && element.equals("name")) {
                        name = value;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String end = r.getLocalName();
                    if (end.equals("trkpt") || end.equals("rtept")) {
                        current = null;
                    }
                    element = null;
                }
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("The GPX file cannot be read: " + firstLine(e.getMessage()));
        }
        return new Track(name, "GPX", valid(track.isEmpty() ? route : track));
    }

    // ---- KML ----

    private static Track kml(byte[] bytes) {
        List<double[]> coords = new ArrayList<>();
        List<Double> whens = new ArrayList<>();
        List<double[]> line = new ArrayList<>();
        String name = null;
        try {
            XMLStreamReader r = xml(bytes);
            String element = null;
            StringBuilder text = new StringBuilder();
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    element = r.getLocalName();
                    text.setLength(0);
                } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                    if (text.length() < 50_000_000) {
                        text.append(r.getText());
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String end = r.getLocalName();
                    String value = text.toString().strip();
                    switch (end) {
                        case "coord" -> {
                            String[] f = value.split("\\s+");
                            if (f.length >= 2) {
                                coords.add(new double[] {num(f[1]), num(f[0]), f.length > 2 ? num(f[2]) * 3.28084 : Double.NaN, Double.NaN});
                            }
                        }
                        case "when" -> whens.add(epoch(value));
                        case "coordinates" -> {
                            if (line.isEmpty()) {
                                for (String tuple : value.split("\\s+")) {
                                    String[] f = tuple.split(",");
                                    if (f.length >= 2) {
                                        line.add(new double[] {num(f[1]), num(f[0]), f.length > 2 ? num(f[2]) * 3.28084 : Double.NaN, Double.NaN});
                                    }
                                }
                            }
                        }
                        case "name" -> {
                            if (name == null && !value.isEmpty()) {
                                name = value;
                            }
                        }
                        default -> {
                        }
                    }
                    if (coords.size() + line.size() > MAX_POINTS * 20) {
                        throw new IllegalArgumentException("The file has too many points.");
                    }
                    text.setLength(0);
                    element = null;
                }
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("The KML file cannot be read: " + firstLine(e.getMessage()));
        }
        if (!coords.isEmpty()) {
            if (whens.size() == coords.size()) {
                for (int i = 0; i < coords.size(); i++) {
                    coords.get(i)[3] = whens.get(i);
                }
            }
            return new Track(name, "KML", valid(coords));
        }
        return new Track(name, "KML", valid(line));
    }

    // ---- IGC ----

    private static Track igc(String text) {
        List<double[]> out = new ArrayList<>();
        LocalDate date = null;
        String name = null;
        long dayOffset = 0;
        double previousSeconds = -1;
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith("HFDTE")) {
                String digits = line.replaceAll("[^0-9]", "");
                if (digits.length() >= 6) {
                    int dd = Integer.parseInt(digits.substring(0, 2));
                    int mm = Integer.parseInt(digits.substring(2, 4));
                    int yy = Integer.parseInt(digits.substring(4, 6));
                    try {
                        date = LocalDate.of(2000 + yy, mm, dd);
                    } catch (RuntimeException ignored) {
                        date = null;
                    }
                }
            } else if (line.startsWith("HFGID") || line.startsWith("HFGTY")) {
                int colon = line.indexOf(':');
                if (colon > 0 && name == null) {
                    name = line.substring(colon + 1).strip();
                }
            } else if (line.length() >= 35 && line.charAt(0) == 'B') {
                try {
                    int h = Integer.parseInt(line.substring(1, 3));
                    int m = Integer.parseInt(line.substring(3, 5));
                    int s = Integer.parseInt(line.substring(5, 7));
                    double lat = Integer.parseInt(line.substring(7, 9)) + Integer.parseInt(line.substring(9, 14)) / 60000.0;
                    if (line.charAt(14) == 'S') {
                        lat = -lat;
                    }
                    double lon = Integer.parseInt(line.substring(15, 18)) + Integer.parseInt(line.substring(18, 23)) / 60000.0;
                    if (line.charAt(23) == 'W') {
                        lon = -lon;
                    }
                    int pressure = Integer.parseInt(line.substring(25, 30));
                    int gnss = Integer.parseInt(line.substring(30, 35));
                    double alt = (gnss != 0 ? gnss : pressure) * 3.28084;
                    double seconds = h * 3600 + m * 60 + s;
                    if (previousSeconds >= 0 && seconds < previousSeconds - 3600) {
                        dayOffset += 86400;
                    }
                    previousSeconds = seconds;
                    double epoch = date == null ? Double.NaN : date.atStartOfDay(ZoneOffset.UTC).toEpochSecond() + dayOffset + seconds;
                    out.add(new double[] {lat, lon, alt, epoch});
                } catch (NumberFormatException ignored) {
                    // A broken fix is left out.
                }
            }
            if (out.size() > MAX_POINTS * 20) {
                throw new IllegalArgumentException("The file has too many points.");
            }
        }
        return new Track(name, "IGC", valid(out));
    }

    // ---- CSV ----

    private static Track csv(String text) {
        String[] lines = text.split("\\r?\\n");
        if (lines.length < 3) {
            throw new IllegalArgumentException("The file is not GPX, KML, IGC or CSV with latitude and longitude columns.");
        }
        char sep = lines[0].contains(";") && !lines[0].contains(",") ? ';' : lines[0].contains("\t") ? '\t' : ',';
        List<String> header = split(lines[0], sep);
        int lat = -1;
        int lon = -1;
        int alt = -1;
        int time = -1;
        int position = -1;
        boolean altMetres = false;
        for (int i = 0; i < header.size(); i++) {
            String h = header.get(i).strip().toLowerCase(Locale.ROOT);
            if (lat < 0 && (h.equals("lat") || h.startsWith("latitude"))) {
                lat = i;
            } else if (lon < 0 && (h.equals("lon") || h.equals("lng") || h.equals("long") || h.startsWith("longitude"))) {
                lon = i;
            } else if (alt < 0 && (h.startsWith("alt") || h.startsWith("elev") || h.equals("ele"))) {
                alt = i;
                altMetres = h.contains("(m)") || h.endsWith("_m") || h.contains("metre") || h.contains("meter") || h.equals("ele");
            } else if (time < 0 && (h.equals("timestamp") || h.startsWith("time") || h.equals("utc") || h.startsWith("date"))) {
                time = i;
            } else if (position < 0 && h.equals("position")) {
                position = i;
            }
        }
        if ((lat < 0 || lon < 0) && position < 0) {
            throw new IllegalArgumentException("The CSV file needs latitude and longitude columns (or a Position column with \"lat,lon\").");
        }
        List<double[]> out = new ArrayList<>();
        for (int n = 1; n < lines.length; n++) {
            if (lines[n].isBlank()) {
                continue;
            }
            List<String> f = split(lines[n], sep);
            try {
                double la;
                double lo;
                if (lat >= 0 && lon >= 0 && lat < f.size() && lon < f.size()) {
                    la = num(f.get(lat));
                    lo = num(f.get(lon));
                } else if (position >= 0 && position < f.size()) {
                    String[] p = f.get(position).split(",");
                    la = num(p[0]);
                    lo = num(p[1]);
                } else {
                    continue;
                }
                double a = alt >= 0 && alt < f.size() && !f.get(alt).isBlank() ? num(f.get(alt)) * (altMetres ? 3.28084 : 1) : Double.NaN;
                double t = time >= 0 && time < f.size() ? epoch(f.get(time)) : Double.NaN;
                out.add(new double[] {la, lo, a, t});
            } catch (RuntimeException ignored) {
                // A row that does not read is left out.
            }
            if (out.size() > MAX_POINTS * 20) {
                throw new IllegalArgumentException("The file has too many points.");
            }
        }
        return new Track(null, "CSV", valid(out));
    }

    private static List<String> split(String line, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (c == sep && !quoted) {
                out.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        out.add(cell.toString());
        return out;
    }

    // ---- Shared ----

    private static List<double[]> valid(List<double[]> points) {
        List<double[]> out = new ArrayList<>(points.size());
        for (double[] p : points) {
            if (Double.isFinite(p[0]) && Double.isFinite(p[1]) && Math.abs(p[0]) <= 90 && Math.abs(p[1]) <= 180
                    && !(p[0] == 0 && p[1] == 0)) {
                if (!Double.isFinite(p[2]) || Math.abs(p[2]) > 200_000) {
                    p[2] = Double.NaN;
                }
                out.add(p);
            }
        }
        return out;
    }

    private static double num(String s) {
        if (s == null) {
            return Double.NaN;
        }
        try {
            return Double.parseDouble(s.strip());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    /** ISO date-time, or Unix seconds / milliseconds. NaN when it cannot be read. */
    static double epoch(String s) {
        String t = s == null ? "" : s.strip();
        if (t.isEmpty()) {
            return Double.NaN;
        }
        if (t.matches("\\d{9,10}(\\.\\d+)?")) {
            return Double.parseDouble(t);
        }
        if (t.matches("\\d{12,13}")) {
            return Long.parseLong(t) / 1000.0;
        }
        try {
            return Instant.parse(t).getEpochSecond();
        } catch (DateTimeParseException e) {
            try {
                return OffsetDateTime.parse(t).toEpochSecond();
            } catch (DateTimeParseException again) {
                try {
                    return Instant.parse(t.replace(' ', 'T') + (t.endsWith("Z") ? "" : "Z")).getEpochSecond();
                } catch (DateTimeParseException last) {
                    return Double.NaN;
                }
            }
        }
    }

    private static String firstLine(String message) {
        String m = message == null ? "" : message.split("\\R")[0];
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
