package com.dpl.navnotam.serve;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Answers that are the same for everyone (the warnings on the chart, the 3D scene, pictures from GeoServer), made once
 * and then served from memory, already compressed. When many people open the same thing at the same moment, one request
 * makes it and the others wait for that one, so 200 people cost the database and GeoServer no more than one.
 *
 * Nothing personal may be put here: keys say what was asked, never who asked. The memory used is capped, oldest out
 * first (CACHE_MB; 64 by default).
 */
@Component
public class ResponseCache {

    private static final Logger log = LoggerFactory.getLogger(ResponseCache.class);

    /** One stored answer. data is compressed when gzip is set. */
    public record Body(byte[] data, boolean gzip, String etag, MediaType type, long expires) {
    }

    private final long maxBytes;
    private long bytes;
    private final LinkedHashMap<String, Body> stored = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, CompletableFuture<Body>> making = new ConcurrentHashMap<>();

    public ResponseCache(@Value("${app.cache-mb:64}") int megabytes) {
        this.maxBytes = Math.max(1, megabytes) * 1024L * 1024L;
    }

    /** The answer for this key, from memory if it is less than ttlMillis old, otherwise made now. */
    public Body get(String key, MediaType type, long ttlMillis, Supplier<byte[]> maker) {
        Body held = held(key);
        if (held != null) {
            return held;
        }
        CompletableFuture<Body> mine = new CompletableFuture<>();
        CompletableFuture<Body> other = making.putIfAbsent(key, mine);
        if (other != null) {
            try {
                return other.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException r ? r : e;
            }
        }
        try {
            // Another thread may have finished it between the two looks.
            held = held(key);
            Body body = held != null ? held : pack(maker.get(), type, System.currentTimeMillis() + ttlMillis);
            if (held == null) {
                store(key, body);
            }
            mine.complete(body);
            return body;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            making.remove(key, mine);
        }
    }

    private synchronized Body held(String key) {
        Body body = stored.get(key);
        if (body != null && body.expires() < System.currentTimeMillis()) {
            stored.remove(key);
            bytes -= body.data().length;
            return null;
        }
        return body;
    }

    private synchronized void store(String key, Body body) {
        if (body.data().length > maxBytes / 4) {
            return;     // one answer must not push everything else out
        }
        Body before = stored.put(key, body);
        bytes += body.data().length - (before == null ? 0 : before.data().length);
        Iterator<Map.Entry<String, Body>> oldest = stored.entrySet().iterator();
        while (bytes > maxBytes && oldest.hasNext()) {
            bytes -= oldest.next().getValue().data().length;
            oldest.remove();
        }
    }

    public synchronized Map<String, Object> status() {
        return Map.of("answers", stored.size(), "megabytes", Math.round(bytes / 1e5) / 10.0, "limitMegabytes", maxBytes / 1024 / 1024);
    }

    private static Body pack(byte[] raw, MediaType type, long expires) {
        boolean picture = "image".equals(type.getType()) && !type.getSubtype().contains("svg");
        byte[] data = picture || raw.length < 1024 ? raw : gzip(raw, Deflater.DEFAULT_COMPRESSION);
        return new Body(data, data != raw, "\"" + hash(raw) + "\"", type, expires);
    }

    /** The stored answer as a response: 304 when the browser has it already, compressed when the browser takes that. */
    public static ResponseEntity<byte[]> respond(HttpServletRequest request, Body body, CacheControl cache) {
        String seen = request.getHeader(HttpHeaders.IF_NONE_MATCH);
        if (seen != null && (seen.contains(body.etag()))) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(body.etag()).cacheControl(cache).build();
        }
        ResponseEntity.BodyBuilder out = ResponseEntity.ok().contentType(body.type()).eTag(body.etag()).cacheControl(cache);
        if (!body.gzip()) {
            return out.body(body.data());
        }
        out.header(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
        if (takesGzip(request)) {
            return out.header(HttpHeaders.CONTENT_ENCODING, "gzip").body(body.data());
        }
        return out.body(gunzip(body.data()));
    }

    public static boolean takesGzip(HttpServletRequest request) {
        return Optional.ofNullable(request.getHeader(HttpHeaders.ACCEPT_ENCODING)).orElse("").toLowerCase(java.util.Locale.ROOT).contains("gzip");
    }

    public static String hash(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data), 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] gzip(byte[] raw, int level) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 3 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(out, 8192) {
            {
                def.setLevel(level);
            }
        }) {
            gz.write(raw);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] data) {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return in.readAllBytes();
        } catch (IOException e) {
            log.error("A stored answer could not be unpacked", e);
            throw new UncheckedIOException(e);
        }
    }
}
