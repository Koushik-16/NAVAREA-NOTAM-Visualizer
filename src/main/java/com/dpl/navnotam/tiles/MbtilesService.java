package com.dpl.navnotam.tiles;

import com.dpl.navnotam.config.AppProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The catalog of base maps: the configured default, plus every map in the maps folder. A map can be an
 * MBTiles file (.mbtiles), a PMTiles file (.pmtiles), a folder of z/x/y tiles, or a PNG/JPEG picture with
 * its world file; raster or vector, any zoom range and tile size. Maps can be copied into the folder
 * directly (then Refresh) or, for single files, uploaded through the application.
 */
@Service
public class MbtilesService {

    /** A file in the maps folder that could not be used, and why. */
    public record Problem(String filename, String reason) {
    }

    private static final Logger log = LoggerFactory.getLogger(MbtilesService.class);
    private static final List<String> UPLOADABLE = List.of(".mbtiles", ".pmtiles", ".tiff", ".tif");

    private final Map<String, TileSource> maps = new ConcurrentHashMap<>();
    private final Path configuredDefault;
    private final Path mapsDir;
    private final int poolSize;
    private final long maxUploadBytes;
    private volatile String defaultId;
    private volatile List<Problem> problems = List.of();

    public MbtilesService(AppProperties properties) {
        AppProperties.Mbtiles config = properties.mbtiles();
        this.configuredDefault = config.path() == null || config.path().isBlank() ? null : Path.of(config.path());
        this.mapsDir = Path.of(config.mapsDir());
        this.poolSize = config.poolSize();
        this.maxUploadBytes = config.maxUpload().toBytes();
        refresh();
    }

    public List<MapInfo> list() {
        return maps.values().stream().map(TileSource::info)
                .sorted(Comparator.comparing((MapInfo m) -> !m.id().equals(defaultId)).thenComparing(m -> m.name().toLowerCase(Locale.ROOT)))
                .toList();
    }

    public String defaultId() {
        return defaultId;
    }

    public List<Problem> problems() {
        return problems;
    }

    public String mapsFolder() {
        return mapsDir.toAbsolutePath().toString();
    }

    public long maxUploadBytes() {
        return maxUploadBytes;
    }

    /** Folders below a map folder that are searched for its zoom folders, as in MyMap/tiles/{z}/{x}/{y}.png. */
    private static final int TILE_FOLDER_DEPTH = 2;
    /** Subfolders looked into per folder while searching. Zoom and column folders, named by numbers, are never searched. */
    private static final int TILE_FOLDER_BREADTH = 20;

    /**
     * The folder that holds the {z}/{x}/{y} tiles: the folder itself, or one up to two levels below it, which is how a
     * downloaded or unzipped tile set is often laid out (MyMap/tiles/..., MyMap/MyMap/...). Null if there is none.
     */
    static Path tileFolderIn(Path dir, int depth) {
        if (TileFolder.looksLike(dir)) {
            return dir;
        }
        if (depth <= 0) {
            return null;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir, Files::isDirectory)) {
            int looked = 0;
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (name.startsWith(".") || name.chars().allMatch(Character::isDigit)) {
                    continue;
                }
                if (++looked > TILE_FOLDER_BREADTH) {
                    break;
                }
                Path found = tileFolderIn(child, depth - 1);
                if (found != null) {
                    return found;
                }
            }
        } catch (IOException e) {
            // An unreadable folder holds no map.
        }
        return null;
    }

    /** What kind of map a path is, or null if it is not one this application reads. */
    private static String kind(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (Files.isDirectory(path)) {
            return tileFolderIn(path, TILE_FOLDER_DEPTH) != null ? "FOLDER" : null;
        }
        if (!Files.isRegularFile(path)) {
            return null;
        }
        if (name.endsWith(".mbtiles")) {
            return "MBTILES";
        }
        if (name.endsWith(".pmtiles")) {
            return "PMTILES";
        }
        if (GeoTiffMap.looksLike(path)) {
            return "GEOTIFF";
        }
        return ImageMap.looksLike(path) ? "IMAGE" : null;
    }

    private static String idFor(Path path, String kind) throws IOException {
        return "FOLDER".equals(kind) ? TileFolder.idFor(tileFolderIn(path, TILE_FOLDER_DEPTH), label(path)) : MbtilesFile.idFor(path);
    }

    /** The name a map folder is listed under. Tiles put straight into the maps folder are named after it. */
    private static String label(Path path) {
        Path name = path.getFileName();
        return name == null ? "tiles" : name.toString();
    }

    private TileSource open(Path path, String id, String kind) throws MbtilesFile.InvalidMapException {
        return switch (kind) {
            case "MBTILES" -> MbtilesFile.open(path, id, poolSize);
            case "PMTILES" -> PmtilesFile.open(path, id);
            case "FOLDER" -> {
                Path tiles = tileFolderIn(path, TILE_FOLDER_DEPTH);
                if (tiles == null) {
                    throw new MbtilesFile.InvalidMapException("This folder no longer holds tiles in z/x/y folders.");
                }
                yield TileFolder.open(tiles, id, label(path));
            }
            case "IMAGE" -> ImageMap.open(path, id);
            case "GEOTIFF" -> GeoTiffMap.open(path, id);
            default -> throw new MbtilesFile.InvalidMapException("This is not a map this application reads.");
        };
    }

    /** Brings the catalog in line with the files on disk, leaving unchanged maps open. */
    public final synchronized void refresh() {
        Map<String, Path> wanted = new HashMap<>();
        Map<String, String> kinds = new HashMap<>();
        List<Problem> found = new ArrayList<>();
        String configuredId = null;
        if (configuredDefault != null) {
            String kind = Files.exists(configuredDefault) ? kind(configuredDefault) : null;
            if (kind != null) {
                try {
                    configuredId = idFor(configuredDefault, kind);
                    wanted.put(configuredId, configuredDefault);
                    kinds.put(configuredId, kind);
                } catch (IOException e) {
                    found.add(new Problem(configuredDefault.getFileName().toString(), "The map could not be read."));
                }
            } else {
                log.warn("Default base map not found, or not a map, at {}", configuredDefault);
            }
        }
        // Tiles copied straight into the maps folder, as maps/{z}/{x}/{y}.png, are a map of their own.
        if (Files.isDirectory(mapsDir) && TileFolder.looksLike(mapsDir)) {
            try {
                String id = idFor(mapsDir, "FOLDER");
                wanted.putIfAbsent(id, mapsDir);
                kinds.put(id, "FOLDER");
            } catch (IOException e) {
                found.add(new Problem(label(mapsDir), "The tiles in the maps folder could not be read."));
            }
        }
        if (Files.isDirectory(mapsDir)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(mapsDir)) {
                for (Path entry : entries) {
                    String name = entry.getFileName().toString();
                    // Zoom folders of tiles kept straight in the maps folder are part of that map, not maps themselves.
                    if (name.endsWith(".part") || name.startsWith(".") || (name.length() <= 2 && name.chars().allMatch(Character::isDigit) && Files.isDirectory(entry))) {
                        continue;
                    }
                    String kind = kind(entry);
                    if (kind == null) {
                        continue;
                    }
                    try {
                        String id = idFor(entry, kind);
                        if (wanted.putIfAbsent(id, entry) == null) {
                            kinds.put(id, kind);
                        }
                    } catch (IOException e) {
                        found.add(new Problem(name, "The map could not be read."));
                    }
                }
            } catch (IOException e) {
                log.warn("Cannot read maps folder {}: {}", mapsDir, e.getMessage());
            }
        }

        maps.keySet().removeIf(id -> {
            if (wanted.containsKey(id)) {
                return false;
            }
            maps.get(id).close();
            return true;
        });
        wanted.forEach((id, path) -> {
            if (maps.containsKey(id)) {
                return;
            }
            try {
                TileSource map = open(path, id, kinds.get(id));
                maps.put(id, map);
                MapInfo info = map.info();
                log.info("Base map available: {} ({}, {} MB, zoom {}-{}, {} px {})", path, info.container(), info.sizeBytes() / (1024 * 1024),
                        info.minZoom(), info.maxZoom(), info.tileSize(), info.format());
            } catch (MbtilesFile.InvalidMapException e) {
                log.warn("Skipping {}: {}", path, e.getMessage());
                found.add(new Problem(path.getFileName().toString(), e.getMessage()));
            }
        });
        problems = List.copyOf(found);
        if (configuredId != null && maps.containsKey(configuredId)) {
            defaultId = configuredId;
        } else {
            defaultId = maps.values().stream().map(TileSource::info)
                    .min(Comparator.comparing(m -> m.name().toLowerCase(Locale.ROOT))).map(MapInfo::id).orElse(null);
        }
    }

    /** Whether the map holds vector tiles, which the browser draws and styles itself. */
    public boolean isVector(String mapId) {
        TileSource map = maps.get(mapId);
        return map != null && map.isVector();
    }

    public Optional<byte[]> tile(String mapId, int z, int x, int y) {
        TileSource map = maps.get(mapId);
        if (map == null || z < 0 || z > 30) {
            return Optional.empty();
        }
        try {
            return map.tileOrCoarser(z, x, y);
        } catch (IOException e) {
            log.warn("Tile read failed for {} {}/{}/{}: {}", mapId, z, x, y, e.getMessage());
            return Optional.empty();
        }
    }

    /** The picture of a single-image map. */
    public Optional<Path> imageFile(String mapId) {
        TileSource map = maps.get(mapId);
        return map == null ? Optional.empty() : map.imageFile();
    }

    /**
     * Streams an uploaded map to disk, so a file of many gigabytes never sits in memory, and only adds
     * it once it has proved to be a usable map. A partial or invalid upload leaves nothing behind.
     */
    public MapInfo store(String originalName, InputStream body, long declaredLength) throws IOException, MbtilesFile.InvalidMapException {
        String filename = cleanName(originalName);
        Files.createDirectories(mapsDir);
        if (declaredLength > maxUploadBytes) {
            throw new IllegalArgumentException("This map is larger than the " + maxUploadBytes / (1024 * 1024 * 1024) + " GB upload limit. Copy it into the maps folder instead.");
        }
        if (declaredLength > mapsDir.toFile().getUsableSpace()) {
            throw new IllegalArgumentException("There is not enough free disk space on the server for this map.");
        }
        Path part = mapsDir.resolve(UUID.randomUUID() + ".part");
        try {
            copyWithLimit(body, part);
            String lower = filename.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".pmtiles")) {
                PmtilesFile.inspect(part);
            } else if (lower.endsWith(".tif") || lower.endsWith(".tiff")) {
                GeoTiffMap.open(part, "upload").close();
            } else {
                MbtilesFile.inspect(part, "upload");
            }
            Path target = mapsDir.resolve(filename);
            if (Files.exists(target) && Files.size(target) == Files.size(part)) {
                return existing(target);
            }
            target = uniqueTarget(filename);
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            refresh();
            return existing(target);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private MapInfo existing(Path target) throws IOException, MbtilesFile.InvalidMapException {
        TileSource map = maps.get(MbtilesFile.idFor(target));
        if (map == null) {
            refresh();
            map = maps.get(MbtilesFile.idFor(target));
        }
        if (map == null) {
            throw new MbtilesFile.InvalidMapException("The map was saved but could not be opened.");
        }
        return map.info();
    }

    private void copyWithLimit(InputStream body, Path part) throws IOException {
        byte[] buffer = new byte[1024 * 1024];
        long total = 0;
        try (OutputStream out = Files.newOutputStream(part)) {
            int read;
            while ((read = body.read(buffer)) != -1) {
                total += read;
                if (total > maxUploadBytes) {
                    throw new IllegalArgumentException("This map is larger than the upload limit. Copy it into the maps folder instead.");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private Path uniqueTarget(String filename) {
        int dot = filename.lastIndexOf('.');
        String base = filename.substring(0, dot);
        String extension = filename.substring(dot);
        Path target = mapsDir.resolve(filename);
        for (int i = 2; Files.exists(target); i++) {
            target = mapsDir.resolve(base + "-" + i + extension);
        }
        return target;
    }

    /** Keeps only the file's own name, in safe characters, so an upload cannot write outside the folder. */
    private static String cleanName(String original) {
        String name = original == null ? "" : original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^\\.+", "");
        String lower = name.toLowerCase(Locale.ROOT);
        String extension = UPLOADABLE.stream().filter(lower::endsWith).findFirst().orElse(null);
        if (extension == null || name.length() <= extension.length()) {
            throw new IllegalArgumentException("Choose a .mbtiles, .pmtiles or GeoTIFF (.tif) map, or shapes as a zipped shapefile or .geojson. "
                    + "A folder of tiles, or a picture with its world file, is copied into the maps folder on the server instead.");
        }
        return name.length() > 200 ? name.substring(name.length() - 200) : name;
    }

    @PreDestroy
    void close() {
        maps.values().forEach(TileSource::close);
    }
}
