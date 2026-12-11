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
        boolean alongParallels) {

    public enum Shape { POLYGON, LINE, POINT, CIRCLE }

    public enum LocationSource { COORDINATES, Q_LINE, AERODROME }

    private static final int CIRCLE_SEGMENTS = 64;

    public ParsedArea(String label, Shape shape, List<double[]> vertices, Double radiusNm, LocationSource source) {
        this(label, shape, vertices, radiusNm, source, false);
    }

    /** The shape as drawn and stored, in WKT with longitude first. */
    public String wkt() {
        return switch (shape) {
            case POINT -> "POINT(" + xy(vertices.get(0)) + ")";
            case LINE -> "LINESTRING(" + join(GeoMath.alongGreatCircles(vertices, false), false) + ")";
            case POLYGON -> "POLYGON((" + join(alongParallels ? vertices : GeoMath.alongGreatCircles(vertices, true), true) + "))";
            case CIRCLE -> "POLYGON((" + join(GeoMath.alongGreatCircles(circleRing(), true), true) + "))";
        };
    }

    private List<double[]> circleRing() {
        double[] centre = vertices.get(0);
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
