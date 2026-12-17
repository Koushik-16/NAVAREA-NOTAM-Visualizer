package com.dpl.navnotam.api;

import com.dpl.navnotam.config.AppProperties;
import com.dpl.navnotam.search.MapExclusions;
import com.dpl.navnotam.search.WarningFilter;
import com.dpl.navnotam.search.WarningQueryService;
import com.dpl.navnotam.serve.ResponseCache;
import com.dpl.navnotam.serve.WarningVersion;
import com.dpl.navnotam.search.WarningWorkbook;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/warnings")
public class WarningController {

    private static final String GEOJSON = "application/geo+json";

    private final WarningQueryService queries;
    private final AppProperties properties;
    private final WarningWorkbook workbook;
    private final com.dpl.navnotam.search.S124Writer s124;
    private final ResponseCache cache;
    private final WarningVersion version;
    private final tools.jackson.databind.json.JsonMapper json;

    public WarningController(WarningQueryService queries, AppProperties properties, WarningWorkbook workbook,
                             com.dpl.navnotam.search.S124Writer s124, ResponseCache cache, WarningVersion version,
                             tools.jackson.databind.json.JsonMapper json) {
        this.json = json;
        this.cache = cache;
        this.version = version;
        this.queries = queries;
        this.properties = properties;
        this.workbook = workbook;
        this.s124 = s124;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request,
                                    @RequestParam(defaultValue = "recent") String sort,
                                    @RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "50") int size) {
        WarningQueryService.Page page = queries.list(WarningFilter.from(request), parseSort(sort), cursor, size);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", page.items());
        body.put("nextCursor", page.nextCursor());
        return body;
    }

    /** Kept at most this long: whether a warning is in force depends on the time as well as on what is stored. */
    static final long KEEP_MS = 20_000;

    @GetMapping("/facets")
    public ResponseEntity<byte[]> facets(HttpServletRequest request) {
        WarningFilter filter = WarningFilter.from(request);
        MapExclusions exclusions = MapExclusions.from(request);
        return ResponseCache.respond(request, cache.get("facets|" + version.current() + "|" + filter.key() + "|" + exclusions.sql("w", "a"), MediaType.APPLICATION_JSON, KEEP_MS,
                () -> json.writeValueAsBytes(queries.facets(filter, exclusions))), CacheControl.noCache());
    }

    @GetMapping("/extent")
    public ResponseEntity<double[]> extent(HttpServletRequest request) {
        return queries.extent(WarningFilter.from(request), MapExclusions.from(request)).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/{id:\\d+}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable long id) {
        return queries.detail(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/at")
    public List<Map<String, Object>> at(HttpServletRequest request,
                                        @RequestParam double lon,
                                        @RequestParam double lat,
                                        @RequestParam(defaultValue = "0.01") double tolerance) {
        return queries.at(WarningFilter.from(request), MapExclusions.from(request), lon, lat, tolerance);
    }

    @GetMapping(value = "/geojson", produces = {GEOJSON, "application/json"})
    public ResponseEntity<byte[]> geoJson(HttpServletRequest request) {
        WarningFilter filter = WarningFilter.from(request);
        MapExclusions exclusions = MapExclusions.from(request);
        // The same shapes for everyone with the same filters, so they are made once for all of them.
        return ResponseCache.respond(request, cache.get("geojson|" + version.current() + "|" + filter.key() + "|" + exclusions.sql("w", "a"), MediaType.parseMediaType(GEOJSON), KEEP_MS,
                () -> queries.geoJson(filter, exclusions, properties.query().maxMapFeatures()).getBytes(StandardCharsets.UTF_8)), CacheControl.noCache());
    }

    @GetMapping(value = "/export.geojson", produces = GEOJSON)
    public ResponseEntity<String> exportGeoJson(HttpServletRequest request) {
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"navnotam-warnings.geojson\"")
                .body(queries.geoJson(WarningFilter.from(request), MapExclusions.NONE, properties.query().maxExportFeatures()));
    }

    /** The filtered NAVAREA, coastal and NAVTEX warnings as IHO S-124 (GML), for ECDIS and other offices. */
    @GetMapping(value = "/export.s124.gml", produces = "application/gml+xml")
    public void exportS124(HttpServletRequest request, HttpServletResponse response) throws IOException {
        WarningFilter filter = WarningFilter.from(request);
        response.setContentType("application/gml+xml");
        response.setHeader("Content-Disposition", "attachment; filename=\"navnotam-warnings.s124.gml\"");
        try {
            s124.write(filter, response.getOutputStream());
        } catch (javax.xml.stream.XMLStreamException e) {
            throw new IOException("The S-124 file could not be written.", e);
        }
    }

    @GetMapping("/export.xlsx")
    public void exportExcel(HttpServletRequest request, HttpServletResponse response) throws IOException {
        WarningFilter filter = WarningFilter.from(request);
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename=\"navnotam-warnings.xlsx\"");
        workbook.write(filter, response.getOutputStream());
    }

    @GetMapping("/export.csv")
    public void exportCsv(HttpServletRequest request, HttpServletResponse response) throws IOException {
        WarningFilter filter = WarningFilter.from(request);
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Content-Disposition", "attachment; filename=\"navnotam-warnings.csv\"");
        PrintWriter out = response.getWriter();
        out.println("identifier,type,status,severity,category,place,location,countries,issued,valid_from,valid_to,permanent,lower,upper,area_km2,text");
        queries.export(filter, rs -> {
            Array countries = rs.getArray("countries");
            out.println(String.join(",",
                    csv(rs.getString("identifier")), csv(rs.getString("warning_type")), csv(rs.getString("status")),
                    csv(rs.getString("severity")), csv(rs.getString("category")), csv(rs.getString("place")),
                    csv(rs.getString("location_icao")),
                    csv(String.join(" ", Arrays.stream((Object[]) countries.getArray()).map(String::valueOf).toList())),
                    csv(time(rs.getTimestamp("issued_at"))), csv(time(rs.getTimestamp("valid_from"))),
                    csv(time(rs.getTimestamp("valid_to"))), csv(String.valueOf(rs.getBoolean("permanent"))),
                    csv(rs.getString("lower_limit")), csv(rs.getString("upper_limit")),
                    csv(rs.getObject("area_km2") == null ? "" : String.format(Locale.ROOT, "%.2f", rs.getDouble("area_km2"))), csv(rs.getString("body"))));
        });
        out.flush();
    }

    private static String time(Timestamp timestamp) {
        return timestamp == null ? "" : timestamp.toInstant().toString();
    }

    /** Quotes for CSV, and defuses leading characters that spreadsheets would run as a formula. */
    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        String safe = value;
        if (!safe.isEmpty() && "=+-@".indexOf(safe.charAt(0)) >= 0) {
            safe = "'" + safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private static WarningQueryService.Sort parseSort(String sort) {
        try {
            return WarningQueryService.Sort.valueOf(sort.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Sort must be 'recent' or 'severity'.");
        }
    }
}
