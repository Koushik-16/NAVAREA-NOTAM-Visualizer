package com.dpl.navnotam.tiles;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * One picture (PNG or JPEG) placed on the map by its world file (.pgw, .jgw, .pngw, .jpgw, .wld), such as a
 * scanned or exported chart. The browser shows it whole, so its size is capped; larger pictures should be
 * cut into tiles first (QGIS: Generate XYZ tiles).
 */
final class ImageMap implements TileSource {

    static final long MAX_PIXELS = 120_000_000L;
    static final long MAX_BYTES = 250L * 1024 * 1024;
    private static final double WEB_MERCATOR_LIMIT = 20037508.35;
    private static final double METRES_PER_DEGREE = 111_319.49;

    private final Path image;
    private final MapInfo info;

    private ImageMap(Path image, MapInfo info) {
        this.image = image;
        this.info = info;
    }

    /** Whether a file is a PNG or JPEG picture with a world file beside it. */
    static boolean looksLike(Path file) {
        return extension(file) != null && worldFile(file).isPresent();
    }

    static ImageMap open(Path file, String id) throws MbtilesFile.InvalidMapException {
        Path world = worldFile(file).orElseThrow(() -> new MbtilesFile.InvalidMapException("The picture has no world file (.pgw, .jgw or .wld) beside it."));
        try {
            double[] w = readWorldFile(world);
            if (w[1] != 0 || w[2] != 0) {
                throw new MbtilesFile.InvalidMapException("The world file rotates the picture. Save it north-up (for example with QGIS: Raster > Projections > Warp).");
            }
            int[] size = pixelSize(file);
            long pixels = (long) size[0] * size[1];
            if (pixels > MAX_PIXELS || Files.size(file) > MAX_BYTES) {
                throw new MbtilesFile.InvalidMapException(String.format(Locale.ROOT, "The picture is %,d x %,d pixels, too large to show whole. "
                        + "Cut it into tiles with QGIS (Processing: Generate XYZ tiles) and put the folder or .mbtiles file here instead.", size[0], size[1]));
            }
            // The world file gives the centre of the top-left pixel and the pixel size.
            double left = w[4] - w[0] / 2;
            double top = w[5] - w[3] / 2;
            double right = left + w[0] * size[0];
            double bottom = top + w[3] * size[1];
            double[] extent = {Math.min(left, right), Math.min(top, bottom), Math.max(left, right), Math.max(top, bottom)};
            String projection;
            double[] bounds;
            double metresPerPixel;
            if (Math.abs(extent[0]) <= 180.0001 && Math.abs(extent[2]) <= 180.0001 && Math.abs(extent[1]) <= 90.0001 && Math.abs(extent[3]) <= 90.0001) {
                projection = "EPSG:4326";
                bounds = new double[] {extent[0], Math.max(extent[1], -85.0511), extent[2], Math.min(extent[3], 85.0511)};
                double midLat = Math.toRadians((bounds[1] + bounds[3]) / 2);
                metresPerPixel = Math.abs(w[0]) * METRES_PER_DEGREE * Math.cos(midLat);
            } else if (Math.abs(extent[0]) <= WEB_MERCATOR_LIMIT && Math.abs(extent[2]) <= WEB_MERCATOR_LIMIT
                    && Math.abs(extent[1]) <= WEB_MERCATOR_LIMIT && Math.abs(extent[3]) <= WEB_MERCATOR_LIMIT) {
                projection = "EPSG:3857";
                bounds = new double[] {mercatorToLon(extent[0]), mercatorToLat(extent[1]), mercatorToLon(extent[2]), mercatorToLat(extent[3])};
                double midLat = Math.toRadians((bounds[1] + bounds[3]) / 2);
                metresPerPixel = Math.abs(w[0]) * Math.cos(midLat);
            } else {
                throw new MbtilesFile.InvalidMapException("The world file's coordinates are neither degrees (EPSG:4326) nor Web Mercator metres "
                        + "(EPSG:3857). Reproject the picture to one of them, for example with QGIS: Raster > Projections > Warp.");
            }
            if (isPlain(file, size)) {
                throw new MbtilesFile.InvalidMapException("The picture is a single plain colour, so it holds no map.");
            }
            // The zoom at which one picture pixel is one screen pixel; the view may magnify a little past it.
            int detailZoom = (int) Math.round(Math.log(156_543.034 / Math.max(metresPerPixel, 0.01)) / Math.log(2));
            String filename = file.getFileName().toString();
            MapInfo info = new MapInfo(id, MbtilesFile.stripExtension(filename), filename, Files.size(file) + Files.size(world),
                    0, Math.max(0, Math.min(detailZoom, 24)), 256, MapInfo.IMAGE, bounds, true, "IMAGE", projection, extent);
            return new ImageMap(file, info);
        } catch (IOException | NumberFormatException e) {
            throw new MbtilesFile.InvalidMapException("The picture or its world file could not be read: " + e.getMessage());
        }
    }

    @Override
    public MapInfo info() {
        return info;
    }

    @Override
    public Optional<byte[]> tile(int z, int x, int y) {
        return Optional.empty();
    }

    @Override
    public Optional<byte[]> tileOrCoarser(int z, int x, int y) {
        return Optional.empty();
    }

    @Override
    public Optional<Path> imageFile() {
        return Optional.of(image);
    }

    @Override
    public void close() {
        // Nothing is held open.
    }

    /** "png" or "jpg" for a picture this can show, otherwise null. */
    static String extension(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".png")) {
            return "png";
        }
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return "jpg";
        }
        return null;
    }

    /** The world file beside a picture, by the usual names: name.pgw / .pngw / .jgw / .jpgw / .jpegw / .wld. */
    static Optional<Path> worldFile(Path file) {
        String name = file.getFileName().toString();
        String base = MbtilesFile.stripExtension(name);
        if (base.length() >= name.length()) {
            return Optional.empty();
        }
        String ext = name.substring(base.length() + 1).toLowerCase(Locale.ROOT);
        if (ext.isEmpty()) {
            return Optional.empty();
        }
        String shortForm = ext.charAt(0) + "" + ext.charAt(ext.length() - 1) + "w";
        for (String candidate : List.of(shortForm, ext + "w", "wld")) {
            for (String variant : List.of(candidate, candidate.toUpperCase(Locale.ROOT))) {
                Path world = file.resolveSibling(base + "." + variant);
                if (Files.isRegularFile(world)) {
                    return Optional.of(world);
                }
            }
        }
        return Optional.empty();
    }

    /** Six numbers: x pixel size, rotation, rotation, y pixel size (negative), x and y of the top-left pixel's centre. */
    private static double[] readWorldFile(Path world) throws IOException, MbtilesFile.InvalidMapException {
        List<String> lines = Files.readAllLines(world, StandardCharsets.UTF_8).stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (lines.size() < 6) {
            throw new MbtilesFile.InvalidMapException("The world file " + world.getFileName() + " needs six numbers, one per line.");
        }
        double[] values = new double[6];
        for (int i = 0; i < 6; i++) {
            values[i] = Double.parseDouble(lines.get(i).replace(',', '.'));
        }
        if (values[0] == 0 || values[3] == 0) {
            throw new MbtilesFile.InvalidMapException("The world file gives a pixel size of zero.");
        }
        return values;
    }

    private static int[] pixelSize(Path file) throws IOException, MbtilesFile.InvalidMapException {
        try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                throw new MbtilesFile.InvalidMapException("The picture is not a readable PNG or JPEG.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                return new int[] {reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        }
    }

    /** Reads a small, subsampled copy and checks it is not one flat colour, as an empty export would be. */
    private static boolean isPlain(Path file, int[] size) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
            ImageReader reader = ImageIO.getImageReaders(in).next();
            try {
                reader.setInput(in);
                ImageReadParam param = reader.getDefaultReadParam();
                int step = Math.max(1, Math.max(size[0], size[1]) / 256);
                param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage small = reader.read(0, param);
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(small, "png", png);
                return MbtilesFile.plainColour(png.toByteArray()) != null;
            } finally {
                reader.dispose();
            }
        }
    }

    private static double mercatorToLon(double x) {
        return Math.toDegrees(x / 6378137.0);
    }

    private static double mercatorToLat(double y) {
        return Math.max(-85.0511, Math.min(85.0511, Math.toDegrees(Math.atan(Math.sinh(y / 6378137.0)))));
    }
}
