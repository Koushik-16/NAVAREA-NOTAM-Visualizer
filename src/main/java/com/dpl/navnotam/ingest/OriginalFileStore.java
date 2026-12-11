package com.dpl.navnotam.ingest;

import com.dpl.navnotam.config.AppProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Keeps every ingested file exactly as it arrived, one folder per source. The database stores only
 * the path relative to the root, so the whole folder can be moved by changing ARCHIVE_DIR.
 */
@Component
public class OriginalFileStore {

    private final Path root;

    public OriginalFileStore(AppProperties properties) {
        this.root = Path.of(properties.archive().dir()).toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** Saves the bytes and returns the relative path. A different file with the same name gets a numbered name. */
    public String save(String source, String filename, byte[] bytes) throws IOException {
        Path folder = root.resolve(cleanSource(source));
        Files.createDirectories(folder);
        String name = cleanFilename(filename);
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        Path target = folder.resolve(name);
        for (int i = 2; Files.exists(target); i++) {
            if (Files.size(target) == bytes.length && Arrays.equals(Files.readAllBytes(target), bytes)) {
                return relative(target);
            }
            target = folder.resolve(base + "-" + i + extension);
        }
        Files.write(target, bytes);
        return relative(target);
    }

    /** The file for a stored path, refusing anything that would point outside the folder. */
    public Optional<Path> find(String relativePath) {
        if (relativePath == null) {
            return Optional.empty();
        }
        Path path = root.resolve(relativePath).normalize();
        return path.startsWith(root) && Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
    }

    private String relative(Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }

    public static String cleanSource(String source) {
        String clean = source == null ? "" : source.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
        return clean.isEmpty() ? "uploads" : clean;
    }

    private static String cleanFilename(String filename) {
        String name = filename == null ? "" : filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^\\p{L}\\p{N}._ -]", "_").replaceAll("^\\.+", "").strip();
        return name.isEmpty() ? "unnamed" : name;
    }
}
