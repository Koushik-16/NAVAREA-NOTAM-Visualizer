package com.dpl.navnotam.flight;

import java.util.ArrayList;
import java.util.List;

/** Great-circle helpers in nautical miles and degrees true. */
public final class FlightGeo {

    static final double EARTH_NM = 3440.065;

    private FlightGeo() {
    }

    public static double distanceNm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_NM * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Initial great-circle course from the first point to the second, degrees true 0-360. */
    public static double course(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    /** The point a fraction f of the way along the great circle from the first point to the second: [lat, lon]. */
    public static double[] intermediate(double lat1, double lon1, double lat2, double lon2, double f) {
        double p1 = Math.toRadians(lat1);
        double l1 = Math.toRadians(lon1);
        double p2 = Math.toRadians(lat2);
        double l2 = Math.toRadians(lon2);
        double d = distanceNm(lat1, lon1, lat2, lon2) / EARTH_NM;
        if (d < 1e-12) {
            return new double[] {lat1, lon1};
        }
        double a = Math.sin((1 - f) * d) / Math.sin(d);
        double b = Math.sin(f * d) / Math.sin(d);
        double x = a * Math.cos(p1) * Math.cos(l1) + b * Math.cos(p2) * Math.cos(l2);
        double y = a * Math.cos(p1) * Math.sin(l1) + b * Math.cos(p2) * Math.sin(l2);
        double z = a * Math.sin(p1) + b * Math.sin(p2);
        return new double[] {Math.toDegrees(Math.atan2(z, Math.hypot(x, y))), Math.toDegrees(Math.atan2(y, x))};
    }

    /** Points along the great circle no more than stepNm apart, both ends included, longitudes continuous. */
    public static List<double[]> greatCircle(double lat1, double lon1, double lat2, double lon2, double stepNm) {
        double d = distanceNm(lat1, lon1, lat2, lon2);
        int n = Math.max(1, (int) Math.ceil(d / stepNm));
        List<double[]> out = new ArrayList<>(n + 1);
        double previous = lon1;
        for (int i = 0; i <= n; i++) {
            double[] p = intermediate(lat1, lon1, lat2, lon2, (double) i / n);
            p[1] = unwrap(p[1], previous);
            previous = p[1];
            out.add(p);
        }
        return out;
    }

    public static double unwrap(double lon, double near) {
        double v = lon;
        while (v - near > 180) {
            v -= 360;
        }
        while (v - near < -180) {
            v += 360;
        }
        return v;
    }

    public static double normalized(double lon) {
        double v = ((lon + 180) % 360 + 360) % 360 - 180;
        return v == -180 && lon > 0 ? 180 : v;
    }

    /** Smallest angle between two directions, 0-180. */
    public static double angle(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    public static double norm360(double deg) {
        double v = deg % 360;
        return v < 0 ? v + 360 : v;
    }
}
