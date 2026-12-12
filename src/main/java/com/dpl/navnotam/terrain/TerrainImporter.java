package com.dpl.navnotam.terrain;

import com.dpl.navnotam.config.LocalSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Turns elevation files into terrain grids. Files are put into the import folder (TERRAIN_DIR/import): by hand, by
 * scripts/get-dem.py, or uploaded on the administration page. Each is read (GeoTIFF, SRTM .hgt, ESRI .asc, BIL
 * .dem/.bil with .hdr, USGS .dem, this application's .dem + .json, or a .zip of these), converted to
 * longitude/latitude if it is in a UTM zone, and stored as NAME.dem + NAME.json in the terrain folder. The original
 * is then deleted; a file that cannot be used goes to import/failed/ with a .reason.txt beside it. One file at a
 * time, in the background, so the application stays responsive.
 */
@Service
public class TerrainImporter {

    private static final Logger log = LoggerFactory.getLogger(TerrainImporter.class);

    static final Set<String> MAIN = Set.of("tif", "tiff", "hgt", "asc", "dem", "bil", "zip");
    static final Set<String> SIDECARS = Set.of("hdr", "prj", "tfw", "tifw", "json", "xml", "ovr", "txt", "md", "stx", "blw", "aux");
    private static final long MAX_UNZIPPED = 16L * 1024 * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 5000;
    private static final int BATCH = 200;

    private record Seen(long size, long modified) {
    }

    private final TerrainService terrain;
    private final Path importFolder;
    private final Path failedFolder;
    private final long maxUploadBytes;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "terrain-import");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Map<Path, Seen> waiting = new HashMap<>();
    private final Set<Path> uploaded = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private volatile String current;
    private volatile int pending;
    private volatile int doneCount;
    private volatile int failedCount;

    public TerrainImporter(TerrainService terrain, LocalSettings settings) {
        this.terrain = terrain;
        this.importFolder = terrain.folder().resolve("import");
        this.failedFolder = importFolder.resolve("failed");
        this.maxUploadBytes = settings.number("TERRAIN_MAX_UPLOAD_MB", 4096, 1, 1_000_000) * 1024L * 1024L;
    }

    public Path importFolder() {
        return importFolder;
    }

    public long maxUploadBytes() {
        return maxUploadBytes;
    }

    // ---- Upload ----

    /**
     * Stores an uploaded file in the import folder (written as .part, then renamed) and starts the import.
     * The name is reduced to a plain file name with an extension this importer reads.
     */
    public String receive(String name, InputStream body, long declaredLength) throws IOException {
        String clean = cleanFileName(name);
        String extension = extension(clean);
        if (!MAIN.contains(extension) && !SIDECARS.contains(extension)) {
            throw new IllegalArgumentException("Files ending in ." + extension + " are not elevation files this application reads. "
                    + "Use GeoTIFF (.tif), SRTM (.hgt), ESRI ASCII (.asc), .dem (USGS, or BIL with its .hdr) or a .zip of these.");
        }
        if (declaredLength > maxUploadBytes) {
            throw new IllegalArgumentException("The file is larger than the limit of " + (maxUploadBytes >> 20) + " MB (TERRAIN_MAX_UPLOAD_MB in devices.ini).");
        }
        Files.createDirectories(importFolder);
        long free = Files.getFileStore(importFolder).getUsableSpace();
        if (declaredLength > 0 && free < declaredLength * 3 + (1L << 30)) {
            throw new IllegalArgumentException("There is not enough free disk space for this file and its conversion.");
        }
        Path target = importFolder.resolve(clean);
        Path part = importFolder.resolve(clean + ".part");
        long written = 0;
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(part), 1 << 16)) {
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = body.read(buffer)) > 0) {
                written += n;
                if (written > maxUploadBytes) {
                    throw new IllegalArgumentException("The file is larger than the limit of " + (maxUploadBytes >> 20) + " MB.");
                }
                out.write(buffer, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }
        if (written == 0) {
            Files.deleteIfExists(part);
            throw new IllegalArgumentException("The file is empty.");
        }
        move(part, target);
        uploaded.add(target);
        log.info("Terrain: received {} ({} MB) for import", clean, written >> 20);
        requestScan();
        return clean;
    }

    static String cleanFileName(String name) {
        String base = name == null ? "" : name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).trim();
        base = base.replaceAll("[^A-Za-z0-9._ -]", "_").replaceAll("\\s+", "_");
        while (base.startsWith(".")) {
            base = base.substring(1);
        }
        if (base.isEmpty() || base.length() > 120 || !base.contains(".")) {
            throw new IllegalArgumentException("The file name is not usable.");
        }
        return base;
    }

    // ---- Scanning the import folder ----

    /** Looks at the import folder soon (after an upload, or when an administrator asks). */
    public void requestScan() {
        if (queued.compareAndSet(false, true)) {
            worker.submit(() -> {
                queued.set(false);
                scan();
            });
        }
    }

    @Scheduled(initialDelay = 20_000, fixedDelay = 30_000)
    public void scheduledScan() {
        requestScan();
    }

    private synchronized void scan() {
        if (!Files.isDirectory(importFolder)) {
            return;
        }
        List<Path> ready = new ArrayList<>();
        int seen = 0;
        try (Stream<Path> files = Files.walk(importFolder, 4)) {
            for (Path file : (Iterable<Path>) files.sorted()::iterator) {
                if (file.startsWith(failedFolder) || !Files.isRegularFile(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                String extension = extension(name);
                if (name.endsWith(".part") || !MAIN.contains(extension) || hidden(importFolder.relativize(file))) {
                    continue;
                }
                seen++;
                Seen now = new Seen(Files.size(file), Files.getLastModifiedTime(file).toMillis());
                // A file copied in by hand is taken on the second look, when it has not changed in between.
                if (uploaded.remove(file) || now.equals(waiting.put(file, now))) {
                    ready.add(file);
                }
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Terrain: cannot read the import folder {}: {}", importFolder, e.getMessage());
            return;
        }
        waiting.keySet().removeIf(p -> !Files.exists(p));
        pending = seen;
        if (ready.isEmpty()) {
            return;
        }
        int sinceReload = 0;
        for (Path file : ready) {
            importOne(file);
            pending = Math.max(0, pending - 1);
            if (++sinceReload >= BATCH) {
                terrain.reload();
                sinceReload = 0;
            }
        }
        terrain.reload();
        current = null;
        if (!ready.isEmpty()) {
            requestScan();  // more may have arrived meanwhile
        }
    }

    private void importOne(Path file) {
        String relative = importFolder.relativize(file).toString().replace('\\', '/');
        current = relative;
        long started = System.nanoTime();
        String result;
        String reason = null;
        List<Path> used = new ArrayList<>();
        used.add(file);
        try {
            if (extension(file.getFileName().toString()).equals("zip")) {
                result = importZip(file);
            } else {
                result = importFile(file, file.getFileName().toString(), used);
            }
            for (Path p : used) {
                Files.deleteIfExists(p);
            }
            doneCount++;
            log.info("Terrain: {} -> {} ({} s)", relative, result, Math.round((System.nanoTime() - started) / 1e9));
        } catch (IOException | RuntimeException e) {
            reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            result = null;
            failedCount++;
            log.warn("Terrain: {} not imported: {}", relative, reason);
            try {
                Path target = failedFolder.resolve(relative).normalize();
                if (!target.startsWith(failedFolder)) {
                    target = failedFolder.resolve(file.getFileName().toString());
                }
                Files.createDirectories(target.getParent());
                for (Path p : used) {
                    if (Files.exists(p)) {
                        Files.move(p, target.resolveSibling(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                Files.writeString(target.resolveSibling(file.getFileName() + ".reason.txt"), reason + System.lineSeparator(), StandardCharsets.UTF_8);
            } catch (IOException moveError) {
                log.warn("Terrain: could not move {} to failed: {}", relative, moveError.getMessage());
            }
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("at", Instant.now().toString());
        entry.put("file", relative);
        entry.put("grid", result);
        entry.put("reason", reason);
        synchronized (recent) {
            recent.addFirst(entry);
            while (recent.size() > 40) {
                recent.removeLast();
            }
        }
    }

    /** Unpacks a .zip beside it (safely: plain names only, limited size) and imports the elevation files in it. */
    private String importZip(Path zip) throws IOException {
        Path unpack = importFolder.resolve("." + zip.getFileName() + ".unpacked");
        deleteTree(unpack);
        Files.createDirectories(unpack);
        try {
            long total = 0;
            int entries = 0;
            try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
                ZipEntry entry;
                byte[] buffer = new byte[1 << 16];
                while ((entry = in.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    if (++entries > MAX_ZIP_ENTRIES) {
                        throw new IOException("the .zip holds too many files");
                    }
                    String name;
                    try {
                        name = cleanFileName(entry.getName());
                    } catch (IllegalArgumentException e) {
                        continue;
                    }
                    String extension = extension(name);
                    if (!MAIN.contains(extension) && !SIDECARS.contains(extension)) {
                        continue;
                    }
                    Path target = unpack.resolve(name);
                    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target), 1 << 16)) {
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            total += n;
                            if (total > MAX_UNZIPPED) {
                                throw new IOException("the .zip unpacks to more than 16 GB");
                            }
                            out.write(buffer, 0, n);
                        }
                    }
                }
            }
            List<String> grids = new ArrayList<>();
            List<String> problems = new ArrayList<>();
            List<Path> mains;
            try (Stream<Path> files = Files.list(unpack)) {
                mains = files.filter(p -> MAIN.contains(extension(p.getFileName().toString())) && !extension(p.getFileName().toString()).equals("zip"))
                        .sorted().toList();
            }
            if (mains.isEmpty()) {
                throw new IOException("the .zip holds no elevation file this application reads");
            }
            for (Path file : mains) {
                try {
                    grids.add(importFile(file, file.getFileName().toString(), new ArrayList<>()));
                } catch (IOException | RuntimeException e) {
                    problems.add(file.getFileName() + ": " + e.getMessage());
                }
            }
            if (grids.isEmpty()) {
                throw new IOException(String.join("; ", problems));
            }
            if (!problems.isEmpty()) {
                log.warn("Terrain: in {}, not imported: {}", zip.getFileName(), String.join("; ", problems));
            }
            return String.join(", ", grids) + (problems.isEmpty() ? "" : " (" + problems.size() + " other files not usable)");
        } finally {
            deleteTree(unpack);
        }
    }

    /** Reads one elevation file (and the files beside it that describe it) and stores it as a grid. */
    String importFile(Path file, String originalName, List<Path> used) throws IOException {
        String extension = extension(originalName);
        String base = originalName.substring(0, originalName.length() - extension.length() - 1);
        Path prj = sibling(file, ".prj");
        DemSource.Crs hint = null;
        if (prj != null) {
            used.add(prj);
            hint = DemFormats.crsFromPrj(Files.readString(prj, StandardCharsets.ISO_8859_1));
        }
        Path about = sibling(file, ".json");
        String aboutText = about != null ? Files.readString(about, StandardCharsets.UTF_8) : null;
        DemSource source;
        switch (extension) {
            case "tif", "tiff" -> {
                Path tfw = sibling(file, ".tfw");
                if (tfw == null) {
                    tfw = sibling(file, ".tifw");
                }
                double[] world = null;
                if (tfw != null) {
                    used.add(tfw);
                    world = worldFile(tfw);
                }
                source = new GeoTiff(file, world);
            }
            case "hgt" -> source = DemFormats.hgt(file, originalName);
            case "asc" -> source = DemFormats.asciiGrid(file, hint);
            case "bil" -> {
                Path hdr = sibling(file, ".hdr");
                if (hdr == null) {
                    throw new IOException("a .bil file needs its .hdr beside it (put both in a .zip)");
                }
                used.add(hdr);
                source = DemFormats.bil(file, hdr, hint);
            }
            case "dem" -> {
                Path hdr = sibling(file, ".hdr");
                if (hdr != null) {
                    used.add(hdr);
                    source = DemFormats.bil(file, hdr, hint);
                } else if (aboutText != null && aboutText.contains("\"cols\"")) {
                    source = DemFormats.own(file, about);
                } else {
                    source = DemFormats.usgs(file);
                }
            }
            default -> throw new IOException("." + extension + " files are not elevation files this application reads");
        }
        if (about != null) {
            used.add(about);
        }
        try (DemSource opened = source) {
            DemSource geographic = opened.crs().geographic() ? opened : DemFormats.toGeographic(opened);
            String name = aboutText != null && !aboutText.contains("\"cols\"") ? DemFormats.jsonString(aboutText, "name") : null;
            String sourceText = aboutText != null ? DemFormats.jsonString(aboutText, "source") : null;
            String license = aboutText != null ? DemFormats.jsonString(aboutText, "license") : null;
            String credit = aboutText != null ? DemFormats.jsonString(aboutText, "credit") : null;
            Boolean landOnly = aboutText != null && aboutText.contains("\"landOnly\"")
                    ? aboutText.matches("(?s).*\"landOnly\"\\s*:\\s*true.*") : null;
            return write(gridId(base), geographic, name != null ? name : base,
                    (sourceText != null ? sourceText + "; " : "") + "imported from " + originalName + " (" + geographic.format() + ")",
                    license, credit, landOnly);
        }
    }

    static String gridId(String base) {
        String id = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        if (id.length() > 80) {
            id = id.substring(0, 80);
        }
        return id.isEmpty() ? "terrain" : id;
    }

    /** Writes the grid as NAME.dem (int16 little-endian, -32768 = no data) and NAME.json, the description last. */
    private String write(String id, DemSource source, String name, String sourceText, String license, String credit, Boolean landOnlyGiven) throws IOException {
        int cols = source.cols();
        int rows = source.rows();
        double west = source.x0();
        if (west > 180) {
            west -= 360;
        }
        double east = west + (cols - 1) * source.dx();
        double north = source.y0();
        double south = north - (rows - 1) * source.dy();
        if (east > 180 + source.dx() || west < -180 - source.dx()) {
            throw new IOException("it crosses the 180° meridian; split it into an eastern and a western part");
        }
        if (north > 90 + source.dy() || south < -90 - source.dy()) {
            throw new IOException("its latitudes go beyond the poles; is it really in longitude/latitude?");
        }
        if ((long) cols * rows > GeoTiff.MAX_CELLS) {
            throw new IOException("it is too large (" + cols + " x " + rows + " points)");
        }
        Path dataFile = terrain.folder().resolve(id + ".dem");
        if (terrain.inUse(dataFile) || Files.exists(dataFile)) {
            // The old file may still be mapped (Windows locks it): write the new data under a new name.
            dataFile = terrain.folder().resolve(id + "-" + System.currentTimeMillis() + ".dem");
        }
        Files.createDirectories(terrain.folder());
        Path part = dataFile.resolveSibling(dataFile.getFileName() + ".part");
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        long valid = 0;
        long sea = 0;
        float[] row = new float[cols];
        ByteBuffer buffer = ByteBuffer.allocate(cols * 2).order(ByteOrder.LITTLE_ENDIAN);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(part), 1 << 20)) {
            for (int y = 0; y < rows; y++) {
                source.readRow(y, row);
                buffer.clear();
                for (int x = 0; x < cols; x++) {
                    float v = row[x];
                    short s;
                    if (Float.isNaN(v)) {
                        s = DemFormats.NO_DATA;
                    } else {
                        s = (short) Math.max(-32767, Math.min(32767, Math.round(v)));
                        valid++;
                        if (s < min) {
                            min = s;
                        }
                        if (s > max) {
                            max = s;
                        }
                        if (s <= 0) {
                            sea++;
                        }
                    }
                    buffer.putShort(s);
                }
                out.write(buffer.array(), 0, cols * 2);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }
        if (valid == 0) {
            Files.deleteIfExists(part);
            throw new IOException("it holds no heights (every point is marked as missing)");
        }
        move(part, dataFile);
        // Land only: a land model with its sea at sea level (Copernicus, SRTM). Its sea then shows a coarser grid's depths.
        boolean landOnly = landOnlyGiven != null ? landOnlyGiven : min > -500;
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("source", sourceText);
        if (license != null) {
            json.put("license", license);
        }
        if (credit != null && !credit.isBlank()) {
            json.put("credit", credit.length() > 200 ? credit.substring(0, 200) : credit);
        }
        json.put("format", "int16 little-endian, metres above (+) or below (-) sea level, rows from north to south, cell centres, -32768 = no data");
        json.put("data", dataFile.getFileName().toString());
        json.put("cols", cols);
        json.put("rows", rows);
        json.put("westCentre", west);
        json.put("southCentre", south);
        json.put("northCentre", north);
        json.put("eastCentre", east);
        json.put("cellDegrees", source.dy());
        json.put("cellDegreesX", source.dx());
        json.put("min", min);
        json.put("max", max);
        json.put("landOnly", landOnly);
        json.put("importedAt", Instant.now().toString());
        Path jsonFile = terrain.folder().resolve(id + ".json");
        Path jsonPart = jsonFile.resolveSibling(jsonFile.getFileName() + ".part");
        Files.writeString(jsonPart, toJson(json), StandardCharsets.UTF_8);
        move(jsonPart, jsonFile);
        return id;
    }

    // ---- Small helpers ----

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** A file beside this one with the same base name and the given ending (any letter case), or null. */
    private static Path sibling(Path file, String ending) throws IOException {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        try (Stream<Path> files = Files.list(file.getParent())) {
            return files.filter(p -> p.getFileName().toString().equalsIgnoreCase(base + ending)).findFirst().orElse(null);
        }
    }

    /** A file or folder whose name starts with a dot (such as a .zip being unpacked) is left alone. */
    private static boolean hidden(Path relative) {
        for (Path part : relative) {
            if (part.toString().startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    private static double[] worldFile(Path tfw) throws IOException {
        List<String> lines = Files.readAllLines(tfw, StandardCharsets.ISO_8859_1).stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (lines.size() < 6) {
            throw new IOException("its .tfw world file is incomplete");
        }
        double[] v = new double[6];
        for (int i = 0; i < 6; i++) {
            try {
                v[i] = Double.parseDouble(lines.get(i));
            } catch (NumberFormatException e) {
                throw new IOException("its .tfw world file is not understood");
            }
        }
        return v;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return;
        }
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path p : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String toJson(Map<String, Object> map) {
        StringBuilder s = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            s.append("  \"").append(e.getKey()).append("\": ");
            Object v = e.getValue();
            if (v instanceof String text) {
                s.append('"');
                for (char c : text.toCharArray()) {
                    if (c == '"' || c == '\\') {
                        s.append('\\').append(c);
                    } else if (c < 0x20) {
                        s.append(String.format("\\u%04x", (int) c));
                    } else {
                        s.append(c);
                    }
                }
                s.append('"');
            } else {
                s.append(v);
            }
            s.append(++i < map.size() ? ",\n" : "\n");
        }
        return s.append("}\n").toString();
    }

    /** For the administration page. */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder", importFolder.toString());
        out.put("working", current);
        out.put("waiting", pending);
        out.put("imported", doneCount);
        out.put("failed", failedCount);
        out.put("maxUploadBytes", maxUploadBytes);
        synchronized (recent) {
            out.put("recent", List.copyOf(recent));
        }
        return out;
    }
}
