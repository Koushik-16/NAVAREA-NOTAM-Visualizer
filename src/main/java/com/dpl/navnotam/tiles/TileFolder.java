package com.dpl.navnotam.tiles;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A folder of tiles laid out as {z}/{x}/{y}.{png|jpg|jpeg|webp|gif|pbf|mvt}, as QGIS ("Generate XYZ tiles
 * (Directory)"), gdal2tiles, mb-util and tippecanoe write them, or as {z}/{y}/{x} (the level/row/column order of
 * ArcGIS REST and WMTS addresses, kept by some downloaders). Which of the two, and whether rows count from the top
 * (XYZ) or the bottom (TMS), is read from the pictures themselves (TileLayout); metadata.json "scheme": "tms" or a
 * gdal2tiles tilemapresource.xml decide the row direction when the pictures cannot. High-resolution tiles named
 * y@2x.png are read too. A picture folder with few zoom levels, often one, is shown further out too: the levels
 * below its coarsest are made from it on the fly.
 */
final class TileFolder implements TileSource {

    private static final Set<String> RASTER = Set.of("png", "jpg", "jpeg", "webp", "gif");
    private static final Set<String> VECTOR = Set.of("pbf", "mvt");
    private static final Pattern TILE_NAME = Pattern.compile("(\\d+)(@\\d(?:\\.\\d+)?x)?\\.([A-Za-z]+)");
    private static final Pattern NUMBER = Pattern.compile("\\d{1,8}");
    private static final int MAX_ZOOM_LEVEL = 30;
    /** The extent is measured at the most detailed zoom with no more than this many columns, so a huge folder is not listed whole. */
    private static final int MAX_COLUMNS_TO_MEASURE = 512;
    private static final int MAX_FILES_TO_SIZE = 200_0000;
    private static final int VECTOR_TILE_SIZE = 512;
    /** Zoom levels made below the coarsest stored one, each tile from the four below it. */
    static final int LEVELS_MADE_BELOW = 4;
    /** Made tiles kept in memory, in bytes. */
    private static final long CACHE_BYTES = 64L * 1024 * 1024;
    /** Zoom levels measured for the map's area: the coarsest few, plus the finest that is cheap to list. */
    private static final int ZOOMS_TO_MEASURE = 4;

    private final Path root;
    private final MapInfo info;
    private final String extension;
    private final String suffix;
    private final boolean columnsFirst;
    private final int storedMinZoom;
    private final Map<String, byte[]> made = new LinkedHashMap<>(256, 0.75f, true);
    private long madeBytes;

    private TileFolder(Path root, MapInfo info, String extension, String suffix, boolean columnsFirst, int storedMinZoom) {
        this.root = root;
        this.info = info;
        this.extension = extension;
        this.suffix = suffix;
        this.columnsFirst = columnsFirst;
        this.storedMinZoom = storedMinZoom;
    }

    /** Whether a folder holds tiles in z/x/y form: a zoom folder, with a column folder, with a tile file. */
    static boolean looksLike(Path dir) {
        try {
            return !zoomLevels(dir).isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    static TileFolder open(Path dir, String id) throws MbtilesFile.InvalidMapException {
        return open(dir, id, dir.getFileName().toString());
    }

    /**
     * label names the map when its metadata does not: the folder the administrator put in the maps folder, which
     * may hold the zoom folders further down (MyMap/tiles/{z}/{x}/{y}.png).
     */
    static TileFolder open(Path dir, String id, String label) throws MbtilesFile.InvalidMapException {
        try {
            TreeSet<Integer> zooms = zoomLevels(dir);
            if (zooms.isEmpty()) {
                throw new MbtilesFile.InvalidMapException("This folder holds no tiles in z/x/y folders.");
            }
            int minZoom = zooms.first();
            int maxZoom = zooms.last();
            Path sample = firstTile(dir.resolve(String.valueOf(maxZoom)));
            Matcher name = TILE_NAME.matcher(sample.getFileName().toString());
            if (!name.matches()) {
                throw new MbtilesFile.InvalidMapException("The tile files are not named {y}.png, {y}.jpg, {y}.pbf or similar.");
            }
            String suffix = name.group(2) == null ? "" : name.group(2);
            String extension = name.group(3);
            byte[] sampleBytes = Files.readAllBytes(sample);
            TileImages.Format format = TileImages.format(sampleBytes);
            boolean vector = format == TileImages.Format.VECTOR || VECTOR.contains(extension.toLowerCase(Locale.ROOT));
            if (!vector && (format == TileImages.Format.UNKNOWN || format == TileImages.Format.VECTOR)) {
                throw new MbtilesFile.InvalidMapException("The tiles in this folder are not JPEG, PNG, WebP or GIF images, nor vector tiles.");
            }

            Map<String, String> metadata = metadata(dir);
            boolean declaredXyz = !"tms".equalsIgnoreCase(metadata.getOrDefault("scheme", "xyz"));
            int measureZoom = measureZoom(dir, zooms);
            // Which way round the folder is, from the pictures; vector tiles cannot be compared, and keep {z}/{x}/{y}.
            TileLayout.Layout layout = vector ? new TileLayout.Layout(true, declaredXyz, false, "vector tiles")
                    : TileLayout.detect(dir.resolve(String.valueOf(measureZoom)), extension, suffix, declaredXyz);
            boolean xyz = layout.xyz();
            boolean columnsFirst = layout.columnsFirst();
            long[] extent = extent(dir.resolve(String.valueOf(measureZoom)), extension, suffix, columnsFirst);
            String faults = Stream.of(MbtilesFile.gridProblem(extent, measureZoom),
                            vector ? null : MbtilesFile.imageryProblem(samples(dir, zooms, extension, suffix), new int[] {minZoom, maxZoom}))
                    .filter(java.util.Objects::nonNull).reduce((a, b) -> a + " " + b).orElse(null);
            if (faults != null) {
                throw new MbtilesFile.InvalidMapException(faults + " Export the tiles again.");
            }
            // The area is measured over several zoom levels: one level alone may be only partly downloaded.
            double[] measured = MbtilesFile.extentToBounds(extent, measureZoom, xyz);
            for (int z : zoomsToMeasure(dir, zooms, measureZoom)) {
                long[] e = extent(dir.resolve(String.valueOf(z)), extension, suffix, columnsFirst);
                if (MbtilesFile.gridProblem(e, z) == null) {
                    measured = union(measured, MbtilesFile.extentToBounds(e, z, xyz));
                }
            }
            double[] claimed = MbtilesFile.parseBounds(metadata.get("bounds"));
            boolean trustworthy = claimed != null && claimed[2] - claimed[0] < 350 && MbtilesFile.overlaps(claimed, measured);
            double[] bounds = trustworthy ? claimed : measured;
            int tileSize = vector ? VECTOR_TILE_SIZE : Math.max(TileImages.width(sampleBytes), 1);
            String folder = label;
            String title = metadata.getOrDefault("name", "").isBlank() ? folder : metadata.get("name").trim();
            List<String> notes = new ArrayList<>();
            if (!columnsFirst) {
                notes.add("Tiles are stored as {z}/{y}/{x} (row folders), found from the pictures.");
            }
            if (layout.detected() && xyz != declaredXyz) {
                notes.add("Rows count from the " + (xyz ? "top (XYZ)" : "bottom (TMS)") + ", found from the pictures"
                        + (metadata.containsKey("scheme") ? ", not as the folder's metadata says." : "."));
            }
            String gaps = coverageNote(dir.resolve(String.valueOf(measureZoom)), extent, measureZoom, extension, suffix);
            if (gaps != null) {
                notes.add(gaps);
            }
            // Pictures are also shown further out than the coarsest stored level: those levels are made from it.
            int shownMinZoom = vector ? minZoom : Math.max(0, minZoom - LEVELS_MADE_BELOW);
            if (shownMinZoom < minZoom) {
                notes.add("Stored zoom " + minZoom + (maxZoom > minZoom ? " to " + maxZoom : "") + "; zoom " + shownMinZoom + " to " + (minZoom - 1)
                        + " are made from it when needed.");
            }
            MapInfo info = new MapInfo(id, title, folder, sizeOf(dir), shownMinZoom, maxZoom, tileSize,
                    vector ? MapInfo.VECTOR : format.name(), bounds, xyz, "FOLDER", null, null,
                    notes.isEmpty() ? null : String.join(" ", notes));
            return new TileFolder(dir, info, extension, suffix, columnsFirst, minZoom);
        } catch (IOException e) {
            throw new MbtilesFile.InvalidMapException("The tile folder could not be read: " + e.getMessage());
        }
    }

    @Override
    public MapInfo info() {
        return info;
    }

    @Override
    public Optional<byte[]> tile(int z, int x, int y) throws IOException {
        if (z < info.minZoom() || z > info.maxZoom() || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
            return Optional.empty();
        }
        return z < storedMinZoom ? made(z, x, y) : stored(z, x, y);
    }

    private Optional<byte[]> stored(int z, int x, int y) throws IOException {
        long row = info.xyzScheme() ? y : (1L << z) - 1 - y;
        String first = columnsFirst ? Integer.toString(x) : Long.toString(row);
        String second = columnsFirst ? Long.toString(row) : Integer.toString(x);
        // Built from numbers only, so a request can never reach outside the folder.
        Path file = root.resolve(Integer.toString(z)).resolve(first).resolve(second + suffix + "." + extension);
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    /** A tile below the coarsest stored level, made from the four tiles under it and kept in memory. */
    private Optional<byte[]> made(int z, int x, int y) throws IOException {
        if (!MbtilesFile.overlaps(tileBounds(z, x, y), info.bounds())) {
            return Optional.empty();
        }
        String key = z + "/" + x + "/" + y;
        synchronized (made) {
            byte[] cached = made.get(key);
            if (cached != null) {
                return cached.length == 0 ? Optional.empty() : Optional.of(cached);
            }
        }
        int size = info.tileSize();
        BufferedImage out = null;
        Graphics2D g = null;
        for (int dy = 0; dy < 2; dy++) {
            for (int dx = 0; dx < 2; dx++) {
                Optional<byte[]> child = tile(z + 1, 2 * x + dx, 2 * y + dy);
                if (child.isEmpty()) {
                    continue;
                }
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(child.get()));
                if (image == null) {
                    continue;
                }
                if (out == null) {
                    out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
                    g = out.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                }
                g.drawImage(image, dx * size / 2, dy * size / 2, size / 2, size / 2, null);
            }
        }
        byte[] bytes = new byte[0];
        if (out != null) {
            g.dispose();
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            ImageIO.write(out, "png", png);
            bytes = png.toByteArray();
        }
        synchronized (made) {
            if (made.put(key, bytes) == null) {
                madeBytes += bytes.length + 64;
            }
            var oldest = made.entrySet().iterator();
            while (madeBytes > CACHE_BYTES && oldest.hasNext()) {
                madeBytes -= oldest.next().getValue().length + 64;
                oldest.remove();
            }
        }
        return bytes.length == 0 ? Optional.empty() : Optional.of(bytes);
    }

    /** [west, south, east, north] of an XYZ tile. */
    private static double[] tileBounds(int z, int x, int y) {
        return MbtilesFile.extentToBounds(new long[] {x, x, y, y}, z, true);
    }

    private static double[] union(double[] a, double[] b) {
        return new double[] {Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3])};
    }

    /** The coarsest few zoom levels and any others that are cheap to list, apart from the one already measured. */
    private static List<Integer> zoomsToMeasure(Path dir, TreeSet<Integer> zooms, int measured) throws IOException {
        List<Integer> out = new ArrayList<>();
        for (int z : zooms) {
            if (out.size() >= ZOOMS_TO_MEASURE) {
                break;
            }
            if (z != measured && columns(dir.resolve(String.valueOf(z))).size() <= MAX_COLUMNS_TO_MEASURE) {
                out.add(z);
            }
        }
        return out;
    }

    /**
     * A note when much of the map's rectangle has no tiles at the measured zoom, as after a download that stopped
     * part way: the map then shows only where tiles are.
     */
    private static String coverageNote(Path zoomDir, long[] extent, int zoom, String extension, String suffix) throws IOException {
        long expected = (extent[1] - extent[0] + 1) * (extent[3] - extent[2] + 1);
        long count = 0;
        String end = suffix + "." + extension;
        for (Path folder : columns(zoomDir)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*" + end)) {
                for (Path ignored : files) {
                    count++;
                }
            }
        }
        if (expected <= 0 || count >= expected * 0.8) {
            return null;
        }
        return String.format(Locale.ROOT, "Zoom %d holds %,d of the %,d tiles of its area (%d%%): the download may be incomplete.",
                zoom, count, expected, Math.round(100.0 * count / expected));
    }

    @Override
    public void close() {
        // Nothing is held open between requests.
    }

    /** Zoom folders (0 to 30) that contain at least one column folder with a tile in it. */
    private static TreeSet<Integer> zoomLevels(Path dir) throws IOException {
        TreeSet<Integer> zooms = new TreeSet<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (Files.isDirectory(child) && name.matches("\\d{1,2}") && Integer.parseInt(name) <= MAX_ZOOM_LEVEL) {
                    try {
                        firstTile(child);
                        zooms.add(Integer.parseInt(name));
                    } catch (MbtilesFile.InvalidMapException e) {
                        // An empty zoom folder is ignored.
                    }
                }
            }
        }
        return zooms;
    }

    private static Path firstTile(Path zoomDir) throws IOException, MbtilesFile.InvalidMapException {
        try (DirectoryStream<Path> columns = Files.newDirectoryStream(zoomDir)) {
            for (Path column : columns) {
                if (!Files.isDirectory(column) || !NUMBER.matcher(column.getFileName().toString()).matches()) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(column)) {
                    for (Path file : files) {
                        Matcher m = TILE_NAME.matcher(file.getFileName().toString());
                        if (m.matches() && (RASTER.contains(m.group(3).toLowerCase(Locale.ROOT)) || VECTOR.contains(m.group(3).toLowerCase(Locale.ROOT)))
                                && Files.isRegularFile(file) && Files.size(file) > 0) {
                            return file;
                        }
                    }
                }
            }
        }
        throw new MbtilesFile.InvalidMapException("No tile files found.");
    }

    private static List<Path> columns(Path zoomDir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> columns = Files.newDirectoryStream(zoomDir)) {
            for (Path column : columns) {
                if (Files.isDirectory(column) && NUMBER.matcher(column.getFileName().toString()).matches()) {
                    out.add(column);
                }
            }
        }
        return out;
    }

    private static int measureZoom(Path dir, TreeSet<Integer> zooms) throws IOException {
        for (int z : zooms.descendingSet()) {
            if (columns(dir.resolve(String.valueOf(z))).size() <= MAX_COLUMNS_TO_MEASURE) {
                return z;
            }
        }
        return zooms.first();
    }

    /**
     * Columns and rows present at one zoom, as stored: min column, max column, min row, max row. In a
     * {z}/{y}/{x} folder the folders are rows and the files columns.
     */
    private static long[] extent(Path zoomDir, String extension, String suffix, boolean columnsFirst) throws IOException {
        long[] e = extent(zoomDir, extension, suffix);
        return columnsFirst ? e : new long[] {e[2], e[3], e[0], e[1]};
    }

    /** The first and second numbered levels present at one zoom: min folder, max folder, min file, max file. */
    private static long[] extent(Path zoomDir, String extension, String suffix) throws IOException {
        long minX = Long.MAX_VALUE, maxX = Long.MIN_VALUE, minY = Long.MAX_VALUE, maxY = Long.MIN_VALUE;
        String end = suffix + "." + extension;
        for (Path column : columns(zoomDir)) {
            long x = Long.parseLong(column.getFileName().toString());
            try (DirectoryStream<Path> files = Files.newDirectoryStream(column, "*" + end)) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    String number = name.substring(0, name.length() - end.length());
                    if (!NUMBER.matcher(number).matches()) {
                        continue;
                    }
                    long y = Long.parseLong(number);
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (minX == Long.MAX_VALUE) {
            throw new IOException("no tiles at zoom " + zoomDir.getFileName());
        }
        return new long[] {minX, maxX, minY, maxY};
    }

    /** A few tiles from the lowest zooms and from the most detailed one, for the blank-export check. */
    private static Collection<byte[]> samples(Path dir, TreeSet<Integer> zooms, String extension, String suffix) throws IOException {
        Map<String, byte[]> samples = new LinkedHashMap<>();
        String end = suffix + "." + extension;
        List<Integer> levels = new ArrayList<>(zooms.headSet(zooms.first() + 4));
        levels.add(zooms.last());
        for (int z : levels) {
            List<Path> columns = columns(dir.resolve(String.valueOf(z)));
            int step = Math.max(1, columns.size() / 5);
            for (int i = 0; i < columns.size() && samples.size() < 40; i += step) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(columns.get(i), "*" + end)) {
                    for (Path file : files) {
                        samples.put(z + "/" + file, Files.readAllBytes(file));
                        break;
                    }
                }
            }
        }
        return samples.values();
    }

    private static long sizeOf(Path dir) throws IOException {
        
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).sum();
        }
        
    }

    /** name, scheme and bounds from mb-util / tippecanoe metadata.json, or the scheme of a gdal2tiles folder. */
    private static Map<String, String> metadata(Path dir) {
        Map<String, String> out = new java.util.HashMap<>();
        Path json = dir.resolve("metadata.json");
        if (Files.isRegularFile(json)) {
            try {
                String text = Files.readString(json, StandardCharsets.UTF_8);
                for (String key : new String[] {"name", "scheme", "bounds"}) {
                    Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\"([^\"]*)\"|\\[([^\\]]*)])").matcher(text);
                    if (m.find()) {
                        out.put(key, m.group(2) != null ? m.group(2) : m.group(3));
                    }
                }
            } catch (IOException e) {
                // Unreadable metadata is ignored; the tiles themselves are measured.
            }
        }
        if (!out.containsKey("scheme") && Files.isRegularFile(dir.resolve("tilemapresource.xml"))) {
            out.put("scheme", "tms");
        }
        return out;
    }

    /** Stable while the folder is unchanged; a new value when tiles are added or removed, so browsers fetch them again. */
    static String idFor(Path dir) throws IOException {
        return idFor(dir, dir.getFileName().toString());
    }

    static String idFor(Path dir, String label) throws IOException {
        String folder = label.toLowerCase(Locale.ROOT);
        String slug = folder.replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        StringBuilder version = new StringBuilder().append(Files.getLastModifiedTime(dir).toMillis());
        for (int z : zoomLevels(dir)) {
            version.append(':').append(z).append('=').append(Files.getLastModifiedTime(dir.resolve(String.valueOf(z))).toMillis());
        }
        return (slug.isEmpty() ? "tiles" : slug) + "-" + Integer.toHexString(version.toString().hashCode());
    }
}
