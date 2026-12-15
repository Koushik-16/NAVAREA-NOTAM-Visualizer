package com.dpl.navnotam.lanes;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Sea lanes, IMO routeing measures and ports for the chart, and voyages planned along the lanes. Nothing is stored. */
@RestController
public class LanesController {

    static final int MAX_FEATURES = 5000;
    static final int MAX_NETWORK_LINES = 6000;
    static final int MAX_VIA = 20;
    static final int MAX_WAYPOINTS = 450;

    private final SeaLanes lanes;
    private final PortDirectory ports;

    public LanesController(SeaLanes lanes, PortDirectory ports) {
        this.lanes = lanes;
        this.ports = ports;
    }

    @GetMapping("/api/sealanes/info")
    public Map<String, Object> info() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", lanes.available());
        out.put("routeingMeasures", lanes.featureCount());
        out.put("ports", ports.size());
        List<Map<String, String>> passages = new ArrayList<>();
        for (String p : SeaLanes.PASSAGES) {
            passages.add(Map.of("key", p, "name", SeaLanes.passageLabel(p)));
        }
        out.put("passages", passages);
        return out;
    }

    /** IMO routeing measures in the view, and the open-water lane network when the view is small enough. */
    @GetMapping("/api/sealanes")
    public Map<String, Object> view(@RequestParam double west, @RequestParam double south, @RequestParam double east,
                                    @RequestParam double north, @RequestParam(defaultValue = "false") boolean network) {
        if (!(Double.isFinite(west) && Double.isFinite(east) && south >= -90 && north <= 90 && south < north)) {
            throw new IllegalArgumentException("The view is not a box on the chart.");
        }
        if (east < west) {
            east += 360;
        }
        if (east - west > 360) {
            west = -180;
            east = 180;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "FeatureCollection");
        out.put("features", lanes.featuresIn(west, south, east, north, MAX_FEATURES));
        if (network) {
            out.put("network", lanes.networkIn(west, south, east, north, MAX_NETWORK_LINES));
        }
        return out;
    }

    @GetMapping("/api/ports")
    public List<PortDirectory.Port> ports(@RequestParam(defaultValue = "") String q) {
        if (q.length() > 60) {
            throw new IllegalArgumentException("The search is too long.");
        }
        return ports.search(q, 25);
    }

    /** A place for a voyage: a port by UN/LOCODE, or a position. */
    public record Place(String port, Double lat, Double lon, String name) {
    }

    public record AutoInput(Place from, Place to, List<Place> via, List<String> avoid) {
    }

    /**
     * The shortest voyage along the sea lanes, through the places given in order, entering traffic separation schemes
     * in their proper lanes. The waypoints are a proposal for the route form.
     */
    @PostMapping("/api/routes/auto")
    public Map<String, Object> auto(@RequestBody AutoInput input) {
        if (input == null || input.from() == null || input.to() == null) {
            throw new IllegalArgumentException("Give a departure and a destination.");
        }
        List<Place> via = input.via() == null ? List.of() : input.via();
        if (via.size() > MAX_VIA) {
            throw new IllegalArgumentException("At most " + MAX_VIA + " places on the way.");
        }
        Set<String> avoid = new LinkedHashSet<>();
        if (input.avoid() != null) {
            for (String a : input.avoid()) {
                String key = a == null ? "" : a.strip().toLowerCase(Locale.ROOT);
                if (!SeaLanes.PASSAGES.contains(key)) {
                    throw new IllegalArgumentException("Unknown passage: " + (key.length() > 20 ? key.substring(0, 20) : key));
                }
                avoid.add(key);
            }
        }
        List<double[]> stops = new ArrayList<>();
        List<String> names = new ArrayList<>();
        resolve(input.from(), "Departure", stops, names);
        for (int i = 0; i < via.size(); i++) {
            resolve(via.get(i), "Place " + (i + 1) + " on the way", stops, names);
        }
        resolve(input.to(), "Destination", stops, names);

        for (double tolerance : new double[] {0.5, 1, 2, 4, 8}) {
            List<Map<String, Object>> waypoints = new ArrayList<>();
            Set<String> passages = new LinkedHashSet<>();
            Set<String> schemes = new LinkedHashSet<>();
            double length = 0;
            for (int s = 1; s < stops.size(); s++) {
                double[] a = stops.get(s - 1);
                double[] b = stops.get(s);
                SeaLanes.Plan plan = lanes.route(a[0], a[1], b[0], b[1], avoid, tolerance);
                length += plan.lengthNm();
                plan.passages().forEach(p -> passages.add(SeaLanes.passageLabel(p)));
                schemes.addAll(plan.schemes());
                List<double[]> points = plan.points();
                for (int i = s == 1 ? 0 : 1; i < points.size(); i++) {
                    Map<String, Object> w = new LinkedHashMap<>();
                    boolean first = i == 0;
                    boolean last = i == points.size() - 1;
                    w.put("name", first ? names.get(s - 1) : last ? names.get(s) : plan.fixed().contains(i) ? "TSS lane" : null);
                    w.put("lat", Math.round(points.get(i)[0] * 1e5) / 1e5);
                    w.put("lon", Math.round(SeaGeo.normalized(points.get(i)[1]) * 1e5) / 1e5);
                    w.put("legType", "GC");
                    waypoints.add(w);
                }
            }
            if (waypoints.size() <= MAX_WAYPOINTS) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("waypoints", waypoints);
                out.put("lengthNm", length);
                out.put("passages", List.copyOf(passages));
                out.put("schemes", List.copyOf(schemes));
                out.put("simplifiedNm", tolerance);
                out.put("routeingMeasures", lanes.featureCount() > 0);
                return out;
            }
        }
        throw new IllegalArgumentException("The voyage needs more than " + MAX_WAYPOINTS + " waypoints; add places on the way and plan it in parts.");
    }

    private void resolve(Place place, String label, List<double[]> stops, List<String> names) {
        if (place == null) {
            throw new IllegalArgumentException(label + " is missing.");
        }
        if (place.port() != null && !place.port().isBlank()) {
            PortDirectory.Port port = ports.find(place.port())
                    .orElseThrow(() -> new IllegalArgumentException(label + ": no port with that UN/LOCODE."));
            stops.add(new double[] {port.lat(), port.lon()});
            names.add(cut(port.name() + " (" + port.locode() + ")"));
            return;
        }
        if (place.lat() == null || place.lon() == null || !Double.isFinite(place.lat()) || !Double.isFinite(place.lon())
                || Math.abs(place.lat()) > 85 || Math.abs(place.lon()) > 180) {
            throw new IllegalArgumentException(label + " needs a port or a position (85S to 85N, 180W to 180E).");
        }
        stops.add(new double[] {place.lat(), place.lon()});
        names.add(place.name() == null || place.name().isBlank() ? label : cut(place.name().strip()));
    }

    private static String cut(String text) {
        return text.length() > 60 ? text.substring(0, 60) : text;
    }
}
