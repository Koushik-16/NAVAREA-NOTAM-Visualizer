package com.dpl.navnotam.geoserver;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps the GeoServer map layer in step with the stored warnings. After every change to the database the
 * layer is refreshed and checked against the database; a refresh GeoServer missed is retried every minute.
 */
@Component
public class MapLayerSync {

    private final GeoServerService geoServer;
    private final JdbcTemplate jdbc;

    public MapLayerSync(GeoServerService geoServer, JdbcTemplate jdbc) {
        this.geoServer = geoServer;
        this.jdbc = jdbc;
    }

    public GeoServerService.LayerUpdate afterStore() {
        return geoServer.dataChanged(shapeCount());
    }

    long shapeCount() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM v_warning_area", Long.class);
        return count == null ? 0 : count;
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
    public void retryMissed() {
        if (geoServer.refreshPending() && geoServer.available()) {
            afterStore();
        }
    }
}
