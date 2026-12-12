package com.dpl.navnotam.terrain;

import com.dpl.navnotam.config.LocalSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Elevation and sea depth for the 3D view, from grids in the terrain folder (TERRAIN_DIR in devices.ini): each a
 * NAME.dem of 16-bit heights in metres (little-endian, rows from north to south, -32768 where there is no data),
 * described by NAME.json. Every place takes its height from the finest grid that has one there: the world grid
 * everywhere, finer regional grids where they reach, imported high-resolution tiles finer still. A grid marked
 * "land only" (such as the Copernicus land model, which puts the sea at 0 m) lets the sea depth of a coarser grid
 * show through wherever it is at or below sea level.
 *
 * Files are memory-mapped, not read into memory. Grids can be added (by the importer) or removed while the
 * application runs; a removed grid's file is deleted once Windows lets go of it (at the latest on the next start).
 * Served as height tiles of the geographic tiling scheme CesiumJS uses: two tiles at level 0, each 65 x 65
 * heights including both edges.
 */
@Service
public class TerrainService {

    private static final Logger log = LoggerFactory.getLogger(TerrainService.class);
    public static final int TILE_SIZE = 65;
    /** The finest tile level served: about 20 m between heights, enough for 1 arc-second (30 m) data. */
    public static final int MAX_LEVEL = 15;
    private static final double SMALL_GRID_DEGREES = 20;
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,100}");

    record Grid(String id, String description, String source, String license, String credit, int cols, int rows, double west, double north,
                double east, double south, double cellX, double cellY, boolean landOnly, Path dataFile, long bytes, short min,
                short max, ShortBuffer heights) {

        /** Inside the grid, or within one cell of its edge (where neighbouring tiles of a set meet). */
        boolean covers(double lat, double lon) {
            return lat <= north + cellY && lat >= south - cellY && lon >= west - cellX && lon <= east + cellX;
        }

        /** Bilinear height at a point; missing corners are left out; NaN when all four are missing. */
        double height(double lat, double lon) {
            double fx = (lon - west) / cellX;
            double fy = (north - lat) / cellY;
            int x0 = (int) Math.floor(fx);
            int y0 = (int) Math.floor(fy);
            double tx = Math.max(0, Math.min(1, fx - x0));
            double ty = Math.max(0, Math.min(1, fy - y0));
            double sum = 0;
            double weight = 0;
            for (int j = 0; j <= 1; j++) {
                int y = Math.max(0, Math.min(rows - 1, y0 + j));
                double wy = j == 0 ? 1 - ty : ty;
                for (int i = 0; i <= 1; i++) {
                    int x = Math.max(0, Math.min(cols - 1, x0 + i));
                    short v = heights.get(y * cols + x);
                    if (v != DemFormats.NO_DATA) {
                        double w = wy * (i == 0 ? 1 - tx : tx);
                        sum += v * w;
                        weight += w;
                    }
                }
            }
            return weight > 1e-9 ? sum / weight : Double.NaN;
        }

        double metres() {
            return cellY * 111_320;
        }
    }

    /** What is loaded now: grids finest first, and for small grids an index by whole degree. */
    private record State(List<Grid> grids, Grid[] large, Map<Integer, Grid[]> buckets, int maxLevel, long version) {

        Grid[] candidates(double lat, double lon) {
            Grid[] bucket = buckets.get(key((int) Math.floor(lat), (int) Math.floor(lon)));
            return bucket != null ? bucket : large;
        }
    }

    private static int key(int lat, int lon) {
        return (lat + 91) * 400 + (lon + 181);
    }

    private final Path folder;
    private volatile State state = new State(List.of(), new Grid[0], Map.of(), MAX_LEVEL, 0);
    private final Set<Path> deleteLater = new HashSet<>();

    public TerrainService(LocalSettings settings) {
        this.folder = settings.folder("TERRAIN_DIR", "maps/terrain");
        removeLeftovers();
        reload();
    }

    public Path folder() {
        return folder;
    }

    /** Reads the folder again: after an import, or when files were copied in by hand. */
    public synchronized void reload() {
        List<Grid> grids = new ArrayList<>();
        if (Files.isDirectory(folder)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
                for (Path json : files) {
                    String base = json.getFileName().toString().replaceFirst("\\.json$", "");
                    try {
                        Grid g = open(base, json);
                        if (g != null) {
                            grids.add(g);
                        }
                    } catch (IOException | RuntimeException e) {
                        log.warn("Terrain {} not used: {}", base, e.getMessage());
                    }
                }
            } catch (IOException e) {
                log.warn("Cannot read terrain folder {}: {}", folder, e.getMessage());
            }
        } else {
            log.info("No terrain folder at {}: the 3D view shows a smooth globe.", folder);
        }
        // Finest first, so a finer grid wins wherever it reaches.
        grids.sort(Comparator.comparingDouble(Grid::cellY).thenComparing(Grid::id));
        List<Grid> large = new ArrayList<>();
        Map<Integer, List<Grid>> index = new HashMap<>();
        for (Grid g : grids) {
            if (g.east() - g.west() > SMALL_GRID_DEGREES || g.north() - g.south() > SMALL_GRID_DEGREES) {
                large.add(g);
                continue;
            }
            for (int lat = (int) Math.floor(g.south() - g.cellY()); lat <= (int) Math.floor(g.north() + g.cellY()); lat++) {
                for (int lon = (int) Math.floor(g.west() - g.cellX()); lon <= (int) Math.floor(g.east() + g.cellX()); lon++) {
                    index.computeIfAbsent(key(lat, lon), k -> new ArrayList<>()).add(g);
                }
            }
        }
        Map<Integer, Grid[]> buckets = new HashMap<>();
        for (Map.Entry<Integer, List<Grid>> e : index.entrySet()) {
            List<Grid> list = new ArrayList<>(e.getValue());
            list.addAll(large);
            list.sort(Comparator.comparingDouble(Grid::cellY).thenComparing(Grid::id));
            buckets.put(e.getKey(), list.toArray(Grid[]::new));
        }
        int level = 8;
        if (!grids.isEmpty()) {
            double finest = grids.get(0).cellY();
            level = (int) Math.ceil(Math.log(180 / ((TILE_SIZE - 1) * finest)) / Math.log(2));
            level = Math.max(8, Math.min(MAX_LEVEL, level));
        }
        long version = Math.max(System.currentTimeMillis(), state.version() + 1);
        state = new State(List.copyOf(grids), large.toArray(Grid[]::new), buckets, level, version);
        if (grids.size() <= 12) {
            grids.forEach(g -> log.info("Terrain available: {} ({} x {}, about {} m)", g.id(), g.cols(), g.rows(), Math.round(g.metres())));
        } else {
            log.info("Terrain available: {} grids, the finest about {} m", grids.size(), Math.round(grids.get(0).metres()));
        }
        retryDeletes();
    }

    private Grid open(String id, Path json) throws IOException {
        String text = Files.readString(json, StandardCharsets.UTF_8);
        if (!text.contains("\"cols\"")) {
            return null;    // not a grid description
        }
        String dataName = DemFormats.jsonString(text, "data");
        if (dataName == null) {
            dataName = id + ".dem";
        }
        if (!SAFE_NAME.matcher(dataName).matches() || !dataName.endsWith(".dem")) {
            throw new IOException("its data file name is not allowed");
        }
        Path dem = folder.resolve(dataName);
        int cols = (int) DemFormats.jsonNumber(text, "cols");
        int rows = (int) DemFormats.jsonNumber(text, "rows");
        double west = DemFormats.jsonNumber(text, "westCentre");
        double north = DemFormats.jsonNumber(text, "northCentre");
        double east = DemFormats.jsonNumber(text, "eastCentre");
        double south = DemFormats.jsonNumber(text, "southCentre");
        double cellY = DemFormats.jsonNumber(text, "cellDegrees");
        double cellX = text.contains("\"cellDegreesX\"") ? DemFormats.jsonNumber(text, "cellDegreesX") : cellY;
        boolean landOnly = text.matches("(?s).*\"landOnly\"\\s*:\\s*true.*");
        long expected = 2L * cols * rows;
        if (cols < 2 || rows < 2 || !(cellX > 0) || !(cellY > 0) || expected > Integer.MAX_VALUE || !Files.isRegularFile(dem)
                || Files.size(dem) != expected) {
            throw new IOException("its data file is missing or does not match its description");
        }
        short min = (short) (text.contains("\"min\"") ? DemFormats.jsonNumber(text, "min") : 0);
        short max = (short) (text.contains("\"max\"") ? DemFormats.jsonNumber(text, "max") : 0);
        try (FileChannel channel = FileChannel.open(dem, StandardOpenOption.READ)) {
            ByteBuffer mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, expected).order(ByteOrder.LITTLE_ENDIAN);
            String name = DemFormats.jsonString(text, "name");
            return new Grid(id, name != null ? name : id, DemFormats.jsonString(text, "source"), DemFormats.jsonString(text, "license"),
                    DemFormats.jsonString(text, "credit"),
                    cols, rows, west, north, east, south, cellX, cellY, landOnly, dem, expected, min, max, mapped.asShortBuffer());
        }
    }

    // ---- Removing grids ----

    /**
     * Removes a grid: its description at once (so it is no longer used), its data file as soon as Windows allows,
     * which may be only after the next start, since a mapped file stays locked until it is collected.
     */
    public synchronized boolean remove(String id) {
        Grid grid = state.grids().stream().filter(g -> g.id().equals(id)).findFirst().orElse(null);
        if (grid == null) {
            return false;
        }
        try {
            Files.deleteIfExists(folder.resolve(id + ".json"));
        } catch (IOException e) {
            throw new IllegalStateException("Could not remove " + id + ": " + e.getMessage());
        }
        deleteLater.add(grid.dataFile());
        log.info("Terrain {} removed", id);
        reload();
        return true;
    }

    private void retryDeletes() {
        deleteLater.removeIf(file -> {
            try {
                Files.deleteIfExists(file);
                return true;
            } catch (IOException e) {
                return false;   // still mapped: tried again on the next reload or start
            }
        });
    }

    /** .dem files no description points to any more (an earlier removal or replacement), and stale partial files. */
    private void removeLeftovers() {
        if (!Files.isDirectory(folder)) {
            return;
        }
        Set<String> used = new HashSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
            for (Path json : files) {
                String text = Files.readString(json, StandardCharsets.UTF_8);
                String data = DemFormats.jsonString(text, "data");
                used.add(data != null ? data : json.getFileName().toString().replaceFirst("\\.json$", ".dem"));
            }
        } catch (IOException | RuntimeException e) {
            return;
        }
        Instant old = Instant.now().minus(Duration.ofHours(1));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.{dem,part}")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                FileTime modified = Files.getLastModifiedTime(file);
                if (!used.contains(name) && modified.toInstant().isBefore(old)) {
                    try {
                        Files.delete(file);
                        log.info("Terrain: removed unused file {}", name);
                    } catch (IOException e) {
                        log.warn("Terrain: could not remove unused file {}: {}", name, e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Terrain: could not tidy {}: {}", folder, e.getMessage());
        }
    }

    /** Whether a data file name is in use by a loaded grid (the importer then writes under another name). */
    synchronized boolean inUse(Path dataFile) {
        return state.grids().stream().anyMatch(g -> g.dataFile().equals(dataFile)) || deleteLater.contains(dataFile);
    }

    // ---- Answers ----

    public boolean available() {
        return !state.grids().isEmpty();
    }

    public Map<String, Object> info() {
        State s = state;
        List<Map<String, Object>> list = new ArrayList<>();
        for (Grid g : s.grids()) {
            if (s.grids().size() > 40 && g.east() - g.west() <= SMALL_GRID_DEGREES && g.north() - g.south() <= SMALL_GRID_DEGREES) {
                continue;   // hundreds of small tiles: summarised below instead
            }
            list.add(describe(g, false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", !s.grids().isEmpty());
        out.put("tileSize", TILE_SIZE);
        out.put("maxLevel", s.maxLevel());
        out.put("version", s.version());
        out.put("finestMetres", s.grids().isEmpty() ? null : Math.round(s.grids().get(0).metres()));
        out.put("gridCount", s.grids().size());
        out.put("grids", list);
        // Short attributions of every source in use, for the globe's credit line (Copernicus asks for one).
        out.put("credits", s.grids().stream().map(Grid::credit).filter(c -> c != null && !c.isBlank()).distinct().limit(10).toList());
        return out;
    }

    /** Every grid, with file sizes: for administrators. */
    public List<Map<String, Object>> grids() {
        return state.grids().stream().map(g -> describe(g, true)).toList();
    }

    private static Map<String, Object> describe(Grid g, boolean details) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", g.id());
        row.put("name", g.description());
        row.put("bounds", List.of(round(g.west() - g.cellX() / 2), round(g.south() - g.cellY() / 2), round(g.east() + g.cellX() / 2),
                round(g.north() + g.cellY() / 2)));
        row.put("metres", Math.round(g.metres()));
        row.put("arcSeconds", Math.round(g.cellY() * 3600 * 100) / 100.0);
        row.put("source", g.source());
        if (details) {
            row.put("license", g.license());
            row.put("credit", g.credit());
            row.put("cols", g.cols());
            row.put("rows", g.rows());
            row.put("bytes", g.bytes());
            row.put("min", g.min());
            row.put("max", g.max());
            row.put("landOnly", g.landOnly());
        }
        return row;
    }

    private static double round(double v) {
        return Math.round(v * 1e6) / 1e6;
    }

    /** Height in metres at a point, from the finest grid with data there; 0 (sea level) where none has any. */
    public double height(double lat, double lon) {
        return height(state, lat, lon);
    }

    private static double height(State s, double lat, double lon) {
        double seaLevel = Double.NaN;
        for (Grid g : s.candidates(lat, lon)) {
            if (!g.covers(lat, lon)) {
                continue;
            }
            double v = g.height(lat, lon);
            if (Double.isNaN(v)) {
                continue;
            }
            if (!Double.isNaN(seaLevel)) {
                // A land-only grid shows sea here: take the depth from the first grid that has sea depths.
                if (g.landOnly()) {
                    continue;
                }
                return v < 0 ? v : seaLevel;
            }
            if (g.landOnly() && v <= 0.5) {
                seaLevel = v;
                continue;
            }
            return v;
        }
        return Double.isNaN(seaLevel) ? 0 : seaLevel;
    }

    public int maxLevel() {
        return state.maxLevel();
    }

    public long version() {
        return state.version();
    }

    /**
     * One tile of the geographic tiling scheme (2 x 1 tiles at level 0): 65 x 65 heights as little-endian 16-bit
     * metres, rows from north to south, both edges included so neighbouring tiles meet. Null when out of range.
     */
    public byte[] tile(int level, int x, int y) {
        State s = state;
        if (level < 0 || level > s.maxLevel() || x < 0 || y < 0 || x >= (2 << level) || y >= (1 << level)) {
            return null;
        }
        double size = 180.0 / (1 << level);
        double west = -180 + x * size;
        double north = 90 - y * size;
        ByteBuffer out = ByteBuffer.allocate(TILE_SIZE * TILE_SIZE * 2).order(ByteOrder.LITTLE_ENDIAN);
        boolean any = !s.grids().isEmpty();
        for (int j = 0; j < TILE_SIZE; j++) {
            double lat = north - size * j / (TILE_SIZE - 1);
            for (int i = 0; i < TILE_SIZE; i++) {
                double lon = west + size * i / (TILE_SIZE - 1);
                double h = any ? height(s, lat, lon) : 0;
                out.putShort((short) Math.max(-32767, Math.min(32767, Math.round(h))));
            }
        }
        return out.array();
    }
}
