package com.dpl.navnotam.terrain;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Elevation and sea depth for the 3D view, for anyone signed in. */
@RestController
public class TerrainController {

    private final TerrainService terrain;

    public TerrainController(TerrainService terrain) {
        this.terrain = terrain;
    }

    @GetMapping("/api/terrain")
    public Map<String, Object> info() {
        return terrain.info();
    }

    /**
     * One tile. The page asks with ?v= set to the terrain version from {@link #info()}; that version changes whenever
     * a grid is added or removed, so a browser may keep the tile for a day. Without it (or with an old one) the tile
     * is not kept, so that a newly imported grid shows at once.
     */
    @GetMapping("/api/terrain/{level:\\d{1,2}}/{x:\\d{1,6}}/{y:\\d{1,6}}")
    public ResponseEntity<byte[]> tile(@PathVariable int level, @PathVariable int x, @PathVariable int y,
                                       @RequestParam(name = "v", required = false) Long version) {
        byte[] tile = terrain.tile(level, x, y);
        if (tile == null) {
            return ResponseEntity.notFound().build();
        }
        boolean current = version != null && version == terrain.version();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .cacheControl(current ? CacheControl.maxAge(1, TimeUnit.DAYS).cachePrivate() : CacheControl.noStore())
                .body(tile);
    }
}
