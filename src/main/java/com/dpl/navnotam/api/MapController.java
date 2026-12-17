package com.dpl.navnotam.api;

import com.dpl.navnotam.config.AppProperties;
import com.dpl.navnotam.geoserver.GeoServerService;
import com.dpl.navnotam.geoserver.RouteDrawing;
import com.dpl.navnotam.serve.ResponseCache;
import com.dpl.navnotam.serve.WarningVersion;
import com.dpl.navnotam.parse.CountryResolver;
import com.dpl.navnotam.ingest.OriginalFileStore;
import com.dpl.navnotam.search.MapExclusions;
import com.dpl.navnotam.search.WarningFilter;
import com.dpl.navnotam.search.WarningQueryService;
import com.dpl.navnotam.tiles.MapInfo;
import com.dpl.navnotam.tiles.MbtilesFile.InvalidMapException;
import com.dpl.navnotam.tiles.MbtilesService;
import com.dpl.navnotam.tiles.OverlayService;
import com.dpl.navnotam.tiles.TileImages;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
public class MapController {

    private static final Set<String> CRS_ALLOWED = Set.of("EPSG:3857", "EPSG:4326");
    private static final int MAX_IMAGE_SIZE = 4096;

    private final MbtilesService tiles;
    private final OverlayService overlays;
    private final GeoServerService geoServer;
    private final WarningQueryService queries;
    private final CountryResolver countries;
    private final OriginalFileStore originals;
    private final AppProperties properties;
    private final ResponseCache cache;
    private final WarningVersion version;

    public MapController(MbtilesService tiles, GeoServerService geoServer, WarningQueryService queries, CountryResolver countries, OriginalFileStore originals, AppProperties properties,
                         OverlayService overlays, ResponseCache cache, WarningVersion version) {
        this.cache = cache;
        this.version = version;
        this.overlays = overlays;
        this.tiles = tiles;
        this.geoServer = geoServer;
        this.queries = queries;
        this.countries = countries;
        this.originals = originals;
        this.properties = properties;
    }

    /**
     * Missing tiles answer 204, so areas beyond a map's coverage show the plain background. The map id
     * changes whenever its file does, so tiles can be cached for a long time.
     */
    @GetMapping("/maps/{mapId:[a-z0-9-]+}/{z:\\d+}/{x:\\d+}/{y:\\d+}")
    public ResponseEntity<byte[]> tile(@PathVariable String mapId, @PathVariable int z, @PathVariable int x, @PathVariable int y) {
        Optional<byte[]> tile = tiles.tile(mapId, z, x, y);
        if (tile.isEmpty()) {
            return ResponseEntity.noContent().cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate()).build();
        }
        if (tiles.isVector(mapId)) {
            // Stored compressed, and sent as stored. The browser unpacks it, so the server never does.
            ResponseEntity.BodyBuilder vector = ResponseEntity.ok()
                    .contentType(TileImages.VECTOR_TILE)
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate());
            String encoding = TileImages.contentEncoding(tile.get());
            if (encoding != null) {
                vector.header(HttpHeaders.CONTENT_ENCODING, encoding);
            }
            return vector.body(tile.get());
        }
        return ResponseEntity.ok()
                .contentType(TileImages.mediaType(tile.get()))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate())
                .body(tile.get());
    }

    /** The picture of a single-image map (a PNG or JPEG placed by its world file). The browser positions it itself. */
    @GetMapping("/maps/{mapId:[a-z0-9-]+}/image")
    public ResponseEntity<org.springframework.core.io.Resource> image(@PathVariable String mapId) {
        Optional<java.nio.file.Path> file = tiles.imageFile(mapId);
        if (file.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        String name = file.get().getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return ResponseEntity.ok()
                .contentType(name.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate())
                .body(new org.springframework.core.io.FileSystemResource(file.get()));
    }

    @GetMapping("/api/maps")
    public Map<String, Object> maps(Authentication viewer) {
        return mapCatalog(viewer);
    }

    /** Picks up files copied into or removed from the maps folder. Administrators only. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/maps/refresh")
    public Map<String, Object> refreshMaps(Authentication viewer) {
        tiles.refresh();
        overlays.refresh();
        return mapCatalog(viewer);
    }

    /** Shapes to draw over the base map: shapefiles and GeoJSON files in the maps folder. */
    @GetMapping("/api/overlays")
    public Map<String, Object> overlays(Authentication viewer) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("overlays", overlays.list());
        body.put("problems", isAdmin(viewer) ? overlays.problems() : List.of());
        return body;
    }

    /** One overlay's shapes and attributes as GeoJSON. The id changes when the file does, so it may be kept a day. */
    @GetMapping("/api/overlays/{id:[a-z0-9-]+}")
    public ResponseEntity<byte[]> overlay(@PathVariable String id) {
        return overlays.geoJson(id)
                .map(bytes -> ResponseEntity.ok().contentType(MediaType.parseMediaType("application/geo+json"))
                        .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate()).body(bytes))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Adds a map from a raw file body, read as a stream so its size is limited only by the configured cap. Administrators only. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value = "/api/maps", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Map<String, Object>> uploadMap(@RequestParam String name, HttpServletRequest request, Authentication viewer) throws IOException {
        try {
            if (OverlayService.isOverlayName(name)) {
                OverlayService.Overlay added = overlays.store(name, request.getInputStream(), request.getContentLengthLong());
                Map<String, Object> body = mapCatalog(viewer);
                body.put("addedOverlay", added);
                return ResponseEntity.ok(body);
            }
            MapInfo added = tiles.store(name, request.getInputStream(), request.getContentLengthLong());
            Map<String, Object> body = mapCatalog(viewer);
            body.put("added", added);
            return ResponseEntity.ok(body);
        } catch (InvalidMapException e) {
            return ResponseEntity.unprocessableContent().body(Map.of("error", e.getMessage()));
        }
    }

    /** Server folders and unusable files are administrator matters, so other accounts do not see them. */
    private Map<String, Object> mapCatalog(Authentication viewer) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("maps", tiles.list());
        body.put("defaultMap", tiles.defaultId());
        if (isAdmin(viewer)) {
            body.put("mapsFolder", tiles.mapsFolder());
            body.put("maxUploadBytes", tiles.maxUploadBytes());
            body.put("problems", tiles.problems());
        } else {
            body.put("problems", List.of());
        }
        return body;
    }

    private static boolean isAdmin(Authentication viewer) {
        return viewer != null && viewer.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    /**
     * WMS proxy. The browser sends the map window and the same filters as the list; the CQL is built
     * here from validated values, and GeoServer's address and credentials stay on the server.
     */
    @GetMapping("/gis/wms")
    public ResponseEntity<byte[]> wms(HttpServletRequest request) {
        Map<String, String> params = window(request);
        String cql = MapExclusions.from(request).narrow(WarningFilter.from(request).toCql());
        // Many people look at the same default view: it is drawn once for all of them, until the warnings change.
        return picture(request, "wms|" + version.current() + "|" + params + "|" + cql, () -> geoServer.getMap(params, cql));
    }

    /**
     * A route or flight plan drawn by GeoServer, for browsers without a graphics card. The query gives the map window
     * as for WMS, the body the shapes (see {@link RouteDrawing}). Nothing is stored.
     */
    @PostMapping("/gis/route")
    public ResponseEntity<byte[]> route(HttpServletRequest request, @org.springframework.web.bind.annotation.RequestBody RouteDrawing.Drawing drawing) {
        Map<String, String> params = window(request);
        if (!"EPSG:3857".equals(params.get("CRS"))) {
            throw new IllegalArgumentException("Unsupported CRS.");
        }
        String[] box = params.get("BBOX").split(",");
        String sld = RouteDrawing.sld(drawing, (Double.parseDouble(box[2]) - Double.parseDouble(box[0])) / Integer.parseInt(params.get("WIDTH")));
        return picture(request, "route|" + params + "|" + ResponseCache.hash(sld.getBytes(java.nio.charset.StandardCharsets.UTF_8)), () -> geoServer.drawRoute(params, sld));
    }

    private interface Painter {
        Optional<byte[]> draw() throws IOException, InterruptedException;
    }

    /** Thrown inside the cache, so that a failed picture is never kept. */
    private static final class NotDrawn extends RuntimeException {
    }

    private ResponseEntity<byte[]> picture(HttpServletRequest request, String key, Painter painter) {
        try {
            return ResponseCache.respond(request, cache.get(key, MediaType.IMAGE_PNG, 60_000, () -> {
                try {
                    return painter.draw().orElseThrow(NotDrawn::new);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new NotDrawn();
                } catch (IOException e) {
                    throw new NotDrawn();
                }
            }), CacheControl.noCache());
        } catch (NotDrawn e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
    }

    /** The map window asked for, checked value by value. */
    private static Map<String, String> window(HttpServletRequest request) {
        String crs = request.getParameter("CRS");
        if (crs == null) {
            crs = "EPSG:3857";
        }
        if (!CRS_ALLOWED.contains(crs)) {
            throw new IllegalArgumentException("Unsupported CRS.");
        }
        int width = imageSize(request.getParameter("WIDTH"));
        int height = imageSize(request.getParameter("HEIGHT"));
        String bbox = request.getParameter("BBOX");
        if (bbox == null || !bbox.matches("-?[0-9.eE+\\-]+(,-?[0-9.eE+\\-]+){3}")) {
            throw new IllegalArgumentException("Invalid BBOX.");
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("SERVICE", "WMS");
        params.put("VERSION", "1.3.0");
        params.put("REQUEST", "GetMap");
        params.put("FORMAT", "image/png");
        params.put("TRANSPARENT", "true");
        params.put("CRS", crs);
        params.put("BBOX", bbox);
        params.put("WIDTH", String.valueOf(width));
        params.put("HEIGHT", String.valueOf(height));
        return params;
    }

    /** Layer feature count from GeoServer WFS, for checking that the map and the list agree. */
    @GetMapping("/gis/count")
    public ResponseEntity<Map<String, Object>> layerCount(HttpServletRequest request) throws IOException, InterruptedException {
        String cql = WarningFilter.from(request).toCql();
        Optional<Long> count = geoServer.countFeatures(cql);
        if (count.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("features", count.get());
        body.put("cql", cql);
        return ResponseEntity.ok(body);
    }

    /**
     * Public, for start scripts, monitoring and load balancers: whether the application, its database and its
     * map layer are up, and nothing else. Without the database it answers 503, so a load balancer sends people
     * to a server that can serve them; without GeoServer the application still works, drawing in the browser.
     */
    @GetMapping("/api/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean database = queries.databaseReachable();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", database ? "UP" : "DOWN");
        body.put("database", database ? "UP" : "DOWN");
        body.put("layerReady", geoServer.available());
        return ResponseEntity.status(database ? 200 : 503).header("Cache-Control", "no-store").body(body);
    }

    @GetMapping("/api/config")
    public Map<String, Object> config(Authentication viewer) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("wmsAvailable", geoServer.available());
        body.put("maxMapFeatures", properties.query().maxMapFeatures());
        body.putAll(mapCatalog(viewer));
        if (isAdmin(viewer)) {
            body.put("archiveFolder", originals.root().toString());
        }
        List<Map<String, String>> countryOptions = new ArrayList<>();
        for (String code : countries.allCodes()) {
            Map<String, String> option = new LinkedHashMap<>();
            option.put("code", code);
            option.put("name", countries.displayName(code));
            countryOptions.add(option);
        }
        body.put("countries", countryOptions);
        return body;
    }

    private static int imageSize(String raw) {
        try {
            int size = Integer.parseInt(raw);
            if (size < 1 || size > MAX_IMAGE_SIZE) {
                throw new IllegalArgumentException("Image size out of range.");
            }
            return size;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid image size.");
        }
    }
}
