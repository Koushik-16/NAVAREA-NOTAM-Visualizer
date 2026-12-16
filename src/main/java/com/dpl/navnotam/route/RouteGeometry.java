package com.dpl.navnotam.route;

import com.dpl.navnotam.parse.GeoMath;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/**
 * The path a ship sails along a route: each leg along its great circle (GC, the shortest way) or its rhumb line
 * (RL, a constant course), and at a waypoint with a turn radius an arc from the incoming to the outgoing leg, as
 * a ship turns. Times follow from each leg's speed. js/routes.js draws the same path while a route is edited;
 * this class is the one that is stored and checked against the warnings.
 *
 * <p>Positions are [lat, lon] in degrees. Longitudes continue past 180 rather than jump back by 360, so a route
 * across the antimeridian stays one line.
 */
public final class RouteGeometry {

    /**
     * A route point: legType and speedKn are for the leg from this waypoint to the next. waitHours is the time spent
     * there before sailing on (a port call, an anchorage); at the last waypoint it is not counted.
     */
    public record Waypoint(String name, double lat, double lon, String legType, Double speedKn, double turnRadiusNm, double waitHours) {

        public Waypoint(String name, double lat, double lon, String legType, Double speedKn, double turnRadiusNm) {
            this(name, lat, lon, legType, speedKn, turnRadiusNm, 0);
        }
    }

    /** A point of the sailed path, with the distance and time from the start to it, and the leg it is on. */
    public record PathPoint(double lat, double lon, double nm, double hours, int leg) {
    }

    /**
     * distanceNm and etaHours are where the ship passes the waypoint: at the middle of its turn, if it has one.
     * etdHours is when it sails on, later than etaHours by the waiting time there.
     */
    public record WaypointPass(int index, double distanceNm, double etaHours, double etdHours, int pathIndex) {
    }

    public record Leg(int from, String type, double courseDeg, double distanceNm, double speedKn, double hours) {
    }

    public record Result(List<PathPoint> path, List<WaypointPass> waypoints, List<Leg> legs, double lengthNm, double durationHours) {

        /** The path as WKT with longitude first, split where it crosses the antimeridian so PostGIS reads each part right. */
        public String wkt() {
            List<List<double[]>> parts = new ArrayList<>();
            List<double[]> part = new ArrayList<>();
            Double previous = null;
            for (PathPoint p : path) {
                double lon = normalized(p.lon());
                if (previous != null && Math.abs(lon - previous) > 180) {
                    // Close this part on the antimeridian and open the next from the other side.
                    double edge = previous > 0 ? 180 : -180;
                    double[] last = part.get(part.size() - 1);
                    double t = (edge - last[1]) / (lon + (previous > 0 ? 360 : -360) - last[1]);
                    double lat = last[0] + (p.lat() - last[0]) * t;
                    part.add(new double[] {lat, edge});
                    parts.add(part);
                    part = new ArrayList<>();
                    part.add(new double[] {lat, -edge});
                }
                part.add(new double[] {p.lat(), lon});
                previous = lon;
            }
            parts.add(part);
            StringJoiner lines = new StringJoiner(",", parts.size() == 1 ? "LINESTRING" : "MULTILINESTRING(", parts.size() == 1 ? "" : ")");
            for (List<double[]> line : parts) {
                StringJoiner points = new StringJoiner(",", "(", ")");
                for (double[] p : line) {
                    points.add(String.format(Locale.ROOT, "%.7f %.7f", p[1], p[0]));
                }
                // A part of one point (a route that starts exactly on the antimeridian) is repeated to stay a line.
                if (line.size() == 1) {
                    points.add(String.format(Locale.ROOT, "%.7f %.7f", line.get(0)[1], line.get(0)[0]));
                }
                lines.add(points.toString());
            }
            return lines.toString();
        }

        /** The stored path as one line, longitudes continuing past 180 where it crosses the antimeridian. */
        public String lineWkt() {
            StringJoiner points = new StringJoiner(",", "LINESTRING(", ")");
            for (PathPoint p : path) {
                points.add(String.format(Locale.ROOT, "%.7f %.7f", p.lon(), p.lat()));
            }
            return points.toString();
        }
    }

    /** Longest step of a drawn leg. Short enough that a great circle looks curved, as it is, on a Mercator chart. */
    static final double STEP_NM = 5.0;
    /** Longest step around a turn, in degrees of the turn. */
    static final double ARC_STEP_DEG = 5.0;
    /** A turn's arc may use at most this share of either leg, so a large radius on a short leg stays a turn. */
    static final double MAX_SHARE_OF_LEG = 0.45;
    static final int MAX_PATH_POINTS = 50_000;

    private RouteGeometry() {
    }

    public static Result build(List<Waypoint> waypoints, double defaultSpeedKn) {
        int n = waypoints.size();
        if (n < 2) {
            throw new IllegalArgumentException("A route needs at least two waypoints.");
        }
        List<double[]> at = new ArrayList<>(n);
        double previousLon = waypoints.get(0).lon();
        for (Waypoint w : waypoints) {
            double lon = continuous(w.lon(), previousLon);
            at.add(new double[] {w.lat(), lon});
            previousLon = lon;
        }

        // Where each turn starts (on the incoming leg) and ends (on the outgoing leg), and its arc.
        double[][] turnIn = new double[n][];
        double[][] turnOut = new double[n][];
        List<List<double[]>> arcs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            arcs.add(List.of());
        }
        for (int i = 1; i < n - 1; i++) {
            double radius = waypoints.get(i).turnRadiusNm();
            if (radius <= 0) {
                continue;
            }
            String inType = legType(waypoints.get(i - 1));
            String outType = legType(waypoints.get(i));
            double courseIn = arrivalCourse(at.get(i - 1), at.get(i), inType);
            double courseOut = departureCourse(at.get(i), at.get(i + 1), outType);
            double turn = signedTurn(courseIn, courseOut);
            if (Math.abs(turn) < 0.5 || Math.abs(turn) > 179) {
                continue;
            }
            double half = Math.toRadians(Math.abs(turn) / 2);
            double cut = radius * Math.tan(half);
            double limit = MAX_SHARE_OF_LEG * Math.min(legLength(at.get(i - 1), at.get(i), inType), legLength(at.get(i), at.get(i + 1), outType));
            if (cut > limit) {
                cut = limit;
            }
            if (cut < 1e-4) {
                continue;
            }
            double effectiveRadius = cut / Math.tan(half);
            double[] start = alongFrom(at.get(i), at.get(i - 1), cut, inType);
            double[] end = alongFrom(at.get(i), at.get(i + 1), cut, outType);
            double side = Math.signum(turn);
            double[] centre = GeoMath.destination(start, effectiveRadius, courseIn + 90 * side);
            centre[1] = continuous(centre[1], start[1]);
            double fromBearing = GeoMath.bearing(centre, start);
            double sweep = Math.abs(turn);
            int steps = Math.max(2, (int) Math.ceil(sweep / ARC_STEP_DEG));
            List<double[]> arc = new ArrayList<>(steps + 1);
            for (int k = 0; k <= steps; k++) {
                double[] p = k == 0 ? start : k == steps ? end : GeoMath.destination(centre, effectiveRadius, fromBearing + side * sweep * k / steps);
                arc.add(new double[] {p[0], continuous(p[1], start[1])});
            }
            turnIn[i] = start;
            turnOut[i] = end;
            arcs.set(i, arc);
        }

        List<double[]> points = new ArrayList<>();
        List<Integer> legOf = new ArrayList<>();
        List<Integer> waypointPathIndex = new ArrayList<>();
        points.add(at.get(0));
        legOf.add(0);
        waypointPathIndex.add(0);
        for (int i = 0; i < n - 1; i++) {
            double[] from = turnOut[i] != null ? turnOut[i] : at.get(i);
            double[] to = turnIn[i + 1] != null ? turnIn[i + 1] : at.get(i + 1);
            for (double[] p : legPath(from, to, legType(waypoints.get(i)))) {
                points.add(p);
                legOf.add(i);
            }
            List<double[]> arc = arcs.get(i + 1);
            if (arc.isEmpty()) {
                waypointPathIndex.add(points.size() - 1);
            } else {
                // The first half of a turn is still on the incoming leg; the ship passes the waypoint at its middle.
                int middle = arc.size() / 2;
                for (int k = 1; k < arc.size(); k++) {
                    points.add(arc.get(k));
                    legOf.add(k <= middle ? i : i + 1);
                    if (k == middle) {
                        waypointPathIndex.add(points.size() - 1);
                    }
                }
            }
            if (points.size() > MAX_PATH_POINTS) {
                throw new IllegalArgumentException("This route is too long to draw. Split it into shorter routes.");
            }
        }

        // A wait at a waypoint is a second path point at the same place, later by the waiting time.
        java.util.Map<Integer, Double> waitAt = new java.util.HashMap<>();
        for (int i = 0; i < n - 1; i++) {
            if (waypoints.get(i).waitHours() > 0) {
                waitAt.merge(waypointPathIndex.get(i), waypoints.get(i).waitHours(), Double::sum);
            }
        }
        List<PathPoint> path = new ArrayList<>(points.size() + waitAt.size());
        int[] pathIndexOf = new int[points.size()];
        double nm = 0;
        double hours = 0;
        for (int k = 0; k < points.size(); k++) {
            if (k > 0) {
                double step = GeoMath.distanceNm(points.get(k - 1), points.get(k));
                nm += step;
                hours += step / speedOf(waypoints.get(legOf.get(k)), defaultSpeedKn);
            }
            path.add(new PathPoint(points.get(k)[0], points.get(k)[1], nm, hours, legOf.get(k)));
            pathIndexOf[k] = path.size() - 1;
            Double wait = waitAt.get(k);
            if (wait != null) {
                hours += wait;
                path.add(new PathPoint(points.get(k)[0], points.get(k)[1], nm, hours, legOf.get(k)));
            }
        }

        List<WaypointPass> passes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int index = pathIndexOf[waypointPathIndex.get(i)];
            PathPoint p = path.get(index);
            double wait = i < n - 1 ? waypoints.get(i).waitHours() : 0;
            passes.add(new WaypointPass(i, p.nm(), p.hours(), p.hours() + wait, index));
        }
        List<Leg> legs = new ArrayList<>(n - 1);
        for (int i = 0; i < n - 1; i++) {
            String type = legType(waypoints.get(i));
            double speed = speedOf(waypoints.get(i), defaultSpeedKn);
            double distance = legLength(at.get(i), at.get(i + 1), type);
            legs.add(new Leg(i, type, departureCourse(at.get(i), at.get(i + 1), type), distance, speed, distance / speed));
        }
        return new Result(path, passes, legs, nm, hours);
    }

    static String legType(Waypoint w) {
        return "RL".equals(w.legType()) ? "RL" : "GC";
    }

    private static double speedOf(Waypoint w, double defaultSpeedKn) {
        return w.speedKn() != null && w.speedKn() > 0 ? w.speedKn() : defaultSpeedKn;
    }

    /** The turn from one course to another, -180 to 180 degrees; positive is to starboard. */
    static double signedTurn(double from, double to) {
        double turn = ((to - from) % 360 + 540) % 360 - 180;
        return turn == -180 ? 180 : turn;
    }

    static double departureCourse(double[] from, double[] to, String type) {
        return "RL".equals(type) ? rhumbCourse(from, to) : GeoMath.bearing(from, to);
    }

    /** The course on arriving at {@code to}: on a great circle the reverse of the course from {@code to} back to {@code from}. */
    static double arrivalCourse(double[] from, double[] to, String type) {
        return "RL".equals(type) ? rhumbCourse(from, to) : (GeoMath.bearing(to, from) + 180) % 360;
    }

    static double legLength(double[] from, double[] to, String type) {
        return "RL".equals(type) ? rhumbDistanceNm(from, to) : GeoMath.distanceNm(from, to);
    }

    /** The point {@code distanceNm} from {@code origin} toward {@code toward}, on the leg between them. */
    private static double[] alongFrom(double[] origin, double[] toward, double distanceNm, String type) {
        double[] p = "RL".equals(type)
                ? rhumbDestination(origin, distanceNm, rhumbCourse(origin, toward))
                : GeoMath.destination(origin, distanceNm, GeoMath.bearing(origin, toward));
        return new double[] {p[0], continuous(p[1], origin[1])};
    }

    /** The points after {@code from}, up to and including {@code to}, no more than STEP_NM apart. */
    private static List<double[]> legPath(double[] from, double[] to, String type) {
        if ("RL".equals(type)) {
            double length = rhumbDistanceNm(from, to);
            int steps = Math.max(1, (int) Math.ceil(length / STEP_NM));
            List<double[]> out = new ArrayList<>(steps);
            double y1 = mercatorY(from[0]);
            double y2 = mercatorY(to[0]);
            double dLon = to[1] - from[1];
            for (int k = 1; k <= steps; k++) {
                double f = (double) k / steps;
                // A rhumb line is straight on a Mercator chart.
                out.add(k == steps ? to : new double[] {latitudeOf(y1 + (y2 - y1) * f), from[1] + dLon * f});
            }
            return out;
        }
        return GeoMath.greatCirclePath(from, to, STEP_NM);
    }

    static double rhumbCourse(double[] from, double[] to) {
        double dLon = Math.toRadians(continuous(to[1], from[1]) - from[1]);
        double dPsi = mercatorY(to[0]) - mercatorY(from[0]);
        return (Math.toDegrees(Math.atan2(dLon, dPsi)) + 360) % 360;
    }

    static double rhumbDistanceNm(double[] from, double[] to) {
        double dLat = Math.toRadians(to[0] - from[0]);
        double dLon = Math.toRadians(continuous(to[1], from[1]) - from[1]);
        double dPsi = mercatorY(to[0]) - mercatorY(from[0]);
        double q = Math.abs(dPsi) > 1e-12 ? dLat / dPsi : Math.cos(Math.toRadians(from[0]));
        return Math.sqrt(dLat * dLat + q * q * dLon * dLon) * GeoMath.EARTH_RADIUS_NM;
    }

    static double[] rhumbDestination(double[] from, double distanceNm, double courseDeg) {
        double delta = distanceNm / GeoMath.EARTH_RADIUS_NM;
        double theta = Math.toRadians(courseDeg);
        double lat1 = Math.toRadians(from[0]);
        double dLat = delta * Math.cos(theta);
        double lat2 = Math.max(-Math.PI / 2 + 1e-9, Math.min(Math.PI / 2 - 1e-9, lat1 + dLat));
        double dPsi = mercatorY(Math.toDegrees(lat2)) - mercatorY(from[0]);
        double q = Math.abs(dPsi) > 1e-12 ? (lat2 - lat1) / dPsi : Math.cos(lat1);
        double dLon = delta * Math.sin(theta) / q;
        return new double[] {Math.toDegrees(lat2), from[1] + Math.toDegrees(dLon)};
    }

    private static double mercatorY(double latDeg) {
        double lat = Math.max(-89.9, Math.min(89.9, latDeg));
        return Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2));
    }

    private static double latitudeOf(double mercatorY) {
        return Math.toDegrees(2 * Math.atan(Math.exp(mercatorY)) - Math.PI / 2);
    }

    static double continuous(double lon, double near) {
        while (lon - near > 180) {
            lon -= 360;
        }
        while (lon - near < -180) {
            lon += 360;
        }
        return lon;
    }

    static double normalized(double lon) {
        double value = ((lon + 180) % 360 + 360) % 360 - 180;
        return value == -180 && lon > 0 ? 180 : value;
    }
}
