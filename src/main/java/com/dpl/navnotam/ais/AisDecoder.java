package com.dpl.navnotam.ais;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Decodes AIS messages from NMEA 0183 sentences (!AIVDM from other ships, !AIVDO from one's own), as an AIS receiver
 * sends them: the checksum is verified, sentences of a multi-part message are put back together, and the 6-bit
 * payload is read for the messages that carry a position or a name:
 * 1, 2 and 3 (class A position), 18 and 19 (class B position), 5 (class A name and voyage) and 24 (class B name).
 * Field layout as in ITU-R M.1371-5. Not thread-safe: one decoder per input.
 */
public final class AisDecoder {

    /** What one message said. Fields a message does not carry are null. */
    public record Report(int type, int mmsi, Double lat, Double lon, Double sog, Double cog, Integer heading, Integer navStatus,
                         String name, String callsign, Integer shipType, String destination) {
    }

    private static final long PART_TIMEOUT_MS = 10_000;

    private record Pending(String[] parts, long started) {
    }

    private final Map<String, Pending> pending = new HashMap<>();

    /** The report a sentence completes, or null (a part of a longer message, a message type not read, or damage). */
    public Report accept(String line) {
        if (line == null) {
            return null;
        }
        String sentence = line.strip();
        int start = Math.max(sentence.indexOf("!AIVDM"), sentence.indexOf("!AIVDO"));
        if (start < 0) {
            return null;
        }
        sentence = sentence.substring(start);
        int star = sentence.indexOf('*');
        if (star < 0 || star + 3 > sentence.length() || !checksumOk(sentence.substring(1, star), sentence.substring(star + 1, star + 3))) {
            return null;
        }
        String[] f = sentence.substring(0, star).split(",", -1);
        if (f.length < 7) {
            return null;
        }
        int count;
        int number;
        int fill;
        try {
            count = Integer.parseInt(f[1]);
            number = Integer.parseInt(f[2]);
            fill = f[6].isEmpty() ? 0 : Integer.parseInt(f[6]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (count < 1 || count > 9 || number < 1 || number > count || fill < 0 || fill > 5) {
            return null;
        }
        String payload = f[5];
        if (count > 1) {
            expire();
            String key = f[3] + "|" + f[4] + "|" + count;
            Pending entry = pending.computeIfAbsent(key, k -> new Pending(new String[count], System.currentTimeMillis()));
            entry.parts()[number - 1] = payload;
            for (String part : entry.parts()) {
                if (part == null) {
                    return null;
                }
            }
            pending.remove(key);
            payload = String.join("", entry.parts());
        }
        boolean[] bits = bits(payload, fill);
        return bits == null ? null : decode(bits);
    }

    private void expire() {
        long now = System.currentTimeMillis();
        for (Iterator<Pending> it = pending.values().iterator(); it.hasNext(); ) {
            if (now - it.next().started() > PART_TIMEOUT_MS) {
                it.remove();
            }
        }
        if (pending.size() > 500) {
            pending.clear();
        }
    }

    static boolean checksumOk(String body, String hex) {
        int sum = 0;
        for (int i = 0; i < body.length(); i++) {
            sum ^= body.charAt(i);
        }
        try {
            return sum == Integer.parseInt(hex, 16);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** The payload's 6-bit characters as bits, without the fill bits at the end. */
    static boolean[] bits(String payload, int fill) {
        int total = payload.length() * 6 - fill;
        if (total <= 0 || payload.length() > 200) {
            return null;
        }
        boolean[] out = new boolean[payload.length() * 6];
        for (int i = 0; i < payload.length(); i++) {
            int v = payload.charAt(i) - 48;
            if (v > 40) {
                v -= 8;
            }
            if (v < 0 || v > 63) {
                return null;
            }
            for (int b = 0; b < 6; b++) {
                out[i * 6 + b] = ((v >> (5 - b)) & 1) == 1;
            }
        }
        return java.util.Arrays.copyOf(out, total);
    }

    private static long unsigned(boolean[] bits, int from, int length) {
        long value = 0;
        for (int i = from; i < from + length; i++) {
            value = (value << 1) | (i < bits.length && bits[i] ? 1 : 0);
        }
        return value;
    }

    private static long signed(boolean[] bits, int from, int length) {
        long value = unsigned(bits, from, length);
        return (value & (1L << (length - 1))) != 0 ? value - (1L << length) : value;
    }

    /** Six-bit text: '@' is padding, and trailing spaces go. */
    private static String text(boolean[] bits, int from, int chars) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < chars && from + i * 6 + 6 <= bits.length; i++) {
            int v = (int) unsigned(bits, from + i * 6, 6);
            out.append((char) (v < 32 ? v + 64 : v));
        }
        String value = out.toString().replace('@', ' ').strip();
        return value.isEmpty() ? null : value;
    }

    private static Double position(long raw, double limit) {
        double degrees = raw / 600000.0;
        return Math.abs(degrees) > limit ? null : degrees;
    }

    static Report decode(boolean[] bits) {
        if (bits.length < 38) {
            return null;
        }
        int type = (int) unsigned(bits, 0, 6);
        int mmsi = (int) unsigned(bits, 8, 30);
        switch (type) {
            case 1, 2, 3 -> {
                if (bits.length < 137) {
                    return null;
                }
                long sog = unsigned(bits, 50, 10);
                long cog = unsigned(bits, 116, 12);
                long heading = unsigned(bits, 128, 9);
                return new Report(type, mmsi, position(signed(bits, 89, 27), 90), position(signed(bits, 61, 28), 180),
                        sog == 1023 ? null : sog / 10.0, cog >= 3600 ? null : cog / 10.0, heading == 511 ? null : (int) heading,
                        (int) unsigned(bits, 38, 4), null, null, null, null);
            }
            case 18, 19 -> {
                if (bits.length < 133) {
                    return null;
                }
                long sog = unsigned(bits, 46, 10);
                long cog = unsigned(bits, 112, 12);
                long heading = unsigned(bits, 124, 9);
                String name = type == 19 && bits.length >= 263 ? text(bits, 143, 20) : null;
                Integer shipType = type == 19 && bits.length >= 271 ? (int) unsigned(bits, 263, 8) : null;
                return new Report(type, mmsi, position(signed(bits, 85, 27), 90), position(signed(bits, 57, 28), 180),
                        sog == 1023 ? null : sog / 10.0, cog >= 3600 ? null : cog / 10.0, heading == 511 ? null : (int) heading,
                        null, name, null, shipType, null);
            }
            case 5 -> {
                if (bits.length < 420) {
                    return null;
                }
                return new Report(type, mmsi, null, null, null, null, null, null, text(bits, 112, 20), text(bits, 70, 7),
                        (int) unsigned(bits, 232, 8), text(bits, 302, 20));
            }
            case 24 -> {
                if (bits.length < 160) {
                    return null;
                }
                int part = (int) unsigned(bits, 38, 2);
                if (part == 0) {
                    return new Report(type, mmsi, null, null, null, null, null, null, text(bits, 40, 20), null, null, null);
                }
                return new Report(type, mmsi, null, null, null, null, null, null, null,
                        bits.length >= 132 ? text(bits, 90, 7) : null, (int) unsigned(bits, 40, 8), null);
            }
            default -> {
                return null;
            }
        }
    }
}
