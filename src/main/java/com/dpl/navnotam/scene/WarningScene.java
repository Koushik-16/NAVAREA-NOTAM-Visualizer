package com.dpl.navnotam.scene;

import com.dpl.navnotam.terrain.TerrainService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The warnings as ready-made 3D shapes: areas cut into triangles that lie on the land, airspace as solids between its
 * lower and upper limits, outlines and places. The browser only hands them to the graphics card; all the cutting and
 * the looking up of heights is done here, once for everyone.
 *
 * The file: "NVS1", the length of a JSON description, the description padded to 4 bytes, then the numbers it refers
 * to: positions (32-bit lon and lat in 1e-7 degrees, height in decimetres above sea level) and triangle corners.
 * One warning shape in "shapes" is { id, name, severity, solid, fill: [first position, positions, first corner, corners],
 * lines: [[first position, positions], ...], at: position }, where every part is optional. Triangle corners count from
 * the shape's own first position.
 */
@Component
public class WarningScene {

    private static final double FT = 0.3048;
    private static final double MAX_VOLUME_M = 20_000;
    /** Shapes float this far over the ground, so they are not cut by small bumps between their corners. */
    private static final int LIFT_M = 25;
    private static final int MAX_TRIANGLES = 3000;
    private static final List<String> SEVERITIES = List.of("INFO", "LOW", "MEDIUM", "HIGH", "CRITICAL");

    private static final Pattern FLIGHT_LEVEL = Pattern.compile("^FL ?(\\d{1,3})\\b");
    private static final Pattern HEIGHT = Pattern.compile("^(\\d+(?:\\.\\d+)?) ?(FT|F|M|METRES|METERS|KM)?\\b");

    private final TerrainService terrain;
    private final JsonMapper json;

    public WarningScene(TerrainService terrain, JsonMapper json) {
        this.terrain = terrain;
        this.json = json;
    }

    /** Positions and triangle corners as they are put together. */
    private static final class Numbers {
        int[] positions = new int[30_000];
        int[] corners = new int[60_000];
        int p;
        int c;

        int position(double lon, double lat, double height) {
            if (p + 3 > positions.length) {
                positions = Arrays.copyOf(positions, positions.length * 2);
            }
            positions[p++] = (int) Math.round(wrap(lon) * 1e7);
            positions[p++] = (int) Math.round(lat * 1e7);
            positions[p++] = (int) Math.round(height * 10);
            return p / 3 - 1;
        }

        void corner(int index) {
            if (c == corners.length) {
                corners = Arrays.copyOf(corners, corners.length * 2);
            }
            corners[c++] = index;
        }

        int count() {
            return p / 3;
        }
    }

    private static double wrap(double lon) {
        return lon > 180 ? lon - 360 : lon < -180 ? lon + 360 : lon;
    }

    /** geoJson: the same collection the 2D chart draws. volumes: NOTAM airspace as solids. */
    public byte[] build(String geoJson, boolean volumes) {
        Numbers out = new Numbers();
        List<Map<String, Object>> shapes = new ArrayList<>();
        List<JsonNode> order = new ArrayList<>();
        json.readTree(geoJson).path("features").forEach(order::add);
        // Least severe first, so the most serious are drawn last, on top.
        order.sort(Comparator.comparingInt(f -> SEVERITIES.indexOf(f.path("properties").path("severity").asString(""))));
        for (JsonNode feature : order) {
            JsonNode p = feature.path("properties");
            JsonNode g = feature.path("geometry");
            Double lower = metres(p.path("lowerLimit").asString(""));
            Double upper = metres(p.path("upperLimit").asString(""));
            double floor = lower == null ? 0 : lower;
            Double top = volumes && "NOTAM".equals(p.path("type").asString("")) && upper != null && upper > floor ? Math.min(upper, MAX_VOLUME_M) : null;
            JsonNode c = g.path("coordinates");
            switch (g.path("type").asString("")) {
                case "Polygon" -> shapes.add(area(out, p, c, floor, top));
                case "MultiPolygon" -> c.forEach(part -> shapes.add(area(out, p, part, floor, top)));
                case "LineString" -> shapes.add(line(out, p, c));
                case "MultiLineString" -> c.forEach(part -> shapes.add(line(out, p, part)));
                case "Point" -> shapes.add(place(out, p, c));
                case "MultiPoint" -> c.forEach(part -> shapes.add(place(out, p, part)));
                default -> { }
            }
        }
        byte[] head = json.writeValueAsBytes(Map.of("shapes", shapes, "positions", out.count(), "corners", out.c));
        int padded = (head.length + 3) / 4 * 4;
        ByteBuffer file = ByteBuffer.allocate(8 + padded + 4 * (out.p + out.c)).order(ByteOrder.LITTLE_ENDIAN);
        file.put("NVS1".getBytes(StandardCharsets.US_ASCII)).putInt(padded).put(head);
        for (int i = head.length; i < padded; i++) {
            file.put((byte) ' ');
        }
        file.asIntBuffer().put(out.positions, 0, out.p).put(out.corners, 0, out.c);
        return file.array();
    }

    private static Map<String, Object> described(JsonNode p) {
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("id", p.path("warningId").asLong());
        shape.put("name", p.path("identifier").asString(""));
        shape.put("severity", p.path("severity").asString("INFO"));
        return shape;
    }

    /** top: the upper limit of a solid, or null for an area lying on the ground. */
    private Map<String, Object> area(Numbers out, JsonNode p, JsonNode rings, double floor, Double top) {
        List<double[][]> points = new ArrayList<>();
        rings.forEach(ring -> points.add(coordinates(ring)));
        Map<String, Object> shape = described(p);
        if (points.isEmpty() || points.get(0).length < 3) {
            return shape;
        }
        double step = Math.max(0.02, Math.min(0.5, size(points.get(0)) / 14));
        Mesh.Triangles mesh = Mesh.of(points, step, MAX_TRIANGLES);
        int first = out.count();
        int firstCorner = out.c;
        List<int[]> lines = new ArrayList<>();
        if (top != null) {
            shape.put("solid", true);
            cap(out, mesh, first, top, true);
            cap(out, mesh, first, floor, false);
            for (double[][] ring : points) {
                double[][] side = Mesh.dense(ring, step);
                int start = out.count() - first;
                for (double[] q : side) {
                    out.position(q[0], q[1], floor);
                    out.position(q[0], q[1], top);
                }
                for (int i = 0; i + 1 < side.length; i++) {
                    int a = start + i * 2;
                    for (int corner : new int[] {a, a + 2, a + 1, a + 1, a + 2, a + 3}) {
                        out.corner(corner);
                    }
                }
            }
            shape.put("fill", new int[] {first, out.count() - first, firstCorner, out.c - firstCorner});
            for (double[][] ring : points) {
                double[][] side = Mesh.dense(ring, step);
                lines.add(level(out, side, top));
                lines.add(level(out, side, floor));
                // Upright edges at the corners, when there are few enough to tell apart.
                if (ring.length <= 14) {
                    for (int i = 0; i + 1 < ring.length; i++) {
                        int at = out.position(ring[i][0], ring[i][1], floor);
                        out.position(ring[i][0], ring[i][1], top);
                        lines.add(new int[] {at, 2});
                    }
                }
            }
        } else {
            double[] xy = mesh.points();
            for (int i = 0; i < xy.length; i += 2) {
                out.position(xy[i], xy[i + 1], ground(xy[i], xy[i + 1]));
            }
            for (int corner : mesh.corners()) {
                out.corner(corner);
            }
            shape.put("fill", new int[] {first, out.count() - first, firstCorner, out.c - firstCorner});
            for (double[][] ring : points) {
                lines.add(onGround(out, Mesh.dense(ring, step)));
            }
        }
        shape.put("lines", lines);
        return shape;
    }

    /** One flat end of a solid, facing up or down. */
    private static void cap(Numbers out, Mesh.Triangles mesh, int first, double height, boolean up) {
        int offset = out.count() - first;
        for (int i = 0; i < mesh.points().length; i += 2) {
            out.position(mesh.points()[i], mesh.points()[i + 1], height);
        }
        int[] c = mesh.corners();
        for (int i = 0; i < c.length; i += 3) {
            out.corner(offset + c[i]);
            out.corner(offset + (up ? c[i + 1] : c[i + 2]));
            out.corner(offset + (up ? c[i + 2] : c[i + 1]));
        }
    }

    private Map<String, Object> line(Numbers out, JsonNode p, JsonNode coordinates) {
        Map<String, Object> shape = described(p);
        double[][] points = coordinates(coordinates);
        if (points.length >= 2) {
            shape.put("lines", List.of(onGround(out, Mesh.dense(points, Math.max(0.02, Math.min(0.5, size(points) / 40))))));
        }
        return shape;
    }

    private Map<String, Object> place(Numbers out, JsonNode p, JsonNode c) {
        Map<String, Object> shape = described(p);
        double lon = c.path(0).asDouble();
        double lat = c.path(1).asDouble();
        shape.put("at", out.position(lon, lat, ground(lon, lat)));
        return shape;
    }

    private int[] onGround(Numbers out, double[][] line) {
        int first = out.count();
        for (double[] q : line) {
            out.position(q[0], q[1], ground(q[0], q[1]));
        }
        return new int[] {first, line.length};
    }

    private static int[] level(Numbers out, double[][] line, double height) {
        int first = out.count();
        for (double[] q : line) {
            out.position(q[0], q[1], height);
        }
        return new int[] {first, line.length};
    }

    private double ground(double lon, double lat) {
        return Math.max(0, terrain.height(Math.max(-90, Math.min(90, lat)), wrap(lon))) + LIFT_M;
    }

    private static double[][] coordinates(JsonNode ring) {
        double[][] out = new double[ring.size()][];
        for (int i = 0; i < out.length; i++) {
            out[i] = new double[] {ring.get(i).path(0).asDouble(), ring.get(i).path(1).asDouble()};
        }
        return out;
    }

    /** The longer side of the box around some points, in degrees of latitude. */
    private static double size(double[][] points) {
        double west = 1e9;
        double east = -1e9;
        double south = 1e9;
        double north = -1e9;
        for (double[] p : points) {
            west = Math.min(west, p[0]);
            east = Math.max(east, p[0]);
            south = Math.min(south, p[1]);
            north = Math.max(north, p[1]);
        }
        return Math.max((east - west) * Math.cos(Math.toRadians((south + north) / 2)), north - south);
    }

    /** Metres above mean sea level from a NOTAM limit such as SFC, FL245, 5000FT AMSL, 1500M or UNL; null if unreadable. */
    static Double metres(String text) {
        String t = text == null ? "" : text.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
        if (t.isEmpty()) {
            return null;
        }
        if (t.matches("^(SFC|GND|SURFACE|MSL|0)\\b.*")) {
            return 0.0;
        }
        if (t.matches("^(UNL|UNLTD|UNLIMITED)\\b.*")) {
            return MAX_VOLUME_M;
        }
        Matcher level = FLIGHT_LEVEL.matcher(t);
        if (level.find()) {
            return Integer.parseInt(level.group(1)) * 100 * FT;
        }
        Matcher height = HEIGHT.matcher(t);
        if (!height.find()) {
            return null;
        }
        double n = Double.parseDouble(height.group(1));
        String unit = height.group(2) == null ? "FT" : height.group(2);
        return "KM".equals(unit) ? n * 1000 : unit.startsWith("M") ? n : n * FT;
    }
}
