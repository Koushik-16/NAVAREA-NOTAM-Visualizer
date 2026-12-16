package com.dpl.navnotam.tiles;

import com.dpl.navnotam.terrain.Utm;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An ESRI shapefile read into GeoJSON: points, multipoints, lines and polygons (with their holes), and the attribute
 * table of the .dbf. Coordinates in WGS 84 longitude/latitude are kept; Web Mercator and UTM (from the .prj) are
 * converted. Z and M values are dropped, and multipatches are skipped. Everything is read from bytes in memory,
 * checked against the declared lengths, so a damaged file stops with a message rather than reading past its end.
 */
final class Shapefile {

    static final int MAX_FEATURES = 300_000;
    static final long MAX_POINTS = 8_000_000;
    private static final double EARTH = 6378137.0;
    private static final Pattern UTM = Pattern.compile("UTM[ _]ZONE[ _](\\d{1,2})([NS])", Pattern.CASE_INSENSITIVE);

    /** What was read: the GeoJSON FeatureCollection, how many features, which kinds of shape, and their extent. */
    record Result(String geoJson, int features, String shapeType, double[] bounds, List<String> fields, String note) {
    }

    private enum Crs { LONLAT, MERCATOR, UTM }

    private Shapefile() {
    }

    static Result read(byte[] shp, byte[] dbf, String prj, String cpg) throws MbtilesFile.InvalidMapException {
        try {
            return parse(shp, dbf, prj, cpg);
        } catch (java.nio.BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException e) {
            throw new MbtilesFile.InvalidMapException("The shapefile is damaged or cut short: " + e.getMessage());
        }
    }

    private static Result parse(byte[] shp, byte[] dbf, String prj, String cpg) throws MbtilesFile.InvalidMapException {
        if (shp.length < 100) {
            throw new MbtilesFile.InvalidMapException("The .shp file is too short to be a shapefile.");
        }
        ByteBuffer big = ByteBuffer.wrap(shp).order(ByteOrder.BIG_ENDIAN);
        if (big.getInt(0) != 9994) {
            throw new MbtilesFile.InvalidMapException("This is not a shapefile (.shp): its first bytes are wrong.");
        }
        ByteBuffer little = ByteBuffer.wrap(shp).order(ByteOrder.LITTLE_ENDIAN);
        int fileType = little.getInt(32);
        double[] box = {little.getDouble(36), little.getDouble(44), little.getDouble(52), little.getDouble(60)};
        Crs crs = Crs.LONLAT;
        int zone = 0;
        boolean south = false;
        String note = null;
        String p = prj == null ? "" : prj.toUpperCase(Locale.ROOT);
        Matcher utm = UTM.matcher(p);
        if (p.startsWith("PROJCS") && (p.contains("MERCATOR_AUXILIARY_SPHERE") || p.contains("PSEUDO") || p.contains("POPULAR VISUALISATION")
                || p.contains("WEB_MERCATOR") || p.contains("WEB MERCATOR"))) {
            crs = Crs.MERCATOR;
        } else if (p.startsWith("PROJCS") && utm.find()) {
            crs = Crs.UTM;
            zone = Integer.parseInt(utm.group(1));
            south = utm.group(2).equalsIgnoreCase("S");
            if (zone < 1 || zone > 60) {
                throw new MbtilesFile.InvalidMapException("The .prj gives UTM zone " + zone + ", which does not exist.");
            }
        } else if (p.startsWith("PROJCS")) {
            throw new MbtilesFile.InvalidMapException("The shapefile's projection is not WGS 84 longitude/latitude, Web Mercator or UTM. "
                    + "Save it as EPSG:4326 (QGIS: Export > Save Features As, CRS EPSG:4326).");
        } else if (p.isEmpty()) {
            if (Math.abs(box[0]) > 360 || Math.abs(box[2]) > 360 || Math.abs(box[1]) > 90.01 || Math.abs(box[3]) > 90.01) {
                throw new MbtilesFile.InvalidMapException("The shapefile has no .prj and its coordinates are not degrees. Add its .prj file.");
            }
            note = "No .prj: taken as WGS 84 longitude/latitude.";
        }

        Dbf table = dbf == null ? null : Dbf.read(dbf, charset(cpg));
        StringBuilder json = new StringBuilder((int) Math.min(64_000_000L, shp.length * 2L + 1024));
        json.append("{\"type\":\"FeatureCollection\",\"features\":[");
        int count = 0;
        long points = 0;
        int record = 0;
        double[] extent = {180, 90, -180, -90};
        int pos = 100;
        int fileLength = Math.min(shp.length, big.getInt(24) * 2);
        while (pos + 8 <= fileLength) {
            int contentLength = big.getInt(pos + 4) * 2;
            int start = pos + 8;
            if (contentLength < 4 || start + contentLength > shp.length) {
                break;
            }
            int type = little.getInt(start);
            String geometry = null;
            int shapePoints = 0;
            switch (type) {
                case 1, 11, 21 -> {
                    double[] xy = project(little.getDouble(start + 4), little.getDouble(start + 12), crs, zone, south);
                    grow(extent, xy);
                    geometry = "{\"type\":\"Point\",\"coordinates\":" + coord(xy) + "}";
                    shapePoints = 1;
                }
                case 8, 18, 28 -> {
                    int n = little.getInt(start + 36);
                    check(n, contentLength, 40 + 16L * n);
                    StringBuilder g = new StringBuilder("{\"type\":\"MultiPoint\",\"coordinates\":[");
                    for (int i = 0; i < n; i++) {
                        double[] xy = project(little.getDouble(start + 40 + 16 * i), little.getDouble(start + 48 + 16 * i), crs, zone, south);
                        grow(extent, xy);
                        g.append(i == 0 ? "" : ",").append(coord(xy));
                    }
                    geometry = g.append("]}").toString();
                    shapePoints = n;
                }
                case 3, 13, 23, 5, 15, 25 -> {
                    int parts = little.getInt(start + 36);
                    int n = little.getInt(start + 40);
                    check(parts, contentLength, 44 + 4L * parts + 16L * n);
                    List<double[][]> rings = new ArrayList<>(parts);
                    for (int r = 0; r < parts; r++) {
                        int from = little.getInt(start + 44 + 4 * r);
                        int to = r + 1 < parts ? little.getInt(start + 44 + 4 * (r + 1)) : n;
                        if (from < 0 || to > n || from >= to) {
                            continue;
                        }
                        double[][] ring = new double[to - from][];
                        for (int i = from; i < to; i++) {
                            int at = start + 44 + 4 * parts + 16 * i;
                            ring[i - from] = project(little.getDouble(at), little.getDouble(at + 8), crs, zone, south);
                            grow(extent, ring[i - from]);
                        }
                        rings.add(ring);
                    }
                    boolean polygon = type == 5 || type == 15 || type == 25;
                    geometry = polygon ? polygon(rings) : lines(rings);
                    shapePoints = n;
                }
                default -> {
                    // Null shapes and multipatches carry nothing to draw.
                }
            }
            if (geometry != null) {
                points += shapePoints;
                if (++count > MAX_FEATURES || points > MAX_POINTS) {
                    throw new MbtilesFile.InvalidMapException("The shapefile has more than " + MAX_FEATURES + " shapes or " + MAX_POINTS
                            + " points, too many to draw in a browser. Simplify it first (QGIS: Vector > Geometry Tools > Simplify).");
                }
                json.append(count == 1 ? "" : ",").append("{\"type\":\"Feature\",\"geometry\":").append(geometry).append(",\"properties\":");
                if (table != null && record < table.rows()) {
                    table.appendRow(json, record);
                } else {
                    json.append("{}");
                }
                json.append('}');
            }
            record++;
            pos = start + contentLength;
        }
        json.append("]}");
        if (count == 0) {
            throw new MbtilesFile.InvalidMapException("The shapefile holds no shapes.");
        }
        return new Result(json.toString(), count, shapeTypeName(fileType), extent, table == null ? List.of() : table.names(), note);
    }

    private static void check(int n, int contentLength, long needed) {
        if (n < 0 || needed > contentLength) {
            throw new IllegalArgumentException("a shape is longer than its record");
        }
    }

    private static String shapeTypeName(int type) {
        return switch (type) {
            case 1, 11, 21 -> "points";
            case 8, 18, 28 -> "multipoints";
            case 3, 13, 23 -> "lines";
            case 5, 15, 25 -> "polygons";
            default -> "shapes";
        };
    }

    private static double[] project(double x, double y, Crs crs, int zone, boolean south) {
        return switch (crs) {
            case LONLAT -> new double[] {x, y};
            case MERCATOR -> new double[] {Math.toDegrees(x / EARTH), Math.toDegrees(Math.atan(Math.sinh(y / EARTH)))};
            case UTM -> {
                double[] ll = Utm.inverse(x, y, zone, south);
                yield new double[] {ll[1], ll[0]};
            }
        };
    }

    private static void grow(double[] extent, double[] xy) {
        extent[0] = Math.min(extent[0], xy[0]);
        extent[1] = Math.min(extent[1], xy[1]);
        extent[2] = Math.max(extent[2], xy[0]);
        extent[3] = Math.max(extent[3], xy[1]);
    }

    private static String coord(double[] xy) {
        return "[" + number(xy[0]) + "," + number(xy[1]) + "]";
    }

    private static String number(double v) {
        if (!Double.isFinite(v)) {
            return "0";
        }
        return String.format(Locale.ROOT, "%.6f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static String ringJson(double[][] ring) {
        StringBuilder s = new StringBuilder("[");
        for (int i = 0; i < ring.length; i++) {
            s.append(i == 0 ? "" : ",").append(coord(ring[i]));
        }
        return s.append(']').toString();
    }

    private static String lines(List<double[][]> parts) {
        if (parts.size() == 1) {
            return "{\"type\":\"LineString\",\"coordinates\":" + ringJson(parts.get(0)) + "}";
        }
        StringBuilder s = new StringBuilder("{\"type\":\"MultiLineString\",\"coordinates\":[");
        for (int i = 0; i < parts.size(); i++) {
            s.append(i == 0 ? "" : ",").append(ringJson(parts.get(i)));
        }
        return s.append("]}").toString();
    }

    /**
     * Shapefile polygons are rings: outer rings clockwise, holes anticlockwise. Each hole goes with the outer ring that
     * holds it, making a MultiPolygon of polygons with their holes.
     */
    private static String polygon(List<double[][]> rings) {
        List<double[][]> outers = new ArrayList<>();
        List<List<double[][]>> holes = new ArrayList<>();
        List<double[][]> loose = new ArrayList<>();
        for (double[][] ring : rings) {
            if (ring.length < 4) {
                continue;
            }
            if (signedArea(ring) <= 0) {
                outers.add(ring);
                holes.add(new ArrayList<>());
            } else {
                loose.add(ring);
            }
        }
        for (double[][] hole : loose) {
            int owner = -1;
            for (int i = 0; i < outers.size(); i++) {
                if (inside(hole[0], outers.get(i))) {
                    owner = i;
                    break;
                }
            }
            if (owner >= 0) {
                holes.get(owner).add(hole);
            } else {
                // A ring the wrong way round with nothing around it: drawn as an outer ring of its own.
                outers.add(hole);
                holes.add(new ArrayList<>());
            }
        }
        StringBuilder s = new StringBuilder("{\"type\":\"MultiPolygon\",\"coordinates\":[");
        for (int i = 0; i < outers.size(); i++) {
            s.append(i == 0 ? "" : ",").append('[').append(ringJson(outers.get(i)));
            for (double[][] hole : holes.get(i)) {
                s.append(',').append(ringJson(hole));
            }
            s.append(']');
        }
        return s.append("]}").toString();
    }

    /** Twice the signed area: negative for a clockwise ring (x east, y north). */
    private static double signedArea(double[][] ring) {
        double sum = 0;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            sum += (ring[j][0] * ring[i][1]) - (ring[i][0] * ring[j][1]);
        }
        return sum;
    }

    private static boolean inside(double[] p, double[][] ring) {
        boolean in = false;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            if ((ring[i][1] > p[1]) != (ring[j][1] > p[1])
                    && p[0] < (ring[j][0] - ring[i][0]) * (p[1] - ring[i][1]) / (ring[j][1] - ring[i][1]) + ring[i][0]) {
                in = !in;
            }
        }
        return in;
    }

    private static Charset charset(String cpg) {
        if (cpg != null) {
            String name = cpg.strip();
            if (name.matches("\\d{3,5}")) {
                name = "windows-" + name;
            }
            try {
                return Charset.forName(name);
            } catch (RuntimeException e) {
                // Unknown code page: guessed below.
            }
        }
        return null;
    }

    /** The attribute table: dBASE III records of fixed-width text fields. */
    private static final class Dbf {
        private final byte[] data;
        private final int records;
        private final int headerLength;
        private final int recordLength;
        private final List<String> names = new ArrayList<>();
        private final List<Character> types = new ArrayList<>();
        private final List<int[]> fields = new ArrayList<>();
        private final Charset charset;

        private Dbf(byte[] data, Charset charset) {
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            this.data = data;
            this.records = Math.max(0, b.getInt(4));
            this.headerLength = b.getShort(8) & 0xffff;
            this.recordLength = b.getShort(10) & 0xffff;
            int offset = 1;
            for (int at = 32; at + 32 <= headerLength && data[at] != 0x0D; at += 32) {
                int end = at;
                while (end < at + 11 && data[end] != 0) {
                    end++;
                }
                String name = new String(data, at, end - at, StandardCharsets.ISO_8859_1).trim();
                int length = data[at + 16] & 0xff;
                names.add(name.isEmpty() ? "field" + (names.size() + 1) : name);
                types.add((char) data[at + 11]);
                fields.add(new int[] {offset, length});
                offset += length;
            }
            this.charset = charset != null ? charset : guess(data, headerLength);
        }

        static Dbf read(byte[] data, Charset charset) {
            return data.length < 32 ? null : new Dbf(data, charset);
        }

        /** UTF-8 when every byte of the records reads as UTF-8; otherwise Windows-1252, the usual for older files. */
        private static Charset guess(byte[] data, int headerLength) {
            try {
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(data, headerLength, Math.max(0, Math.min(data.length - headerLength, 4_000_000))));
                return StandardCharsets.UTF_8;
            } catch (CharacterCodingException | IllegalArgumentException e) {
                return Charset.forName("windows-1252");
            }
        }

        int rows() {
            return records;
        }

        List<String> names() {
            return names;
        }

        void appendRow(StringBuilder json, int row) {
            int start = headerLength + row * recordLength;
            json.append('{');
            if (start + recordLength > data.length || data[start] == '*') {
                json.append('}');
                return;
            }
            for (int i = 0; i < fields.size(); i++) {
                int[] f = fields.get(i);
                int from = start + f[0];
                int length = Math.min(f[1], data.length - from);
                String text = length <= 0 ? "" : new String(data, from, length, charset).trim();
                json.append(i == 0 ? "" : ",");
                string(json, names.get(i));
                json.append(':');
                char type = types.get(i);
                if ((type == 'N' || type == 'F') && text.matches("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?")) {
                    json.append(text);
                } else if (type == 'L') {
                    json.append("TtYy".indexOf(text.isEmpty() ? '?' : text.charAt(0)) >= 0 ? "true" : "FfNn".indexOf(text.isEmpty() ? '?' : text.charAt(0)) >= 0 ? "false" : "null");
                } else if (text.isEmpty()) {
                    json.append("null");
                } else {
                    string(json, text);
                }
            }
            json.append('}');
        }
    }

    /** A JSON string, escaped so that no attribute text can break out of it. */
    static void string(StringBuilder json, String text) {
        json.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (c < 0x20 || c == ' ' || c == ' ' || c == '<' || c == '>') {
                        json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        json.append('"');
    }
}
