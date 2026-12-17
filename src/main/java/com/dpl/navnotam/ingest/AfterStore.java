package com.dpl.navnotam.ingest;

import com.dpl.navnotam.alert.AlertService;
import com.dpl.navnotam.geoserver.MapLayerSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What follows every store of new or changed warnings, whichever way they came in (upload, the inbox folder, a NAVTEX
 * receiver): the GeoServer map layer is brought up to date, and the watches are checked for new alerts.
 */
@Component
public class AfterStore {

    private static final Logger log = LoggerFactory.getLogger(AfterStore.class);

    private final MapLayerSync mapLayer;
    private final AlertService alerts;
    private final com.dpl.navnotam.serve.WarningVersion version;

    public AfterStore(MapLayerSync mapLayer, AlertService alerts, com.dpl.navnotam.serve.WarningVersion version) {
        this.mapLayer = mapLayer;
        this.alerts = alerts;
        this.version = version;
    }

    /** Returns the map layer's state: UPDATED, PENDING (GeoServer not reachable yet) or OFF. */
    public String run() {
        version.changed();
        String layer = mapLayer.afterStore().name();
        try {
            int raised = alerts.check();
            if (raised > 0) {
                log.info("{} new alert(s) for watched areas and routes", raised);
            }
        } catch (RuntimeException e) {
            // Alerts are checked again within a minute; storing the warnings must not fail because of them.
            log.warn("Checking watches failed: {}", e.getMessage());
        }
        return layer;
    }
}
