package com.dpl.navnotam.tiles;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * One PMTiles (version 3) archive: a single file holding raster or vector tiles, read at fixed positions
 * so any number of requests share it without locking. Format: github.com/protomaps/PMTiles, spec/v3.
 */
final class PmtilesFile implements TileSource {

    private static final int HEADER_LENGTH = 127;
    private static final int COMPRESSION_NONE = 1;
    private static final int COMPRESSION_GZIP = 2;
    private static final int MAX_DIRECTORY_DEPTH = 4;
    private static final int LEAF_CACHE_SIZE = 64;
    private static final int VECTOR_TILE_SIZE = 512;
    private static final int SAMPLES = 24;

    private record DirEntry(long tileId, long offset, int length, long runLength) {
    }

    private record Header(long rootOffset, long rootLength, long metadataOffset, long metadataLength, long leafOffset,
                          long dataOffset, int internalCompression, int tileCompression, int tileType,
                          int minZoom, int maxZoom, double[] bounds) {
    }

    private final Path path;
    private final FileChannel channel;
    private final Header header;
    private final List<DirEntry> root;
    private MapInfo info;
    private final Map<Long, List<DirEntry>> leaves = java.util.Collections.synchronizedMap(new LinkedHashMap<>(LEAF_CACHE_SIZE, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, List<DirEntry>> eldest) {
            return size() > LEAF_CACHE_SIZE;
        }
    });

    private PmtilesFile(Path path, FileChannel channel, Header header, List<DirEntry> root) {
        this.path = path;
        this.channel = channel;
        this.header = header;
        this.root = root;
    }

    static PmtilesFile open(Path path, String id) throws MbtilesFile.InvalidMapException {
        FileChannel channel = null;
        try {
            channel = FileChannel.open(path, StandardOpenOption.READ);
            Header header = readHeader(channel);
            List<DirEntry> root = parseDirectory(decompress(read(channel, header.rootOffset, header.rootLength), header.internalCompression));
            if (root.isEmpty()) {
                throw new MbtilesFile.InvalidMapException("This PMTiles file contains no tiles.");
            }
            PmtilesFile file = new PmtilesFile(path, channel, header, root);
            file.info = file.describe(id);
            return file;
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel);
            throw new MbtilesFile.InvalidMapException("This is not a readable PMTiles file: " + e.getMessage());
        } catch (MbtilesFile.InvalidMapException e) {
            closeQuietly(channel);
            throw e;
        }
    }

    /** Checks a file (for example an upload in progress) without keeping it open. */
    static void inspect(Path path) throws MbtilesFile.InvalidMapException {
        open(path, "upload").close();
    }

    @Override
    public MapInfo info() {
        return info;
    }

    @Override
    public Optional<byte[]> tile(int z, int x, int y) throws IOException {
        if (z < header.minZoom || z > header.maxZoom || z > 26 || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
            return Optional.empty();
        }
        Optional<byte[]> raw = find(zxyToTileId(z, x, y));
        // Vector tiles are sent still compressed, and the browser unpacks them. Pictures must arrive as pictures.
        if (raw.isPresent() && !isVector() && header.tileCompression == COMPRESSION_GZIP) {
            return Optional.of(decompress(raw.get(), COMPRESSION_GZIP));
        }
        return raw;
    }

    @Override
    public void close() {
        closeQuietly(channel);
    }

    private Optional<byte[]> find(long tileId) throws IOException {
        List<DirEntry> directory = root;
        for (int depth = 0; depth < MAX_DIRECTORY_DEPTH; depth++) {
            DirEntry entry = findEntry(directory, tileId);
            if (entry == null) {
                return Optional.empty();
            }
            if (entry.runLength > 0) {
                return Optional.of(read(channel, header.dataOffset + entry.offset, entry.length));
            }
            directory = leaf(header.leafOffset + entry.offset, entry.length);
        }
        return Optional.empty();
    }

    private List<DirEntry> leaf(long offset, int length) throws IOException {
        List<DirEntry> cached = leaves.get(offset);
        if (cached == null) {
            cached = parseDirectory(decompress(read(channel, offset, length), header.internalCompression));
            leaves.put(offset, cached);
        }
        return cached;
    }

    /** The entry holding a tile id: an exact or run-length match, or the leaf directory that covers it. */
    private static DirEntry findEntry(List<DirEntry> entries, long tileId) {
        int low = 0;
        int high = entries.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            long cmp = tileId - entries.get(mid).tileId;
            if (cmp > 0) {
                low = mid + 1;
            } else if (cmp < 0) {
                high = mid - 1;
            } else {
                return entries.get(mid);
            }
        }
        if (high >= 0) {
            DirEntry candidate = entries.get(high);
            if (candidate.runLength == 0 || tileId - candidate.tileId < candidate.runLength) {
                return candidate;
            }
        }
        return null;
    }

    private MapInfo describe(String id) throws IOException, MbtilesFile.InvalidMapException {
        boolean vector = header.tileType == 1;
        List<byte[]> samples = samples();
        if (samples.isEmpty()) {
            throw new MbtilesFile.InvalidMapException("This PMTiles file contains no tiles.");
        }
        String format;
        int tileSize;
        if (vector) {
            format = MapInfo.VECTOR;
            tileSize = VECTOR_TILE_SIZE;
        } else {
            List<byte[]> pictures = new ArrayList<>();
            for (byte[] s : samples) {
                pictures.add(header.tileCompression == COMPRESSION_GZIP ? decompress(s, COMPRESSION_GZIP) : s);
            }
            TileImages.Format detected = TileImages.format(pictures.get(0));
            if (detected == TileImages.Format.UNKNOWN || detected == TileImages.Format.VECTOR) {
                throw new MbtilesFile.InvalidMapException("The tiles in this file are not JPEG, PNG, WebP, AVIF or GIF images, nor vector tiles.");
            }
            format = detected.name();
            tileSize = Math.max(TileImages.width(pictures.get(0)), 256);
            if (detected != TileImages.Format.AVIF) {
                String blank = MbtilesFile.imageryProblem(pictures, new int[] {header.minZoom, header.maxZoom});
                if (blank != null) {
                    throw new MbtilesFile.InvalidMapException(blank + " Export the map again.");
                }
            }
        }
        String name = metadataName();
        String filename = path.getFileName().toString();
        return new MapInfo(id, name == null || name.isBlank() ? MbtilesFile.stripExtension(filename) : name.trim(), filename,
                Files.size(path), header.minZoom, header.maxZoom, tileSize, format, header.bounds, true, "PMTILES");
    }

    /** Tiles from the start of the archive, which holds the lowest zooms, plus some spread through the rest. */
    private List<byte[]> samples() throws IOException {
        List<DirEntry> tiles = new ArrayList<>();
        collect(root, tiles, 0);
        List<byte[]> out = new ArrayList<>();
        int step = Math.max(1, tiles.size() / SAMPLES);
        for (int i = 0; i < tiles.size() && out.size() < SAMPLES; i += step) {
            DirEntry e = tiles.get(i);
            out.add(read(channel, header.dataOffset + e.offset, e.length));
        }
        return out;
    }

    private void collect(List<DirEntry> directory, List<DirEntry> tiles, int depth) throws IOException {
        for (DirEntry e : directory) {
            if (tiles.size() >= SAMPLES * 8) {
                return;
            }
            if (e.runLength > 0) {
                tiles.add(e);
            } else if (depth + 1 < MAX_DIRECTORY_DEPTH && tiles.size() < SAMPLES) {
                collect(leaf(header.leafOffset + e.offset, e.length), tiles, depth + 1);
            }
        }
    }

    private String metadataName() {
        try {
            if (header.metadataLength <= 0 || header.metadataLength > 8 * 1024 * 1024) {
                return null;
            }
            String json = new String(decompress(read(channel, header.metadataOffset, header.metadataLength), header.internalCompression), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
            return m.find() ? m.group(1) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static Header readHeader(FileChannel channel) throws IOException, MbtilesFile.InvalidMapException {
        ByteBuffer b = ByteBuffer.wrap(read(channel, 0, HEADER_LENGTH)).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[7];
        b.get(magic);
        if (!"PMTiles".equals(new String(magic, StandardCharsets.US_ASCII))) {
            throw new MbtilesFile.InvalidMapException("This file does not start like a PMTiles archive.");
        }
        int version = b.get(7) & 0xff;
        if (version != 3) {
            throw new MbtilesFile.InvalidMapException("This is a PMTiles version " + version + " file. Convert it to version 3 with: pmtiles convert old.pmtiles new.pmtiles");
        }
        long rootOffset = b.getLong(8);
        long rootLength = b.getLong(16);
        long metadataOffset = b.getLong(24);
        long metadataLength = b.getLong(32);
        long leafOffset = b.getLong(40);
        long dataOffset = b.getLong(56);
        int internal = b.get(97) & 0xff;
        int tileCompression = b.get(98) & 0xff;
        int tileType = b.get(99) & 0xff;
        int minZoom = b.get(100) & 0xff;
        int maxZoom = b.get(101) & 0xff;
        double[] bounds = {b.getInt(102) / 1e7, b.getInt(106) / 1e7, b.getInt(110) / 1e7, b.getInt(114) / 1e7};
        if (internal != COMPRESSION_NONE && internal != COMPRESSION_GZIP) {
            throw new MbtilesFile.InvalidMapException("This PMTiles file stores its index with Brotli or Zstandard compression, which this "
                    + "application does not read. Re-create it with gzip, for example: pmtiles convert input.mbtiles output.pmtiles");
        }
        if (tileCompression > COMPRESSION_GZIP) {
            throw new MbtilesFile.InvalidMapException("The tiles in this PMTiles file use Brotli or Zstandard compression, which this "
                    + "application does not serve. Re-create it with gzip compression.");
        }
        if (tileType < 1 || tileType > 5) {
            throw new MbtilesFile.InvalidMapException("This PMTiles file does not say what kind of tiles it holds.");
        }
        if (minZoom > maxZoom || maxZoom > 30) {
            throw new MbtilesFile.InvalidMapException("This PMTiles file has an impossible zoom range " + minZoom + " to " + maxZoom + ".");
        }
        boolean boundsValid = bounds[0] >= -180 && bounds[2] <= 180 && bounds[0] < bounds[2] && bounds[1] >= -90 && bounds[3] <= 90 && bounds[1] < bounds[3];
        return new Header(rootOffset, rootLength, metadataOffset, metadataLength, leafOffset, dataOffset, internal, tileCompression, tileType,
                minZoom, maxZoom, boundsValid ? bounds : new double[] {-180, -85.0511, 180, 85.0511});
    }

    /** A directory: entry count, then tile ids (delta coded), run lengths, lengths and offsets, all as varints. */
    private static List<DirEntry> parseDirectory(byte[] bytes) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(bytes);
        int count = (int) Math.min(readVarint(b), 10_000_000);
        long[] ids = new long[count];
        long last = 0;
        for (int i = 0; i < count; i++) {
            last += readVarint(b);
            ids[i] = last;
        }
        long[] runs = new long[count];
        for (int i = 0; i < count; i++) {
            runs[i] = readVarint(b);
        }
        int[] lengths = new int[count];
        for (int i = 0; i < count; i++) {
            lengths[i] = (int) readVarint(b);
        }
        long[] offsets = new long[count];
        for (int i = 0; i < count; i++) {
            long value = readVarint(b);
            // 0 means "straight after the previous entry".
            offsets[i] = value == 0 && i > 0 ? offsets[i - 1] + lengths[i - 1] : value - 1;
        }
        List<DirEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            entries.add(new DirEntry(ids[i], offsets[i], lengths[i], runs[i]));
        }
        return entries;
    }

    private static long readVarint(ByteBuffer b) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (!b.hasRemaining()) {
                throw new IOException("the tile index ends too early");
            }
            int part = b.get() & 0xff;
            value |= (long) (part & 0x7f) << shift;
            if ((part & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("a number in the tile index is too long");
    }

    /** Tile ids count every tile of the zooms below, then follow a Hilbert curve across the zoom's grid. */
    static long zxyToTileId(int z, long x, long y) {
        long acc = ((1L << (2 * z)) - 1) / 3;
        long n = 1L << z;
        long tx = x;
        long ty = y;
        long d = 0;
        for (long s = n / 2; s > 0; s /= 2) {
            long rx = (tx & s) > 0 ? 1 : 0;
            long ry = (ty & s) > 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ ry);
            if (ry == 0) {
                if (rx == 1) {
                    tx = n - 1 - tx;
                    ty = n - 1 - ty;
                }
                long t = tx;
                tx = ty;
                ty = t;
            }
        }
        return acc + d;
    }

    private static byte[] read(FileChannel channel, long offset, long length) throws IOException {
        if (length < 0 || length > 64L * 1024 * 1024 || offset < 0 || offset + length > channel.size()) {
            throw new IOException("a tile or index position lies outside the file");
        }
        ByteBuffer buffer = ByteBuffer.allocate((int) length);
        long position = offset;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, position);
            if (n < 0) {
                throw new IOException("the file ends too early");
            }
            position += n;
        }
        return buffer.array();
    }

    private static byte[] decompress(byte[] data, int compression) throws IOException {
        if (compression != COMPRESSION_GZIP) {
            return data;
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return in.readNBytes(64 * 1024 * 1024);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                // Nothing more to do.
            }
        }
    }
}
