package com.dpl.navnotam.scene;

import com.dpl.navnotam.config.AppProperties;
import com.dpl.navnotam.lanes.LanesController;
import com.dpl.navnotam.lanes.PortDirectory;
import com.dpl.navnotam.parse.AerodromeDirectory;
import com.dpl.navnotam.search.MapExclusions;
import com.dpl.navnotam.search.WarningFilter;
import com.dpl.navnotam.search.WarningQueryService;
import com.dpl.navnotam.serve.ResponseCache;
import com.dpl.navnotam.serve.WarningVersion;
import com.dpl.navnotam.terrain.TerrainService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything on the 3D globe, prepared by the server and the same for everyone: the shapes of the warnings, the
 * movement of a voyage or flight, and the ports and airports to stand on the ground. For anyone signed in.
 */
@RestController
@RequestMapping("/api/scene")
public class SceneController {

    /** Whether a warning is in force depends on the time as well as on what is stored. */
    private static final long KEEP_MS = 20_000;
    private static final int MAX_STRUCTURES = 60;
    private static final MediaType BINARY = MediaType.APPLICATION_OCTET_STREAM;

    private final WarningScene warnings;
    private final JourneyScene journeys;
    private final WarningQueryService queries;
    private final AppProperties properties;
    private final ResponseCache cache;
    private final WarningVersion version;
    private final TerrainService terrain;
    private final PortDirectory ports;
    private final AerodromeDirectory aerodromes;
    private final JsonMapper json;

    public SceneController(WarningScene warnings, JourneyScene journeys, WarningQueryService queries, AppProperties properties, ResponseCache cache,
                           WarningVersion version, TerrainService terrain, PortDirectory ports, AerodromeDirectory aerodromes, JsonMapper json) {
        this.warnings = warnings;
        this.journeys = journeys;
        this.queries = queries;
        this.properties = properties;
        this.cache = cache;
        this.version = version;
        this.terrain = terrain;
        this.ports = ports;
        this.aerodromes = aerodromes;
        this.json = json;
    }

    /** The warnings as 3D shapes (see {@link WarningScene}), with the same filters as the list and the chart. */
    @GetMapping("/warnings")
    public ResponseEntity<byte[]> warnings(HttpServletRequest request, @RequestParam(defaultValue = "true") boolean volumes) {
        WarningFilter filter = WarningFilter.from(request);
        MapExclusions exclusions = MapExclusions.from(request);
        String key = "scene|" + version.current() + "|" + terrain.version() + "|" + volumes + "|" + filter.key() + "|" + exclusions.sql("w", "a");
        return ResponseCache.respond(request, cache.get(key, BINARY, KEEP_MS,
                () -> warnings.build(queries.geoJson(filter, exclusions, properties.query().maxMapFeatures()), volumes)), CacheControl.noCache());
    }

    /** A voyage or flight ready to play (see {@link JourneyScene}). Nothing is stored; the same route is worked out once. */
    @PostMapping("/journey")
    public ResponseEntity<byte[]> journey(HttpServletRequest request, @RequestBody JourneyScene.Journey journey) {
        String key = "journey|" + terrain.version() + "|" + ResponseCache.hash(json.writeValueAsBytes(journey));
        return ResponseCache.respond(request, cache.get(key, MediaType.APPLICATION_JSON, 600_000, () -> json.writeValueAsBytes(journeys.build(journey))),
                CacheControl.noStore());
    }

    /** Ports and airports inside a box, with the height of the ground they stand on; the larger ones when there are many. */
    @GetMapping("/structures")
    public ResponseEntity<byte[]> structures(HttpServletRequest request, @RequestParam double west, @RequestParam double south,
                                             @RequestParam double east, @RequestParam double north) {
        LanesController.checkBox(west, south, east, north);
        // Rounded outwards to whole tenths of a degree, so that views close to each other share one answer.
        double w = Math.max(-180, Math.floor(west * 10) / 10);
        double s = Math.max(-90, Math.floor(south * 10) / 10);
        double e = Math.min(180, Math.ceil(east * 10) / 10);
        double n = Math.min(90, Math.ceil(north * 10) / 10);
        String key = "structures|" + terrain.version() + "|" + w + "|" + s + "|" + e + "|" + n;
        return ResponseCache.respond(request, cache.get(key, MediaType.APPLICATION_JSON, 3_600_000, () -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (AerodromeDirectory.Aerodrome a : aerodromes.within(w, s, e, n, false, MAX_STRUCTURES / 2)) {
                out.add(structure("airport", a.icao(), a.name(), a.lat(), a.lon()));
            }
            for (PortDirectory.Port p : ports.within(w, s, e, n, MAX_STRUCTURES / 2)) {
                out.add(structure("port", p.locode(), p.name(), p.lat(), p.lon()));
            }
            return json.writeValueAsBytes(out);
        }), CacheControl.noCache());
    }

    private Map<String, Object> structure(String kind, String id, String name, double lat, double lon) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", kind);
        row.put("id", id);
        row.put("name", name);
        row.put("lat", lat);
        row.put("lon", lon);
        row.put("height", Math.round(Math.max(0, terrain.height(lat, lon))));
        row.put("heading", "port".equals(kind) ? seaward(lat, lon) : 0);
        return row;
    }

    /** The compass direction with the deepest water near a port: its quay faces that way. */
    private int seaward(double lat, double lon) {
        int best = 180;
        double lowest = Double.MAX_VALUE;
        for (int course = 0; course < 360; course += 30) {
            double sum = 0;
            for (double km : new double[] {1.5, 3, 6}) {
                double north = km / 111.2 * Math.cos(Math.toRadians(course));
                double east = km / 111.2 * Math.sin(Math.toRadians(course)) / Math.max(0.05, Math.cos(Math.toRadians(lat)));
                // Deep water far out counts no more than shallow water close by.
                sum += Math.max(-20, Math.min(50, terrain.height(Math.max(-90, Math.min(90, lat + north)), Math.max(-180, Math.min(180, lon + east)))));
            }
            if (sum < lowest) {
                lowest = sum;
                best = course;
            }
        }
        return best;
    }
}
