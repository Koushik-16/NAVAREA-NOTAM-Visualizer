package com.dpl.navnotam.flight;

import com.dpl.navnotam.security.AuditLog;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** Administrators: waypoints and airways for flight planning (X-Plane or ARINC 424 files). */
@RestController
public class NavDataAdminController {

    private final NavData nav;
    private final NavDataImport importer;
    private final AuditLog audit;

    public NavDataAdminController(NavData nav, NavDataImport importer, AuditLog audit) {
        this.nav = nav;
        this.importer = importer;
        this.audit = audit;
    }

    @GetMapping("/api/admin/navdata")
    public Map<String, Object> counts() {
        return nav.counts();
    }

    @PostMapping("/api/admin/navdata")
    public Map<String, Object> upload(@RequestParam MultipartFile file, Authentication user) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose earth_fix.dat, earth_awy.dat, an ARINC 424 file, or a zip of them.");
        }
        Map<String, Object> result;
        try (InputStream in = file.getInputStream()) {
            result = importer.importFile(file.getOriginalFilename(), in);
        }
        audit.record(user.getName(), "NAVDATA_IMPORTED", String.valueOf(result.get("source")),
                result.get("fixes") + " waypoints, " + result.get("airwaySegments") + " airway segments");
        return result;
    }

    @DeleteMapping("/api/admin/navdata/{source:XPLANE|ARINC424}")
    public Map<String, Object> clear(@PathVariable String source, Authentication user) {
        importer.clear(source);
        audit.record(user.getName(), "NAVDATA_CLEARED", source, "waypoints and airways removed");
        return Map.of("cleared", source);
    }
}
