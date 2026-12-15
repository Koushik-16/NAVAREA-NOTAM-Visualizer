package com.dpl.navnotam.lanes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * The world's sea lanes, for planning a voyage and checking it.
 *
 * <ul>
 * <li>The lane network: Eurostat SeaRoute "marnet" (EUPL-1.2), lines between ports and through straits and canals.</li>
 * <li>IMO routeing measures as mapped in OpenStreetMap (ODbL): traffic separation lanes (drawn in the direction of
 * traffic), separation zones and lines, roundabouts, precautionary areas, inshore traffic zones, deep-water and
 * recommended routes.</li>
 * </ul>
 *
 * <p>Routing joins the two: each separation lane is added as a one-way lane in its direction of traffic, cheaper than
 * open water, and network lines that cross a separation zone or line, or run against a lane, cost more. The shortest
 * way then enters a scheme in its proper lane, as COLREG Rule 10 asks. {@link #check} looks at any route, made by
 * hand or not, for what Rule 10 forbids or advises against.
 */
@Component
public class SeaLanes {

    private static final Logger log = LoggerFactory.getLogger(SeaLanes.class);

    /** A lane in its own direction costs this share of its length: ships keep to schemes. */
    static final double LANE_FACTOR = 0.8;
    /** Open-water lines that cross a separation zone or line cost this many times their length. */
    static final double ZONE_FACTOR = 6;
    /** Open-water lines that run against a nearby lane cost this many times their length. */
    static final double AGAINST_FACTOR = 8;
    /** A lane centre line counts as "nearby" within this distance, NM (lanes are usually 2 to 5 NM wide). */
    static final double LANE_HALF_WIDTH_NM = 1.5;
    /** Joining or leaving a lane other than at its ends costs this much extra, NM. */
    static final double SIDE_JOIN_PENALTY_NM = 15;
    /** Lane ends are joined to network points this close, NM. */
    static final double LANE_LINK_NM = 25;
    /** Lane pieces whose end and start are this close, going the same way, are joined into one lane. */
    static final double LANE_CHAIN_NM = 12;
    /** Within this distance of its start or end, a voyage may use an inshore traffic zone (Rule 10(d)), and its crossings into or out of a scheme are information. */
    static final double ZONE_PORT_NM = 20;
    /** A start or end is joined to the network points this close, NM. */
    static final double START_LINK_NM = 300;

    public static final List<String> PASSAGES = List.of("suez", "panama", "malacca", "babelmandeb", "gibraltar", "dover",
            "kiel", "corinth", "bering", "magellan", "northwest", "northeast");

    /** An IMO routeing measure: points are [lat, lon]; closed for an area. */
    public record Feature(int id, String type, String name, boolean closed, double[][] points, double south, double north,
                          double west, double east) {

        boolean isLane() {
            return type.equals("separation_lane");
        }

        boolean isZoneOrLine() {
            return type.equals("separation_zone") || type.equals("separation_line") || type.equals("separation_roundabout")
                    && closed;
        }
    }

    /** One point of a finding about a route. */
    public record Finding(String kind, String severity, String rule, String title, String detail, String name, double lat,
                          double lon, double alongNm) {
    }

    /** A planned voyage along the lanes. */
    public record Plan(List<double[]> points, double lengthNm, List<String> passages, List<String> schemes,
                       List<Integer> fixed) {
    }

    // ---- The graph ----

    private double[] nodeLat = new double[0];
    private double[] nodeLon = new double[0];
    private int nodeCount;
    private final Map<Long, Integer> nodeIndex = new HashMap<>();
    private int[][] adjacency = new int[0][];
    private final List<int[]> adjacencyBuild = new ArrayList<>();

    // Edges: from, to, geometry (lat, lon pairs), length, cost factor, passage, whether part of a scheme lane.
    private final List<Edge> edges = new ArrayList<>();
    private int marnetNodeCount;

    private record Edge(int from, int to, double[] geometry, double lengthNm, double factor, double extraNm, String passage,
                        int laneFeature) {
    }

    private final Map<Integer, int[]> nodeCells = new HashMap<>();
    /** Network points on a named passage (canal or strait), so lanes there count as that passage too. */
    private final Map<Integer, String> nodePassage = new HashMap<>();
    private final Map<Integer, String> lanePassage = new HashMap<>();
    private final List<Feature> features = new ArrayList<>();
    private final Map<Integer, int[]> featureCells = new HashMap<>();
    private final Map<String, Integer> featureTypes = new LinkedHashMap<>();
    private boolean loaded;

    public SeaLanes() {
        long start = System.nanoTime();
        try {
            loadFeatures();
            loadNetwork();
            addLanes();
            freeze();
            loaded = nodeCount > 0;
            log.info("Sea lanes: {} network points, {} lines, {} IMO routeing measures {} ({} ms)", marnetNodeCount, edges.size(),
                    features.size(), featureTypes, (System.nanoTime() - start) / 1_000_000);
        } catch (IOException e) {
            log.warn("Sea lanes not available: {}", e.getMessage());
        }
    }

    public boolean available() {
        return loaded;
    }

    public int featureCount() {
        return features.size();
    }

    private static BufferedReader open(String name) throws IOException {
        ClassPathResource resource = new ClassPathResource("data/" + name);
        if (!resource.exists()) {
            throw new IOException("data/" + name + " is missing (scripts/get-route-data.py makes it)");
        }
        return new BufferedReader(new InputStreamReader(new GZIPInputStream(resource.getInputStream()), StandardCharsets.UTF_8));
    }

    private static double[][] parsePoints(String text) {
        String[] parts = text.trim().split(" ");
        double[][] points = new double[parts.length][];
        double previous = Double.NaN;
        for (int i = 0; i < parts.length; i++) {
            int comma = parts[i].indexOf(',');
            double lon = Double.parseDouble(parts[i].substring(0, comma));
            double lat = Double.parseDouble(parts[i].substring(comma + 1));
            // Longitudes continue across the antimeridian within one line.
            if (!Double.isNaN(previous)) {
                lon = SeaGeo.unwrap(lon, previous);
            }
            previous = lon;
            points[i] = new double[] {lat, lon};
        }
        return points;
    }

    private void loadFeatures() throws IOException {
        ClassPathResource resource = new ClassPathResource("data/tss.tsv.gz");
        if (!resource.exists()) {
            log.warn("No IMO routeing measures (data/tss.tsv.gz): sea lanes route without traffic separation schemes.");
            return;
        }
        try (BufferedReader reader = open("tss.tsv.gz")) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] f = line.split("\t", 4);
                if (f.length < 4) {
                    continue;
                }
                double[][] points = parsePoints(f[3]);
                if (points.length < 2) {
                    continue;
                }
                double south = 90;
                double north = -90;
                double west = 1e9;
                double east = -1e9;
                for (double[] p : points) {
                    south = Math.min(south, p[0]);
                    north = Math.max(north, p[0]);
                    west = Math.min(west, p[1]);
                    east = Math.max(east, p[1]);
                }
                Feature feature = new Feature(features.size(), f[0], f[1].isBlank() ? null : f[1], f[2].equals("1"), points, south,
                        north, west, east);
                features.add(feature);
                featureTypes.merge(feature.type(), 1, Integer::sum);
                for (int cell : cellsOf(south, north, west, east, 0.05)) {
                    featureCells.merge(cell, new int[] {feature.id()}, SeaLanes::append);
                }
            }
        }
    }

    private void loadNetwork() throws IOException {
        try (BufferedReader reader = open("marnet.tsv.gz")) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                String passage = line.substring(0, tab);
                double[][] points = parsePoints(line.substring(tab + 1));
                if (points.length < 2) {
                    continue;
                }
                int a = node(points[0][0], SeaGeo.normalized(points[0][1]));
                int b = node(points[points.length - 1][0], SeaGeo.normalized(points[points.length - 1][1]));
                if (a == b) {
                    continue;
                }
                double length = 0;
                double[] geometry = new double[points.length * 2];
                for (int i = 0; i < points.length; i++) {
                    geometry[2 * i] = points[i][0];
                    geometry[2 * i + 1] = points[i][1];
                    if (i > 0) {
                        length += SeaGeo.distanceNm(points[i - 1][0], points[i - 1][1], points[i][0], points[i][1]);
                    }
                }
                double[] factor = openWaterFactors(points);
                String pass = passage.isEmpty() ? null : passage;
                if (pass != null) {
                    nodePassage.put(a, pass);
                    nodePassage.put(b, pass);
                }
                addEdge(new Edge(a, b, geometry, length, factor[0], 0, pass, -1));
                addEdge(new Edge(b, a, reversed(geometry), length, factor[1], 0, pass, -1));
            }
        }
        // Points on the antimeridian are one place on both sides.
        Map<Long, Integer> byLat = new HashMap<>();
        for (int i = 0; i < nodeCount; i++) {
            if (Math.abs(Math.abs(nodeLon[i]) - 180) < 1e-6) {
                long key = Math.round(nodeLat[i] * 1e5);
                Integer other = byLat.putIfAbsent(key, i);
                if (other != null && Math.signum(nodeLon[other]) != Math.signum(nodeLon[i])) {
                    addEdge(new Edge(i, other, new double[] {nodeLat[i], nodeLon[i], nodeLat[other], nodeLon[i]}, 0, 1, 0, null, -1));
                    addEdge(new Edge(other, i, new double[] {nodeLat[other], nodeLon[other], nodeLat[i], nodeLon[other]}, 0, 1, 0, null, -1));
                }
            }
        }
        marnetNodeCount = nodeCount;
    }

    /** Cost factors for a network line, {as stored, reversed}: running against a lane depends on the direction. */
    private double[] openWaterFactors(double[][] points) {
        if (features.isEmpty()) {
            return new double[] {1, 1};
        }
        double crossFactor = crossesZoneOrLine(points) ? ZONE_FACTOR : 1;
        double forward = crossFactor;
        double backward = crossFactor;
        for (int i = 1; i < points.length; i++) {
            boolean[] against = againstLanes(points[i - 1], points[i]);
            if (against[0]) {
                forward = Math.max(forward, AGAINST_FACTOR);
            }
            if (against[1]) {
                backward = Math.max(backward, AGAINST_FACTOR);
            }
        }
        return new double[] {forward, backward};
    }

    /**
     * Whether a straight piece of water a to b runs inside a separation lane against its traffic {sailed a to b, sailed
     * b to a}. Checked every half mile, as the Rule 10 check does, so that a long line partly inside a lane is caught.
     */
    private boolean[] againstLanes(double[] a, double[] b) {
        boolean[] out = new boolean[2];
        double bLon = SeaGeo.unwrap(b[1], a[1]);
        double margin = LANE_HALF_WIDTH_NM / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(Math.max(Math.abs(a[0]), Math.abs(b[0])))));
        boolean anyLane = false;
        for (Feature f : featuresNear(Math.min(a[0], b[0]), Math.max(a[0], b[0]), Math.min(a[1], bLon), Math.max(a[1], bLon), margin)) {
            if (f.isLane()) {
                anyLane = true;
                break;
            }
        }
        if (!anyLane) {
            return out;
        }
        double course = SeaGeo.bearing(a[0], a[1], b[0], b[1]);
        double length = SeaGeo.distanceNm(a[0], a[1], b[0], b[1]);
        int steps = (int) Math.min(400, Math.max(1, Math.ceil(length / 0.5)));
        for (int s = 0; s <= steps && !(out[0] && out[1]); s++) {
            double t = (double) s / steps;
            Double laneCourse = nearbyLaneCourse(a[0] + t * (b[0] - a[0]), SeaGeo.normalized(a[1] + t * (bLon - a[1])));
            if (laneCourse != null) {
                double diff = SeaGeo.angleBetween(course, laneCourse);
                if (diff > 120) {
                    out[0] = true;
                } else if (diff < 60) {
                    out[1] = true;
                }
            }
        }
        return out;
    }

    private boolean crossesZoneOrLine(double[][] points) {
        for (int i = 1; i < points.length; i++) {
            double[] a = points[i - 1];
            double[] b = points[i];
            for (Feature f : featuresNear(Math.min(a[0], b[0]), Math.max(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[1], b[1]), 0.02)) {
                if (!f.isZoneOrLine()) {
                    continue;
                }
                SeaGeo.Plane plane = SeaGeo.Plane.at(a[0], a[1]);
                if (segmentMeetsFeature(plane, a, b, f) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The course of a separation lane within LANE_HALF_WIDTH_NM of a point, or null. */
    private Double nearbyLaneCourse(double lat, double lon) {
        double margin = LANE_HALF_WIDTH_NM / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(lat)));
        SeaGeo.Plane plane = SeaGeo.Plane.at(lat, lon);
        double best = LANE_HALF_WIDTH_NM;
        Double course = null;
        for (Feature f : featuresNear(lat, lat, lon, lon, margin)) {
            if (!f.isLane()) {
                continue;
            }
            double[][] p = f.points();
            for (int i = 1; i < p.length; i++) {
                double d = SeaGeo.pointSegment(0, 0, plane.x(p[i - 1][1]), plane.y(p[i - 1][0]), plane.x(p[i][1]), plane.y(p[i][0]));
                if (d < best) {
                    best = d;
                    course = SeaGeo.bearing(p[i - 1][0], p[i - 1][1], p[i][0], p[i][1]);
                }
            }
        }
        return course;
    }

    /** Separation lanes become one-way lines, joined to the network at their ends and, at a cost, along their sides. */
    private void addLanes() {
        Map<Integer, int[]> ends = new HashMap<>();
        for (Feature f : features) {
            if (!f.isLane() || f.closed()) {
                continue;
            }
            double[][] p = f.points();
            int[] ids = new int[p.length];
            for (int i = 0; i < p.length; i++) {
                ids[i] = newNode(p[i][0], SeaGeo.normalized(p[i][1]));
            }
            ends.put(f.id(), new int[] {ids[0], ids[p.length - 1]});
            // A lane in a canal or strait is part of that passage, so avoiding the passage avoids its lanes too.
            Map<String, Integer> votes = new HashMap<>();
            for (double[] point : p) {
                for (int n : nearestNodes(point[0], point[1], 1, LANE_LINK_NM, marnetNodeCount)) {
                    String pass = nodePassage.get(n);
                    if (pass != null) {
                        votes.merge(pass, 1, Integer::sum);
                    }
                }
            }
            String pass = votes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
            if (pass != null) {
                lanePassage.put(f.id(), pass);
            }
            for (int i = 1; i < p.length; i++) {
                double length = SeaGeo.distanceNm(p[i - 1][0], p[i - 1][1], p[i][0], p[i][1]);
                addEdge(new Edge(ids[i - 1], ids[i], new double[] {p[i - 1][0], p[i - 1][1], p[i][0], p[i][1]}, length, LANE_FACTOR, 0, pass,
                        f.id()));
            }
            // Links to the network cost like open water: dearer across a separation zone or against the other lane.
            for (int i = 0; i < p.length; i++) {
                double extra = i == 0 || i == p.length - 1 ? 0 : SIDE_JOIN_PENALTY_NM;
                for (int n : nearestNodes(p[i][0], p[i][1], 4, LANE_LINK_NM, marnetNodeCount)) {
                    double length = SeaGeo.distanceNm(nodeLat[n], nodeLon[n], p[i][0], p[i][1]);
                    double[][] link = {{nodeLat[n], SeaGeo.unwrap(nodeLon[n], p[i][1])}, {p[i][0], p[i][1]}};
                    double[] factor = openWaterFactors(link);
                    if (i < p.length - 1) {
                        addEdge(new Edge(n, ids[i], new double[] {nodeLat[n], nodeLon[n], p[i][0], p[i][1]}, length, factor[0], extra, pass, -1));
                    }
                    if (i > 0) {
                        addEdge(new Edge(ids[i], n, new double[] {p[i][0], p[i][1], nodeLat[n], nodeLon[n]}, length, factor[1], extra, pass, -1));
                    }
                }
            }
        }
        chainLanes(ends);
    }

    /**
     * A scheme is often mapped as several lane pieces one after another. The end of a piece is linked straight to the
     * start of the next piece going the same way, so a route stays in its lane instead of leaving it between pieces.
     */
    private void chainLanes(Map<Integer, int[]> ends) {
        for (Map.Entry<Integer, int[]> entry : ends.entrySet()) {
            Feature f = features.get(entry.getKey());
            double[][] p = f.points();
            double[] end = p[p.length - 1];
            double endCourse = SeaGeo.bearing(p[p.length - 2][0], p[p.length - 2][1], end[0], end[1]);
            double margin = LANE_CHAIN_NM / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(end[0])));
            for (Feature g : featuresNear(end[0], end[0], end[1], end[1], margin)) {
                int[] gEnds = ends.get(g.id());
                if (g.id() == f.id() || gEnds == null) {
                    continue;
                }
                double[][] q = g.points();
                double[] start = {q[0][0], SeaGeo.unwrap(q[0][1], end[1])};
                double gap = SeaGeo.distanceNm(end[0], end[1], start[0], start[1]);
                double startCourse = SeaGeo.bearing(q[0][0], q[0][1], q[1][0], q[1][1]);
                if (gap > LANE_CHAIN_NM || SeaGeo.angleBetween(endCourse, startCourse) > 45) {
                    continue;
                }
                // The gap is crossed forwards, not back or sideways across the scheme.
                if (gap > 0.05 && SeaGeo.angleBetween(SeaGeo.bearing(end[0], end[1], start[0], start[1]), endCourse) > 60) {
                    continue;
                }
                double factor = Math.max(LANE_FACTOR, openWaterFactors(new double[][] {end, start})[0] * LANE_FACTOR);
                String pass = lanePassage.getOrDefault(f.id(), lanePassage.get(g.id()));
                addEdge(new Edge(entry.getValue()[1], gEnds[0], new double[] {end[0], end[1], q[0][0], q[0][1]}, gap, factor, 0, pass, -1));
            }
        }
    }

    private int node(double lat, double lon) {
        long key = Math.round(lat * 1e5) * 100_000_000L + Math.round(lon * 1e5);
        Integer existing = nodeIndex.get(key);
        if (existing != null) {
            return existing;
        }
        int id = newNode(lat, lon);
        nodeIndex.put(key, id);
        return id;
    }

    private int newNode(double lat, double lon) {
        if (nodeCount == nodeLat.length) {
            nodeLat = Arrays.copyOf(nodeLat, Math.max(1024, nodeCount * 2));
            nodeLon = Arrays.copyOf(nodeLon, Math.max(1024, nodeCount * 2));
        }
        nodeLat[nodeCount] = lat;
        nodeLon[nodeCount] = lon;
        adjacencyBuild.add(new int[0]);
        nodeCells.merge(cell(lat, lon), new int[] {nodeCount}, SeaLanes::append);
        return nodeCount++;
    }

    private void addEdge(Edge e) {
        int id = edges.size();
        edges.add(e);
        adjacencyBuild.set(e.from(), append(adjacencyBuild.get(e.from()), new int[] {id}));
    }

    private void freeze() {
        adjacency = adjacencyBuild.toArray(new int[0][]);
        adjacencyBuild.clear();
    }

    private static int[] append(int[] a, int[] b) {
        int[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static double[] reversed(double[] geometry) {
        double[] out = new double[geometry.length];
        int n = geometry.length / 2;
        for (int i = 0; i < n; i++) {
            out[2 * i] = geometry[2 * (n - 1 - i)];
            out[2 * i + 1] = geometry[2 * (n - 1 - i) + 1];
        }
        return out;
    }

    // ---- Spatial index: 1 degree cells ----

    private static int cell(double lat, double lon) {
        int y = (int) Math.floor(Math.max(-90, Math.min(89.999, lat))) + 90;
        int x = (int) Math.floor(SeaGeo.normalized(lon)) + 180;
        return y * 360 + Math.min(359, x);
    }

    private static int[] cellsOf(double south, double north, double west, double east, double margin) {
        List<Integer> out = new ArrayList<>();
        int y0 = (int) Math.floor(Math.max(-90, south - margin));
        int y1 = (int) Math.floor(Math.min(89.999, north + margin));
        double width = east - west + 2 * margin;
        int x0 = (int) Math.floor(west - margin);
        int x1 = width >= 360 ? x0 + 359 : (int) Math.floor(east + margin);
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                out.add((y + 90) * 360 + Math.floorMod(x + 180, 360));
            }
        }
        return out.stream().distinct().mapToInt(Integer::intValue).toArray();
    }

    private Collection<Feature> featuresNear(double south, double north, double west, double east, double margin) {
        Set<Feature> out = new LinkedHashSet<>();
        for (int c : cellsOf(south, north, west, east, margin)) {
            int[] ids = featureCells.get(c);
            if (ids == null) {
                continue;
            }
            for (int id : ids) {
                Feature f = features.get(id);
                double w = SeaGeo.unwrap(f.west(), west);
                double e = w + (f.east() - f.west());
                if (f.north() >= south - margin && f.south() <= north + margin && e >= west - margin && w <= east + margin) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Up to k network points within maxNm, nearest first; only points below the given index (the network itself). */
    private List<Integer> nearestNodes(double lat, double lon, int k, double maxNm, int below) {
        List<double[]> found = new ArrayList<>();
        double degrees = maxNm / 60.0;
        double lonDegrees = degrees / Math.max(0.05, Math.cos(Math.toRadians(Math.min(85, Math.abs(lat) + degrees))));
        for (int c : cellsOf(lat, lat, lon, lon, 0)) {
            nodesInRing(c, lat, lon, maxNm, below, found);
        }
        // Widen to the cells around, as far as the distance needs.
        int ringsLat = (int) Math.ceil(degrees);
        int ringsLon = (int) Math.ceil(Math.min(180, lonDegrees));
        for (int dy = -ringsLat; dy <= ringsLat; dy++) {
            for (int dx = -ringsLon; dx <= ringsLon; dx++) {
                if (dx == 0 && dy == 0) {
                    continue;
                }
                double cl = lat + dy;
                if (cl < -90 || cl > 90) {
                    continue;
                }
                nodesInRing(cell(cl, lon + dx), lat, lon, maxNm, below, found);
            }
        }
        found.sort((a, b) -> Double.compare(a[1], b[1]));
        List<Integer> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (double[] f : found) {
            if (seen.add((int) f[0])) {
                out.add((int) f[0]);
                if (out.size() == k) {
                    break;
                }
            }
        }
        return out;
    }

    private void nodesInRing(int c, double lat, double lon, double maxNm, int below, List<double[]> found) {
        int[] ids = nodeCells.get(c);
        if (ids == null) {
            return;
        }
        for (int n : ids) {
            if (n >= below) {
                continue;
            }
            double d = SeaGeo.distanceNm(lat, lon, nodeLat[n], nodeLon[n]);
            if (d <= maxNm) {
                found.add(new double[] {n, d});
            }
        }
    }

    // ---- Routing ----

    /**
     * The shortest way by sea from one position to another along the lanes, entering traffic separation schemes in
     * their proper lanes, without the passages listed in avoid (suez, panama, ...). The result is simplified to the
     * points where the course changes, keeping every point where a scheme lane is joined or left.
     */
    public Plan route(double fromLat, double fromLon, double toLat, double toLon, Set<String> avoid, double toleranceNm) {
        if (!loaded) {
            throw new IllegalStateException("The sea-lane network is not available on this server.");
        }
        List<Integer> starts = nearestNodes(fromLat, fromLon, 6, START_LINK_NM, marnetNodeCount);
        List<Integer> ends = nearestNodes(toLat, toLon, 6, START_LINK_NM, marnetNodeCount);
        if (starts.isEmpty()) {
            throw new IllegalArgumentException("The departure is more than " + (int) START_LINK_NM + " NM from any sea lane.");
        }
        if (ends.isEmpty()) {
            throw new IllegalArgumentException("The destination is more than " + (int) START_LINK_NM + " NM from any sea lane.");
        }
        int n = nodeCount;
        double[] cost = new double[n];
        Arrays.fill(cost, Double.POSITIVE_INFINITY);
        int[] via = new int[n];
        Arrays.fill(via, -1);
        double[] startCost = new double[n];
        BitSet done = new BitSet(n);
        Map<Integer, Double> goal = new HashMap<>();
        for (int e : ends) {
            goal.put(e, SeaGeo.distanceNm(nodeLat[e], nodeLon[e], toLat, toLon));
        }
        PriorityQueue<double[]> queue = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        for (int s : starts) {
            double c = SeaGeo.distanceNm(fromLat, fromLon, nodeLat[s], nodeLon[s]);
            cost[s] = c;
            startCost[s] = c;
            queue.add(new double[] {c + LANE_FACTOR * SeaGeo.distanceNm(nodeLat[s], nodeLon[s], toLat, toLon), s});
        }
        double best = Double.POSITIVE_INFINITY;
        int bestEnd = -1;
        while (!queue.isEmpty()) {
            double[] top = queue.poll();
            int u = (int) top[1];
            if (done.get(u)) {
                continue;
            }
            if (top[0] >= best) {
                break;
            }
            done.set(u);
            Double tail = goal.get(u);
            if (tail != null && cost[u] + tail < best) {
                best = cost[u] + tail;
                bestEnd = u;
            }
            for (int id : adjacency[u]) {
                Edge e = edges.get(id);
                if (e.passage() != null && avoid.contains(e.passage())) {
                    continue;
                }
                double c = cost[u] + e.lengthNm() * e.factor() + e.extraNm();
                if (c < cost[e.to()]) {
                    cost[e.to()] = c;
                    via[e.to()] = id;
                    queue.add(new double[] {c + LANE_FACTOR * SeaGeo.distanceNm(nodeLat[e.to()], nodeLon[e.to()], toLat, toLon), e.to()});
                }
            }
        }
        if (bestEnd < 0) {
            throw new IllegalArgumentException("No way by sea between these points along the lanes"
                    + (avoid.isEmpty() ? "." : " without " + String.join(", ", avoid) + "."));
        }
        List<Edge> chain = new ArrayList<>();
        for (int v = bestEnd; via[v] >= 0; v = edges.get(via[v]).from()) {
            chain.add(edges.get(via[v]));
        }
        java.util.Collections.reverse(chain);

        List<double[]> points = new ArrayList<>();
        List<Boolean> keep = new ArrayList<>();
        points.add(new double[] {fromLat, fromLon});
        keep.add(true);
        Set<String> passages = new LinkedHashSet<>();
        Set<String> schemes = new LinkedHashSet<>();
        int first = chain.isEmpty() ? bestEnd : chain.get(0).from();
        points.add(new double[] {nodeLat[first], nodeLon[first]});
        keep.add(false);
        for (Edge e : chain) {
            if (e.passage() != null) {
                passages.add(e.passage());
            }
            boolean lane = e.laneFeature() >= 0;
            if (lane) {
                String name = features.get(e.laneFeature()).name();
                schemes.add(name != null ? name : "Traffic separation scheme");
                // Where the lane is joined stays a waypoint, as do all its points.
                keep.set(keep.size() - 1, true);
            }
            double[] g = e.geometry();
            for (int i = 2; i < g.length; i += 2) {
                points.add(new double[] {g[i], g[i + 1]});
                keep.add(lane);
            }
        }
        points.add(new double[] {toLat, toLon});
        keep.add(true);
        // Continuous longitudes, so a route across the antimeridian stays one line.
        for (int i = 1; i < points.size(); i++) {
            points.get(i)[1] = SeaGeo.unwrap(points.get(i)[1], points.get(i - 1)[1]);
        }
        List<Integer> kept = simplify(points, keep, toleranceNm);
        List<double[]> out = new ArrayList<>();
        List<Integer> fixed = new ArrayList<>();
        for (int i : kept) {
            if (!out.isEmpty() && SeaGeo.distanceNm(out.get(out.size() - 1)[0], out.get(out.size() - 1)[1], points.get(i)[0], points.get(i)[1]) < 0.05) {
                continue;
            }
            if (keep.get(i)) {
                fixed.add(out.size());
            }
            out.add(points.get(i));
        }
        double length = 0;
        for (int i = 1; i < out.size(); i++) {
            length += SeaGeo.distanceNm(out.get(i - 1)[0], out.get(i - 1)[1], out.get(i)[0], out.get(i)[1]);
        }
        return new Plan(out, length, List.copyOf(passages), List.copyOf(schemes), fixed);
    }

    /**
     * Douglas-Peucker on the local plane, tolerance in NM, never dropping points marked keep, and never taking a
     * shortcut across a separation zone or line, or against a lane, that the full path did not take.
     */
    List<Integer> simplify(List<double[]> points, List<Boolean> keep, double toleranceNm) {
        int n = points.size();
        boolean[] marked = new boolean[n];
        marked[0] = true;
        marked[n - 1] = true;
        for (int i = 0; i < n; i++) {
            if (keep.get(i)) {
                marked[i] = true;
            }
        }
        // Simplify each run between kept points on its own.
        int start = 0;
        for (int i = 1; i < n; i++) {
            if (marked[i]) {
                douglasPeucker(points, start, i, toleranceNm, marked);
                start = i;
            }
        }
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (marked[i]) {
                out.add(i);
            }
        }
        return out;
    }

    private void douglasPeucker(List<double[]> points, int first, int last, double tolerance, boolean[] marked) {
        if (last - first < 2) {
            return;
        }
        double[] a = points.get(first);
        double[] b = points.get(last);
        SeaGeo.Plane plane = SeaGeo.Plane.at(a[0], a[1]);
        double ax = plane.x(a[1]);
        double ay = plane.y(a[0]);
        double bx = plane.x(b[1]);
        double by = plane.y(b[0]);
        double worst = -1;
        int index = -1;
        for (int i = first + 1; i < last; i++) {
            double[] p = points.get(i);
            double d = SeaGeo.pointSegment(plane.x(p[1]), plane.y(p[0]), ax, ay, bx, by);
            if (d > worst) {
                worst = d;
                index = i;
            }
        }
        if (worst > tolerance || shortcutBreaksRule10(a, b)) {
            marked[index] = true;
            douglasPeucker(points, first, index, tolerance, marked);
            douglasPeucker(points, index, last, tolerance, marked);
        }
    }

    /** Whether a straight line a to b crosses a separation zone or line, or runs against a traffic lane. */
    private boolean shortcutBreaksRule10(double[] a, double[] b) {
        if (features.isEmpty()) {
            return false;
        }
        double[][] line = {a, b};
        return crossesZoneOrLine(line) || againstLanes(a, b)[0];
    }

    // ---- Checking a route against Rule 10 ----

    /**
     * What COLREG Rule 10 says about a route, as a list of findings along it. path: [lat, lon, alongNm] points of the
     * route as sailed, close together (as RouteGeometry gives them).
     */
    public List<Finding> check(List<double[]> path) {
        if (features.isEmpty() || path.size() < 2) {
            return List.of();
        }
        Map<String, Finding> found = new LinkedHashMap<>();
        for (int i = 1; i < path.size(); i++) {
            double[] a = path.get(i - 1);
            double[] b = new double[] {path.get(i)[0], SeaGeo.unwrap(path.get(i)[1], a[1]), path.get(i)[2]};
            if (SeaGeo.distanceNm(a[0], a[1], b[0], b[1]) < 1e-6) {
                continue;
            }
            double course = SeaGeo.bearing(a[0], a[1], b[0], b[1]);
            double margin = LANE_HALF_WIDTH_NM / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(a[0])));
            SeaGeo.Plane plane = SeaGeo.Plane.at(a[0], a[1]);
            for (Feature f : featuresNear(Math.min(a[0], b[0]), Math.max(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[1], b[1]), margin)) {
                String label = f.name() != null ? f.name() : "traffic separation scheme";
                switch (f.type()) {
                    case "separation_lane" -> checkLane(found, f, a, b, course, plane, label);
                    case "separation_zone", "separation_line", "separation_roundabout" -> {
                        double t = segmentMeetsFeature(plane, a, b, f);
                        if (t >= 0) {
                            double[] at = along(a, b, t);
                            Double laneCourse = nearbyLaneCourse(at[0], at[1]);
                            boolean squareCrossing = laneCourse != null && Math.abs(SeaGeo.angleBetween(course, laneCourse) - 90) <= 20;
                            String what = f.type().equals("separation_line") ? "separation line" : "separation zone";
                            if (squareCrossing) {
                                put(found, "cross-scheme:" + f.id(), new Finding("CROSSING_SCHEME", "INFO", "Rule 10(c)",
                                        "Crosses the scheme at right angles", "Crossing the " + what + " of " + label
                                                + " while crossing the scheme is allowed; keep the heading at right angles to the traffic flow.",
                                        f.name(), at[0], SeaGeo.normalized(at[1]), at[2]));
                            } else {
                                put(found, "zone:" + f.id(), new Finding("CROSSES_SEPARATION", "HIGH", "Rule 10(e)",
                                        "Enters a " + what, "A vessel shall not cross or enter the " + what + " of " + label
                                                + " except when crossing, joining or leaving a lane, in an emergency, or to fish.",
                                        f.name(), at[0], SeaGeo.normalized(at[1]), at[2]));
                            }
                        }
                    }
                    case "precautionary_area" -> {
                        if (entersArea(plane, a, b, f)) {
                            put(found, "pa:" + f.id(), new Finding("PRECAUTIONARY_AREA", "INFO", "Rule 10 / IMO routeing",
                                    "Passes a precautionary area", "Navigate with particular caution in the precautionary area "
                                            + (f.name() != null ? "of " + f.name() : "") + "; follow any recommended direction of traffic.",
                                    f.name(), a[0], SeaGeo.normalized(a[1]), a[2]));
                        }
                    }
                    case "inshore_traffic_zone" -> {
                        // Rule 10(d)(ii): a vessel may use the zone going to or from a port or place inside or near it.
                        if (entersArea(plane, a, b, f) && !nearArea(path.get(0), f, ZONE_PORT_NM)
                                && !nearArea(path.get(path.size() - 1), f, ZONE_PORT_NM)) {
                            put(found, "itz:" + f.id(), new Finding("INSHORE_TRAFFIC_ZONE", "MEDIUM", "Rule 10(d)",
                                    "Uses an inshore traffic zone", "Through traffic should use the adjacent lane of " + label
                                            + "; an inshore traffic zone is for vessels under 20 m, sailing vessels, fishing vessels, or going to or from a place inside it.",
                                    f.name(), a[0], SeaGeo.normalized(a[1]), a[2]));
                        }
                    }
                    case "deep_water_route_centreline", "deep_water_route_part" -> {
                        if (nearLine(plane, a, f, LANE_HALF_WIDTH_NM)) {
                            put(found, "dw:" + f.id(), new Finding("DEEP_WATER_ROUTE", "INFO", "IMO routeing",
                                    "Follows a deep-water route", "A deep-water route is for ships that need it because of their draught; others should avoid it where they can.",
                                    f.name(), a[0], SeaGeo.normalized(a[1]), a[2]));
                        }
                    }
                    default -> {
                    }
                }
            }
        }
        double total = path.get(path.size() - 1)[2];
        List<Finding> out = new ArrayList<>();
        for (Finding f : found.values()) {
            boolean nearPort = f.alongNm() <= ZONE_PORT_NM || f.alongNm() >= total - ZONE_PORT_NM;
            boolean crossing = f.kind().equals("OBLIQUE_CROSSING") || f.kind().equals("CROSSES_SEPARATION");
            // Leaving or reaching a port beside a scheme means crossing into or out of it (Rule 10(b)(iii), (c)).
            out.add(nearPort && crossing ? new Finding(f.kind(), "INFO", f.rule(), f.title() + " (joining or leaving near the port)",
                    f.detail() + " Near the port this may be the way in or out of the scheme: join or leave a lane at as small an angle as practicable, and cross at right angles.",
                    f.name(), f.lat(), f.lon(), f.alongNm()) : f);
        }
        out.sort((x, y) -> Double.compare(x.alongNm(), y.alongNm()));
        return out;
    }

    private void checkLane(Map<String, Finding> found, Feature f, double[] a, double[] b, double course, SeaGeo.Plane plane, String label) {
        double[][] p = f.points();
        double ax = plane.x(a[1]);
        double ay = plane.y(a[0]);
        double bx = plane.x(b[1]);
        double by = plane.y(b[0]);
        for (int i = 1; i < p.length; i++) {
            double cx = plane.x(p[i - 1][1]);
            double cy = plane.y(p[i - 1][0]);
            double dx = plane.x(p[i][1]);
            double dy = plane.y(p[i][0]);
            double laneCourse = SeaGeo.bearing(p[i - 1][0], p[i - 1][1], p[i][0], p[i][1]);
            double diff = SeaGeo.angleBetween(course, laneCourse);
            double mx = (ax + bx) / 2;
            double my = (ay + by) / 2;
            boolean within = SeaGeo.pointSegment(mx, my, cx, cy, dx, dy) <= LANE_HALF_WIDTH_NM;
            // Where lanes are close together, a route is in the lane nearest to it: only that one's direction counts.
            if (within && diff > 120 && againstNearestLane(a, b, course)) {
                double[] at = along(a, b, 0.5);
                put(found, "against:" + f.id(), new Finding("AGAINST_TRAFFIC", "CRITICAL", "Rule 10(b)(i)",
                        "Against the traffic flow", "The route follows a traffic lane of " + label + " the wrong way: proceed in the lane in its general direction of traffic flow ("
                                + Math.round(laneCourse) + "°).", f.name(), at[0], SeaGeo.normalized(at[1]), at[2]));
                return;
            }
            double t = SeaGeo.crossing(ax, ay, bx, by, cx, cy, dx, dy);
            if (t >= 0 && diff >= 30 && diff <= 150 && Math.abs(diff - 90) > 20) {
                double[] at = along(a, b, t);
                put(found, "oblique:" + f.id(), new Finding("OBLIQUE_CROSSING", "MEDIUM", "Rule 10(c)",
                        "Crosses a lane at an angle", "Cross the traffic lanes of " + label + " on a heading as nearly as practicable at right angles to the traffic flow (now "
                                + Math.round(diff) + "° to it).", f.name(), at[0], SeaGeo.normalized(at[1]), at[2]));
            }
        }
    }

    private boolean againstNearestLane(double[] a, double[] b, double course) {
        Double nearest = nearbyLaneCourse((a[0] + b[0]) / 2, SeaGeo.normalized((a[1] + b[1]) / 2));
        return nearest != null && SeaGeo.angleBetween(course, nearest) > 120;
    }

    private static void put(Map<String, Finding> found, String key, Finding finding) {
        Finding existing = found.get(key);
        if (existing == null) {
            found.put(key, finding);
        }
    }

    private static double[] along(double[] a, double[] b, double t) {
        return new double[] {a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t};
    }

    /** The parameter where segment ab first meets the feature's outline (or -1); for an area, also starting inside. */
    private static double segmentMeetsFeature(SeaGeo.Plane plane, double[] a, double[] b, Feature f) {
        double ax = plane.x(a[1]);
        double ay = plane.y(a[0]);
        double bx = plane.x(b[1]);
        double by = plane.y(b[0]);
        double[][] p = f.points();
        double first = -1;
        for (int i = 1; i < p.length; i++) {
            double t = SeaGeo.crossing(ax, ay, bx, by, plane.x(p[i - 1][1]), plane.y(p[i - 1][0]), plane.x(p[i][1]), plane.y(p[i][0]));
            if (t >= 0 && (first < 0 || t < first)) {
                first = t;
            }
        }
        if (first < 0 && f.closed()) {
            double[] xs = new double[p.length];
            double[] ys = new double[p.length];
            for (int i = 0; i < p.length; i++) {
                xs[i] = plane.x(p[i][1]);
                ys[i] = plane.y(p[i][0]);
            }
            if (SeaGeo.inside(ax, ay, xs, ys)) {
                return 0;
            }
        }
        return first;
    }

    private static boolean entersArea(SeaGeo.Plane plane, double[] a, double[] b, Feature f) {
        return f.closed() && segmentMeetsFeature(plane, a, b, f) >= 0;
    }

    /** Whether a point is inside a closed area or within nm of its edge. */
    private static boolean nearArea(double[] point, Feature f, double nm) {
        SeaGeo.Plane plane = SeaGeo.Plane.at(point[0], point[1]);
        double[][] p = f.points();
        double[] xs = new double[p.length];
        double[] ys = new double[p.length];
        for (int i = 0; i < p.length; i++) {
            xs[i] = plane.x(SeaGeo.unwrap(p[i][1], point[1]));
            ys[i] = plane.y(p[i][0]);
        }
        double[] at = {point[0], point[1]};
        return SeaGeo.inside(plane.x(point[1]), plane.y(point[0]), xs, ys) || nearLine(plane, at, f, nm);
    }

    private static boolean nearLine(SeaGeo.Plane plane, double[] a, Feature f, double nm) {
        double ax = plane.x(a[1]);
        double ay = plane.y(a[0]);
        double[][] p = f.points();
        for (int i = 1; i < p.length; i++) {
            if (SeaGeo.pointSegment(ax, ay, plane.x(p[i - 1][1]), plane.y(p[i - 1][0]), plane.x(p[i][1]), plane.y(p[i][0])) <= nm) {
                return true;
            }
        }
        return false;
    }

    // ---- For the map ----

    /** The routeing measures inside a view, as GeoJSON features (at most max). */
    public List<Map<String, Object>> featuresIn(double west, double south, double east, double north, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Feature f : featuresNear(south, north, west, east, 0)) {
            if (out.size() >= max) {
                break;
            }
            List<List<Double>> coordinates = new ArrayList<>();
            for (double[] p : f.points()) {
                coordinates.add(List.of(round(p[1]), round(p[0])));
            }
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("type", f.type());
            properties.put("name", f.name());
            properties.put("closed", f.closed());
            Map<String, Object> geometry = new LinkedHashMap<>();
            if (f.closed()) {
                geometry.put("type", "Polygon");
                geometry.put("coordinates", List.of(coordinates));
            } else {
                geometry.put("type", "LineString");
                geometry.put("coordinates", coordinates);
            }
            Map<String, Object> feature = new LinkedHashMap<>();
            feature.put("type", "Feature");
            feature.put("geometry", geometry);
            feature.put("properties", properties);
            out.add(feature);
        }
        return out;
    }

    /** The open-water lane network inside a view, as line coordinates [[lon, lat], ...] (at most max lines). */
    public List<List<List<Double>>> networkIn(double west, double south, double east, double north, int max) {
        List<List<List<Double>>> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int c : cellsOf(south, north, west, east, 0)) {
            int[] ids = nodeCells.get(c);
            if (ids == null) {
                continue;
            }
            for (int n : ids) {
                if (n >= marnetNodeCount || adjacency.length <= n) {
                    continue;
                }
                for (int id : adjacency[n]) {
                    Edge e = edges.get(id);
                    if (e.laneFeature() >= 0 || e.to() >= marnetNodeCount || e.from() > e.to() || !seen.add(id)) {
                        continue;
                    }
                    List<List<Double>> line = new ArrayList<>();
                    double[] g = e.geometry();
                    for (int i = 0; i < g.length; i += 2) {
                        line.add(List.of(round(g[i + 1]), round(g[i])));
                    }
                    out.add(line);
                    if (out.size() >= max) {
                        return out;
                    }
                }
            }
        }
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 1e5) / 1e5;
    }

    /** Lower-case passage names that exist, for the page's choices. */
    public static String passageLabel(String key) {
        return switch (key) {
            case "suez" -> "Suez Canal";
            case "panama" -> "Panama Canal";
            case "malacca" -> "Strait of Malacca";
            case "babelmandeb" -> "Bab-el-Mandeb";
            case "gibraltar" -> "Strait of Gibraltar";
            case "dover" -> "Dover Strait";
            case "kiel" -> "Kiel Canal";
            case "corinth" -> "Corinth Canal";
            case "bering" -> "Bering Strait";
            case "magellan" -> "Strait of Magellan";
            case "northwest" -> "Northwest Passage";
            case "northeast" -> "Northeast Passage";
            default -> key.substring(0, 1).toUpperCase(Locale.ROOT) + key.substring(1);
        };
    }
}
