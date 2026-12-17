package com.dpl.navnotam.parse;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/**
 * One drawable shape. Vertices are [lat, lon] in published order; a circle holds its centre.
 *
 * <p>Edges between vertices follow great circles, the shortest path over the Earth, except for an area
 * given as a band of latitudes and longitudes ("16-44N TO 16-54N AND 070-41E TO 070-56E"), whose north and
 * south edges are parallels of latitude by definition.
 */
public record ParsedArea(
        String label,
        Shape shape,
        List<double[]> vertices,
        Double radiusNm,
        LocationSource source,
        boolean alongParallels,
        String note) {

    public enum Shape { POLYGON, LINE, POINT, CIRCLE }

    public enum LocationSource { COORDINATES, Q_LINE, AERODROME }

    private static final int CIRCLE_SEGMENTS = 64;

    public ParsedArea(String label, Shape shape, List<double[]> vertices, Double radiusNm, LocationSource source) {
        this(label, shape, vertices, radiusNm, source, false, null);
    }

    public ParsedArea(String label, Shape shape, List<double[]> vertices, Double radiusNm, LocationSource source, boolean alongParallels) {
        this(label, shape, vertices, radiusNm, source, alongParallels, null);
    }

    /**
     * SQL that turns the WKT in the given column into a geometry. A corridor arrives as overlapping pieces, which are
     * merged into one outline; anything else is only repaired.
     */
    public static String geometrySql(String column) {
        return "CASE WHEN left(" + column + ", 5) = 'MULTI' THEN ST_UnaryUnion(ST_GeomFromText(" + column + ", 4326)) "
                + "ELSE ST_MakeValid(ST_GeomFromText(" + column + ", 4326)) END";
    }

    /** The same for a bound parameter. */
    public static final String GEOMETRY_OF_PARAMETER = "(SELECT " + geometrySql("v.wkt") + " FROM (SELECT ?::text AS wkt) v)";

    /** The shape as drawn and stored, in WKT with longitude first. */
    public String wkt() {
        return switch (shape) {
            case POINT -> "POINT(" + xy(vertices.get(0)) + ")";
            case LINE -> radiusNm != null ? corridor()
                    : "LINESTRING(" + join(GeoMath.alongGreatCircles(vertices, false), false) + ")";
            case POLYGON -> "POLYGON((" + join(alongParallels ? vertices : GeoMath.alongGreatCircles(vertices, true), true) + "))";
            case CIRCLE -> "POLYGON((" + join(GeoMath.alongGreatCircles(circleRing(), true), true) + "))";
        };
    }

    /** The area within radiusNm either side of a line: a strip along each leg and a circle at each point, overlapping. */
    private String corridor() {
        StringJoiner parts = new StringJoiner(",", "MULTIPOLYGON(", ")");
        List<double[]> path = GeoMath.alongGreatCircles(vertices, false);
        for (int i = 1; i < path.size(); i++) {
            double[] a = path.get(i - 1);
            double[] b = path.get(i);
            double out = GeoMath.bearing(a, b);
            double back = GeoMath.bearing(b, a);
            parts.add("((" + join(near(a[1], List.of(GeoMath.destination(a, radiusNm, out - 90), GeoMath.destination(b, radiusNm, back + 90),
                    GeoMath.destination(b, radiusNm, back - 90), GeoMath.destination(a, radiusNm, out + 90))), true) + "))");
        }
        for (double[] point : vertices) {
            parts.add("((" + join(near(point[1], circleRing(point)), true) + "))");
        }
        return parts.toString();
    }

    /** The same points with longitudes continuing from lon, so a corridor across the antimeridian stays together. */
    private static List<double[]> near(double lon, List<double[]> points) {
        List<double[]> out = new ArrayList<>(points.size());
        for (double[] p : points) {
            double x = p[1];
            while (x - lon > 180) {
                x -= 360;
            }
            while (x - lon < -180) {
                x += 360;
            }
            out.add(new double[] {p[0], x});
        }
        return out;
    }

    private List<double[]> circleRing() {
        return circleRing(vertices.get(0));
    }

    private List<double[]> circleRing(double[] centre) {
        List<double[]> ring = new ArrayList<>(CIRCLE_SEGMENTS);
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (int i = 0; i < CIRCLE_SEGMENTS; i++) {
            double[] point = GeoMath.destination(centre, radiusNm, i * 360.0 / CIRCLE_SEGMENTS);
            ring.add(point);
            min = Math.min(min, point[1]);
            max = Math.max(max, point[1]);
        }
        // A circle over the antimeridian keeps its eastern longitudes past 180, so the ring stays whole.
        if (max - min > 180) {
            for (double[] point : ring) {
                if (point[1] < 0) {
                    point[1] += 360;
                }
            }
        }
        return ring;
    }

    private static String join(List<double[]> points, boolean close) {
        StringJoiner joiner = new StringJoiner(",");
        for (double[] point : points) {
            joiner.add(xy(point));
        }
        if (close) {
            joiner.add(xy(points.get(0)));
        }
        return joiner.toString();
    }

    private static String xy(double[] latLon) {
        return String.format(Locale.ROOT, "%.7f %.7f", latLon[1], latLon[0]);
    }
}
