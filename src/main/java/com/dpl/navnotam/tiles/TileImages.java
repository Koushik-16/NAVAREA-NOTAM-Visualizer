package com.dpl.navnotam.tiles;

import org.springframework.http.MediaType;

/** Identifies a tile's image format and pixel size from its bytes, without decoding the image. */
public final class TileImages {

    enum Format {
        JPEG("image/jpeg"), PNG("image/png"), WEBP("image/webp"), GIF("image/gif"), AVIF("image/avif"), VECTOR(null), UNKNOWN(null);

        final String mimeType;

        Format(String mimeType) {
            this.mimeType = mimeType;
        }
    }

    private TileImages() {
    }

    static Format format(byte[] b) {
        if (b.length > 3 && u(b, 0) == 0xFF && u(b, 1) == 0xD8) {
            return Format.JPEG;
        }
        if (b.length > 8 && u(b, 0) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return Format.PNG;
        }
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return Format.WEBP;
        }
        if (b.length > 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p' && b[8] == 'a' && b[9] == 'v' && b[10] == 'i') {
            return Format.AVIF;
        }
        if (b.length > 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') {
            return Format.GIF;
        }
        // Vector tiles are stored gzip or zlib compressed.
        if (b.length > 2 && (u(b, 0) == 0x1F && u(b, 1) == 0x8B || u(b, 0) == 0x78 && (u(b, 0) * 256 + u(b, 1)) % 31 == 0)) {
            return Format.VECTOR;
        }
        return Format.UNKNOWN;
    }

    /** Vector tiles, the type map clients ask for. */
    public static final MediaType VECTOR_TILE = MediaType.parseMediaType("application/vnd.mapbox-vector-tile");

    /**
     * The HTTP Content-Encoding a stored vector tile already has, so the browser unpacks it without the
     * server doing any work: "gzip", "deflate" (zlib, as HTTP defines it), or null when it is not compressed.
     */
    public static String contentEncoding(byte[] b) {
        if (b.length > 2 && u(b, 0) == 0x1F && u(b, 1) == 0x8B) {
            return "gzip";
        }
        if (b.length > 2 && u(b, 0) == 0x78 && (u(b, 0) * 256 + u(b, 1)) % 31 == 0) {
            return "deflate";
        }
        return null;
    }

    public static MediaType mediaType(byte[] b) {
        String mime = format(b).mimeType;
        return mime == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(mime);
    }

    /** The tile's width in pixels, or 0 if it cannot be read from the header. */
    static int width(byte[] b) {
        return switch (format(b)) {
            case PNG -> b.length > 20 ? u(b, 16) << 24 | u(b, 17) << 16 | u(b, 18) << 8 | u(b, 19) : 0;
            case JPEG -> jpegWidth(b);
            case WEBP -> webpWidth(b);
            case GIF -> u(b, 6) | u(b, 7) << 8;
            default -> 0;
        };
    }

    private static int jpegWidth(byte[] b) {
        int i = 2;
        while (i + 8 < b.length) {
            if (u(b, i) != 0xFF) {
                i++;
                continue;
            }
            int marker = u(b, i + 1);
            if (marker == 0xFF) {
                i++;
                continue;
            }
            boolean startOfFrame = marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (startOfFrame) {
                return u(b, i + 7) << 8 | u(b, i + 8);
            }
            if (marker == 0xDA) {
                return 0;
            }
            i += 2 + (u(b, i + 2) << 8 | u(b, i + 3));
        }
        return 0;
    }

    private static int webpWidth(byte[] b) {
        if (b.length < 30 || b[12] != 'V' || b[13] != 'P' || b[14] != '8') {
            return 0;
        }
        return switch (b[15]) {
            case ' ' -> (u(b, 26) | u(b, 27) << 8) & 0x3FFF;
            case 'L' -> ((u(b, 22) & 0x3F) << 8 | u(b, 21)) + 1;
            case 'X' -> (u(b, 24) | u(b, 25) << 8 | u(b, 26) << 16) + 1;
            default -> 0;
        };
    }

    private static int u(byte[] b, int i) {
        return b[i] & 0xFF;
    }
}
