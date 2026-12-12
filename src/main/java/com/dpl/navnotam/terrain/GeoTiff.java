package com.dpl.navnotam.terrain;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads the first image of a GeoTIFF elevation file: classic TIFF or BigTIFF, either byte order, strips or tiles,
 * no compression, Deflate, LZW or PackBits, predictor none, horizontal (2) or floating point (3), 8 to 64-bit
 * integer or floating point samples (the first sample of each pixel). Its position comes from the GeoTIFF tags
 * (or a .tfw world file): longitude/latitude, or a UTM zone. Rows are decoded one strip or row of tiles at a time,
 * so large files need little memory. The file is untrusted: every size and offset is checked before use.
 */
final class GeoTiff implements DemSource {

    static final long MAX_CELLS = 1_000_000_000L;
    private static final long MAX_CHUNK_BYTES = 512L * 1024 * 1024;
    private static final int MAX_DIMENSION = 2_000_000;

    private static final int WIDTH = 256, HEIGHT = 257, BITS = 258, COMPRESSION = 259, STRIP_OFFSETS = 273,
            SAMPLES = 277, ROWS_PER_STRIP = 278, STRIP_BYTES = 279, PLANAR = 284, PREDICTOR = 317, TILE_WIDTH = 322,
            TILE_LENGTH = 323, TILE_OFFSETS = 324, TILE_BYTES = 325, SAMPLE_FORMAT = 339, PIXEL_SCALE = 33550,
            TIEPOINT = 33922, TRANSFORMATION = 34264, GEO_KEYS = 34735, GEO_DOUBLES = 34736, GDAL_NODATA = 42113;

    private record Entry(int type, long count, long valueOffset, byte[] inline) {
    }

    private final FileChannel channel;
    private final long fileSize;
    private final ByteOrder order;
    private final boolean big;
    private final Map<Integer, Entry> tags = new HashMap<>();

    private final int width;
    private final int height;
    private final int bytesPerSample;
    private final int sampleFormat;
    private final int samplesInChunk;
    private final int compression;
    private final int predictor;
    private final int chunkWidth;
    private final int chunkHeight;
    private final int chunksAcross;
    private final boolean tiled;
    private final long[] offsets;
    private final long[] byteCounts;
    private final double nodata;
    private final boolean hasNodata;
    private final double x0, y0, dx, dy;
    private final Crs crs;
    private final String format;

    private int bandIndex = -1;
    private float[] band;

    /** worldFile: the six numbers of a .tfw beside the file, or null. */
    GeoTiff(Path file, double[] worldFile) throws IOException {
        channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            fileSize = channel.size();
            ByteBuffer head = read(0, 16);
            int b0 = head.get(0), b1 = head.get(1);
            if (b0 == 'I' && b1 == 'I') {
                order = ByteOrder.LITTLE_ENDIAN;
            } else if (b0 == 'M' && b1 == 'M') {
                order = ByteOrder.BIG_ENDIAN;
            } else {
                throw new IOException("not a TIFF file");
            }
            head.order(order);
            int magic = head.getShort(2) & 0xffff;
            long ifd;
            if (magic == 42) {
                big = false;
                ifd = head.getInt(4) & 0xffffffffL;
            } else if (magic == 43) {
                big = true;
                ifd = head.getLong(8);
            } else {
                throw new IOException("not a TIFF file");
            }
            readDirectory(ifd);

            width = (int) single(WIDTH, 0);
            height = (int) single(HEIGHT, 0);
            if (width < 2 || height < 2 || width > MAX_DIMENSION || height > MAX_DIMENSION || (long) width * height > MAX_CELLS) {
                throw new IOException("the picture size " + width + " x " + height + " is not usable (at most " + MAX_CELLS + " points)");
            }
            int bits = (int) single(BITS, 1);
            if (bits != 8 && bits != 16 && bits != 32 && bits != 64) {
                throw new IOException(bits + "-bit samples are not supported");
            }
            bytesPerSample = bits / 8;
            sampleFormat = (int) single(SAMPLE_FORMAT, 1);
            if (sampleFormat < 1 || sampleFormat > 3 || (sampleFormat == 3 && bits < 32)) {
                throw new IOException("sample format " + sampleFormat + " with " + bits + " bits is not supported");
            }
            int samples = (int) single(SAMPLES, 1);
            int planar = (int) single(PLANAR, 1);
            if (samples < 1 || samples > 16) {
                throw new IOException("unusual number of samples per pixel: " + samples);
            }
            samplesInChunk = planar == 2 ? 1 : samples;
            compression = (int) single(COMPRESSION, 1);
            if (compression != 1 && compression != 5 && compression != 8 && compression != 32946 && compression != 32773) {
                throw new IOException("compression " + compression + " is not supported (re-save it with Deflate or LZW, for example "
                        + "gdal_translate -co COMPRESS=DEFLATE in.tif out.tif)");
            }
            predictor = (int) single(PREDICTOR, 1);
            if (predictor < 1 || predictor > 3 || (predictor == 3 && sampleFormat != 3)) {
                throw new IOException("predictor " + predictor + " is not supported for these samples");
            }

            tiled = tags.containsKey(TILE_OFFSETS);
            int chunksDown;
            if (tiled) {
                chunkWidth = (int) single(TILE_WIDTH, 0);
                chunkHeight = (int) single(TILE_LENGTH, 0);
                if (chunkWidth < 1 || chunkHeight < 1 || chunkWidth > 65536 || chunkHeight > 65536) {
                    throw new IOException("unusual tile size");
                }
                chunksAcross = (width + chunkWidth - 1) / chunkWidth;
                chunksDown = (height + chunkHeight - 1) / chunkHeight;
                offsets = longs(TILE_OFFSETS);
                byteCounts = longs(TILE_BYTES);
            } else {
                chunkWidth = width;
                long rps = single(ROWS_PER_STRIP, height);
                chunkHeight = (int) Math.max(1, Math.min(rps, height));
                chunksAcross = 1;
                chunksDown = (height + chunkHeight - 1) / chunkHeight;
                offsets = longs(STRIP_OFFSETS);
                byteCounts = longs(STRIP_BYTES);
            }
            long needed = (long) chunksAcross * chunksDown;
            if (offsets.length < needed || byteCounts.length < needed) {
                throw new IOException("the file is incomplete (" + offsets.length + " of " + needed + " pieces)");
            }
            if ((long) chunkWidth * chunkHeight * samplesInChunk * bytesPerSample > MAX_CHUNK_BYTES) {
                throw new IOException("its strips or tiles are too large to read; re-save it tiled (gdal_translate -co TILED=YES)");
            }

            String nodataText = ascii(GDAL_NODATA);
            double nd = Double.NaN;
            if (nodataText != null) {
                try {
                    nd = Double.parseDouble(nodataText.trim());
                } catch (NumberFormatException ignored) {
                    // an unreadable no-data value: only NaN counts as missing
                }
            }
            nodata = nd;
            hasNodata = !Double.isNaN(nd);

            // ---- Position ----
            Map<Integer, Integer> keys = geoKeys();
            boolean pixelIsPoint = keys.getOrDefault(1025, 1) == 2;
            double half = pixelIsPoint ? 0 : 0.5;
            double[] scale = doubles(PIXEL_SCALE);
            double[] tie = doubles(TIEPOINT);
            double[] matrix = doubles(TRANSFORMATION);
            if (scale != null && tie != null && scale.length >= 2 && tie.length >= 6) {
                if (!(scale[0] > 0) || !(scale[1] > 0)) {
                    throw new IOException("its pixel size is not usable");
                }
                dx = scale[0];
                dy = scale[1];
                x0 = tie[3] + (half - tie[0]) * dx;
                y0 = tie[4] - (half - tie[1]) * dy;
            } else if (matrix != null && matrix.length >= 8) {
                if (matrix[1] != 0 || matrix[4] != 0 || !(matrix[0] > 0) || !(matrix[5] < 0)) {
                    throw new IOException("rotated pictures are not supported");
                }
                dx = matrix[0];
                dy = -matrix[5];
                x0 = matrix[3] + half * dx;
                y0 = matrix[7] - half * dy;
            } else if (worldFile != null) {
                if (worldFile[1] != 0 || worldFile[2] != 0 || !(worldFile[0] > 0) || !(worldFile[3] < 0)) {
                    throw new IOException("the world file describes a rotated picture, which is not supported");
                }
                dx = worldFile[0];
                dy = -worldFile[3];
                x0 = worldFile[4];
                y0 = worldFile[5];
            } else {
                throw new IOException("it has no position (no GeoTIFF tags and no .tfw world file beside it)");
            }
            crs = crs(keys);

            format = "GeoTIFF" + (big ? " (BigTIFF)" : "") + ", " + (sampleFormat == 3 ? "float" : sampleFormat == 2 ? "int" : "uint") + bits
                    + ", " + switch (compression) {
                case 1 -> "uncompressed";
                case 5 -> "LZW";
                case 32773 -> "PackBits";
                default -> "Deflate";
            };
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
    }

    private Crs crs(Map<Integer, Integer> keys) throws IOException {
        int model = keys.getOrDefault(1024, 0);
        if (model == 2 || (model == 0 && Math.abs(x0) <= 360 && Math.abs(y0) <= 90)) {
            return Crs.GEOGRAPHIC;
        }
        if (model == 1) {
            int units = keys.getOrDefault(3076, 9001);
            if (units != 9001) {
                throw new IOException("its map units are not metres");
            }
            int code = keys.getOrDefault(3072, 0);
            if (code >= 32601 && code <= 32660) {
                return Crs.utm(code - 32600, false);
            }
            if (code >= 32701 && code <= 32760) {
                return Crs.utm(code - 32700, true);
            }
            if (code >= 26901 && code <= 26923) {
                return Crs.utm(code - 26900, false);    // NAD83 / UTM: taken as WGS 84 (they differ by about a metre)
            }
            if (code >= 25828 && code <= 25838) {
                return Crs.utm(code - 25800, false);    // ETRS89 / UTM
            }
            // Older datums, taken as WGS 84: positions may be off by up to about 200 m, little for a terrain backdrop.
            if (code >= 26701 && code <= 26722) {
                return Crs.utm(code - 26700, false);    // NAD27 / UTM
            }
            if (code >= 32201 && code <= 32260) {
                return Crs.utm(code - 32200, false);    // WGS 72 / UTM north
            }
            if (code >= 32301 && code <= 32360) {
                return Crs.utm(code - 32300, true);     // WGS 72 / UTM south
            }
            throw new IOException("its projection" + (code > 0 ? " (EPSG:" + code + ")" : "") + " is not supported. Use longitude/latitude "
                    + "(EPSG:4326) or a WGS 84 UTM zone, for example: gdalwarp -t_srs EPSG:4326 in.tif out.tif");
        }
        throw new IOException("its coordinate system is not supported");
    }

    // ---- TIFF directory ----

    private ByteBuffer read(long position, int length) throws IOException {
        if (position < 0 || length < 0 || position + length > fileSize) {
            throw new IOException("the file is damaged or incomplete");
        }
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new IOException("the file ended early");
            }
        }
        return buffer.flip().order(order == null ? ByteOrder.BIG_ENDIAN : order);
    }

    private void readDirectory(long ifd) throws IOException {
        int countSize = big ? 8 : 2;
        int entrySize = big ? 20 : 12;
        ByteBuffer countBuffer = read(ifd, countSize);
        long count = big ? countBuffer.getLong(0) : countBuffer.getShort(0) & 0xffff;
        if (count < 1 || count > 4096) {
            throw new IOException("the TIFF directory is damaged");
        }
        ByteBuffer entries = read(ifd + countSize, (int) count * entrySize);
        for (int i = 0; i < count; i++) {
            int at = i * entrySize;
            int tag = entries.getShort(at) & 0xffff;
            int type = entries.getShort(at + 2) & 0xffff;
            long n = big ? entries.getLong(at + 4) : entries.getInt(at + 4) & 0xffffffffL;
            int valueAt = at + (big ? 12 : 8);
            int inlineSize = big ? 8 : 4;
            long bytes = n * typeSize(type);
            if (n < 0 || bytes < 0) {
                continue;
            }
            if (bytes <= inlineSize) {
                byte[] inline = new byte[inlineSize];
                entries.get(valueAt, inline);
                tags.put(tag, new Entry(type, n, -1, inline));
            } else {
                long offset = big ? entries.getLong(valueAt) : entries.getInt(valueAt) & 0xffffffffL;
                tags.put(tag, new Entry(type, n, offset, null));
            }
        }
    }

    private static int typeSize(int type) {
        return switch (type) {
            case 1, 2, 6, 7 -> 1;
            case 3, 8 -> 2;
            case 4, 9, 11, 13 -> 4;
            case 5, 10, 12, 16, 17, 18 -> 8;
            default -> 0;
        };
    }

    private ByteBuffer values(Entry e, long maxBytes) throws IOException {
        long bytes = e.count() * typeSize(e.type());
        if (bytes > maxBytes) {
            throw new IOException("a TIFF field is unreasonably large");
        }
        if (e.inline() != null) {
            return ByteBuffer.wrap(e.inline()).order(order);
        }
        return read(e.valueOffset(), (int) bytes);
    }

    private static long number(ByteBuffer b, int type, int index) {
        return switch (type) {
            case 1, 7 -> b.get(index) & 0xff;
            case 6 -> b.get(index);
            case 3 -> b.getShort(index * 2) & 0xffff;
            case 8 -> b.getShort(index * 2);
            case 4, 13 -> b.getInt(index * 4) & 0xffffffffL;
            case 9 -> b.getInt(index * 4);
            case 16, 17, 18 -> b.getLong(index * 8);
            default -> throw new IllegalArgumentException("not a whole-number field");
        };
    }

    private long single(int tag, long fallback) throws IOException {
        Entry e = tags.get(tag);
        if (e == null || e.count() < 1) {
            return fallback;
        }
        return number(values(e, 1 << 20), e.type(), 0);
    }

    private long[] longs(int tag) throws IOException {
        Entry e = tags.get(tag);
        if (e == null) {
            throw new IOException("the file has no picture data");
        }
        if (e.count() > 50_000_000L) {
            throw new IOException("the file has too many pieces");
        }
        ByteBuffer b = values(e, 400L << 20);
        long[] out = new long[(int) e.count()];
        for (int i = 0; i < out.length; i++) {
            out[i] = number(b, e.type(), i);
        }
        return out;
    }

    private double[] doubles(int tag) throws IOException {
        Entry e = tags.get(tag);
        if (e == null || e.type() != 12 || e.count() > 1024) {
            return null;
        }
        ByteBuffer b = values(e, 1 << 16);
        double[] out = new double[(int) e.count()];
        for (int i = 0; i < out.length; i++) {
            out[i] = b.getDouble(i * 8);
        }
        return out;
    }

    private String ascii(int tag) throws IOException {
        Entry e = tags.get(tag);
        if (e == null || e.type() != 2 || e.count() > 4096) {
            return null;
        }
        ByteBuffer b = values(e, 4096);
        StringBuilder s = new StringBuilder();
        while (b.hasRemaining()) {
            char c = (char) (b.get() & 0xff);
            if (c == 0) {
                break;
            }
            s.append(c);
        }
        return s.toString();
    }

    /** GeoKey number to its (short) value; keys held elsewhere are left out. */
    private Map<Integer, Integer> geoKeys() throws IOException {
        Map<Integer, Integer> out = new HashMap<>();
        Entry e = tags.get(GEO_KEYS);
        if (e == null || e.type() != 3 || e.count() < 4 || e.count() > 4096) {
            return out;
        }
        ByteBuffer b = values(e, 8192);
        int n = b.getShort(6) & 0xffff;
        for (int k = 1; k <= n && (k * 4 + 3) < e.count(); k++) {
            int id = b.getShort(k * 8) & 0xffff;
            int location = b.getShort(k * 8 + 2) & 0xffff;
            int value = b.getShort(k * 8 + 6) & 0xffff;
            if (location == 0) {
                out.put(id, value);
            }
        }
        return out;
    }

    // ---- Pixels ----

    @Override
    public void readRow(int y, float[] out) throws IOException {
        if (y < 0 || y >= height) {
            throw new IllegalArgumentException("row " + y);
        }
        int index = y / chunkHeight;
        if (index != bandIndex) {
            decodeBand(index);
        }
        System.arraycopy(band, (y - index * chunkHeight) * width, out, 0, width);
    }

    private void decodeBand(int index) throws IOException {
        int rowsInBand = Math.min(chunkHeight, height - index * chunkHeight);
        if (band == null || band.length < chunkHeight * width) {
            band = new float[chunkHeight * width];
        }
        // A strip may be shorter at the bottom; a tile is always whole.
        int chunkRows = tiled ? chunkHeight : rowsInBand;
        int expected = chunkWidth * chunkRows * samplesInChunk * bytesPerSample;
        for (int across = 0; across < chunksAcross; across++) {
            int chunk = index * chunksAcross + across;
            long offset = offsets[chunk];
            long count = byteCounts[chunk];
            byte[] data;
            if (count == 0) {
                data = null;   // a missing piece (sparse file): no data
            } else {
                if (count < 0 || count > MAX_CHUNK_BYTES) {
                    throw new IOException("the file is damaged");
                }
                byte[] raw = new byte[(int) count];
                read(offset, (int) count).get(raw);
                data = decompress(raw, expected);
                undoPredictor(data, chunkRows);
            }
            int x0Chunk = across * chunkWidth;
            int columns = Math.min(chunkWidth, width - x0Chunk);
            for (int r = 0; r < rowsInBand; r++) {
                int target = r * width + x0Chunk;
                if (data == null) {
                    java.util.Arrays.fill(band, target, target + columns, Float.NaN);
                    continue;
                }
                int rowStart = r * chunkWidth * samplesInChunk;
                for (int c = 0; c < columns; c++) {
                    band[target + c] = sample(data, rowStart + c * samplesInChunk);
                }
            }
        }
        bandIndex = index;
    }

    private byte[] decompress(byte[] raw, int expected) throws IOException {
        switch (compression) {
            case 1:
                if (raw.length < expected) {
                    throw new IOException("the file is damaged (a piece is too short)");
                }
                return raw;
            case 8:
            case 32946: {
                Inflater inflater = new Inflater();
                try {
                    inflater.setInput(raw);
                    byte[] out = new byte[expected];
                    int done = 0;
                    while (done < expected && !inflater.finished()) {
                        int n = inflater.inflate(out, done, expected - done);
                        if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                            break;
                        }
                        done += n;
                    }
                    if (done < expected) {
                        throw new IOException("the file is damaged (a compressed piece is too short)");
                    }
                    return out;
                } catch (DataFormatException e) {
                    throw new IOException("the file is damaged (" + e.getMessage() + ")");
                } finally {
                    inflater.end();
                }
            }
            case 5:
                return lzw(raw, expected);
            case 32773:
                return packBits(raw, expected);
            default:
                throw new IOException("unsupported compression");
        }
    }

    /** TIFF LZW: codes of 9 to 12 bits, most significant bit first, widened one code early. */
    static byte[] lzw(byte[] in, int expected) throws IOException {
        byte[] out = new byte[expected];
        byte[][] table = new byte[4096][];
        for (int i = 0; i < 256; i++) {
            table[i] = new byte[]{(byte) i};
        }
        int next = 258;
        int width = 9;
        long buffer = 0;
        int bits = 0;
        int ip = 0;
        int op = 0;
        byte[] previous = null;
        while (op < expected) {
            while (bits < width) {
                if (ip >= in.length) {
                    throw new IOException("the file is damaged (LZW data ended early)");
                }
                buffer = (buffer << 8) | (in[ip++] & 0xff);
                bits += 8;
            }
            int code = (int) ((buffer >>> (bits - width)) & ((1 << width) - 1));
            bits -= width;
            buffer &= (1L << bits) - 1;
            if (code == 257) {
                break;
            }
            if (code == 256) {
                for (int i = 258; i < next; i++) {
                    table[i] = null;
                }
                next = 258;
                width = 9;
                previous = null;
                continue;
            }
            byte[] entry;
            if (code < next && table[code] != null) {
                entry = table[code];
                if (previous != null && next < 4096) {
                    table[next++] = concat(previous, entry[0]);
                }
            } else if (code == next && previous != null) {
                entry = concat(previous, previous[0]);
                if (next < 4096) {
                    table[next++] = entry;
                }
            } else {
                throw new IOException("the file is damaged (bad LZW code)");
            }
            int n = Math.min(entry.length, expected - op);
            System.arraycopy(entry, 0, out, op, n);
            op += n;
            previous = entry;
            if (next >= (1 << width) - 1 && width < 12) {
                width++;
            }
        }
        if (op < expected) {
            throw new IOException("the file is damaged (a compressed piece is too short)");
        }
        return out;
    }

    private static byte[] concat(byte[] a, byte b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + 1);
        out[a.length] = b;
        return out;
    }

    static byte[] packBits(byte[] in, int expected) throws IOException {
        byte[] out = new byte[expected];
        int ip = 0;
        int op = 0;
        while (op < expected && ip < in.length) {
            int n = in[ip++];
            if (n >= 0) {
                int count = Math.min(n + 1, expected - op);
                if (ip + count > in.length) {
                    throw new IOException("the file is damaged (PackBits)");
                }
                System.arraycopy(in, ip, out, op, count);
                ip += n + 1;
                op += count;
            } else if (n != -128) {
                if (ip >= in.length) {
                    throw new IOException("the file is damaged (PackBits)");
                }
                byte value = in[ip++];
                int count = Math.min(1 - n, expected - op);
                java.util.Arrays.fill(out, op, op + count, value);
                op += count;
            }
        }
        if (op < expected) {
            throw new IOException("the file is damaged (a compressed piece is too short)");
        }
        return out;
    }

    private void undoPredictor(byte[] data, int rows) {
        int perRow = chunkWidth * samplesInChunk;
        if (predictor == 2) {
            for (int r = 0; r < rows; r++) {
                int base = r * perRow;
                for (int i = samplesInChunk; i < perRow; i++) {
                    int at = (base + i) * bytesPerSample;
                    int before = (base + i - samplesInChunk) * bytesPerSample;
                    switch (bytesPerSample) {
                        case 1 -> data[at] = (byte) (data[at] + data[before]);
                        case 2 -> putShort(data, at, (short) (getShort(data, at) + getShort(data, before)));
                        case 4 -> putInt(data, at, getInt(data, at) + getInt(data, before));
                        default -> putLong(data, at, getLong(data, at) + getLong(data, before));
                    }
                }
            }
        } else if (predictor == 3) {
            // Floating point: bytes were differenced across the row, after being split into planes, most
            // significant plane first. Undo both and store the samples big-endian.
            int rowBytes = perRow * bytesPerSample;
            byte[] tmp = new byte[rowBytes];
            for (int r = 0; r < rows; r++) {
                int base = r * rowBytes;
                for (int i = samplesInChunk; i < rowBytes; i++) {
                    data[base + i] = (byte) (data[base + i] + data[base + i - samplesInChunk]);
                }
                System.arraycopy(data, base, tmp, 0, rowBytes);
                for (int s = 0; s < perRow; s++) {
                    for (int b = 0; b < bytesPerSample; b++) {
                        data[base + s * bytesPerSample + b] = tmp[b * perRow + s];
                    }
                }
            }
        }
    }

    private boolean bigEndianSamples() {
        return predictor == 3 || order == ByteOrder.BIG_ENDIAN;
    }

    private short getShort(byte[] d, int at) {
        return bigEndianSamples() ? (short) ((d[at] << 8) | (d[at + 1] & 0xff)) : (short) ((d[at + 1] << 8) | (d[at] & 0xff));
    }

    private void putShort(byte[] d, int at, short v) {
        if (bigEndianSamples()) {
            d[at] = (byte) (v >> 8);
            d[at + 1] = (byte) v;
        } else {
            d[at + 1] = (byte) (v >> 8);
            d[at] = (byte) v;
        }
    }

    private int getInt(byte[] d, int at) {
        int v = 0;
        for (int i = 0; i < 4; i++) {
            v = (v << 8) | (d[at + (bigEndianSamples() ? i : 3 - i)] & 0xff);
        }
        return v;
    }

    private void putInt(byte[] d, int at, int v) {
        for (int i = 0; i < 4; i++) {
            d[at + (bigEndianSamples() ? 3 - i : i)] = (byte) (v >>> (8 * i));
        }
    }

    private long getLong(byte[] d, int at) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (d[at + (bigEndianSamples() ? i : 7 - i)] & 0xff);
        }
        return v;
    }

    private void putLong(byte[] d, int at, long v) {
        for (int i = 0; i < 8; i++) {
            d[at + (bigEndianSamples() ? 7 - i : i)] = (byte) (v >>> (8 * i));
        }
    }

    /** The sample at index (in samples) as metres; NaN when it is the file's "no data" value. */
    private float sample(byte[] d, int index) {
        int at = index * bytesPerSample;
        double v = switch (bytesPerSample) {
            case 1 -> sampleFormat == 2 ? d[at] : d[at] & 0xff;
            case 2 -> sampleFormat == 2 ? getShort(d, at) : getShort(d, at) & 0xffff;
            case 4 -> sampleFormat == 3 ? Float.intBitsToFloat(getInt(d, at)) : sampleFormat == 2 ? getInt(d, at) : getInt(d, at) & 0xffffffffL;
            default -> sampleFormat == 3 ? Double.longBitsToDouble(getLong(d, at)) : getLong(d, at);
        };
        if (Double.isNaN(v) || (hasNodata && Math.abs(v - nodata) <= Math.abs(nodata) * 1e-6)) {
            return Float.NaN;
        }
        if (!hasNodata && sampleFormat == 2 && bytesPerSample == 2 && v == -32768) {
            return Float.NaN;
        }
        if (v < -20000 || v > 20000) {
            return Float.NaN;   // no place on Earth: a fill value
        }
        return (float) v;
    }

    @Override
    public int cols() {
        return width;
    }

    @Override
    public int rows() {
        return height;
    }

    @Override
    public double x0() {
        return x0;
    }

    @Override
    public double y0() {
        return y0;
    }

    @Override
    public double dx() {
        return dx;
    }

    @Override
    public double dy() {
        return dy;
    }

    @Override
    public Crs crs() {
        return crs;
    }

    @Override
    public String format() {
        return format;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "%s %dx%d at %.6f,%.6f step %.8f,%.8f %s", format, width, height, x0, y0, dx, dy, crs.label());
    }
}
