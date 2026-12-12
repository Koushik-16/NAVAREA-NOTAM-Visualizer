package com.dpl.navnotam.terrain;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The elevation formats other than GeoTIFF: SRTM .hgt tiles, ESRI ASCII grids (.asc), BIL rasters with a .hdr
 * (GTOPO30 .dem, .bil), USGS ASCII DEM (.dem, geographic or UTM) and this application's own .dem + .json. Also a
 * grid held in memory, and the step that turns a UTM grid into longitude/latitude.
 */
final class DemFormats {

    static final short NO_DATA = Short.MIN_VALUE;
    private static final long MAX_IN_MEMORY = 150_000_000L;

    private DemFormats() {
    }

    // ---- SRTM .hgt: N27E086.hgt, 1201 or 3601 points square, big-endian 16-bit, -32768 missing ----

    private static final Pattern HGT_NAME = Pattern.compile("(?i)([NS])(\\d{1,2})([EW])(\\d{1,3})");

    static DemSource hgt(Path file, String originalName) throws IOException {
        Matcher m = HGT_NAME.matcher(originalName);
        if (!m.find()) {
            throw new IOException("an .hgt file must be named after its corner, such as N27E086.hgt");
        }
        int lat = Integer.parseInt(m.group(2)) * (m.group(1).equalsIgnoreCase("S") ? -1 : 1);
        int lon = Integer.parseInt(m.group(4)) * (m.group(3).equalsIgnoreCase("W") ? -1 : 1);
        long size = Files.size(file);
        int n = (int) Math.round(Math.sqrt(size / 2.0));
        if (n < 2 || 2L * n * n != size || lat < -90 || lat > 89 || lon < -180 || lon > 179) {
            throw new IOException("this is not an SRTM .hgt tile (" + size + " bytes)");
        }
        double step = 1.0 / (n - 1);
        return new MappedShorts(file, 0, n, n, lon, lat + 1, step, step, ByteOrder.BIG_ENDIAN, Crs0.GEO,
                "SRTM .hgt, " + (n == 3601 ? "1 arc-second" : n == 1201 ? "3 arc-seconds" : n + " points"), NO_DATA, 1);
    }

    private static final class Crs0 {
        static final DemSource.Crs GEO = DemSource.Crs.GEOGRAPHIC;
    }

    /** 16-bit (or 8/32-bit) raw rows from a file, read through a memory map. */
    static final class MappedShorts implements DemSource {
        private final FileChannel channel;
        private final long skip;
        private final int cols, rows, bytes;
        private final double x0, y0, dx, dy;
        private final ByteOrder order;
        private final Crs crs;
        private final String format;
        private final double nodata;
        private final boolean floating;
        private final double scale;

        MappedShorts(Path file, long skip, int cols, int rows, double x0, double y0, double dx, double dy, ByteOrder order,
                     Crs crs, String format, double nodata, double scale) throws IOException {
            this(file, skip, cols, rows, 2, false, x0, y0, dx, dy, order, crs, format, nodata, scale);
        }

        MappedShorts(Path file, long skip, int cols, int rows, int bytes, boolean floating, double x0, double y0, double dx, double dy,
                     ByteOrder order, Crs crs, String format, double nodata, double scale) throws IOException {
            this.channel = FileChannel.open(file, StandardOpenOption.READ);
            this.skip = skip;
            this.cols = cols;
            this.rows = rows;
            this.bytes = bytes;
            this.floating = floating;
            this.x0 = x0;
            this.y0 = y0;
            this.dx = dx;
            this.dy = dy;
            this.order = order;
            this.crs = crs;
            this.format = format;
            this.nodata = nodata;
            this.scale = scale;
            if (channel.size() < skip + (long) cols * rows * bytes) {
                channel.close();
                throw new IOException("the file is shorter than its description says");
            }
        }

        @Override
        public void readRow(int y, float[] out) throws IOException {
            ByteBuffer row = ByteBuffer.allocate(cols * bytes).order(order);
            long at = skip + (long) y * cols * bytes;
            while (row.hasRemaining()) {
                if (channel.read(row, at + row.position()) < 0) {
                    throw new IOException("the file ended early");
                }
            }
            row.flip();
            for (int i = 0; i < cols; i++) {
                double v = switch (bytes) {
                    case 1 -> row.get() & 0xff;
                    case 2 -> row.getShort();
                    case 4 -> floating ? row.getFloat() : row.getInt();
                    default -> row.getDouble();
                };
                out[i] = Double.isNaN(v) || v == nodata || v < -20000 || v > 20000 ? Float.NaN : (float) (v * scale);
            }
        }

        @Override public int cols() { return cols; }
        @Override public int rows() { return rows; }
        @Override public double x0() { return x0; }
        @Override public double y0() { return y0; }
        @Override public double dx() { return dx; }
        @Override public double dy() { return dy; }
        @Override public Crs crs() { return crs; }
        @Override public String format() { return format; }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    // ---- This application's own grid: NAME.dem (int16 little-endian) described by NAME.json ----

    static DemSource own(Path dem, Path json) throws IOException {
        String text = Files.readString(json, StandardCharsets.UTF_8);
        int cols = (int) jsonNumber(text, "cols");
        int rows = (int) jsonNumber(text, "rows");
        double cellY = jsonNumber(text, "cellDegrees");
        double cellX = text.contains("\"cellDegreesX\"") ? jsonNumber(text, "cellDegreesX") : cellY;
        if (cols < 2 || rows < 2 || (long) cols * rows > GeoTiff.MAX_CELLS || !(cellX > 0) || !(cellY > 0)) {
            throw new IOException("its .json description is not usable");
        }
        return new MappedShorts(dem, 0, cols, rows, jsonNumber(text, "westCentre"), jsonNumber(text, "northCentre"), cellX, cellY,
                ByteOrder.LITTLE_ENDIAN, DemSource.Crs.GEOGRAPHIC, "terrain grid of this application", NO_DATA, 1);
    }

    static double jsonNumber(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?[0-9.eE+-]+)").matcher(json);
        if (!m.find()) {
            throw new IllegalArgumentException("missing " + key);
        }
        return Double.parseDouble(m.group(1));
    }

    static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : null;
    }

    // ---- BIL with a .hdr (GTOPO30 .dem, ESRI .bil) ----

    static DemSource bil(Path data, Path hdr, DemSource.Crs hint) throws IOException {
        Map<String, String> h = new HashMap<>();
        for (String line : Files.readAllLines(hdr, StandardCharsets.ISO_8859_1)) {
            String[] parts = line.trim().split("\\s+", 2);
            if (parts.length == 2) {
                h.put(parts[0].toUpperCase(Locale.ROOT), parts[1].trim());
            }
        }
        int rows = (int) headerNumber(h, "NROWS");
        int cols = (int) headerNumber(h, "NCOLS");
        int bits = h.containsKey("NBITS") ? (int) headerNumber(h, "NBITS") : 8;
        int bands = h.containsKey("NBANDS") ? (int) headerNumber(h, "NBANDS") : 1;
        String type = h.getOrDefault("PIXELTYPE", bits == 32 ? "FLOAT" : "SIGNEDINT").toUpperCase(Locale.ROOT);
        String byteOrder = h.getOrDefault("BYTEORDER", "I").toUpperCase(Locale.ROOT);
        if (bands != 1) {
            throw new IOException("only single-band BIL files are read");
        }
        if (bits != 8 && bits != 16 && bits != 32 && bits != 64) {
            throw new IOException(bits + "-bit BIL files are not read");
        }
        if (!h.containsKey("ULXMAP") || !h.containsKey("ULYMAP") || !h.containsKey("XDIM") || !h.containsKey("YDIM")) {
            throw new IOException("its .hdr does not give its position (ULXMAP, ULYMAP, XDIM, YDIM)");
        }
        if (cols < 2 || rows < 2 || (long) cols * rows > GeoTiff.MAX_CELLS) {
            throw new IOException("its size " + cols + " x " + rows + " is not usable");
        }
        double nodata = h.containsKey("NODATA") ? headerNumber(h, "NODATA") : h.containsKey("NODATA_VALUE") ? headerNumber(h, "NODATA_VALUE") : -9999;
        long skip = h.containsKey("SKIPBYTES") ? (long) headerNumber(h, "SKIPBYTES") : 0;
        double x0 = headerNumber(h, "ULXMAP");
        double y0 = headerNumber(h, "ULYMAP");
        DemSource.Crs crs = hint != null ? hint : DemSource.Crs.GEOGRAPHIC;
        if (crs.geographic() && (Math.abs(x0) > 360 || Math.abs(y0) > 90)) {
            throw new IOException("its position is not in degrees, and no .prj says which UTM zone it is in");
        }
        return new MappedShorts(data, skip, cols, rows, bits / 8, type.startsWith("FLOAT"), x0, y0, headerNumber(h, "XDIM"), headerNumber(h, "YDIM"),
                byteOrder.startsWith("M") ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN, crs,
                "BIL raster (" + bits + "-bit) with .hdr", nodata, 1);
    }

    private static double headerNumber(Map<String, String> h, String key) throws IOException {
        String value = h.get(key);
        if (value == null) {
            throw new IOException("its header has no " + key);
        }
        try {
            return Double.parseDouble(value.split("\\s+")[0]);
        } catch (NumberFormatException e) {
            throw new IOException("its header value " + key + " is not a number");
        }
    }

    // ---- ESRI ASCII grid (.asc) ----

    static DemSource asciiGrid(Path file, DemSource.Crs hint) throws IOException {
        return new AsciiGrid(file, hint);
    }

    private static final class AsciiGrid implements DemSource {
        private final Path file;
        private final int cols, rows;
        private final double x0, y0, dx, dy, nodata;
        private final Crs crs;
        private final long[] rowStarts;
        private InputStream in;
        private int nextRow = -1;

        AsciiGrid(Path file, Crs hint) throws IOException {
            this.file = file;
            Map<String, Double> h = new HashMap<>();
            long position = 0;
            try (InputStream raw = new BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
                // Header lines: a word and a number, until the first line that starts with a number.
                while (true) {
                    raw.mark(512);
                    StringBuilder line = new StringBuilder();
                    int c;
                    int read = 0;
                    while ((c = raw.read()) >= 0 && c != '\n' && read < 500) {
                        line.append((char) c);
                        read++;
                    }
                    String text = line.toString().trim();
                    if (text.isEmpty() && c < 0) {
                        break;
                    }
                    if (!text.isEmpty() && !Character.isLetter(text.charAt(0))) {
                        raw.reset();
                        break;
                    }
                    position += read + (c >= 0 ? 1 : 0);
                    String[] parts = text.split("\\s+");
                    if (parts.length >= 2) {
                        try {
                            h.put(parts[0].toLowerCase(Locale.ROOT), Double.parseDouble(parts[1]));
                        } catch (NumberFormatException e) {
                            throw new IOException("its header line \"" + text + "\" is not understood");
                        }
                    }
                    if (h.size() > 12) {
                        throw new IOException("this is not an ESRI ASCII grid");
                    }
                }
                if (!h.containsKey("ncols") || !h.containsKey("nrows")) {
                    throw new IOException("this is not an ESRI ASCII grid (no ncols and nrows)");
                }
                cols = h.get("ncols").intValue();
                rows = h.get("nrows").intValue();
                if (cols < 2 || rows < 2 || (long) cols * rows > GeoTiff.MAX_CELLS) {
                    throw new IOException("its size " + cols + " x " + rows + " is not usable");
                }
                double cellX = h.containsKey("cellsize") ? h.get("cellsize") : h.getOrDefault("dx", Double.NaN);
                double cellY = h.containsKey("cellsize") ? h.get("cellsize") : h.getOrDefault("dy", Double.NaN);
                if (!(cellX > 0) || !(cellY > 0)) {
                    throw new IOException("its header has no cellsize");
                }
                dx = cellX;
                dy = cellY;
                double west = h.containsKey("xllcenter") ? h.get("xllcenter") : h.getOrDefault("xllcorner", Double.NaN) + dx / 2;
                double south = h.containsKey("yllcenter") ? h.get("yllcenter") : h.getOrDefault("yllcorner", Double.NaN) + dy / 2;
                if (Double.isNaN(west) || Double.isNaN(south)) {
                    throw new IOException("its header has no xllcorner/yllcorner");
                }
                x0 = west;
                y0 = south + (rows - 1) * dy;
                nodata = h.getOrDefault("nodata_value", -9999.0);
                crs = hint != null ? hint : Crs.GEOGRAPHIC;
                if (crs.geographic() && (Math.abs(x0) > 360 || Math.abs(y0) > 90.5)) {
                    throw new IOException("its position is not in degrees, and no .prj says which UTM zone it is in");
                }

                // Where each row starts, so rows can be read in any order.
                rowStarts = new long[rows];
                long values = 0;
                boolean inToken = false;
                int c;
                while ((c = raw.read()) >= 0) {
                    boolean space = c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == ',';
                    if (!space && !inToken) {
                        if (values % cols == 0) {
                            int row = (int) (values / cols);
                            if (row >= rows) {
                                break;
                            }
                            rowStarts[row] = position;
                        }
                        values++;
                    }
                    inToken = !space;
                    position++;
                }
                if (values < (long) cols * rows) {
                    throw new IOException("it has " + values + " heights, but its header says " + ((long) cols * rows));
                }
            }
        }

        @Override
        public void readRow(int y, float[] out) throws IOException {
            if (in == null || y != nextRow) {
                if (in != null) {
                    in.close();
                }
                FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
                channel.position(rowStarts[y]);
                in = new BufferedInputStream(Channels.newInputStream(channel), 1 << 16);
            }
            StringBuilder token = new StringBuilder();
            int i = 0;
            while (i < cols) {
                int c = in.read();
                boolean space = c < 0 || c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == ',';
                if (!space) {
                    token.append((char) c);
                    continue;
                }
                if (token.length() > 0) {
                    double v;
                    try {
                        v = Double.parseDouble(token.toString());
                    } catch (NumberFormatException e) {
                        throw new IOException("\"" + token + "\" is not a height");
                    }
                    out[i++] = v == nodata || Double.isNaN(v) || v < -20000 || v > 20000 ? Float.NaN : (float) v;
                    token.setLength(0);
                }
                if (c < 0 && i < cols) {
                    throw new IOException("the file ended early");
                }
            }
            nextRow = y + 1;
        }

        @Override public int cols() { return cols; }
        @Override public int rows() { return rows; }
        @Override public double x0() { return x0; }
        @Override public double y0() { return y0; }
        @Override public double dx() { return dx; }
        @Override public double dy() { return dy; }
        @Override public Crs crs() { return crs; }
        @Override public String format() { return "ESRI ASCII grid"; }

        @Override
        public void close() throws IOException {
            if (in != null) {
                in.close();
            }
        }
    }

    // ---- USGS ASCII DEM ----

    /**
     * The USGS "native" DEM: 1024-character records. Record A describes the file; each B record is one south-to-north
     * profile of heights. Ground units arc-seconds (geographic) or metres/feet (UTM); heights in metres or feet.
     */
    static DemSource usgs(Path file) throws IOException {
        long size = Files.size(file);
        if (size < 2048 || size > 400L * 1024 * 1024) {
            throw new IOException("this is not a USGS DEM file");
        }
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        // Records are 1024 characters: one after another, or each on its own line (LF or CR LF); a long line
        // holds several, and the last record of a file cut short is padded.
        String flat = text.replace("\r", "").replace("\n", "");
        String records;
        if (flat.length() % 1024 == 0 && flat.length() >= 2048) {
            records = flat;
        } else {
            StringBuilder padded = new StringBuilder();
            for (String line : text.split("\r?\n")) {
                for (int from = 0; from < line.length(); from += 1024) {
                    String piece = line.substring(from, Math.min(line.length(), from + 1024));
                    padded.append(piece).append(" ".repeat(1024 - piece.length()));
                }
            }
            records = padded.toString();
        }
        if (records.length() < 2048) {
            throw new IOException("this is not a USGS DEM file");
        }
        String a = records.substring(0, 1024);
        int planimetric = intField(a, 157, 162);
        int zone = intField(a, 163, 168);
        int groundUnits = intField(a, 529, 534);
        int heightUnits = intField(a, 535, 540);
        double resX = doubleField(a, 817, 828);
        double resY = doubleField(a, 829, 840);
        double resZ = doubleField(a, 841, 852);
        int profiles = intField(a, 859, 864);
        double[] cornerX = new double[4];
        double[] cornerY = new double[4];
        for (int c = 0; c < 4; c++) {
            cornerX[c] = doubleField(a, 547 + c * 48, 570 + c * 48);
            cornerY[c] = doubleField(a, 571 + c * 48, 594 + c * 48);
        }
        if (profiles < 1 || profiles > 100_000 || !(resX > 0) || !(resY > 0) || !(resZ > 0)) {
            throw new IOException("this is not a USGS DEM file (its header is not understood)");
        }
        double heightScale = (heightUnits == 1 ? 0.3048 : 1.0) * resZ;
        DemSource.Crs crs;
        double groundScale;
        if (planimetric == 0) {
            if (groundUnits != 3) {
                throw new IOException("its ground units (" + groundUnits + ") are not arc-seconds");
            }
            crs = DemSource.Crs.GEOGRAPHIC;
            groundScale = 1.0 / 3600;
        } else if (planimetric == 1) {
            crs = DemSource.Crs.utm(Math.abs(zone), zone < 0);
            groundScale = groundUnits == 1 ? 0.3048 : 1.0;
        } else {
            throw new IOException("its map projection (code " + planimetric + ") is not supported; only geographic and UTM");
        }

        // Read the profiles. A file cut short keeps the profiles it has; the rest are left without data.
        double[] xs = new double[profiles];
        double[] starts = new double[profiles];
        float[][] columns = new float[profiles][];
        int at = 1024;
        int complete = 0;
        double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        profileLoop:
        for (int p = 0; p < profiles; p++) {
            if (at + 1024 > records.length()) {
                break;
            }
            String b = records.substring(at, at + 1024);
            int m = intField(b, 13, 18);
            if (m < 1 || m > 200_000) {
                break;
            }
            double x = doubleField(b, 25, 48);
            double start = doubleField(b, 49, 72);
            double datum = doubleField(b, 73, 96);
            float[] column = new float[m];
            Arrays.fill(column, Float.NaN);
            int done = 0;
            int pos = 144;
            String block = b;
            while (done < m) {
                if (pos + 6 > 1020) {
                    at += 1024;
                    if (at + 1024 > records.length()) {
                        break;
                    }
                    block = records.substring(at, at + 1024);
                    pos = 0;
                }
                String field = block.substring(pos, pos + 6).trim();
                pos += 6;
                int v;
                try {
                    v = field.isEmpty() ? -32767 : Integer.parseInt(field);
                } catch (NumberFormatException e) {
                    if (complete == 0) {
                        throw new IOException("profile " + (p + 1) + " holds \"" + field + "\", not a height");
                    }
                    break profileLoop;
                }
                column[done++] = v <= -32767 ? Float.NaN : (float) (datum * (heightUnits == 1 ? 0.3048 : 1.0) + v * heightScale);
            }
            at += 1024;
            xs[p] = x;
            starts[p] = start;
            columns[p] = column;
            minY = Math.min(minY, start);
            maxY = Math.max(maxY, start + (m - 1) * resY);
            complete++;
            if (done < m) {
                break;
            }
        }
        if (complete == 0) {
            throw new IOException("it holds no profiles of heights");
        }
        // The grid's extent. A geographic file: from the four corners of record A, as GDAL reads it, its profiles
        // being the columns in order (some old files give wrong profile positions). A UTM file: from the profiles
        // themselves, which lie on the file's own lattice (its corners are those of a skewed map sheet).
        boolean geographic = crs.geographic();
        double x0, xEnd, yTop, yBottom;
        if (geographic) {
            x0 = Math.min(cornerX[0], cornerX[1]);
            xEnd = Math.max(cornerX[2], cornerX[3]);
            yTop = Math.max(cornerY[1], cornerY[2]);
            yBottom = Math.min(cornerY[0], cornerY[3]);
        } else {
            x0 = Arrays.stream(xs, 0, complete).min().orElse(0);
            xEnd = Arrays.stream(xs, 0, complete).max().orElse(0);
            yTop = maxY;
            yBottom = minY;
        }
        if (!(xEnd > x0) || !(yTop > yBottom)) {
            // Corners missing or unusable: fall back to the profiles themselves.
            x0 = geographic ? xs[0] : Arrays.stream(xs, 0, complete).min().orElse(0);
            xEnd = x0 + (profiles - 1) * resX;
            yTop = maxY;
            yBottom = minY;
        }
        yTop = Math.max(yTop, maxY);
        yBottom = Math.min(yBottom, minY);
        int cols = Math.max(profiles, (int) Math.round((xEnd - x0) / resX) + 1);
        int rows = (int) Math.round((yTop - yBottom) / resY) + 1;
        if ((long) rows * cols > MAX_IN_MEMORY || cols < 1 || rows < 2) {
            throw new IOException("its size (" + cols + " x " + rows + " points) is not usable");
        }
        float[] grid = new float[rows * cols];
        Arrays.fill(grid, Float.NaN);
        for (int p = 0; p < complete; p++) {
            int col = p;
            if (!geographic) {
                int byPosition = (int) Math.round((xs[p] - x0) / resX);
                if (byPosition >= 0 && byPosition < cols) {
                    col = byPosition;
                }
            }
            if (col >= cols) {
                continue;
            }
            int top = (int) Math.round((yTop - starts[p]) / resY);
            for (int k = 0; k < columns[p].length; k++) {
                int row = top - k;
                if (row >= 0 && row < rows) {
                    grid[row * cols + col] = columns[p][k];
                }
            }
        }
        return new InMemory(grid, cols, rows, x0 * groundScale, yTop * groundScale, resX * groundScale, resY * groundScale, crs,
                "USGS ASCII DEM (" + (crs.geographic() ? "geographic" : crs.label()) + ")");
    }

    private static int intField(String record, int from, int to) throws IOException {
        String s = record.substring(from - 1, to).trim();
        try {
            return s.isEmpty() ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IOException("this is not a USGS DEM file (\"" + s + "\" where a number belongs)");
        }
    }

    private static double doubleField(String record, int from, int to) throws IOException {
        String s = record.substring(from - 1, to).trim().replace('D', 'E').replace('d', 'e');
        try {
            return s.isEmpty() ? 0 : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new IOException("this is not a USGS DEM file (\"" + s + "\" where a number belongs)");
        }
    }

    // ---- Grids in memory, and UTM to longitude/latitude ----

    static final class InMemory implements DemSource {
        final float[] data;
        private final int cols, rows;
        private final double x0, y0, dx, dy;
        private final Crs crs;
        private final String format;

        InMemory(float[] data, int cols, int rows, double x0, double y0, double dx, double dy, Crs crs, String format) {
            this.data = data;
            this.cols = cols;
            this.rows = rows;
            this.x0 = x0;
            this.y0 = y0;
            this.dx = dx;
            this.dy = dy;
            this.crs = crs;
            this.format = format;
        }

        static InMemory of(DemSource source) throws IOException {
            if ((long) source.cols() * source.rows() > MAX_IN_MEMORY) {
                throw new IOException("a UTM file of " + source.cols() + " x " + source.rows() + " points is too large to convert here. "
                        + "Convert it to longitude/latitude first: gdalwarp -t_srs EPSG:4326 in.tif out.tif");
            }
            float[] data = new float[source.cols() * source.rows()];
            float[] row = new float[source.cols()];
            for (int y = 0; y < source.rows(); y++) {
                source.readRow(y, row);
                System.arraycopy(row, 0, data, y * source.cols(), source.cols());
            }
            return new InMemory(data, source.cols(), source.rows(), source.x0(), source.y0(), source.dx(), source.dy(), source.crs(), source.format());
        }

        /** Bilinear value at fractional column fx and row fy; missing corners are left out; NaN outside or with none. */
        float at(double fx, double fy) {
            if (fx < -0.5 || fy < -0.5 || fx > cols - 0.5 || fy > rows - 0.5) {
                return Float.NaN;
            }
            int x0i = (int) Math.floor(fx);
            int y0i = (int) Math.floor(fy);
            double tx = fx - x0i;
            double ty = fy - y0i;
            double sum = 0;
            double weight = 0;
            for (int j = 0; j <= 1; j++) {
                for (int i = 0; i <= 1; i++) {
                    int x = Math.max(0, Math.min(cols - 1, x0i + i));
                    int y = Math.max(0, Math.min(rows - 1, y0i + j));
                    float v = data[y * cols + x];
                    if (!Float.isNaN(v)) {
                        double w = (i == 0 ? 1 - tx : tx) * (j == 0 ? 1 - ty : ty);
                        sum += v * w;
                        weight += w;
                    }
                }
            }
            return weight > 1e-9 ? (float) (sum / weight) : Float.NaN;
        }

        @Override
        public void readRow(int y, float[] out) {
            System.arraycopy(data, y * cols, out, 0, cols);
        }

        @Override public int cols() { return cols; }
        @Override public int rows() { return rows; }
        @Override public double x0() { return x0; }
        @Override public double y0() { return y0; }
        @Override public double dx() { return dx; }
        @Override public double dy() { return dy; }
        @Override public Crs crs() { return crs; }
        @Override public String format() { return format; }
    }

    /** A UTM grid redrawn on longitude/latitude, about as fine as the original. */
    static DemSource toGeographic(DemSource utm) throws IOException {
        InMemory src = utm instanceof InMemory m ? m : InMemory.of(utm);
        DemSource.Crs crs = src.crs();
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        double xEnd = src.x0() + (src.cols() - 1) * src.dx();
        double yEnd = src.y0() - (src.rows() - 1) * src.dy();
        for (int i = 0; i <= 64; i++) {
            double t = i / 64.0;
            double[][] edge = {
                    Utm.inverse(src.x0() + t * (xEnd - src.x0()), src.y0(), crs.utmZone(), crs.south()),
                    Utm.inverse(src.x0() + t * (xEnd - src.x0()), yEnd, crs.utmZone(), crs.south()),
                    Utm.inverse(src.x0(), src.y0() + t * (yEnd - src.y0()), crs.utmZone(), crs.south()),
                    Utm.inverse(xEnd, src.y0() + t * (yEnd - src.y0()), crs.utmZone(), crs.south())};
            for (double[] p : edge) {
                minLat = Math.min(minLat, p[0]);
                maxLat = Math.max(maxLat, p[0]);
                minLon = Math.min(minLon, p[1]);
                maxLon = Math.max(maxLon, p[1]);
            }
        }
        double cellY = src.dy() / 111_320.0;
        double cellX = src.dx() / (111_320.0 * Math.max(0.05, Math.cos(Math.toRadians((minLat + maxLat) / 2))));
        int cols = (int) Math.floor((maxLon - minLon) / cellX) + 1;
        int rows = (int) Math.floor((maxLat - minLat) / cellY) + 1;
        if ((long) cols * rows > GeoTiff.MAX_CELLS) {
            throw new IOException("it is too large once converted to longitude/latitude");
        }
        final double west = minLon;
        final double north = maxLat;
        return new DemSource() {
            @Override
            public void readRow(int y, float[] out) {
                double lat = north - y * cellY;
                for (int i = 0; i < cols; i++) {
                    double[] en = Utm.forward(lat, west + i * cellX, crs.utmZone(), crs.south());
                    out[i] = src.at((en[0] - src.x0()) / src.dx(), (src.y0() - en[1]) / src.dy());
                }
            }

            @Override public int cols() { return cols; }
            @Override public int rows() { return rows; }
            @Override public double x0() { return west; }
            @Override public double y0() { return north; }
            @Override public double dx() { return cellX; }
            @Override public double dy() { return cellY; }
            @Override public Crs crs() { return Crs.GEOGRAPHIC; }
            @Override public String format() { return src.format() + ", converted from " + crs.label() + " to longitude/latitude"; }
        };
    }

    /** A UTM zone named in a .prj (WKT) file, such as "WGS_1984_UTM_Zone_43N"; null when it names none. */
    static DemSource.Crs crsFromPrj(String wkt) {
        if (wkt == null) {
            return null;
        }
        Matcher m = Pattern.compile("(?i)UTM[ _]*zone[ _]*(\\d{1,2})\\s*([NS])?").matcher(wkt);
        if (m.find()) {
            boolean south = "S".equalsIgnoreCase(m.group(2)) || wkt.toLowerCase(Locale.ROOT).contains("southern");
            return DemSource.Crs.utm(Integer.parseInt(m.group(1)), south);
        }
        return wkt.toUpperCase(Locale.ROOT).startsWith("GEOGCS") || wkt.toUpperCase(Locale.ROOT).startsWith("GEOGCRS") ? DemSource.Crs.GEOGRAPHIC : null;
    }
}
