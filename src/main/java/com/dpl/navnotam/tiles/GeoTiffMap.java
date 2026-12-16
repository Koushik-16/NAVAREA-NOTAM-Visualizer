package com.dpl.navnotam.tiles;

import com.dpl.navnotam.terrain.Utm;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.TIFFField;
import javax.imageio.stream.ImageInputStream;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A georeferenced picture in a GeoTIFF file (.tif, .tiff): a scanned or exported chart, satellite or aerial imagery.
 * It is cut into web map tiles on the server when they are asked for, so a picture of any size shows at full
 * detail. Its position comes from the GeoTIFF tags (or a world file beside it), in longitude/latitude (EPSG:4326),
 * Web Mercator (EPSG:3857) or UTM (WGS 84, EPSG:326xx and 327xx). A cloud-optimised GeoTIFF's overviews are used for
 * the coarser zooms. Pictures in 8-bit colour, grey or a palette are shown; a GeoTIFF of heights belongs under
 * Admin, Terrain instead.
 */
final class GeoTiffMap implements TileSource {

    static final long MAX_BYTES = 8L * 1024 * 1024 * 1024;
    private static final int TILE = 256;
    private static final int PIXEL_SCALE = 33550;
    private static final int TIEPOINT = 33922;
    private static final int TRANSFORMATION = 34264;
    private static final int GEO_KEYS = 34735;
    private static final int GDAL_NODATA = 42113;
    private static final double EARTH = 6378137.0;
    private static final double HALF_WORLD = Math.PI * EARTH;
    private static final int READERS = 4;
    private static final long CACHE_BYTES = 96L * 1024 * 1024;
    /** Zoom levels shown below the picture's full detail. */
    private static final int LEVELS_BELOW_DETAIL = 10;

    /** Where the picture lies: its top-left corner and pixel size in its projection, and that projection. */
    record Placement(double x0, double y0, double dx, double dy, String crs, int utmZone, boolean south) {
    }

    /** One resolution of the picture: the full picture (index 0) or an overview, and its size. */
    private record Level(int index, int width, int height, double factor) {
    }

    private final Path file;
    private final MapInfo info;
    private final Placement place;
    private final List<Level> levels;
    private final Integer noData;
    private final Deque<ImageReader> idle = new ArrayDeque<>();
    private final List<ImageReader> all = new ArrayList<>();
    private final Map<String, byte[]> cache = new LinkedHashMap<>(256, 0.75f, true);
    private long cacheBytes;

    private GeoTiffMap(Path file, MapInfo info, Placement place, List<Level> levels, Integer noData) {
        this.file = file;
        this.info = info;
        this.place = place;
        this.levels = levels;
        this.noData = noData;
    }

    static boolean looksLike(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return (name.endsWith(".tif") || name.endsWith(".tiff")) && Files.isRegularFile(file);
    }

    static GeoTiffMap open(Path file, String id) throws MbtilesFile.InvalidMapException {
        try {
            if (Files.size(file) > MAX_BYTES) {
                throw new MbtilesFile.InvalidMapException("The GeoTIFF is larger than 8 GB. Cut it into tiles (QGIS: Generate XYZ tiles) instead.");
            }
            ImageReader reader = reader(file);
            try {
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                IIOMetadata metadata = reader.getImageMetadata(0);
                TIFFDirectory dir = TIFFDirectory.createFromMetadata(metadata);
                var type = reader.getRawImageType(0);
                int bands = type == null ? 0 : type.getNumBands();
                int bits = type == null ? 0 : type.getSampleModel().getSampleSize(0);
                boolean palette = type != null && type.getColorModel() instanceof java.awt.image.IndexColorModel;
                if (bits > 8 && !palette) {
                    throw new MbtilesFile.InvalidMapException("This GeoTIFF holds " + bits + "-bit values, such as heights, not a picture. "
                            + "Elevation files go under Admin, Terrain.");
                }
                if (bands != 1 && bands != 3 && bands != 4 && bands != 2) {
                    throw new MbtilesFile.InvalidMapException("This GeoTIFF has " + bands + " bands; only colour, grey or palette pictures are shown.");
                }
                Placement place = placement(dir, file);
                // Overviews: further images in the file, smaller by a whole factor.
                List<Level> levels = new ArrayList<>();
                levels.add(new Level(0, width, height, 1));
                int count = reader.getNumImages(true);
                for (int i = 1; i < count && i < 20; i++) {
                    int w = reader.getWidth(i);
                    int h = reader.getHeight(i);
                    double factor = (double) width / w;
                    if (w > 0 && h > 0 && factor > 1.5 && Math.abs((double) height / h - factor) / factor < 0.02) {
                        levels.add(new Level(i, w, h, factor));
                    }
                }
                levels.sort((a, b) -> Double.compare(a.factor(), b.factor()));
                Integer noData = null;
                TIFFField nd = dir.getTIFFField(GDAL_NODATA);
                if (nd != null) {
                    try {
                        noData = (int) Math.round(Double.parseDouble(nd.getAsString(0).trim()));
                    } catch (RuntimeException e) {
                        noData = null;
                    }
                }
                double[] bounds = bounds(place, width, height);
                double midLat = Math.toRadians((bounds[1] + bounds[3]) / 2);
                double metresPerPixel = switch (place.crs()) {
                    case "EPSG:4326" -> place.dx() * 111_319.49 * Math.cos(midLat);
                    case "EPSG:3857" -> place.dx() * Math.cos(midLat);
                    default -> place.dx();
                };
                int detail = (int) Math.round(Math.log(156_543.034 / Math.max(metresPerPixel, 0.01)) / Math.log(2));
                detail = Math.max(0, Math.min(24, detail));
                String filename = file.getFileName().toString();
                String note = String.format(Locale.ROOT, "GeoTIFF %,d x %,d pixels in %s%s, cut into tiles on the server.", width, height,
                        place.crs().equals("UTM") ? "UTM zone " + place.utmZone() + (place.south() ? "S" : "N") : place.crs(),
                        levels.size() > 1 ? " with " + (levels.size() - 1) + " overviews" : "");
                MapInfo info = new MapInfo(id, MbtilesFile.stripExtension(filename), filename, Files.size(file),
                        Math.max(0, detail - LEVELS_BELOW_DETAIL), detail, TILE, "PNG", bounds, true, "GEOTIFF", null, null, note);
                GeoTiffMap map = new GeoTiffMap(file, info, place, List.copyOf(levels), noData);
                map.idle.add(reader);
                map.all.add(reader);
                return map;
            } catch (MbtilesFile.InvalidMapException | IOException | RuntimeException e) {
                close(reader);
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            throw new MbtilesFile.InvalidMapException("The GeoTIFF could not be read: " + e.getMessage());
        }
    }

    private static ImageReader reader(Path file) throws IOException, MbtilesFile.InvalidMapException {
        ImageInputStream in = ImageIO.createImageInputStream(file.toFile());
        if (in == null) {
            throw new MbtilesFile.InvalidMapException("The file could not be opened.");
        }
        Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
        if (!readers.hasNext()) {
            in.close();
            throw new MbtilesFile.InvalidMapException("This is not a TIFF file the server can read.");
        }
        ImageReader reader = readers.next();
        reader.setInput(in, false, false);
        return reader;
    }

    private static void close(ImageReader reader) {
        Object input = reader.getInput();
        reader.dispose();
        if (input instanceof ImageInputStream stream) {
            try {
                stream.close();
            } catch (IOException e) {
                // Closing a read-only stream.
            }
        }
    }

    /** The picture's position from its GeoTIFF tags, or from a world file (.tfw) beside it. */
    static Placement placement(TIFFDirectory dir, Path file) throws IOException, MbtilesFile.InvalidMapException {
        Map<Integer, Integer> keys = new java.util.HashMap<>();
        TIFFField geoKeys = dir.getTIFFField(GEO_KEYS);
        if (geoKeys != null) {
            int n = geoKeys.getCount();
            for (int i = 4; i + 3 < n; i += 4) {
                // Short values stored in the key directory itself.
                if (geoKeys.getAsInt(i + 1) == 0) {
                    keys.put(geoKeys.getAsInt(i), geoKeys.getAsInt(i + 3));
                }
            }
        }
        double x0;
        double y0;
        double dx;
        double dy;
        TIFFField scale = dir.getTIFFField(PIXEL_SCALE);
        TIFFField tie = dir.getTIFFField(TIEPOINT);
        TIFFField matrix = dir.getTIFFField(TRANSFORMATION);
        boolean pixelIsPoint = keys.getOrDefault(1025, 1) == 2;
        if (scale != null && tie != null && tie.getCount() >= 6) {
            dx = scale.getAsDouble(0);
            dy = scale.getAsDouble(1);
            x0 = tie.getAsDouble(3) - tie.getAsDouble(0) * dx;
            y0 = tie.getAsDouble(4) + tie.getAsDouble(1) * dy;
        } else if (matrix != null && matrix.getCount() >= 16) {
            if (Math.abs(matrix.getAsDouble(1)) > 1e-12 || Math.abs(matrix.getAsDouble(4)) > 1e-12) {
                throw new MbtilesFile.InvalidMapException("The GeoTIFF is rotated. Save it north-up (QGIS: Raster > Projections > Warp).");
            }
            dx = matrix.getAsDouble(0);
            dy = -matrix.getAsDouble(5);
            x0 = matrix.getAsDouble(3);
            y0 = matrix.getAsDouble(7);
        } else {
            double[] world = worldFile(file);
            if (world == null) {
                throw new MbtilesFile.InvalidMapException("The TIFF has no position: no GeoTIFF tags and no world file (.tfw) beside it.");
            }
            dx = world[0];
            dy = -world[3];
            // A world file gives the centre of the top-left pixel.
            x0 = world[4] - dx / 2;
            y0 = world[5] + dy / 2;
            pixelIsPoint = false;
        }
        if (pixelIsPoint) {
            x0 -= dx / 2;
            y0 += dy / 2;
        }
        if (!(dx > 0) || !(dy > 0)) {
            throw new MbtilesFile.InvalidMapException("The GeoTIFF gives no usable pixel size.");
        }
        int model = keys.getOrDefault(1024, 0);
        int projected = keys.getOrDefault(3072, 0);
        int geographic = keys.getOrDefault(2048, 0);
        if (projected == 3857 || projected == 900913 || projected == 3785 || projected == 102100) {
            return new Placement(x0, y0, dx, dy, "EPSG:3857", 0, false);
        }
        if (projected >= 32601 && projected <= 32660) {
            return new Placement(x0, y0, dx, dy, "UTM", projected - 32600, false);
        }
        if (projected >= 32701 && projected <= 32760) {
            return new Placement(x0, y0, dx, dy, "UTM", projected - 32700, true);
        }
        if (model == 2 || geographic == 4326 || (model == 0 && Math.abs(x0) <= 360 && Math.abs(y0) <= 90.01)) {
            return new Placement(x0, y0, dx, dy, "EPSG:4326", 0, false);
        }
        if (model == 1 && projected == 0 && Math.abs(x0) <= HALF_WORLD + 1 && Math.abs(y0) <= HALF_WORLD + 1) {
            // A user-defined projection: taken as Web Mercator when the numbers fit it.
            return new Placement(x0, y0, dx, dy, "EPSG:3857", 0, false);
        }
        throw new MbtilesFile.InvalidMapException("The GeoTIFF's projection (EPSG:" + (projected != 0 ? projected : geographic) + ") is not one this "
                + "application reads. Reproject it to EPSG:4326 or EPSG:3857 (gdalwarp -t_srs EPSG:3857 in.tif out.tif).");
    }

    private static double[] worldFile(Path file) throws IOException {
        String name = file.getFileName().toString();
        String base = MbtilesFile.stripExtension(name);
        for (String ext : List.of("tfw", "TFW", "tifw", "tiffw", "wld")) {
            Path world = file.resolveSibling(base + "." + ext);
            if (Files.isRegularFile(world)) {
                List<String> lines = Files.readAllLines(world).stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
                if (lines.size() >= 6) {
                    double[] v = new double[6];
                    for (int i = 0; i < 6; i++) {
                        v[i] = Double.parseDouble(lines.get(i).replace(',', '.'));
                    }
                    return v;
                }
            }
        }
        return null;
    }

    /** [west, south, east, north] in degrees, from the corners and edges of the picture. */
    static double[] bounds(Placement p, int width, int height) {
        double west = 180, east = -180, south = 90, north = -90;
        for (int i = 0; i <= 8; i++) {
            for (int j = 0; j <= 8; j++) {
                if (i != 0 && i != 8 && j != 0 && j != 8) {
                    continue;
                }
                double x = p.x0() + p.dx() * width * i / 8.0;
                double y = p.y0() - p.dy() * height * j / 8.0;
                double[] ll = toLonLat(p, x, y);
                west = Math.min(west, ll[0]);
                east = Math.max(east, ll[0]);
                south = Math.min(south, ll[1]);
                north = Math.max(north, ll[1]);
            }
        }
        return new double[] {Math.max(-180, west), Math.max(-85.0511, south), Math.min(180, east), Math.min(85.0511, north)};
    }

    private static double[] toLonLat(Placement p, double x, double y) {
        return switch (p.crs()) {
            case "EPSG:4326" -> new double[] {x, y};
            case "EPSG:3857" -> new double[] {Math.toDegrees(x / EARTH), Math.toDegrees(Math.atan(Math.sinh(y / EARTH)))};
            default -> {
                double[] ll = Utm.inverse(x, y, p.utmZone(), p.south());
                yield new double[] {ll[1], ll[0]};
            }
        };
    }

    /** A position in degrees to the picture's projection. */
    private double[] fromLonLat(double lon, double lat) {
        return switch (place.crs()) {
            case "EPSG:4326" -> new double[] {lon, lat};
            case "EPSG:3857" -> new double[] {EARTH * Math.toRadians(lon), EARTH * Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2))};
            default -> Utm.forward(lat, lon, place.utmZone(), place.south());
        };
    }

    @Override
    public MapInfo info() {
        return info;
    }

    @Override
    public Optional<byte[]> tile(int z, int x, int y) throws IOException {
        if (z < info.minZoom() || z > info.maxZoom() + 2 || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
            return Optional.empty();
        }
        double[] tileBounds = MbtilesFile.extentToBounds(new long[] {x, x, y, y}, z, true);
        if (!MbtilesFile.overlaps(tileBounds, info.bounds())) {
            return Optional.empty();
        }
        String key = z + "/" + x + "/" + y;
        synchronized (cache) {
            byte[] cached = cache.get(key);
            if (cached != null) {
                return cached.length == 0 ? Optional.empty() : Optional.of(cached);
            }
        }
        byte[] bytes = render(z, x, y);
        synchronized (cache) {
            if (cache.put(key, bytes) == null) {
                cacheBytes += bytes.length + 64;
            }
            var oldest = cache.entrySet().iterator();
            while (cacheBytes > CACHE_BYTES && oldest.hasNext()) {
                cacheBytes -= oldest.next().getValue().length + 64;
                oldest.remove();
            }
        }
        return bytes.length == 0 ? Optional.empty() : Optional.of(bytes);
    }

    /** The picture beyond its detail is enlarged by the browser, not cut finer here. */
    @Override
    public Optional<byte[]> tileOrCoarser(int z, int x, int y) throws IOException {
        return tile(z, x, y);
    }

    /** One 256-pixel tile: each pixel's position looked up in the picture, at the nearest resolution it has. */
    private byte[] render(int z, int x, int y) throws IOException {
        int base = levels.get(0).width();
        int baseHeight = levels.get(0).height();
        // Where every pixel of the tile falls in the full picture, in picture pixels.
        double[] cols = new double[TILE * TILE];
        double[] rows = new double[TILE * TILE];
        double minCol = Double.MAX_VALUE, maxCol = -Double.MAX_VALUE, minRow = Double.MAX_VALUE, maxRow = -Double.MAX_VALUE;
        double tileMetres = 2 * HALF_WORLD / (1L << z);
        for (int j = 0; j < TILE; j++) {
            double my = HALF_WORLD - (y + (j + 0.5) / TILE) * tileMetres;
            double lat = Math.toDegrees(Math.atan(Math.sinh(my / EARTH)));
            for (int i = 0; i < TILE; i++) {
                double mx = -HALF_WORLD + (x + (i + 0.5) / TILE) * tileMetres;
                double lon = Math.toDegrees(mx / EARTH);
                double[] p = fromLonLat(lon, lat);
                double col = (p[0] - place.x0()) / place.dx();
                double row = (place.y0() - p[1]) / place.dy();
                int k = j * TILE + i;
                cols[k] = col;
                rows[k] = row;
                if (col >= 0 && col < base && row >= 0 && row < baseHeight) {
                    minCol = Math.min(minCol, col);
                    maxCol = Math.max(maxCol, col);
                    minRow = Math.min(minRow, row);
                    maxRow = Math.max(maxRow, row);
                }
            }
        }
        if (minCol == Double.MAX_VALUE) {
            return new byte[0];
        }
        // The coarsest level still at least as fine as the tile, then subsampling within it.
        double needed = Math.max(1, Math.min(maxCol - minCol, maxRow - minRow) / TILE);
        Level level = levels.get(0);
        for (Level l : levels) {
            if (l.factor() <= needed) {
                level = l;
            }
        }
        double f = level.factor();
        int rx = (int) Math.max(0, Math.floor(minCol / f) - 1);
        int ry = (int) Math.max(0, Math.floor(minRow / f) - 1);
        int rw = (int) Math.min(level.width() - rx, Math.ceil(maxCol / f) - rx + 2);
        int rh = (int) Math.min(level.height() - ry, Math.ceil(maxRow / f) - ry + 2);
        if (rw <= 0 || rh <= 0) {
            return new byte[0];
        }
        int step = (int) Math.max(1, Math.floor(needed / f));
        BufferedImage part = read(level.index(), new Rectangle(rx, ry, rw, rh), step);
        BufferedImage out = new BufferedImage(TILE, TILE, BufferedImage.TYPE_INT_ARGB);
        boolean any = false;
        for (int k = 0; k < cols.length; k++) {
            double col = cols[k];
            double row = rows[k];
            if (!(col >= 0 && col < base && row >= 0 && row < baseHeight)) {
                continue;
            }
            int u = (int) ((col / f - rx) / step);
            int v = (int) ((row / f - ry) / step);
            if (u < 0 || v < 0 || u >= part.getWidth() || v >= part.getHeight()) {
                continue;
            }
            int argb = part.getRGB(u, v);
            // GDAL's no-data value is per band: a pixel with every band at that value is outside the picture.
            if (noData != null && ((argb >> 16) & 0xff) == noData && ((argb >> 8) & 0xff) == noData && (argb & 0xff) == noData) {
                continue;
            }
            out.setRGB(k % TILE, k / TILE, argb);
            any = true;
        }
        if (!any) {
            return new byte[0];
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(out, "png", png);
        return png.toByteArray();
    }

    private BufferedImage read(int index, Rectangle region, int step) throws IOException {
        ImageReader reader = borrow();
        try {
            ImageReadParam param = reader.getDefaultReadParam();
            param.setSourceRegion(region);
            param.setSourceSubsampling(step, step, 0, 0);
            return reader.read(index, param);
        } finally {
            giveBack(reader);
        }
    }

    private ImageReader borrow() throws IOException {
        synchronized (idle) {
            while (true) {
                ImageReader r = idle.poll();
                if (r != null) {
                    return r;
                }
                if (all.size() < READERS) {
                    try {
                        ImageReader made = reader(file);
                        all.add(made);
                        return made;
                    } catch (MbtilesFile.InvalidMapException e) {
                        throw new IOException(e.getMessage(), e);
                    }
                }
                try {
                    idle.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for the picture");
                }
            }
        }
    }

    private void giveBack(ImageReader reader) {
        synchronized (idle) {
            idle.push(reader);
            idle.notifyAll();
        }
    }

    @Override
    public void close() {
        synchronized (idle) {
            all.forEach(GeoTiffMap::close);
            all.clear();
            idle.clear();
        }
    }
}
