package com.dpl.navnotam.weather;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A small reader for WMO GRIB edition 2 files, the format weather and wave forecasts come in (NOAA GFS and
 * WAVEWATCH III, ECMWF open data). It reads what forecast maps need: grids on regular latitude/longitude
 * (template 3.0), fields described by product templates 4.0 and 4.8, and values packed simply (5.0) or with
 * complex packing (5.2) and spatial differencing (5.3), with or without a bitmap. JPEG 2000 (5.40) and CCSDS (5.42)
 * packing are not read; those fields are skipped. Only field descriptions are read up front; values on request.
 */
final class Grib2Reader {

    /** One field: what it is, when, on which grid, and where its packed values are in the file. */
    record Field(Path file, int discipline, int category, int number, int surfaceType, double surfaceValue,
                 Instant reference, Instant valid, Grid grid, int packing, long dataRepresentationAt, long bitmapAt, long dataAt,
                 int dataLength, int pointsWithValues) {
    }

    /** A regular latitude/longitude grid: ni columns, nj rows; first point la1/lo1, steps di/dj, scanning flags. */
    record Grid(int ni, int nj, double la1, double lo1, double la2, double lo2, double di, double dj, int scan) {

        /** Latitude of row j and longitude of column i, as the values are stored. */
        double lat(int j) {
            return (scan & 0x40) != 0 ? Math.min(la1, la2) + j * dj : Math.max(la1, la2) - j * dj;
        }

        double lon(int i) {
            double west = (scan & 0x80) != 0 ? lo2 : lo1;
            return west + i * di;
        }
    }

    private Grib2Reader() {
    }

    /** Every readable field in the file. Fields on other grids, or packed in ways not read, are left out. */
    static List<Field> index(Path file) throws IOException {
        List<Field> fields = new ArrayList<>();
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            long length = in.length();
            long pos = 0;
            while (pos + 16 <= length) {
                // Section 0: "GRIB", reserved, discipline, edition, total length.
                in.seek(pos);
                byte[] s0 = new byte[16];
                in.readFully(s0);
                if (s0[0] != 'G' || s0[1] != 'R' || s0[2] != 'I' || s0[3] != 'B') {
                    pos = findNext(in, pos + 1, length);
                    if (pos < 0) {
                        break;
                    }
                    continue;
                }
                int edition = s0[7] & 0xFF;
                long total = u64(s0, 8);
                if (edition != 2 || total < 16 || pos + total > length) {
                    pos += Math.max(total, 4);
                    continue;
                }
                readMessage(in, file, pos, total, s0[6] & 0xFF, fields);
                pos += total;
            }
        }
        return fields;
    }

    private static long findNext(RandomAccessFile in, long from, long length) throws IOException {
        byte[] buffer = new byte[65536];
        long pos = from;
        while (pos < length) {
            in.seek(pos);
            int read = in.read(buffer);
            if (read <= 0) {
                return -1;
            }
            for (int i = 0; i + 3 < read; i++) {
                if (buffer[i] == 'G' && buffer[i + 1] == 'R' && buffer[i + 2] == 'I' && buffer[i + 3] == 'B') {
                    return pos + i;
                }
            }
            pos += read - 3;
        }
        return -1;
    }

    private static void readMessage(RandomAccessFile in, Path file, long start, long total, int discipline, List<Field> out) throws IOException {
        long pos = start + 16;
        long end = start + total - 4;
        Instant reference = null;
        Grid grid = null;
        int[] product = null;
        double surfaceValue = 0;
        long forecastSeconds = 0;
        int packing = -1;
        long representationAt = -1;
        int points = 0;
        long bitmapAt = -1;
        while (pos + 5 <= end) {
            in.seek(pos);
            int sectionLength = in.readInt();
            int number = in.readUnsignedByte();
            if (sectionLength < 5 || pos + sectionLength > end + 4) {
                return;
            }
            byte[] s = new byte[Math.min(sectionLength, 4096)];
            in.seek(pos);
            in.readFully(s);
            switch (number) {
                case 1 -> reference = LocalDateTime.of(u16(s, 12), s[14] & 0xFF, s[15] & 0xFF, s[16] & 0xFF, s[17] & 0xFF, s[18] & 0xFF)
                        .toInstant(ZoneOffset.UTC);
                case 3 -> grid = u16(s, 12) == 0 ? latLonGrid(s) : null;
                case 4 -> {
                    int template = u16(s, 7);
                    if (template == 0 || template == 8) {
                        product = new int[] {s[9] & 0xFF, s[10] & 0xFF, s[22] & 0xFF};
                        int unit = s[17] & 0xFF;
                        long forecast = u32(s, 18);
                        forecastSeconds = forecast * switch (unit) {
                            case 0 -> 60L;
                            case 2 -> 86400L;
                            case 10 -> 3 * 3600L;
                            case 11 -> 6 * 3600L;
                            case 12 -> 12 * 3600L;
                            case 13 -> 1L;
                            default -> 3600L;
                        };
                        int scale = (byte) s[23];
                        // All bits set means "no value" (for example the level of a field at the sea surface).
                        long scaled = u32(s, 24) == 0xFFFFFFFFL ? 0 : s32(s, 24);
                        surfaceValue = scaled / Math.pow(10, scale);
                    } else {
                        product = null;
                    }
                }
                case 5 -> {
                    points = (int) u32(s, 5);
                    packing = u16(s, 9);
                    representationAt = pos;
                }
                case 6 -> {
                    int indicator = s[5] & 0xFF;
                    if (indicator == 0) {
                        bitmapAt = pos;
                    } else if (indicator == 255) {
                        bitmapAt = -1;
                    }
                    // 254: the bitmap defined earlier in this message still applies.
                }
                case 7 -> {
                    if (grid != null && product != null && reference != null && (packing == 0 || packing == 2 || packing == 3)) {
                        out.add(new Field(file, discipline, product[0], product[1], product[2], surfaceValue, reference,
                                reference.plusSeconds(forecastSeconds), grid, packing, representationAt, bitmapAt, pos + 5,
                                sectionLength - 5, points));
                    }
                }
                default -> {
                    // Section 2 (local use) and anything else: skipped.
                }
            }
            pos += sectionLength;
        }
    }

    private static Grid latLonGrid(byte[] s) {
        int ni = (int) u32(s, 30);
        int nj = (int) u32(s, 34);
        long basic = u32(s, 38);
        long subdivisions = u32(s, 42);
        double unit = basic == 0 || subdivisions == 0xFFFFFFFFL || subdivisions == 0 ? 1e-6 : (double) basic / subdivisions;
        double la1 = s32(s, 46) * unit;
        double lo1 = s32(s, 50) * unit;
        double la2 = s32(s, 55) * unit;
        double lo2 = s32(s, 59) * unit;
        double di = u32(s, 63) * unit;
        double dj = u32(s, 67) * unit;
        int scan = s[71] & 0xFF;
        if (ni <= 0 || nj <= 0 || (long) ni * nj > 20_000_000L || (scan & 0x20) != 0) {
            return null;
        }
        if (lo2 < lo1 && (scan & 0x80) == 0) {
            lo2 += 360;
        }
        if (di <= 0 || di > 360) {
            di = Math.abs(lo2 - lo1) / Math.max(1, ni - 1);
        }
        if (dj <= 0 || dj > 180) {
            dj = Math.abs(la2 - la1) / Math.max(1, nj - 1);
        }
        return new Grid(ni, nj, la1, lo1, la2, lo2, di, dj, scan);
    }

    /** The field's values, row by row as stored (see Grid); NaN where there is no value. */
    static float[] values(Field f) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(f.file().toFile(), "r")) {
            in.seek(f.dataRepresentationAt());
            int length = in.readInt();
            byte[] s5 = new byte[Math.min(length, 4096)];
            in.seek(f.dataRepresentationAt());
            in.readFully(s5);
            byte[] data = new byte[f.dataLength()];
            in.seek(f.dataAt());
            in.readFully(data);
            int count = f.grid().ni() * f.grid().nj();
            boolean[] present = null;
            if (f.bitmapAt() >= 0) {
                in.seek(f.bitmapAt());
                int bitmapLength = in.readInt();
                byte[] bitmap = new byte[bitmapLength - 6];
                in.seek(f.bitmapAt() + 6);
                in.readFully(bitmap);
                present = new boolean[count];
                for (int i = 0; i < count; i++) {
                    present[i] = (bitmap[i >> 3] & (0x80 >> (i & 7))) != 0;
                }
            }
            int packed = present == null ? count : f.pointsWithValues();
            float[] values = switch (f.packing()) {
                case 0 -> simple(s5, data, packed);
                default -> complex(s5, data, packed, f.packing() == 3);
            };
            if (present == null) {
                return values;
            }
            float[] out = new float[count];
            int k = 0;
            for (int i = 0; i < count; i++) {
                out[i] = present[i] && k < values.length ? values[k++] : Float.NaN;
            }
            return out;
        }
    }

    private static float[] simple(byte[] s5, byte[] data, int count) {
        float reference = Float.intBitsToFloat((int) u32(s5, 11));
        int binary = signed16(s5, 15);
        int decimal = signed16(s5, 17);
        int bits = s5[19] & 0xFF;
        double e = Math.pow(2, binary);
        double d = Math.pow(10, -decimal);
        float[] out = new float[count];
        Bits reader = new Bits(data);
        for (int i = 0; i < count; i++) {
            long x = bits == 0 ? 0 : reader.read(bits);
            out[i] = (float) ((reference + x * e) * d);
        }
        return out;
    }

    /** Complex packing (5.2), with spatial differencing (5.3) when differencing is set. */
    private static float[] complex(byte[] s5, byte[] data, int count, boolean differencing) {
        float reference = Float.intBitsToFloat((int) u32(s5, 11));
        int binary = signed16(s5, 15);
        int decimal = signed16(s5, 17);
        int bits = s5[19] & 0xFF;
        int missingManagement = s5[22] & 0xFF;
        int groups = (int) u32(s5, 31);
        int widthReference = s5[35] & 0xFF;
        int widthBits = s5[36] & 0xFF;
        long lengthReference = u32(s5, 37);
        int lengthIncrement = s5[41] & 0xFF;
        long lastLength = u32(s5, 42);
        int lengthBits = s5[46] & 0xFF;
        int order = differencing ? s5[47] & 0xFF : 0;
        int extraOctets = differencing ? s5[48] & 0xFF : 0;

        Bits reader = new Bits(data);
        long first = 0;
        long second = 0;
        long minimum = 0;
        if (differencing && extraOctets > 0) {
            first = signMagnitude(reader.read(extraOctets * 8), extraOctets * 8);
            if (order == 2) {
                second = signMagnitude(reader.read(extraOctets * 8), extraOctets * 8);
            }
            minimum = signMagnitude(reader.read(extraOctets * 8), extraOctets * 8);
        }
        long[] references = new long[groups];
        for (int g = 0; g < groups; g++) {
            references[g] = bits == 0 ? 0 : reader.read(bits);
        }
        reader.align();
        int[] widths = new int[groups];
        for (int g = 0; g < groups; g++) {
            widths[g] = (int) (widthReference + (widthBits == 0 ? 0 : reader.read(widthBits)));
        }
        reader.align();
        long[] lengths = new long[groups];
        for (int g = 0; g < groups; g++) {
            lengths[g] = lengthReference + (lengthBits == 0 ? 0 : reader.read(lengthBits)) * lengthIncrement;
        }
        if (groups > 0) {
            lengths[groups - 1] = lastLength;
        }
        reader.align();

        long[] raw = new long[count];
        boolean[] missing = new boolean[count];
        int k = 0;
        long allOnes = bits == 0 ? 0 : (1L << bits) - 1;
        for (int g = 0; g < groups && k < count; g++) {
            int width = widths[g];
            long groupMax = width == 0 ? 0 : (1L << width) - 1;
            for (long n = 0; n < lengths[g] && k < count; n++, k++) {
                if (width == 0) {
                    raw[k] = references[g];
                    missing[k] = missingManagement >= 1 && bits > 0 && references[g] == allOnes;
                } else {
                    long x = reader.read(width);
                    missing[k] = (missingManagement == 1 && x == groupMax) || (missingManagement == 2 && x >= groupMax - 1);
                    raw[k] = references[g] + x;
                }
            }
        }
        if (differencing) {
            // Undo the spatial differences, over the values that are present only.
            long previous = 0;
            long beforePrevious = 0;
            int seen = 0;
            for (int i = 0; i < count; i++) {
                if (missing[i]) {
                    continue;
                }
                long value;
                if (seen == 0) {
                    value = first;
                } else if (seen == 1 && order == 2) {
                    value = second;
                } else if (order == 1) {
                    value = raw[i] + minimum + previous;
                } else {
                    value = raw[i] + minimum + 2 * previous - beforePrevious;
                }
                beforePrevious = previous;
                previous = value;
                raw[i] = value;
                seen++;
            }
        }
        double e = Math.pow(2, binary);
        double d = Math.pow(10, -decimal);
        float[] out = new float[count];
        for (int i = 0; i < count; i++) {
            out[i] = missing[i] ? Float.NaN : (float) ((reference + raw[i] * e) * d);
        }
        return out;
    }

    private static long signMagnitude(long value, int bits) {
        long sign = 1L << (bits - 1);
        return (value & sign) != 0 ? -(value & (sign - 1)) : value;
    }

    /** Reads big-endian bit fields. */
    private static final class Bits {
        private final byte[] data;
        private long position;

        Bits(byte[] data) {
            this.data = data;
        }

        long read(int count) {
            long value = 0;
            for (int i = 0; i < count; i++) {
                int index = (int) (position >> 3);
                int bit = index < data.length ? (data[index] >> (7 - (position & 7))) & 1 : 0;
                value = (value << 1) | bit;
                position++;
            }
            return value;
        }

        void align() {
            position = (position + 7) & ~7L;
        }
    }

    private static int u16(byte[] b, int at) {
        return ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF);
    }

    private static int signed16(byte[] b, int at) {
        int value = u16(b, at);
        return (value & 0x8000) != 0 ? -(value & 0x7FFF) : value;
    }

    private static long u32(byte[] b, int at) {
        return ((long) (b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }

    /** GRIB2 signed integers are sign and magnitude, not two's complement. */
    private static long s32(byte[] b, int at) {
        long value = u32(b, at);
        return (value & 0x80000000L) != 0 ? -(value & 0x7FFFFFFFL) : value;
    }

    private static long u64(byte[] b, int at) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (b[at + i] & 0xFF);
        }
        return value;
    }

    @SuppressWarnings("unused")
    private static String debug(float[] values) {
        return Arrays.toString(Arrays.copyOf(values, Math.min(10, values.length)));
    }
}
