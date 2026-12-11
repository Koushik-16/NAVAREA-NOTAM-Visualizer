package com.dpl.navnotam.tiles;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.sqlite.SQLiteConfig;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** One open, read-only .mbtiles file. Each has its own small connection pool. */
public final class MbtilesFile implements TileSource {

    /** The file cannot be used as a raster base map, with a reason a person can act on. */
    public static final class InvalidMapException extends Exception {
        InvalidMapException(String message) {
            super(message);
        }
    }

    private static final double MAX_MERCATOR_LAT = 85.0511;
    private static final int LOW_ZOOMS_TO_SAMPLE = 4;
    private static final int SAMPLES_PER_LOW_ZOOM = 6;
    private static final int SAMPLES_ACROSS_TOP_ZOOM = 5;
    /** JPEG noise on a blank tile stays within a few levels of its colour. */
    private static final int PLAIN_TOLERANCE = 6;
    /** The format reported for vector maps, which the browser draws itself. */
    static final String VECTOR_FORMAT = MapInfo.VECTOR;
    /** Vector tiles are laid out for 512 pixels, so zoom 14 data is drawn at true detail at view zoom 15. */
    private static final int VECTOR_TILE_SIZE = 512;
    private static final int VECTOR_EXTENT_ZOOM = 8;
    private static final int MAX_ZOOM_LEVEL = 30;

    private final MapInfo info;
    private final HikariDataSource pool;

    private MbtilesFile(MapInfo info, HikariDataSource pool) {
        this.info = info;
        this.pool = pool;
    }

    static MbtilesFile open(Path path, String id, int poolSize) throws InvalidMapException {
        MapInfo info = inspect(path, id);
        HikariConfig config = new HikariConfig();
        config.setPoolName("mbtiles-" + UUID.randomUUID());
        config.setJdbcUrl(jdbcUrl(path));
        config.setDriverClassName("org.sqlite.JDBC");
        // SQLite fixes read-only at open time, and refuses a pool setting that disagrees with it.
        config.setReadOnly(true);
        config.setDataSourceProperties(sqliteConfig().toProperties());
        config.setMaximumPoolSize(poolSize);
        // No idle connections, so a map that is not in use keeps no file handle open and can be deleted.
        config.setMinimumIdle(0);
        config.setIdleTimeout(30_000);
        config.setConnectionTestQuery("SELECT 1");
        return new MbtilesFile(info, new HikariDataSource(config));
    }

    /** Reads what the file really holds, and refuses anything that could not be drawn as a base map. */
    static MapInfo inspect(Path path, String id) throws InvalidMapException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(path), sqliteConfig().toProperties())) {
            requireTiles(c);
            Map<String, String> metadata = readMetadata(c);
            int[] zooms = zoomRange(c);
            byte[] sample = sampleTile(c, zooms[1]);
            TileImages.Format format = TileImages.format(sample);
            String declared = metadata.getOrDefault("format", "").toLowerCase(Locale.ROOT);
            if (format == TileImages.Format.VECTOR || declared.equals("pbf") || declared.equals("mvt")) {
                return inspectVector(path, id, c, metadata, zooms);
            }
            if (format == TileImages.Format.UNKNOWN) {
                throw new InvalidMapException("The tiles in this file are not JPEG, PNG, WebP or GIF images.");
            }
            int width = TileImages.width(sample);
            double[] claimedBounds = parseBounds(metadata.get("bounds"));
            long[] extent = tileExtent(c, zooms[1]);
            // Every fault is reported at once, so one new export can fix them all.
            String grid = gridProblem(extent, zooms[1]);
            if (grid == null && zooms[0] != zooms[1]) {
                grid = gridProblem(tileExtent(c, zooms[0]), zooms[0]);
            }
            String faults = String.join(" ", java.util.stream.Stream.of(imageryProblem(sampleTiles(c, zooms, extent), zooms), grid)
                    .filter(java.util.Objects::nonNull).toList());
            if (!faults.isEmpty()) {
                throw new InvalidMapException(faults + " Export the map again.");
            }
            boolean xyz = "xyz".equalsIgnoreCase(metadata.get("scheme"))
                    || (metadata.get("scheme") == null && declaredBoundsPointToXyz(claimedBounds, extent, zooms[1]));
            double[] measured = extentToBounds(extent, zooms[1], xyz);
            // Metadata often claims the whole world or the wrong place, and the tiles do not lie.
            boolean trustworthy = claimedBounds != null && claimedBounds[2] - claimedBounds[0] < 350 && overlaps(claimedBounds, measured);
            // Stated bounds are often rounded, so the tiles themselves are always included.
            double[] bounds = trustworthy ? new double[] {Math.min(claimedBounds[0], measured[0]), Math.min(claimedBounds[1], measured[1]),
                    Math.max(claimedBounds[2], measured[2]), Math.max(claimedBounds[3], measured[3])} : measured;
            String name = metadata.get("name");
            String filename = path.getFileName().toString();
            return new MapInfo(id, name == null || name.isBlank() ? stripExtension(filename) : name.trim(), filename,
                    Files.size(path), zooms[0], zooms[1], width > 0 ? width : 256, format.name(), bounds, xyz, "MBTILES");
        } catch (SQLException | java.io.IOException e) {
            throw new InvalidMapException("This is not a readable MBTiles file. It may be damaged, or not an SQLite database.");
        }
    }

    /**
     * Vector maps are usually whole-world extracts of tens of gigabytes, often stored as a view over
     * de-duplicated tiles. Anything that reads every tile at the top zoom would take minutes, so the
     * area is measured at a zoom of at most {@value #VECTOR_EXTENT_ZOOM}, where even a world map has
     * only tens of thousands of tiles. The browser draws them, so there is no imagery to check.
     */
    private static MapInfo inspectVector(Path path, String id, Connection c, Map<String, String> metadata, int[] zooms)
            throws SQLException, java.io.IOException, InvalidMapException {
        int zoom = Math.max(zooms[0], Math.min(zooms[1], VECTOR_EXTENT_ZOOM));
        long[] extent = tileExtent(c, zoom);
        String grid = gridProblem(extent, zoom);
        if (grid != null) {
            throw new InvalidMapException(grid + " Export the map again.");
        }
        double[] claimedBounds = parseBounds(metadata.get("bounds"));
        boolean xyz = "xyz".equalsIgnoreCase(metadata.get("scheme"))
                || (metadata.get("scheme") == null && declaredBoundsPointToXyz(claimedBounds, extent, zoom));
        double[] measured = extentToBounds(extent, zoom, xyz);
        // A coarse zoom overstates the area, so believable metadata bounds are used as they are.
        boolean trustworthy = claimedBounds != null && claimedBounds[2] - claimedBounds[0] < 350 && overlaps(claimedBounds, measured);
        String name = metadata.get("name");
        String filename = path.getFileName().toString();
        return new MapInfo(id, name == null || name.isBlank() ? stripExtension(filename) : name.trim(), filename,
                Files.size(path), zooms[0], zooms[1], VECTOR_TILE_SIZE, VECTOR_FORMAT, trustworthy ? claimedBounds : measured, xyz, "MBTILES");
    }

    @Override
    public MapInfo info() {
        return info;
    }

    @Override
    public Optional<byte[]> tile(int z, int x, int y) throws java.io.IOException {
        try {
            return read(z, x, y);
        } catch (SQLException e) {
            throw new java.io.IOException(e.getMessage(), e);
        }
    }

    private Optional<byte[]> read(int z, int x, int y) throws SQLException {
        if (z < info.minZoom() || z > info.maxZoom()) {
            return Optional.empty();
        }
        // MBTiles rows normally count from the bottom (TMS). A few tools write XYZ and say so in metadata.
        long row = info.xyzScheme() ? y : (1L << z) - 1 - y;
        try (Connection connection = pool.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?")) {
            statement.setInt(1, z);
            statement.setInt(2, x);
            statement.setLong(3, row);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getBytes(1)) : Optional.empty();
            }
        }
    }


    static Optional<byte[]> cropAndEnlarge(byte[] source, int levels, int x, int y) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(source));
            if (image == null) {
                return Optional.empty();
            }
            int cells = 1 << levels;
            double cell = (double) image.getWidth() / cells;
            int left = (int) Math.floor((x % cells) * cell);
            int top = (int) Math.floor((y % cells) * cell);
            int size = Math.max(1, (int) Math.ceil(cell));
            BufferedImage part = image.getSubimage(left, top, Math.min(size, image.getWidth() - left), Math.min(size, image.getHeight() - top));
            BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(part, 0, 0, out.getWidth(), out.getHeight(), null);
            g.dispose();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(out, "png", bytes);
            return Optional.of(bytes.toByteArray());
        } catch (java.io.IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        pool.close();
    }

    private static void requireTiles(Connection c) throws SQLException, InvalidMapException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT 1 FROM sqlite_master WHERE name = 'tiles' AND type IN ('table', 'view')")) {
            if (!rs.next()) {
                throw new InvalidMapException("This SQLite file has no tiles table, so it is not an MBTiles map.");
            }
        }
    }

    private static Map<String, String> readMetadata(Connection c) {
        Map<String, String> values = new HashMap<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT name, value FROM metadata")) {
            while (rs.next()) {
                values.put(String.valueOf(rs.getString(1)).toLowerCase(Locale.ROOT), rs.getString(2));
            }
        } catch (SQLException e) {
            return Map.of();
        }
        return values;
    }

    /**
     * One indexed lookup per zoom level. MIN and MAX over the whole table would read every tile when
     * "tiles" is a view over de-duplicated tiles, as in most large maps, which takes minutes.
     */
    private static int[] zoomRange(Connection c) throws SQLException, InvalidMapException {
        int min = -1;
        int max = -1;
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM tiles WHERE zoom_level = ? LIMIT 1")) {
            for (int z = 0; z <= MAX_ZOOM_LEVEL; z++) {
                s.setInt(1, z);
                try (ResultSet rs = s.executeQuery()) {
                    if (rs.next()) {
                        min = min < 0 ? z : min;
                        max = z;
                    }
                }
            }
        }
        if (min < 0) {
            throw new InvalidMapException("This MBTiles file contains no tiles.");
        }
        return new int[] {min, max};
    }

    private static byte[] sampleTile(Connection c, int zoom) throws SQLException, InvalidMapException {
        try (PreparedStatement s = c.prepareStatement("SELECT tile_data FROM tiles WHERE zoom_level = ? AND length(tile_data) > 0 LIMIT 1")) {
            s.setInt(1, zoom);
            try (ResultSet rs = s.executeQuery()) {
                if (rs.next()) {
                    return rs.getBytes(1);
                }
            }
        }
        throw new InvalidMapException("The tiles in this file are empty.");
    }

    /** Tile numbers past the edge of the world grid mean the exporter numbered the tiles wrongly, so none would land in the right place. */
    static String gridProblem(long[] extent, int zoom) {
        long last = (1L << zoom) - 1;
        if (extent[0] >= 0 && extent[2] >= 0 && extent[1] <= last && extent[3] <= last) {
            return null;
        }
        return String.format(Locale.ROOT, "The tile numbers run past the edge of the world grid: zoom %d has columns and rows 0 to %,d, "
                + "but the file uses columns %,d to %,d and rows %,d to %,d, so the tiles cannot be placed.",
                zoom, last, extent[0], extent[1], extent[2], extent[3]);
    }

    /**
     * A few tiles from the lowest zooms, where a whole map fits in a handful, and from across the most detailed zoom.
     * Each tile counts once, however many of the queries find it.
     */
    private static Collection<byte[]> sampleTiles(Connection c, int[] zooms, long[] extent) throws SQLException {
        Map<String, byte[]> samples = new LinkedHashMap<>();
        try (PreparedStatement s = c.prepareStatement("SELECT tile_column, tile_row, tile_data FROM tiles "
                + "WHERE zoom_level = ? AND length(tile_data) > 0 LIMIT " + SAMPLES_PER_LOW_ZOOM)) {
            for (int z = zooms[0]; z <= Math.min(zooms[1], zooms[0] + LOW_ZOOMS_TO_SAMPLE - 1); z++) {
                s.setInt(1, z);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        samples.put(z + "/" + rs.getLong(1) + "/" + rs.getLong(2), rs.getBytes(3));
                    }
                }
            }
        }
        try (PreparedStatement s = c.prepareStatement("SELECT tile_column, tile_row, tile_data FROM tiles "
                + "WHERE zoom_level = ? AND tile_column >= ? AND length(tile_data) > 0 LIMIT 1")) {
            for (int step = 0; step < SAMPLES_ACROSS_TOP_ZOOM; step++) {
                s.setInt(1, zooms[1]);
                s.setLong(2, extent[0] + (extent[1] - extent[0]) * step / (SAMPLES_ACROSS_TOP_ZOOM - 1));
                try (ResultSet rs = s.executeQuery()) {
                    if (rs.next()) {
                        samples.put(zooms[1] + "/" + rs.getLong(1) + "/" + rs.getLong(2), rs.getBytes(3));
                    }
                }
            }
        }
        return samples.values();
    }

    /** Exports that fail to download a map often still write a full set of tiles, every one of them blank. */
    static String imageryProblem(Collection<byte[]> samples, int[] zooms) {
        Set<String> distinct = new HashSet<>();
        Set<Integer> colours = new HashSet<>();
        boolean allPlain = true;
        for (byte[] tile : samples) {
            distinct.add(tile.length + ":" + Arrays.hashCode(tile));
            Integer colour = plainColour(tile);
            if (colour == null) {
                allPlain = false;
            } else {
                colours.add(colour);
            }
        }
        String checked = String.format(Locale.ROOT, "Every tile checked (%d, from zoom %d to %d)", samples.size(), zooms[0], zooms[1]);
        String advice = ", so the file holds no map imagery. The exporter probably saved empty tiles, for example when it could not "
                + "download the map.";
        if (allPlain && !samples.isEmpty()) {
            String colour = colours.size() == 1 ? describe(colours.iterator().next()) : "a single plain colour";
            return checked + " is plain " + colour + advice;
        }
        if (samples.size() >= 4 && distinct.size() == 1) {
            return checked + " is the same image" + advice;
        }
        return null;
    }

    /** The tile's colour when it is one flat colour, or null when it shows anything, or cannot be decoded here. */
    static Integer plainColour(byte[] tile) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(tile));
            if (image == null) {
                return null;
            }
            // Every pixel, because a sparse tile can hold only a thin coastline or a small label.
            int[] pixels = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
            int first = pixels[0];
            for (int pixel : pixels) {
                for (int shift = 0; shift <= 24; shift += 8) {
                    if (Math.abs((pixel >>> shift & 0xff) - (first >>> shift & 0xff)) > PLAIN_TOLERANCE) {
                        return null;
                    }
                }
            }
            return first;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    private static String describe(int argb) {
        int alpha = argb >>> 24;
        int red = argb >> 16 & 0xff;
        int green = argb >> 8 & 0xff;
        int blue = argb & 0xff;
        if (alpha < 16) {
            return "transparent";
        }
        if (red >= 240 && green >= 240 && blue >= 240) {
            return "white";
        }
        if (red <= 15 && green <= 15 && blue <= 15) {
            return "black";
        }
        return String.format(Locale.ROOT, "colour #%02X%02X%02X", red, green, blue);
    }

    static double[] parseBounds(String raw) {
        if (raw == null) {
            return null;
        }
        String[] parts = raw.split(",");
        if (parts.length != 4) {
            return null;
        }
        try {
            double west = Double.parseDouble(parts[0].trim());
            double south = Double.parseDouble(parts[1].trim());
            double east = Double.parseDouble(parts[2].trim());
            double north = Double.parseDouble(parts[3].trim());
            boolean valid = Math.abs(west) <= 180 && Math.abs(east) <= 180 && Math.abs(south) <= 90 && Math.abs(north) <= 90 && south < north;
            return valid ? new double[] {west, south, east, north} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The tile columns and rows held at the most detailed zoom: min column, max column, min row, max row. */
    private static long[] tileExtent(Connection c, int zoom) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM " + positionTable(c) + " WHERE zoom_level = ?")) {
            s.setInt(1, zoom);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)};
            }
        }
    }

    /**
     * Where tile positions can be read without the tiles themselves. De-duplicated files (MapTiler,
     * OpenMapTiles, mbutil) keep positions in "map" and the data in "images", joined by the "tiles" view.
     * Reading "map" alone uses only its index: on a 75 GB planet file, zoom 8 takes 0.03 s this way and
     * 10 s through the view, which looks up every tile's data as well.
     */
    private static String positionTable(Connection c) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT"
                     + " (SELECT type FROM sqlite_master WHERE name = 'tiles') = 'view'"
                     + " AND EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'map')"
                     + " AND (SELECT COUNT(*) FROM pragma_table_info('map') WHERE name IN ('zoom_level', 'tile_column', 'tile_row')) = 3")) {
            return rs.next() && rs.getBoolean(1) ? "map" : "tiles";
        }
    }

    static double[] extentToBounds(long[] extent, int zoom, boolean xyz) {
        long n = 1L << zoom;
        long firstRow = xyz ? extent[2] : n - 1 - extent[3];
        long lastRow = xyz ? extent[3] : n - 1 - extent[2];
        return new double[] {extent[0] * 360.0 / n - 180, Math.max(rowToLat(lastRow + 1, n), -MAX_MERCATOR_LAT),
                (extent[1] + 1) * 360.0 / n - 180, Math.min(rowToLat(firstRow, n), MAX_MERCATOR_LAT)};
    }

    /** Some tools write XYZ rows without saying so. The declared area shows which reading is right. */
    private static boolean declaredBoundsPointToXyz(double[] declared, long[] extent, int zoom) {
        if (declared == null || declared[2] - declared[0] >= 350) {
            return false;
        }
        return overlaps(declared, extentToBounds(extent, zoom, true)) && !overlaps(declared, extentToBounds(extent, zoom, false));
    }

    static boolean overlaps(double[] a, double[] b) {
        return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3];
    }

    private static double rowToLat(long row, long n) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2.0 * row / n))));
    }

    private static SQLiteConfig sqliteConfig() {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        return config;
    }

    private static String jdbcUrl(Path path) {
        return "jdbc:sqlite:" + path.toAbsolutePath().toUri() + "?mode=ro&immutable=1";
    }

    static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    static String idFor(Path path) throws java.io.IOException {
        String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
        String slug = stripExtension(filename).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        // The version part changes when the file does, so browsers never show cached tiles from an old copy.
        String version = Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis();
        String hash = Integer.toHexString(java.util.Arrays.hashCode(version.getBytes(StandardCharsets.UTF_8)));
        return (slug.isEmpty() ? "map" : slug) + "-" + hash;
    }
}
