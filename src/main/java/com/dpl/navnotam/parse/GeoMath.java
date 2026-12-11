package com.dpl.navnotam.parse;

import java.util.ArrayList;
import java.util.List;

/** Spherical navigation helpers. All positions are [lat, lon] in degrees. */
public final class GeoMath {

    public static final double EARTH_RADIUS_NM = 3440.065;
    /** Longest edge between two points of a drawn great circle. On a Mercator map it bends by at most tens of metres. */
    public static final double GREAT_CIRCLE_STEP_NM = 10.0;
    /** Upper bound on added points per edge; past it the steps simply get longer. */
    private static final int MAX_STEPS_PER_EDGE = 400;

    private GeoMath() {
    }

    /**
     * The great circle from {@code from} to {@code to}: the points after {@code from}, up to and including
     * {@code to}, no more than {@code stepNm} apart. Longitudes continue from {@code from} without jumping by
     * 360 degrees, so a path across the antimeridian stays in one piece.
     */
    public static List<double[]> greatCirclePath(double[] from, double[] to, double stepNm) {
        List<double[]> out = new ArrayList<>();
        double[] a = unitVector(from);
        double[] b = unitVector(to);
        double[] cross = {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
        double angle = Math.atan2(Math.sqrt(cross[0] * cross[0] + cross[1] * cross[1] + cross[2] * cross[2]),
                a[0] * b[0] + a[1] * b[1] + a[2] * b[2]);
        int steps = (int) Math.ceil(angle * EARTH_RADIUS_NM / stepNm);
        // Near-antipodal ends have no single great circle between them; such an edge is left straight.
        if (steps <= 1 || Math.PI - angle < 1e-9) {
            out.add(to);
            return out;
        }
        steps = Math.min(steps, MAX_STEPS_PER_EDGE);
        double sin = Math.sin(angle);
        double previousLon = from[1];
        for (int k = 1; k < steps; k++) {
            double f = (double) k / steps;
            double wa = Math.sin((1 - f) * angle) / sin;
            double wb = Math.sin(f * angle) / sin;
            double x = wa * a[0] + wb * b[0];
            double y = wa * a[1] + wb * b[1];
            double z = wa * a[2] + wb * b[2];
            double lat = Math.toDegrees(Math.atan2(z, Math.sqrt(x * x + y * y)));
            double lon = continuous(Math.toDegrees(Math.atan2(y, x)), previousLon);
            out.add(new double[] {lat, lon});
            previousLon = lon;
        }
        out.add(new double[] {to[0], continuous(to[1], previousLon)});
        return out;
    }

    /**
     * The same points with each edge following its great circle. A closed ring gets the edge from its
     * last point back to the first as well, but not the first point again.
     */
    public static List<double[]> alongGreatCircles(List<double[]> points, boolean closed) {
        if (points.size() < 2) {
            return points;
        }
        List<double[]> out = new ArrayList<>();
        out.add(points.get(0));
        for (int i = 1; i < points.size(); i++) {
            out.addAll(greatCirclePath(out.get(out.size() - 1), points.get(i), GREAT_CIRCLE_STEP_NM));
        }
        if (closed) {
            List<double[]> back = greatCirclePath(out.get(out.size() - 1), points.get(0), GREAT_CIRCLE_STEP_NM);
            out.addAll(back.subList(0, back.size() - 1));
        }
        return out;
    }

    private static double[] unitVector(double[] latLon) {
        double lat = Math.toRadians(latLon[0]);
        double lon = Math.toRadians(latLon[1]);
        return new double[] {Math.cos(lat) * Math.cos(lon), Math.cos(lat) * Math.sin(lon), Math.sin(lat)};
    }

    /** The longitude equal to {@code lon} (modulo 360) that is nearest to {@code near}. */
    private static double continuous(double lon, double near) {
        while (lon - near > 180) {
            lon -= 360;
        }
        while (lon - near < -180) {
            lon += 360;
        }
        return lon;
    }

    public static double distanceNm(double[] a, double[] b) {
        double lat1 = Math.toRadians(a[0]);
        double lat2 = Math.toRadians(b[0]);
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b[1] - a[1]);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_NM * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    public static double bearing(double[] from, double[] to) {
        double lat1 = Math.toRadians(from[0]);
        double lat2 = Math.toRadians(to[0]);
        double dLon = Math.toRadians(to[1] - from[1]);
        double y = Math.sin(dLon) * Math.cos(lat2);
        double x = Math.cos(lat1) * Math.sin(lat2) - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static double[] destination(double[] from, double distanceNm, double bearingDeg) {
        double angular = distanceNm / EARTH_RADIUS_NM;
        double theta = Math.toRadians(bearingDeg);
        double lat1 = Math.toRadians(from[0]);
        double lon1 = Math.toRadians(from[1]);
        double lat2 = Math.asin(Math.sin(lat1) * Math.cos(angular)
                + Math.cos(lat1) * Math.sin(angular) * Math.cos(theta));
        double lon2 = lon1 + Math.atan2(Math.sin(theta) * Math.sin(angular) * Math.cos(lat1),
                Math.cos(angular) - Math.sin(lat1) * Math.sin(lat2));
        double lon = Math.toDegrees(lon2);
        if (lon > 180) {
            lon -= 360;
        } else if (lon < -180) {
            lon += 360;
        }
        return new double[] {Math.toDegrees(lat2), lon};
    }
}
