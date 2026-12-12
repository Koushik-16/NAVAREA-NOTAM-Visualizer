package com.dpl.navnotam.route;

import com.dpl.navnotam.parse.GeoMath;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * The shortest way round danger areas, worked out on a flat chart of one leg: an azimuthal equidistant projection
 * on the sphere centred on the leg, in which distances from the centre are true and straight lines are close to
 * great circles for the few hundred miles a detour spans. Each danger area is replaced by its convex hull (already
 * widened by the safety margin), overlapping hulls are merged, and the shortest path from the leg's start to its end
 * that enters no hull is found over the hulls' corners (a visibility graph searched with Dijkstra's algorithm).
 *
 * <p>Pure geometry with no database or network: RouteService finds the danger areas and turns the result into
 * waypoints.
 */
final class RouteAvoidance {

    /** Hull corners are pushed out by this share, so the path passes outside an area rather than along its edge. */
    private static final double CLEARANCE = 1.02;
    private static final double EPS = 1e-6;

    /** A local flat chart around one point: x east and y north, in nautical miles. */
    static final class Chart {
        final double lat0;
        final double lon0;

        Chart(double lat0, double lon0) {
            this.lat0 = Math.toRadians(lat0);
            this.lon0 = lon0;
        }

        double[] toXY(double lat, double lon) {
            double phi = Math.toRadians(lat);
            double dLon = Math.toRadians(RouteGeometry.continuous(lon, lon0) - lon0);
            double cosC = Math.sin(lat0) * Math.sin(phi) + Math.cos(lat0) * Math.cos(phi) * Math.cos(dLon);
            double c = Math.acos(Math.max(-1, Math.min(1, cosC)));
            double k = c < 1e-12 ? 1 : c / Math.sin(c);
            double x = k * Math.cos(phi) * Math.sin(dLon);
            double y = k * (Math.cos(lat0) * Math.sin(phi) - Math.sin(lat0) * Math.cos(phi) * Math.cos(dLon));
            return new double[] {x * GeoMath.EARTH_RADIUS_NM, y * GeoMath.EARTH_RADIUS_NM};
        }

        double[] toLatLon(double xNm, double yNm) {
            double x = xNm / GeoMath.EARTH_RADIUS_NM;
            double y = yNm / GeoMath.EARTH_RADIUS_NM;
            double rho = Math.hypot(x, y);
            if (rho < 1e-12) {
                return new double[] {Math.toDegrees(lat0), lon0};
            }
            double c = rho;
            double lat = Math.asin(Math.cos(c) * Math.sin(lat0) + y * Math.sin(c) * Math.cos(lat0) / rho);
            double lon = Math.toRadians(lon0) + Math.atan2(x * Math.sin(c), rho * Math.cos(lat0) * Math.cos(c) - y * Math.sin(lat0) * Math.sin(c));
            return new double[] {Math.toDegrees(lat), RouteGeometry.normalized(Math.toDegrees(lon))};
        }
    }

    /** The result for one leg: the corners to sail round, in order, and which areas could not be avoided. */
    record Detour(List<double[]> corners, boolean blocked) {
    }

    private RouteAvoidance() {
    }

    /**
     * The corners of the shortest path from start to end that stays out of every obstacle, or an empty list when the
     * straight leg is already clear. Obstacles are rings of [lat, lon]. blocked is set when the start or the end lies
     * inside an obstacle, or no way round exists; the leg is then left as it is.
     */
    static Detour detour(double[] start, double[] end, List<List<double[]>> obstacles) {
        Chart chart = new Chart((start[0] + end[0]) / 2, midpointLon(start[1], end[1]));
        double[] a = chart.toXY(start[0], start[1]);
        double[] b = chart.toXY(end[0], end[1]);
        List<double[][]> hulls = new ArrayList<>();
        for (List<double[]> ring : obstacles) {
            List<double[]> projected = new ArrayList<>(ring.size());
            for (double[] p : ring) {
                projected.add(chart.toXY(p[0], p[1]));
            }
            double[][] hull = convexHull(projected);
            if (hull.length >= 3) {
                hulls.add(hull);
            }
        }
        hulls = merge(hulls);
        for (double[][] hull : hulls) {
            if (inside(a, hull) || inside(b, hull)) {
                return new Detour(List.of(), true);
            }
        }
        if (clear(a, b, hulls)) {
            return new Detour(List.of(), false);
        }

        // Nodes: start, end, and every hull corner pushed slightly outward from its hull's centre.
        List<double[]> nodes = new ArrayList<>();
        nodes.add(a);
        nodes.add(b);
        for (double[][] hull : hulls) {
            double[] centre = centroid(hull);
            for (double[] p : hull) {
                nodes.add(new double[] {centre[0] + (p[0] - centre[0]) * CLEARANCE, centre[1] + (p[1] - centre[1]) * CLEARANCE});
            }
        }
        int n = nodes.size();
        double[] distance = new double[n];
        int[] previous = new int[n];
        Arrays.fill(distance, Double.MAX_VALUE);
        Arrays.fill(previous, -1);
        distance[0] = 0;
        boolean[] done = new boolean[n];
        PriorityQueue<double[]> queue = new PriorityQueue<>(Comparator.comparingDouble(e -> e[1]));
        queue.add(new double[] {0, 0});
        while (!queue.isEmpty()) {
            int u = (int) queue.poll()[0];
            if (done[u]) {
                continue;
            }
            done[u] = true;
            if (u == 1) {
                break;
            }
            for (int v = 0; v < n; v++) {
                if (v == u || done[v]) {
                    continue;
                }
                double d = distance[u] + Math.hypot(nodes.get(v)[0] - nodes.get(u)[0], nodes.get(v)[1] - nodes.get(u)[1]);
                if (d < distance[v] && clear(nodes.get(u), nodes.get(v), hulls)) {
                    distance[v] = d;
                    previous[v] = u;
                    queue.add(new double[] {v, d});
                }
            }
        }
        if (previous[1] < 0) {
            return new Detour(List.of(), true);
        }
        List<double[]> corners = new ArrayList<>();
        for (int v = previous[1]; v > 0; v = previous[v]) {
            double[] p = nodes.get(v);
            corners.add(0, chart.toLatLon(p[0], p[1]));
        }
        return new Detour(corners, false);
    }

    private static double midpointLon(double a, double b) {
        double bb = RouteGeometry.continuous(b, a);
        return RouteGeometry.normalized((a + bb) / 2);
    }

    /** Overlapping hulls become the hull of both, until none overlap: a path never squeezes between two that touch. */
    static List<double[][]> merge(List<double[][]> hulls) {
        List<double[][]> out = new ArrayList<>(hulls);
        boolean changed = true;
        while (changed) {
            changed = false;
            outer:
            for (int i = 0; i < out.size(); i++) {
                for (int j = i + 1; j < out.size(); j++) {
                    if (overlap(out.get(i), out.get(j))) {
                        List<double[]> points = new ArrayList<>(Arrays.asList(out.get(i)));
                        points.addAll(Arrays.asList(out.get(j)));
                        double[][] merged = convexHull(points);
                        out.remove(j);
                        out.set(i, merged);
                        changed = true;
                        break outer;
                    }
                }
            }
        }
        return out;
    }

    private static boolean overlap(double[][] p, double[][] q) {
        for (double[] v : p) {
            if (inside(v, q)) {
                return true;
            }
        }
        for (double[] v : q) {
            if (inside(v, p)) {
                return true;
            }
        }
        for (int i = 0; i < p.length; i++) {
            for (int j = 0; j < q.length; j++) {
                if (cross(p[i], p[(i + 1) % p.length], q[j], q[(j + 1) % q.length])) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the segment a-b keeps out of every hull's interior (touching a corner or running along an edge is allowed). */
    static boolean clear(double[] a, double[] b, List<double[][]> hulls) {
        for (double[][] hull : hulls) {
            for (int i = 0; i < hull.length; i++) {
                if (properCross(a, b, hull[i], hull[(i + 1) % hull.length])) {
                    return false;
                }
            }
            // A segment wholly inside, or entering at one corner and leaving at another, has an inside midpoint.
            double[] middle = {(a[0] + b[0]) / 2, (a[1] + b[1]) / 2};
            if (strictlyInside(middle, hull)) {
                return false;
            }
            // Long segments crossing a thin hull between corners: sample a few more points.
            for (int k = 1; k < 8; k++) {
                double t = k / 8.0;
                if (strictlyInside(new double[] {a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t}, hull)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Convex hull, counter-clockwise (Andrew's monotone chain). */
    static double[][] convexHull(List<double[]> points) {
        double[][] p = points.stream().sorted((u, v) -> u[0] != v[0] ? Double.compare(u[0], v[0]) : Double.compare(u[1], v[1]))
                .toArray(double[][]::new);
        if (p.length < 3) {
            return p;
        }
        double[][] hull = new double[2 * p.length][];
        int k = 0;
        for (double[] point : p) {
            while (k >= 2 && turn(hull[k - 2], hull[k - 1], point) <= 0) {
                k--;
            }
            hull[k++] = point;
        }
        for (int i = p.length - 2, lower = k + 1; i >= 0; i--) {
            while (k >= lower && turn(hull[k - 2], hull[k - 1], p[i]) <= 0) {
                k--;
            }
            hull[k++] = p[i];
        }
        return Arrays.copyOf(hull, Math.max(0, k - 1));
    }

    private static double turn(double[] o, double[] a, double[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    private static boolean inside(double[] point, double[][] hull) {
        for (int i = 0; i < hull.length; i++) {
            if (turn(hull[i], hull[(i + 1) % hull.length], point) < -EPS) {
                return false;
            }
        }
        return true;
    }

    private static boolean strictlyInside(double[] point, double[][] hull) {
        for (int i = 0; i < hull.length; i++) {
            if (turn(hull[i], hull[(i + 1) % hull.length], point) <= EPS) {
                return false;
            }
        }
        return true;
    }

    private static boolean cross(double[] p1, double[] p2, double[] q1, double[] q2) {
        double d1 = turn(q1, q2, p1);
        double d2 = turn(q1, q2, p2);
        double d3 = turn(p1, p2, q1);
        double d4 = turn(p1, p2, q2);
        return d1 * d2 <= 0 && d3 * d4 <= 0;
    }

    /** Segments crossing at a point inside both, not at an end of either. */
    private static boolean properCross(double[] p1, double[] p2, double[] q1, double[] q2) {
        double d1 = turn(q1, q2, p1);
        double d2 = turn(q1, q2, p2);
        double d3 = turn(p1, p2, q1);
        double d4 = turn(p1, p2, q2);
        return ((d1 > EPS && d2 < -EPS) || (d1 < -EPS && d2 > EPS)) && ((d3 > EPS && d4 < -EPS) || (d3 < -EPS && d4 > EPS));
    }

    private static double[] centroid(double[][] hull) {
        double x = 0;
        double y = 0;
        for (double[] p : hull) {
            x += p[0];
            y += p[1];
        }
        return new double[] {x / hull.length, y / hull.length};
    }
}
