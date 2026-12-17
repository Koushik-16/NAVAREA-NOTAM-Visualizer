package com.dpl.navnotam.scene;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cuts an outline (with holes) into triangles small enough to follow the curve of the Earth and the land under them.
 * Points are {lon, lat}. The triangles share their corners, so no gaps show between them.
 */
final class Mesh {

    /** Corners as lon, lat pairs, and triangles as three corner numbers each. */
    record Triangles(double[] points, int[] corners) {
        int count() {
            return corners.length / 3;
        }
    }

    private Mesh() {
    }

    /** rings: the outline first, then its holes; each closed or not. maxStep: the longest side wanted, in degrees of latitude. */
    static Triangles of(List<double[][]> rings, double maxStep, int maxTriangles) {
        List<double[]> outline = simple(rings.get(0), true);
        if (outline.size() < 3) {
            return new Triangles(new double[0], new int[0]);
        }
        List<List<double[]>> holes = new ArrayList<>();
        for (int i = 1; i < rings.size(); i++) {
            List<double[]> hole = simple(rings.get(i), false);
            if (hole.size() >= 3) {
                holes.add(hole);
            }
        }
        // Holes are joined to the outline by a cut, the one reaching farthest east first.
        holes.sort((a, b) -> Double.compare(maxLon(b), maxLon(a)));
        for (List<double[]> hole : holes) {
            outline = withHole(outline, hole);
        }
        return divide(outline, clip(outline), maxStep, maxTriangles);
    }

    /** Without its closing point and repeats, turning left (an outline) or right (a hole). */
    private static List<double[]> simple(double[][] ring, boolean left) {
        List<double[]> out = new ArrayList<>(ring.length);
        for (double[] p : ring) {
            if (out.isEmpty() || !same(out.get(out.size() - 1), p)) {
                out.add(p);
            }
        }
        while (out.size() > 1 && same(out.get(0), out.get(out.size() - 1))) {
            out.remove(out.size() - 1);
        }
        double area = 0;
        for (int i = 0; i < out.size(); i++) {
            double[] a = out.get(i);
            double[] b = out.get((i + 1) % out.size());
            area += a[0] * b[1] - b[0] * a[1];
        }
        if (area > 0 != left) {
            java.util.Collections.reverse(out);
        }
        return out;
    }

    private static boolean same(double[] a, double[] b) {
        return Math.abs(a[0] - b[0]) < 1e-9 && Math.abs(a[1] - b[1]) < 1e-9;
    }

    private static double maxLon(List<double[]> ring) {
        return ring.stream().mapToDouble(p -> p[0]).max().orElse(0);
    }

    private static List<double[]> withHole(List<double[]> outline, List<double[]> hole) {
        int from = 0;
        for (int i = 1; i < hole.size(); i++) {
            if (hole.get(i)[0] > hole.get(from)[0]) {
                from = i;
            }
        }
        double[] p = hole.get(from);
        // The nearest outline corner that can be reached without crossing a side.
        int to = -1;
        double nearest = Double.MAX_VALUE;
        for (int i = 0; i < outline.size(); i++) {
            double[] q = outline.get(i);
            double d = Math.hypot(q[0] - p[0], q[1] - p[1]);
            if (d < nearest && clear(p, q, outline) && clear(p, q, hole)) {
                nearest = d;
                to = i;
            }
        }
        if (to < 0) {
            return outline;     // not inside this outline: leave it out
        }
        List<double[]> out = new ArrayList<>(outline.subList(0, to + 1));
        for (int i = 0; i <= hole.size(); i++) {
            out.add(hole.get((from + i) % hole.size()));
        }
        out.addAll(outline.subList(to, outline.size()));
        return out;
    }

    private static boolean clear(double[] p, double[] q, List<double[]> ring) {
        for (int i = 0; i < ring.size(); i++) {
            double[] a = ring.get(i);
            double[] b = ring.get((i + 1) % ring.size());
            if (same(a, p) || same(a, q) || same(b, p) || same(b, q)) {
                continue;
            }
            if (turn(p, q, a) * turn(p, q, b) < 0 && turn(a, b, p) * turn(a, b, q) < 0) {
                return false;
            }
        }
        return true;
    }

    private static double turn(double[] a, double[] b, double[] c) {
        return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]);
    }

    /** Ear clipping: cuts off one corner at a time that has nothing else inside it. */
    private static List<int[]> clip(List<double[]> p) {
        List<int[]> out = new ArrayList<>();
        int n = p.size();
        int[] next = new int[n];
        int[] before = new int[n];
        for (int i = 0; i < n; i++) {
            next[i] = (i + 1) % n;
            before[i] = (i + n - 1) % n;
        }
        int left = n;
        int at = 0;
        int tried = 0;
        while (left > 3 && tried < 2 * left) {
            int a = before[at];
            int c = next[at];
            // After a full round without an ear (a shape that touches itself) any left turn is taken.
            boolean strict = tried < left;
            double turn = turn(p.get(a), p.get(at), p.get(c));
            boolean flat = Math.abs(turn) < 1e-15;
            if (flat || turn > 0 && (!strict || isEar(p, next, a, at, c))) {
                // A corner on a straight side makes no triangle of its own area, but keeps its place on that side.
                out.add(new int[] {a, at, c});
                next[a] = c;
                before[c] = a;
                left--;
                at = flat ? c : next[c];
                tried = 0;
            } else {
                at = c;
                tried++;
            }
        }
        if (left == 3) {
            out.add(new int[] {before[at], at, next[at]});
        }
        return out;
    }

    private static boolean isEar(List<double[]> p, int[] next, int a, int b, int c) {
        double[] pa = p.get(a);
        double[] pb = p.get(b);
        double[] pc = p.get(c);
        for (int i = next[c]; i != a; i = next[i]) {
            double[] q = p.get(i);
            if (same(q, pa) || same(q, pb) || same(q, pc)) {
                continue;
            }
            if (turn(pa, pb, q) >= 0 && turn(pb, pc, q) >= 0 && turn(pc, pa, q) >= 0) {
                return false;
            }
        }
        return true;
    }

    /** Halves every side longer than maxStep until none is, both triangles at a side alike, so they keep meeting. */
    private static Triangles divide(List<double[]> outline, List<int[]> triangles, double maxStep, int maxTriangles) {
        List<double[]> points = new ArrayList<>(outline);
        Map<Long, Integer> halves = new HashMap<>();
        List<int[]> now = triangles;
        for (int round = 0; round < 12; round++) {
            List<int[]> then = new ArrayList<>(now.size() * 2);
            boolean cut = false;
            for (int[] t : now) {
                int ab = half(points, halves, t[0], t[1], maxStep);
                int bc = half(points, halves, t[1], t[2], maxStep);
                int ca = half(points, halves, t[2], t[0], maxStep);
                int how = (ab >= 0 ? 1 : 0) + (bc >= 0 ? 1 : 0) + (ca >= 0 ? 1 : 0);
                cut |= how > 0;
                if (how == 0) {
                    then.add(t);
                } else if (how == 3) {
                    then.add(new int[] {t[0], ab, ca});
                    then.add(new int[] {ab, t[1], bc});
                    then.add(new int[] {ca, bc, t[2]});
                    then.add(new int[] {ab, bc, ca});
                } else {
                    // Turned so that the side from the first corner is cut and the side back to it is not.
                    int[] c = t;
                    int x = ab;
                    int y = bc;
                    int z = ca;
                    while (!(x >= 0 && z < 0)) {
                        c = new int[] {c[1], c[2], c[0]};
                        int w = x;
                        x = y;
                        y = z;
                        z = w;
                    }
                    if (y < 0) {
                        then.add(new int[] {c[0], x, c[2]});
                        then.add(new int[] {x, c[1], c[2]});
                    } else {
                        then.add(new int[] {x, c[1], y});
                        then.add(new int[] {c[0], x, y});
                        then.add(new int[] {c[0], y, c[2]});
                    }
                }
            }
            now = then;
            if (!cut || now.size() > maxTriangles) {
                break;
            }
        }
        double[] flat = new double[points.size() * 2];
        for (int i = 0; i < points.size(); i++) {
            flat[i * 2] = points.get(i)[0];
            flat[i * 2 + 1] = points.get(i)[1];
        }
        int[] corners = new int[now.size() * 3];
        for (int i = 0; i < now.size(); i++) {
            System.arraycopy(now.get(i), 0, corners, i * 3, 3);
        }
        return new Triangles(flat, corners);
    }

    private static int half(List<double[]> points, Map<Long, Integer> halves, int a, int b, double maxStep) {
        double[] p = points.get(a);
        double[] q = points.get(b);
        double lat = Math.toRadians((p[1] + q[1]) / 2);
        if (Math.hypot((p[0] - q[0]) * Math.cos(lat), p[1] - q[1]) <= maxStep) {
            return -1;
        }
        long key = ((long) Math.min(a, b) << 32) | Math.max(a, b);
        Integer known = halves.get(key);
        if (known == null) {
            points.add(new double[] {(p[0] + q[0]) / 2, (p[1] + q[1]) / 2});
            known = points.size() - 1;
            halves.put(key, known);
        }
        return known;
    }

    /** A line with points added so that no part is longer than maxStep. */
    static double[][] dense(double[][] line, double maxStep) {
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < line.length; i++) {
            if (i > 0) {
                double[] p = line[i - 1];
                double[] q = line[i];
                double length = Math.hypot((p[0] - q[0]) * Math.cos(Math.toRadians((p[1] + q[1]) / 2)), p[1] - q[1]);
                int parts = (int) Math.min(512, Math.ceil(length / maxStep));
                for (int k = 1; k < parts; k++) {
                    out.add(new double[] {p[0] + (q[0] - p[0]) * k / parts, p[1] + (q[1] - p[1]) * k / parts});
                }
            }
            out.add(Arrays.copyOf(line[i], 2));
        }
        return out.toArray(double[][]::new);
    }
}
