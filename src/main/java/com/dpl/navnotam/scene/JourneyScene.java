package com.dpl.navnotam.scene;

import com.dpl.navnotam.terrain.TerrainService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A voyage or a flight made ready to play: where the ship or aircraft is, which way it points, how steeply it climbs
 * and how far it leans, at evenly spaced moments. The browser only moves a model between two of them, so playing costs
 * it next to nothing, whatever the length of the route.
 */
@Component
public class JourneyScene {

    public static final int MAX_POINTS = 20_000;
    private static final int MIN_FRAMES = 400;
    private static final int MAX_FRAMES = 3000;
    private static final double G = 9.81;

    private final TerrainService terrain;

    public JourneyScene(TerrainService terrain) {
        this.terrain = terrain;
    }

    /** points: {lat, lon, altitude in ft, hours from the start}, in order of time. */
    public record Journey(String kind, List<double[]> points) {
    }

    public Map<String, Object> build(Journey journey) {
        if (journey == null || journey.points() == null || journey.points().size() < 2 || journey.points().size() > MAX_POINTS) {
            throw new IllegalArgumentException("A journey needs from 2 to " + MAX_POINTS + " points.");
        }
        boolean aircraft = switch (journey.kind() == null ? "" : journey.kind()) {
            case "aircraft" -> true;
            case "ship" -> false;
            default -> throw new IllegalArgumentException("The kind must be 'ship' or 'aircraft'.");
        };
        double[][] p = journey.points().toArray(double[][]::new);
        double last = -1e6;
        for (double[] q : p) {
            if (q == null || q.length != 4 || !(Math.abs(q[0]) <= 90) || !(Math.abs(q[1]) <= 1080) || !(Math.abs(q[2]) <= 200_000)
                    || !(q[3] >= last) || !(q[3] < 1e6)) {
                throw new IllegalArgumentException("Each journey point is [lat, lon, altitude ft, hours], in order of time.");
            }
            last = q[3];
        }
        double start = p[0][3];
        double span = p[p.length - 1][3] - start;
        if (!(span > 0)) {
            throw new IllegalArgumentException("The journey takes no time.");
        }
        int n = Math.max(MIN_FRAMES, Math.min(MAX_FRAMES, p.length * 2));
        double[] lat = new double[n];
        double[] lon = new double[n];
        double[] alt = new double[n];
        boolean[] moving = new boolean[n];
        int at = 0;
        for (int i = 0; i < n; i++) {
            double t = start + span * i / (n - 1);
            while (at < p.length - 2 && p[at + 1][3] <= t) {
                at++;
            }
            double[] a = p[at];
            double[] b = p[at + 1];
            double f = b[3] > a[3] ? Math.max(0, Math.min(1, (t - a[3]) / (b[3] - a[3]))) : 1;
            lat[i] = a[0] + (b[0] - a[0]) * f;
            // Points may jump across 180 degrees; the short way round is the one travelled.
            double step = wrap(b[1] - a[1]);
            lon[i] = a[1] + step * f;
            alt[i] = (a[2] + (b[2] - a[2]) * f) * 0.3048;
            moving[i] = Math.abs(b[0] - a[0]) + Math.abs(step) > 1e-7;
        }
        double[] heading = headings(lat, lon, moving, aircraft ? 3 : 2);
        double seconds = span * 3600 / (n - 1);
        double[] pitch = new double[n];
        double[] bank = new double[n];
        double[] height = new double[n];
        for (int i = 0; i < n; i++) {
            if (!aircraft) {
                continue;
            }
            int a = Math.max(0, i - 1);
            int b = Math.min(n - 1, i + 1);
            double metres = metres(lat[a], lon[a], lat[b], lon[b]);
            if (moving[i] && metres > 1) {
                pitch[i] = clamp(Math.toDegrees(Math.atan2(alt[b] - alt[a], metres)) + 1.5, -12, 18);
                double turn = Math.toRadians(wrap(heading[b] - heading[a])) / (seconds * (b - a));
                double speed = metres / (seconds * (b - a));
                bank[i] = clamp(Math.toDegrees(Math.atan(speed * turn / G)), -30, 30);
            }
            // Never under the ground: a planned height near the runway may differ a little from the land model.
            height[i] = Math.max(alt[i], terrain.height(lat[i], wrap(lon[i])));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", journey.kind());
        out.put("startHours", start);
        out.put("hours", span);
        out.put("frames", n);
        out.put("lat", rounded(lat, 1e6));
        for (int i = 0; i < n; i++) {
            lon[i] = wrap(lon[i]);
        }
        out.put("lon", rounded(lon, 1e6));
        out.put("height", rounded(height, 10));
        out.put("heading", rounded(heading, 10));
        if (aircraft) {
            out.put("pitch", rounded(pitch, 10));
            out.put("bank", rounded(bank, 10));
        }
        return out;
    }

    /** The course at each moment, eased through the turns, and held while standing still. */
    private static double[] headings(double[] lat, double[] lon, boolean[] moving, int ease) {
        int n = lat.length;
        double[] raw = new double[n];
        double known = Double.NaN;
        for (int i = 0; i < n; i++) {
            int b = Math.min(n - 1, i + 1);
            int a = b - 1;
            if (moving[i] && metres(lat[a], lon[a], lat[b], lon[b]) > 0.5) {
                known = bearing(lat[a], lon[a], lat[b], lon[b]);
            }
            raw[i] = known;
        }
        for (int i = n - 1; i >= 0; i--) {      // the stretch before the first move looks the way it will leave
            if (Double.isNaN(raw[i])) {
                raw[i] = i + 1 < n && !Double.isNaN(raw[i + 1]) ? raw[i + 1] : 0;
            }
        }
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            double x = 0;
            double y = 0;
            for (int k = Math.max(0, i - ease); k <= Math.min(n - 1, i + ease); k++) {
                x += Math.cos(Math.toRadians(raw[k]));
                y += Math.sin(Math.toRadians(raw[k]));
            }
            out[i] = (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
        }
        return out;
    }

    private static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double a = Math.toRadians(lat1);
        double b = Math.toRadians(lat2);
        double d = Math.toRadians(lon2 - lon1);
        return (Math.toDegrees(Math.atan2(Math.sin(d) * Math.cos(b), Math.cos(a) * Math.sin(b) - Math.sin(a) * Math.cos(b) * Math.cos(d))) + 360) % 360;
    }

    private static double metres(double lat1, double lon1, double lat2, double lon2) {
        double a = Math.toRadians(lat1);
        double b = Math.toRadians(lat2);
        double h = Math.pow(Math.sin((b - a) / 2), 2) + Math.cos(a) * Math.cos(b) * Math.pow(Math.sin(Math.toRadians(lon2 - lon1) / 2), 2);
        return 2 * 6_371_008.8 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /** An angle from -180 up to 180. */
    private static double wrap(double degrees) {
        return ((degrees + 180) % 360 + 360) % 360 - 180;
    }

    private static double clamp(double v, double low, double high) {
        return Math.max(low, Math.min(high, v));
    }

    private static double[] rounded(double[] v, double scale) {
        double[] out = new double[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = Math.round(v[i] * scale) / scale;
        }
        return out;
    }
}
