package com.dpl.navnotam.geoserver;

import com.dpl.navnotam.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * Publishes the warning layer on GeoServer through its REST API and proxies WMS requests to it.
 * Provisioning is idempotent and re-checked periodically, so GeoServer may start before or after
 * this application, or restart at any time. While it is down, the frontend draws from GeoJSON.
 */
@Service
public class GeoServerService {

    public static final String LAYER = "warning_areas";
    private static final String STORE = "navnotam_postgis";
    private static final String STYLE = "warning_severity";
    private static final String VIEW = "v_warning_area";

    private static final Logger log = LoggerFactory.getLogger(GeoServerService.class);

    private final AppProperties.Geoserver config;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String authorization;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final String applicationDbUser;
    private volatile boolean published;

    public GeoServerService(AppProperties properties, org.springframework.jdbc.core.JdbcTemplate jdbc,
                            @org.springframework.beans.factory.annotation.Value("${spring.datasource.username}") String applicationDbUser) {
        this.config = properties.geoserver();
        this.jdbc = jdbc;
        this.applicationDbUser = applicationDbUser;
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(
                (config.username() + ":" + config.password()).getBytes(StandardCharsets.UTF_8));
    }

    /** A database account name: letters, digits and underscores, so it can stand in a GRANT statement as it is. */
    private static final java.util.regex.Pattern ROLE_NAME = java.util.regex.Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /**
     * When GeoServer has a database account of its own (as start.ps1 sets up), that account may read the one view
     * it publishes and nothing else, so a fault in GeoServer could never change or read the rest of the database.
     * Granted again on every connect, because a migration that rebuilds the view drops the grant with it.
     */
    private void grantReadAccess() {
        String gisUser = config.dbUser();
        if (gisUser == null || gisUser.equals(applicationDbUser)) {
            return;
        }
        if (!ROLE_NAME.matcher(gisUser).matches() || !ROLE_NAME.matcher(config.dbSchema()).matches()) {
            throw new IllegalStateException("The GeoServer database account name may hold only a-z, 0-9 and _.");
        }
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ?)", Boolean.class, gisUser);
        if (!Boolean.TRUE.equals(exists)) {
            log.warn("GeoServer's database account {} does not exist; GeoServer will not be able to read the map layer.", gisUser);
            return;
        }
        jdbc.execute("GRANT USAGE ON SCHEMA " + config.dbSchema() + " TO " + gisUser);
        jdbc.execute("GRANT SELECT ON " + config.dbSchema() + "." + VIEW + " TO " + gisUser);
    }

    public boolean available() {
        return config.enabled() && published;
    }

    /** How the GeoServer layer took a change to the stored warnings. */
    public enum LayerUpdate { UPDATED, PENDING, OFF }

    /** Set when stored warnings changed while GeoServer could not be told; retried with the next refresh. */
    private volatile boolean refreshPending;

    /**
     * Called after warnings are stored or changed. GeoServer reads the shapes from the database view as they
     * are, so the new polygons, lines and points are already there; this clears any tiles GeoWebCache kept
     * for the layer and then asks GeoServer itself how many shapes it now serves, which must match the
     * database. If GeoServer cannot be reached the update is kept and done once it is back.
     */
    public LayerUpdate dataChanged(long expectedShapes) {
        if (!config.enabled()) {
            return LayerUpdate.OFF;
        }
        if (!published) {
            refreshPending = true;
            return LayerUpdate.PENDING;
        }
        try {
            truncateTileCache();
            Optional<Long> served = countFeatures("INCLUDE");
            if (served.isPresent() && served.get() == expectedShapes) {
                refreshPending = false;
                log.info("GeoServer layer {}:{} now serves {} shapes", config.workspace(), LAYER, expectedShapes);
                return LayerUpdate.UPDATED;
            }
            log.warn("GeoServer layer serves {} shapes, the database holds {}; retrying shortly", served.orElse(-1L), expectedShapes);
        } catch (IOException | IllegalStateException e) {
            log.warn("Could not refresh the GeoServer layer, retrying shortly: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        refreshPending = true;
        return LayerUpdate.PENDING;
    }

    /** Drops cached tiles of the layer, when GeoWebCache has any. A layer without a cache is fine as it is. */
    private void truncateTileCache() throws IOException, InterruptedException {
        String body = "<truncateLayer><layerName>" + config.workspace() + ":" + LAYER + "</layerName></truncateLayer>";
        HttpResponse<String> response = rest("POST", "/gwc/rest/masstruncate", body, "text/xml");
        if (response.statusCode() >= 500) {
            throw new IllegalStateException("GeoWebCache could not drop the layer's tiles (" + response.statusCode() + ")");
        }
    }

    public boolean refreshPending() {
        return refreshPending;
    }

    @Scheduled(initialDelay = 2_000, fixedDelay = 60_000)
    public void refresh() {
        if (!config.enabled()) {
            return;
        }
        boolean wasPublished = published;
        try {
            provision(!wasPublished);
            published = true;
            if (!wasPublished) {
                log.info("GeoServer layer {}:{} is published", config.workspace(), LAYER);
                // Shapes may have changed while GeoServer was away, for example redrawn by a database migration.
                truncateTileCache();
            }
        } catch (IOException | IllegalStateException e) {
            published = false;
            if (wasPublished) {
                log.warn("GeoServer became unavailable, map falls back to GeoJSON: {}", e.toString());
            } else {
                log.debug("GeoServer not ready: {}", e.getMessage());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Creates whatever is missing. When (re)connecting, it also rewrites the store's connection settings,
     * so a changed database password reaches GeoServer, and re-reads the layer's columns from the view.
     * Not every minute, since rewriting the store restarts its database connections.
     */
    private void provision(boolean connecting) throws IOException, InterruptedException {
        if (connecting) {
            grantReadAccess();
        }
        String ws = config.workspace();
        ensure("/rest/workspaces/" + ws, "/rest/workspaces", "{\"workspace\":{\"name\":\"" + ws + "\"}}", "application/json");
        String storePath = "/rest/workspaces/" + ws + "/datastores/" + STORE;
        boolean created = ensure(storePath, "/rest/workspaces/" + ws + "/datastores", dataStoreJson(), "application/json");
        if (connecting && !created) {
            expectOk(rest("PUT", storePath, dataStoreJson(), "application/json"), "update the data store");
        }

        String sld = new String(new ClassPathResource("geoserver/" + STYLE + ".sld").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stylePath = "/rest/workspaces/" + ws + "/styles/" + STYLE;
        if (rest("GET", stylePath + ".json", null, null).statusCode() == 404) {
            expectOk(rest("POST", "/rest/workspaces/" + ws + "/styles?name=" + STYLE, sld, "application/vnd.ogc.sld+xml"), "create style");
        } else {
            expectOk(rest("PUT", stylePath, sld, "application/vnd.ogc.sld+xml"), "update style");
        }

        String layerPath = storePath + "/featuretypes/" + LAYER;
        boolean layerCreated = ensure(layerPath, storePath + "/featuretypes", featureTypeJson(), "application/json");
        if (connecting && !layerCreated) {
            expectOk(rest("PUT", layerPath + "?recalculate=attribute", featureTypeJson(), "application/json"), "refresh the layer's columns");
        }

        String layerJson = "{\"layer\":{\"defaultStyle\":{\"name\":\"" + ws + ":" + STYLE + "\"}}}";
        expectOk(rest("PUT", "/rest/layers/" + ws + ":" + LAYER, layerJson, "application/json"), "assign style");
    }

    private String dataStoreJson() {
        return """
                {"dataStore":{"name":"%s","connectionParameters":{"entry":[
                {"@key":"dbtype","$":"postgis"},
                {"@key":"host","$":"%s"},
                {"@key":"port","$":"%d"},
                {"@key":"database","$":"%s"},
                {"@key":"schema","$":"%s"},
                {"@key":"user","$":"%s"},
                {"@key":"passwd","$":"%s"},
                {"@key":"Estimated extends","$":"false"},
                {"@key":"Loose bbox","$":"true"},
                {"@key":"max connections","$":"10"},
                {"@key":"min connections","$":"1"}
                ]}}}
                """.formatted(STORE, jsonEscape(config.dbHost()), config.dbPort(), jsonEscape(config.dbName()),
                jsonEscape(config.dbSchema()), jsonEscape(config.dbUser()), jsonEscape(config.dbPassword()));
    }

    private static String featureTypeJson() {
        return """
                {"featureType":{"name":"%s","nativeName":"%s","title":"NAVAREA / NOTAM warning areas",
                "srs":"EPSG:4326","projectionPolicy":"FORCE_DECLARED",
                "nativeBoundingBox":{"minx":-180,"maxx":180,"miny":-90,"maxy":90,"crs":"EPSG:4326"},
                "latLonBoundingBox":{"minx":-180,"maxx":180,"miny":-90,"maxy":90,"crs":"EPSG:4326"}}}
                """.formatted(LAYER, VIEW);
    }

    /** Creates the resource if it is missing, and says whether it did. */
    private boolean ensure(String checkPath, String createPath, String body, String contentType) throws IOException, InterruptedException {
        HttpResponse<String> check = rest("GET", checkPath + ".json", null, null);
        if (check.statusCode() == 200) {
            return false;
        }
        if (check.statusCode() != 404) {
            throw new IllegalStateException("GeoServer answered " + check.statusCode() + " for " + checkPath);
        }
        expectOk(rest("POST", createPath, body, contentType), "create " + checkPath);
        return true;
    }

    private static void expectOk(HttpResponse<String> response, String action) {
        if (response.statusCode() >= 300) {
            String detail = response.body();
            throw new IllegalStateException("GeoServer could not " + action + " (" + response.statusCode() + "): "
                    + (detail == null ? "" : detail.substring(0, Math.min(detail.length(), 300))));
        }
    }

    private HttpResponse<String> rest(String method, String path, String body, String contentType) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(config.url() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", authorization)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Pictures GeoServer draws at the same moment. The rest wait their turn here, so a crowd cannot overload it. */
    private final java.util.concurrent.Semaphore drawing = new java.util.concurrent.Semaphore(Math.max(2, Math.min(16, Runtime.getRuntime().availableProcessors())), true);

    /** Runs a WMS GetMap with server-built parameters. Browsers never reach GeoServer directly. */
    public Optional<byte[]> getMap(Map<String, String> params, String cql) throws IOException, InterruptedException {
        // Sent as a form, because a long list of switched-off shapes would not fit in a URL.
        StringBuilder form = new StringBuilder();
        params.forEach((key, value) -> form.append(key).append('=').append(encode(value)).append('&'));
        form.append("LAYERS=").append(encode(config.workspace() + ":" + LAYER));
        form.append("&STYLES=&CQL_FILTER=").append(encode(cql));
        return picture("/" + config.workspace() + "/wms", form.toString());
    }

    /** Draws a route or flight plan sent with the request (see {@link RouteDrawing}). */
    public Optional<byte[]> drawRoute(Map<String, String> params, String sld) throws IOException, InterruptedException {
        StringBuilder form = new StringBuilder();
        params.forEach((key, value) -> form.append(key).append('=').append(encode(value)).append('&'));
        return picture("/wms", form.append("SLD_BODY=").append(encode(sld)).toString());
    }

    private Optional<byte[]> picture(String path, String form) throws IOException, InterruptedException {
        if (!drawing.tryAcquire(20, java.util.concurrent.TimeUnit.SECONDS)) {
            log.warn("GeoServer is too busy to draw; a picture was turned away");
            return Optional.empty();
        }
        try {
            return drawPicture(path, form);
        } finally {
            drawing.release();
        }
    }

    private Optional<byte[]> drawPicture(String path, String form) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.url() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", authorization)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        String type = response.headers().firstValue("Content-Type").orElse("");
        if (response.statusCode() == 200 && type.startsWith("image/")) {
            return Optional.of(response.body());
        }
        log.warn("GeoServer GetMap failed ({}, {}): {}", response.statusCode(), type,
                new String(response.body(), 0, Math.min(response.body().length, 400), StandardCharsets.UTF_8));
        return Optional.empty();
    }

    /** WFS feature count, used to check that map and list filters agree. */
    public Optional<Long> countFeatures(String cql) throws IOException, InterruptedException {
        String url = config.url() + "/" + config.workspace() + "/wfs?service=WFS&version=1.1.0&request=GetFeature&resultType=hits&typeName="
                + encode(config.workspace() + ":" + LAYER) + "&cql_filter=" + encode(cql);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Authorization", authorization).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("numberOfFeatures=\"(\\d+)\"").matcher(response.body());
        return m.find() ? Optional.of(Long.parseLong(m.group(1))) : Optional.empty();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
