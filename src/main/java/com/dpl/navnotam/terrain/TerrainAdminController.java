package com.dpl.navnotam.terrain;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * For administrators: the terrain grids, and adding elevation files. A file is sent as the raw request body
 * (any size up to TERRAIN_MAX_UPLOAD_MB), stored in the import folder and converted in the background.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class TerrainAdminController {

    private final TerrainService terrain;
    private final TerrainImporter importer;

    public TerrainAdminController(TerrainService terrain, TerrainImporter importer) {
        this.terrain = terrain;
        this.importer = importer;
    }

    @GetMapping("/api/admin/terrain")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder", terrain.folder().toString());
        out.put("version", terrain.version());
        out.put("maxLevel", terrain.maxLevel());
        out.put("grids", terrain.grids());
        out.put("import", importer.status());
        return out;
    }

    @PutMapping(value = "/api/admin/terrain/files", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Map<String, Object>> upload(@RequestParam String name, HttpServletRequest request) throws IOException {
        try {
            String stored = importer.receive(name, request.getInputStream(), request.getContentLengthLong());
            Map<String, Object> body = status();
            body.put("received", stored);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.unprocessableContent().body(Map.of("error", e.getMessage()));
        }
    }

    /** Looks at the import folder now, for files copied in by hand. */
    @PostMapping("/api/admin/terrain/scan")
    public Map<String, Object> scan() {
        importer.requestScan();
        return status();
    }

    @DeleteMapping("/api/admin/terrain/grids/{id:[a-z0-9][a-z0-9._-]{0,100}}")
    public Map<String, Object> remove(@PathVariable String id) {
        if (!terrain.remove(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such terrain grid.");
        }
        return status();
    }
}
