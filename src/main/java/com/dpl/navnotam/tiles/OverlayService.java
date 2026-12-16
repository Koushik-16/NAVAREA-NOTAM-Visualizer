package com.dpl.navnotam.tiles;

import com.dpl.navnotam.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Shapes drawn over the base map: ESRI shapefiles (.shp with its .dbf, .prj and .cpg, or all of them in one .zip)
 * and GeoJSON files (.geojson) in the maps folder. Each is read once, checked, and served to the browser as GeoJSON
 * with its attributes. Several can be shown at once, over any base map.
 */
@Service
public class OverlayService {

    private static final Logger log = LoggerFactory.getLogger(OverlayService.class);
    static final long MAX_FILE_BYTES = 512L * 1024 * 1024;
    static final long MAX_ZIP_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** One overlay, as the layers panel lists it. bounds: [west, south, east, north]. */
    public record Overlay(String id, String name, String filename, String kind, long sizeBytes, int features, String shapes,
                          double[] bounds, List<String> fields, String note) {
    }

    public record Problem(String filename, String reason) {
    }

    private final Path mapsDir;
    private final long maxUploadBytes;
    private final Map<String, Overlay> overlays = new ConcurrentHashMap<>();
    private final Map<String, Path> files = new ConcurrentHashMap<>();
    private final Map<String, SoftReference<byte[]>> geoJson = new ConcurrentHashMap<>();
    private volatile List<Problem> problems = List.of();

    public OverlayService(AppProperties properties) {
        this.mapsDir = Path.of(properties.mbtiles().mapsDir());
        this.maxUploadBytes = properties.mbtiles().maxUpload().toBytes();
        refresh();
    }

    public List<Overlay> list() {
        return overlays.values().stream().sorted(Comparator.comparing(o -> o.name().toLowerCase(Locale.ROOT))).toList();
    }

    public List<Problem> problems() {
        return problems;
    }

    /** Whether a file name is one this service reads (as opposed to a base map). */
    public static boolean isOverlayName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".geojson") || lower.endsWith(".shp");
    }

    /** The overlay's shapes as GeoJSON, read again from its file if the memory copy was let go. */
    public Optional<byte[]> geoJson(String id) {
        Path file = files.get(id);
        if (file == null) {
            return Optional.empty();
        }
        SoftReference<byte[]> held = geoJson.get(id);
        byte[] bytes = held == null ? null : held.get();
        if (bytes == null) {
            try {
                bytes = read(file).geoJson().getBytes(StandardCharsets.UTF_8);
                geoJson.put(id, new SoftReference<>(bytes));
            } catch (IOException | MbtilesFile.InvalidMapException e) {
                log.warn("Overlay {} could not be read again: {}", file, e.getMessage());
                return Optional.empty();
            }
        }
        return Optional.of(bytes);
    }

    /** Brings the list in line with the files in the maps folder. */
    public final synchronized void refresh() {
        Map<String, Path> wanted = new HashMap<>();
        List<Problem> found = new ArrayList<>();
        if (Files.isDirectory(mapsDir)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(mapsDir)) {
                for (Path entry : entries) {
                    String name = entry.getFileName().toString();
                    if (!Files.isRegularFile(entry) || name.startsWith(".") || name.endsWith(".part") || !isOverlayName(name)) {
                        continue;
                    }
                    try {
                        wanted.put(MbtilesFile.idFor(entry), entry);
                    } catch (IOException e) {
                        found.add(new Problem(name, "The file could not be read."));
                    }
                }
            } catch (IOException e) {
                log.warn("Cannot read maps folder {}: {}", mapsDir, e.getMessage());
            }
        }
        overlays.keySet().removeIf(id -> !wanted.containsKey(id));
        files.keySet().removeIf(id -> !wanted.containsKey(id));
        geoJson.keySet().removeIf(id -> !wanted.containsKey(id));
        wanted.forEach((id, path) -> {
            if (overlays.containsKey(id)) {
                return;
            }
            try {
                Read r = read(path);
                String filename = path.getFileName().toString();
                overlays.put(id, new Overlay(id, MbtilesFile.stripExtension(filename), filename, r.kind(), Files.size(path), r.result().features(),
                        r.result().shapeType(), r.result().bounds(), r.result().fields(), r.result().note()));
                files.put(id, path);
                geoJson.put(id, new SoftReference<>(r.geoJson().getBytes(StandardCharsets.UTF_8)));
                log.info("Overlay available: {} ({} {})", path, r.result().features(), r.result().shapeType());
            } catch (IOException | MbtilesFile.InvalidMapException e) {
                // A .zip that holds no shapefile is not an overlay, and not a problem worth listing.
                if (!(e.getMessage() != null && e.getMessage().startsWith(NO_SHAPEFILE))) {
                    found.add(new Problem(path.getFileName().toString(), e.getMessage()));
                }
            }
        });
        problems = List.copyOf(found);
    }

    private static final String NO_SHAPEFILE = "The zip holds no shapefile";

    record Read(String kind, Shapefile.Result result) {
        String geoJson() {
            return result.geoJson();
        }
    }

    /** Reads and checks one overlay file. */
    static Read read(Path path) throws IOException, MbtilesFile.InvalidMapException {
        return read(path, path.getFileName().toString());
    }

    /** name: the file's name, which decides how it is read (an upload is read before it gets that name). */
    static Read read(Path path, String name) throws IOException, MbtilesFile.InvalidMapException {
        String lower = name.toLowerCase(Locale.ROOT);
        if (Files.size(path) > (lower.endsWith(".zip") ? MAX_ZIP_BYTES : MAX_FILE_BYTES)) {
            throw new MbtilesFile.InvalidMapException("The file is too large to draw in a browser. Simplify it or cut it into tiles first.");
        }
        if (lower.endsWith(".geojson")) {
            return new Read("GEOJSON", geoJsonFile(Files.readAllBytes(path)));
        }
        if (lower.endsWith(".shp")) {
            byte[] dbf = sibling(path, "dbf");
            String prj = text(sibling(path, "prj"));
            String cpg = text(sibling(path, "cpg"));
            return new Read("SHAPEFILE", Shapefile.read(Files.readAllBytes(path), dbf, prj, cpg));
        }
        return new Read("SHAPEFILE", zipped(path));
    }

    private static byte[] sibling(Path shp, String extension) throws IOException {
        String base = MbtilesFile.stripExtension(shp.getFileName().toString());
        for (String ext : List.of(extension, extension.toUpperCase(Locale.ROOT))) {
            Path p = shp.resolveSibling(base + "." + ext);
            if (Files.isRegularFile(p)) {
                if (Files.size(p) > MAX_FILE_BYTES) {
                    throw new IOException(p.getFileName() + " is too large.");
                }
                return Files.readAllBytes(p);
            }
        }
        return null;
    }

    private static String text(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.ISO_8859_1);
    }

    /**
     * The first shapefile in a zip, with the files of the same name beside it. Entries are only read into memory,
     * never written to disk, so names in the zip cannot place files anywhere; sizes and counts are capped.
     */
    private static Shapefile.Result zipped(Path zip) throws IOException, MbtilesFile.InvalidMapException {
        Map<String, byte[]> parts = new HashMap<>();
        long total = 0;
        int entries = 0;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (++entries > MAX_ZIP_ENTRIES) {
                    throw new MbtilesFile.InvalidMapException("The zip has more than " + MAX_ZIP_ENTRIES + " files.");
                }
                String name = entry.getName().replace('\\', '/');
                String lower = name.toLowerCase(Locale.ROOT);
                if (entry.isDirectory() || name.contains("__MACOSX") || !lower.matches(".*\\.(shp|dbf|prj|cpg)$")) {
                    continue;
                }
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_FILE_BYTES) {
                        throw new MbtilesFile.InvalidMapException("The shapefile in the zip is larger than " + MAX_FILE_BYTES / (1024 * 1024) + " MB.");
                    }
                    bytes.write(buffer, 0, read);
                }
                parts.put(lower, bytes.toByteArray());
            }
        } catch (IllegalArgumentException e) {
            throw new MbtilesFile.InvalidMapException("The zip could not be read: " + e.getMessage());
        }
        String shp = parts.keySet().stream().filter(n -> n.endsWith(".shp")).sorted().findFirst()
                .orElseThrow(() -> new MbtilesFile.InvalidMapException(NO_SHAPEFILE + " (.shp)."));
        String base = shp.substring(0, shp.length() - 4);
        return Shapefile.read(parts.get(shp), parts.get(base + ".dbf"), text(parts.get(base + ".prj")), text(parts.get(base + ".cpg")));
    }

    /** A GeoJSON file: checked to be a FeatureCollection, Feature or geometry, and measured. */
    static Shapefile.Result geoJsonFile(byte[] bytes) throws MbtilesFile.InvalidMapException {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (RuntimeException e) {
            throw new MbtilesFile.InvalidMapException("The GeoJSON could not be read: it is not valid JSON.");
        }
        String type = root.path("type").asString("");
        List<JsonNode> features = new ArrayList<>();
        if (type.equals("FeatureCollection")) {
            root.path("features").forEach(features::add);
        } else if (type.equals("Feature")) {
            features.add(root);
        } else if (!type.isEmpty() && root.has("coordinates") || type.equals("GeometryCollection")) {
            features.add(root);
        } else {
            throw new MbtilesFile.InvalidMapException("This JSON file is not GeoJSON (no FeatureCollection, Feature or geometry).");
        }
        if (features.isEmpty()) {
            throw new MbtilesFile.InvalidMapException("The GeoJSON holds no features.");
        }
        if (features.size() > Shapefile.MAX_FEATURES) {
            throw new MbtilesFile.InvalidMapException("The GeoJSON has more than " + Shapefile.MAX_FEATURES + " features, too many to draw in a browser.");
        }
        double[] extent = {180, 90, -180, -90};
        java.util.Set<String> kinds = new java.util.TreeSet<>();
        java.util.Set<String> fields = new java.util.LinkedHashSet<>();
        for (JsonNode f : features) {
            JsonNode geometry = f.has("geometry") ? f.get("geometry") : f;
            if (geometry != null && !geometry.isNull()) {
                kinds.add(geometry.path("type").asString("?"));
                measure(geometry.path("coordinates"), extent);
            }
            JsonNode properties = f.path("properties");
            if (properties.isObject() && fields.size() < 100) {
                properties.propertyNames().forEach(fields::add);
            }
        }
        if (Math.abs(extent[0]) > 180.0001 || Math.abs(extent[2]) > 180.0001 || Math.abs(extent[1]) > 90.0001 || Math.abs(extent[3]) > 90.0001) {
            throw new MbtilesFile.InvalidMapException("The GeoJSON's coordinates are not longitude and latitude (EPSG:4326), as GeoJSON requires.");
        }
        return new Shapefile.Result(new String(bytes, StandardCharsets.UTF_8), features.size(), String.join(", ", kinds).toLowerCase(Locale.ROOT),
                extent, List.copyOf(fields), null);
    }

    private static void measure(JsonNode coordinates, double[] extent) {
        if (!coordinates.isArray() || coordinates.isEmpty()) {
            return;
        }
        if (coordinates.get(0).isNumber()) {
            double x = coordinates.get(0).asDouble();
            double y = coordinates.size() > 1 ? coordinates.get(1).asDouble() : 0;
            extent[0] = Math.min(extent[0], x);
            extent[1] = Math.min(extent[1], y);
            extent[2] = Math.max(extent[2], x);
            extent[3] = Math.max(extent[3], y);
            return;
        }
        for (JsonNode child : coordinates) {
            measure(child, extent);
        }
    }

    /**
     * Saves an uploaded overlay (.zip of a shapefile, or .geojson) into the maps folder, streamed to a temporary file
     * and kept only once it has been read and checked.
     */
    public Overlay store(String originalName, InputStream body, long declaredLength) throws IOException, MbtilesFile.InvalidMapException {
        String filename = cleanName(originalName);
        Files.createDirectories(mapsDir);
        long limit = Math.min(maxUploadBytes, filename.toLowerCase(Locale.ROOT).endsWith(".zip") ? MAX_ZIP_BYTES : MAX_FILE_BYTES);
        if (declaredLength > limit) {
            throw new IllegalArgumentException("This file is larger than the " + limit / (1024 * 1024) + " MB limit for shapes.");
        }
        Path part = mapsDir.resolve(UUID.randomUUID() + ".part");
        try {
            byte[] buffer = new byte[1024 * 1024];
            long total = 0;
            try (OutputStream out = Files.newOutputStream(part)) {
                int read;
                while ((read = body.read(buffer)) != -1) {
                    total += read;
                    if (total > limit) {
                        throw new IllegalArgumentException("This file is larger than the " + limit / (1024 * 1024) + " MB limit for shapes.");
                    }
                    out.write(buffer, 0, read);
                }
            }
            read(part, filename);
            Path target = mapsDir.resolve(filename);
            for (int i = 2; Files.exists(target); i++) {
                target = mapsDir.resolve(MbtilesFile.stripExtension(filename) + "-" + i + filename.substring(filename.lastIndexOf('.')));
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            part = null;
            refresh();
            Overlay added = overlays.get(MbtilesFile.idFor(target));
            if (added == null) {
                throw new MbtilesFile.InvalidMapException("The shapes were saved but could not be opened.");
            }
            return added;
        } finally {
            if (part != null) {
                Files.deleteIfExists(part);
            }
        }
    }

    private static String cleanName(String original) {
        String name = original == null ? "" : original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^\\.+", "");
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".zip") || lower.endsWith(".geojson")) || name.length() < 6) {
            throw new IllegalArgumentException("Choose a .zip holding a shapefile (.shp, .dbf, .prj), or a .geojson file.");
        }
        return name.length() > 200 ? name.substring(name.length() - 200) : name;
    }
}
