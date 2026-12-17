package com.dpl.navnotam.geoserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A route or flight plan as a map for GeoServer to draw, for browsers that do not draw on a graphics card. The shapes
 * travel inside the request (a style document with its features in it), so a route that was never saved can be drawn,
 * and nothing is written to the database for it.
 *
 * The browser sends only positions, a kind from the list below and short labels. Colours and widths are decided here,
 * every number is written by this class and every label is escaped, so no text of the browser's becomes part of the
 * style document's structure.
 */
public final class RouteDrawing {

    public record Shape(String kind, String label, List<double[]> points) {
    }

    public record Drawing(List<Shape> shapes) {
    }

    private static final int MAX_SHAPES = 2000;
    private static final int MAX_POINTS = 40_000;
    private static final int MAX_LABEL = 80;
    private static final double EARTH = 6378137.0;

    /** Each kind's look. Drawn in this order, so places lie over lines and lines over areas. */
    private enum Kind {
        corridor("#ff4fd8", 1, "4 4"),
        detour("#39d98a", 3, "10 6"),
        route("#ff4fd8", 3, null),
        rhumb("#ff4fd8", 3, "10 6"),
        plan("#7cf29c", 2.5, null),
        track("#ff9f1c", 2.5, null),
        waypoint("#ff4fd8", 13, null),
        fix("#7cf29c", 9, null),
        pseudo("#ffffff", 8, null);

        final String color;
        final double size;
        final String dash;

        Kind(String color, double size, String dash) {
            this.color = color;
            this.size = size;
            this.dash = dash;
        }

        boolean place() {
            return this == waypoint || this == fix || this == pseudo;
        }
    }

    private RouteDrawing() {
    }

    /**
     * The style document for one picture. metresPerPixel: points closer together than half a pixel are left out, so the
     * longest route stays small. Coordinates are [lon, lat], and may run past 180 degrees where a route does.
     */
    public static String sld(Drawing drawing, double metresPerPixel) {
        if (drawing == null || drawing.shapes() == null || drawing.shapes().isEmpty() || drawing.shapes().size() > MAX_SHAPES) {
            throw new IllegalArgumentException("A drawing needs from 1 to " + MAX_SHAPES + " shapes.");
        }
        Map<Kind, List<String>> features = new java.util.EnumMap<>(Kind.class);
        int points = 0;
        for (Shape shape : drawing.shapes()) {
            Kind kind;
            try {
                kind = Kind.valueOf(shape.kind() == null ? "" : shape.kind());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Unknown kind of shape.");
            }
            if (shape.points() == null || (points += shape.points().size()) > MAX_POINTS) {
                throw new IllegalArgumentException("A drawing may have up to " + MAX_POINTS + " points.");
            }
            String geometry = geometry(kind, shape.points(), Math.max(0, metresPerPixel) / 2);
            if (geometry != null) {
                features.computeIfAbsent(kind, k -> new ArrayList<>())
                        .add("<featureMember><f><geom>" + geometry + "</geom><label>" + escape(shape.label()) + "</label></f></featureMember>");
            }
        }
        StringBuilder sld = new StringBuilder(8192);
        sld.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><StyledLayerDescriptor version=\"1.0.0\" xmlns=\"http://www.opengis.net/sld\"")
                .append(" xmlns:ogc=\"http://www.opengis.net/ogc\" xmlns:gml=\"http://www.opengis.net/gml\">");
        features.forEach((kind, members) -> {
            sld.append("<UserLayer><Name>").append(kind.name()).append("</Name><InlineFeature><FeatureCollection>");
            members.forEach(sld::append);
            sld.append("</FeatureCollection></InlineFeature><UserStyle><FeatureTypeStyle><Rule>").append(symbols(kind))
                    .append("</Rule></FeatureTypeStyle></UserStyle></UserLayer>");
        });
        return sld.append("</StyledLayerDescriptor>").toString();
    }

    private static String geometry(Kind kind, List<double[]> points, double nearest) {
        StringBuilder xy = new StringBuilder();
        double lastX = Double.NaN;
        double lastY = Double.NaN;
        int kept = 0;
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            if (p == null || p.length != 2 || !(Math.abs(p[0]) <= 720) || !(Math.abs(p[1]) <= 90)) {
                throw new IllegalArgumentException("Each point is [longitude, latitude].");
            }
            double x = Math.toRadians(p[0]) * EARTH;
            double y = Math.log(Math.tan(Math.PI / 4 + Math.toRadians(Math.max(-85.05, Math.min(85.05, p[1]))) / 2)) * EARTH;
            boolean last = i == points.size() - 1;
            if (kept > 0 && !last && Math.abs(x - lastX) < nearest && Math.abs(y - lastY) < nearest) {
                continue;
            }
            xy.append(kept++ == 0 ? "" : " ").append(String.format(Locale.ROOT, "%.1f,%.1f", x, y));
            lastX = x;
            lastY = y;
        }
        String coordinates = "<gml:coordinates decimal=\".\" cs=\",\" ts=\" \">" + xy + "</gml:coordinates>";
        String srs = " srsName=\"http://www.opengis.net/gml/srs/epsg.xml#3857\"";
        if (kind.place()) {
            return kept == 1 ? "<gml:Point" + srs + ">" + coordinates + "</gml:Point>" : null;
        }
        if (kind == Kind.corridor) {
            return kept < 4 ? null : "<gml:Polygon" + srs + "><gml:outerBoundaryIs><gml:LinearRing>" + coordinates
                    + "</gml:LinearRing></gml:outerBoundaryIs></gml:Polygon>";
        }
        return kept < 2 ? null : "<gml:LineString" + srs + ">" + coordinates + "</gml:LineString>";
    }

    private static String symbols(Kind kind) {
        if (kind == Kind.corridor) {
            return "<PolygonSymbolizer><Fill>" + css("fill", kind.color) + css("fill-opacity", "0.08") + "</Fill><Stroke>" + css("stroke", kind.color)
                    + css("stroke-opacity", "0.6") + css("stroke-width", "1") + css("stroke-dasharray", kind.dash) + "</Stroke></PolygonSymbolizer>";
        }
        if (kind.place()) {
            boolean square = kind == Kind.pseudo;
            return "<PointSymbolizer><Graphic><Mark><WellKnownName>" + (square ? "square" : "circle") + "</WellKnownName><Fill>" + css("fill", kind.color)
                    + "</Fill><Stroke>" + css("stroke", kind == Kind.waypoint ? "#ffffff" : "#000000") + css("stroke-width", kind == Kind.waypoint ? "2" : "1.5")
                    + "</Stroke></Mark><Size>" + kind.size + "</Size></Graphic></PointSymbolizer>"
                    + text(11, "<PointPlacement><AnchorPoint><AnchorPointX>0</AnchorPointX><AnchorPointY>0</AnchorPointY></AnchorPoint>"
                    + "<Displacement><DisplacementX>9</DisplacementX><DisplacementY>6</DisplacementY></Displacement></PointPlacement>", "#000000");
        }
        String line = "<LineSymbolizer><Stroke>" + css("stroke", "#000000") + css("stroke-opacity", "0.55") + css("stroke-width", String.valueOf(kind.size + 3))
                + css("stroke-linecap", "round") + css("stroke-linejoin", "round") + "</Stroke></LineSymbolizer>"
                + "<LineSymbolizer><Stroke>" + css("stroke", kind.color) + css("stroke-width", String.valueOf(kind.size))
                + (kind.dash == null ? css("stroke-linecap", "round") : css("stroke-dasharray", kind.dash)) + css("stroke-linejoin", "round") + "</Stroke></LineSymbolizer>";
        return line + text(11, "<LinePlacement><PerpendicularOffset>12</PerpendicularOffset></LinePlacement>", "#3c0834");
    }

    private static String text(int size, String placement, String halo) {
        return "<TextSymbolizer><Label><ogc:PropertyName>label</ogc:PropertyName></Label><Font>" + css("font-family", "SansSerif") + css("font-size", String.valueOf(size))
                + css("font-weight", "bold") + "</Font><LabelPlacement>" + placement + "</LabelPlacement><Halo><Radius>1.5</Radius><Fill>" + css("fill", halo)
                + css("fill-opacity", "0.85") + "</Fill></Halo><Fill>" + css("fill", "#ffffff") + "</Fill><VendorOption name=\"followLine\">false</VendorOption></TextSymbolizer>";
    }

    private static String css(String name, String value) {
        return "<CssParameter name=\"" + name + "\">" + value + "</CssParameter>";
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        text.codePoints().limit(MAX_LABEL).forEach(c -> {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> {
                    if (c >= 0x20 && c != 0xFFFE && c != 0xFFFF && !(c >= 0xD800 && c <= 0xDFFF)) {
                        out.appendCodePoint(c);
                    }
                }
            }
        });
        return out.toString();
    }
}
