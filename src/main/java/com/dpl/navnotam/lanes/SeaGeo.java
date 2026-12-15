package com.dpl.navnotam.lanes;

/**
 * Small spherical and local-plane helpers in nautical miles. Positions are latitude, longitude in degrees. Local
 * plane: x east and y north in NM around a reference latitude, longitudes unwrapped near a reference longitude.
 */
final class SeaGeo {

    static final double EARTH_NM = 3440.065;

    private SeaGeo() {
    }

    static double distanceNm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_NM * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Initial great-circle course in degrees true. */
    static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    /** The smallest angle between two courses, 0 to 180. */
    static double angleBetween(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    static double unwrap(double lon, double near) {
        double v = lon;
        while (v - near > 180) {
            v -= 360;
        }
        while (v - near < -180) {
            v += 360;
        }
        return v;
    }

    static double normalized(double lon) {
        double v = ((lon + 180) % 360 + 360) % 360 - 180;
        return v == -180 && lon > 0 ? 180 : v;
    }

    /** A local plane around (lat0, lon0): x, y in NM. */
    record Plane(double lat0, double lon0, double cos) {

        static Plane at(double lat0, double lon0) {
            return new Plane(lat0, lon0, Math.max(0.05, Math.cos(Math.toRadians(lat0))));
        }

        double x(double lon) {
            return (unwrap(lon, lon0) - lon0) * 60 * cos;
        }

        double y(double lat) {
            return (lat - lat0) * 60;
        }
    }

    /** Distance in NM from point p to segment ab, all in one plane (x, y). */
    static double pointSegment(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double len2 = dx * dx + dy * dy;
        double t = len2 < 1e-12 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / len2));
        return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
    }

    /** The parameter t along segment ab where it crosses segment cd, or -1 when they do not cross. */
    static double crossing(double ax, double ay, double bx, double by, double cx, double cy, double dx, double dy) {
        double rx = bx - ax;
        double ry = by - ay;
        double sx = dx - cx;
        double sy = dy - cy;
        double denominator = rx * sy - ry * sx;
        if (Math.abs(denominator) < 1e-12) {
            return -1;
        }
        double t = ((cx - ax) * sy - (cy - ay) * sx) / denominator;
        double u = ((cx - ax) * ry - (cy - ay) * rx) / denominator;
        return t >= 0 && t <= 1 && u >= 0 && u <= 1 ? t : -1;
    }

    /** Whether (x, y) is inside the ring given as parallel x and y arrays (even-odd rule). */
    static boolean inside(double x, double y, double[] xs, double[] ys) {
        boolean in = false;
        for (int i = 0, j = xs.length - 1; i < xs.length; j = i++) {
            if ((ys[i] > y) != (ys[j] > y) && x < (xs[j] - xs[i]) * (y - ys[i]) / (ys[j] - ys[i]) + xs[i]) {
                in = !in;
            }
        }
        return in;
    }
}
