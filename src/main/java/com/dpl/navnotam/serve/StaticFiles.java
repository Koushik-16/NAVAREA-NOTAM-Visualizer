package com.dpl.navnotam.serve;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.AbstractResourceResolver;
import org.springframework.web.servlet.resource.HttpResource;
import org.springframework.web.servlet.resource.ResourceResolverChain;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * The page's own files. Scripts, styles and 3D models are compressed once, at the best setting, and sent from memory
 * from then on. The 3D library alone is 5 MB: compressing it again for every one of 200 people took the server ten
 * seconds; now it takes none.
 */
@Configuration
public class StaticFiles implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // The libraries change only when they are upgraded, so browsers keep them for a day without asking.
        registry.addResourceHandler("/vendor/**").addResourceLocations("classpath:/static/vendor/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
                .resourceChain(packed()).addResolver(new Compressed());
        // Browsers check for a newer copy of the rest each time, so a rebuild is never hidden by an old cached page.
        registry.addResourceHandler("/**").addResourceLocations("classpath:/static/")
                .setCacheControl(CacheControl.noCache())
                .resourceChain(packed()).addResolver(new Compressed());
    }

    /** In the packaged application the files never change. Run from a folder they may, so each is looked up again. */
    private static boolean packed() {
        var page = StaticFiles.class.getResource("/static/index.html");
        return page != null && !"file".equals(page.getProtocol());
    }

    /** Finds the file as usual, then swaps in its compressed copy when the browser takes one. */
    static final class Compressed extends AbstractResourceResolver {

        private static final Set<String> TYPES = Set.of("js", "css", "html", "json", "svg", "wasm", "glb", "xml", "txt");
        private final Map<String, Gzipped> copies = new ConcurrentHashMap<>();
        private final Map<String, Object> locks = new ConcurrentHashMap<>();

        @Override
        protected Resource resolveResourceInternal(HttpServletRequest request, String path, List<? extends Resource> locations, ResourceResolverChain chain) {
            Resource found = chain.resolveResource(request, path, locations);
            if (found == null || request == null || !ResponseCache.takesGzip(request) || request.getHeader(HttpHeaders.RANGE) != null) {
                return found;
            }
            String name = found.getFilename() == null ? "" : found.getFilename();
            if (!TYPES.contains(name.substring(name.lastIndexOf('.') + 1))) {
                return found;
            }
            try {
                long modified = found.lastModified();
                Gzipped copy = copies.get(path);
                if (copy == null || copy.modified != modified) {
                    if (found.contentLength() < 1024) {
                        return found;
                    }
                    // Once for everybody: when 200 people open the page together, the others wait here for the one copy.
                    synchronized (locks.computeIfAbsent(path, p -> new Object())) {
                        copy = copies.get(path);
                        if (copy == null || copy.modified != modified) {
                            copy = new Gzipped(found, compress(found), modified);
                            copies.put(path, copy);
                        }
                    }
                }
                return copy;
            } catch (IOException e) {
                return found;
            }
        }

        /** Compressed as it is read, so the whole file is never held in memory. */
        private static byte[] compress(Resource file) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(1024, file.contentLength() / 3));
            try (InputStream in = file.getInputStream(); OutputStream gzip = new GZIPOutputStream(out, 16384) {
                {
                    def.setLevel(Deflater.BEST_COMPRESSION);
                }
            }) {
                in.transferTo(gzip);
            }
            return out.toByteArray();
        }

        @Override
        protected String resolveUrlPathInternal(String path, List<? extends Resource> locations, ResourceResolverChain chain) {
            return chain.resolveUrlPath(path, locations);
        }
    }

    static final class Gzipped extends AbstractResource implements HttpResource {

        private final Resource original;
        private final byte[] data;
        private final long modified;

        Gzipped(Resource original, byte[] data, long modified) {
            this.original = original;
            this.data = data;
            this.modified = modified;
        }

        @Override
        public HttpHeaders getResponseHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_ENCODING, "gzip");
            headers.add(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
            return headers;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(data);
        }

        @Override
        public long contentLength() {
            return data.length;
        }

        @Override
        public long lastModified() {
            return modified;
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public String getFilename() {
            return original.getFilename();
        }

        @Override
        public URL getURL() throws IOException {
            return original.getURL();
        }

        @Override
        public URI getURI() throws IOException {
            return original.getURI();
        }

        @Override
        public File getFile() throws IOException {
            return original.getFile();
        }

        @Override
        public String getDescription() {
            return original.getDescription() + " (compressed)";
        }
    }
}
