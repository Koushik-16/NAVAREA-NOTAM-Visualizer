package com.dpl.navnotam.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The settings people edit by hand in the project folder: services.ini (the addresses and ports of every service and
 * receiver; ports.ini before it) and devices.ini (the inbox, weather and terrain folders, and the rest). Read once at
 * start; a change takes effect on the next start.
 * Folders are relative to the project folder (APP_HOME).
 */
@Component
public class LocalSettings {

    private static final Logger log = LoggerFactory.getLogger(LocalSettings.class);

    private final Path home;
    private final Map<String, String> values = new HashMap<>();

    public LocalSettings() {
        String appHome = System.getenv("APP_HOME");
        this.home = Path.of(appHome != null && !appHome.isBlank() ? appHome : System.getProperty("user.dir")).toAbsolutePath().normalize();
        read(home.resolve("ports.ini"));
        read(home.resolve("devices.ini"));
        read(home.resolve("services.ini"));
    }

    private void read(Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String text = line.strip();
                if (text.isEmpty() || text.startsWith(";") || text.startsWith("#")) {
                    continue;
                }
                int equals = text.indexOf('=');
                String value = text.substring(equals + 1).strip();
                // An empty line in a later file does not undo a value set in an earlier one.
                if (equals > 0 && !value.isEmpty()) {
                    values.put(text.substring(0, equals).strip().toUpperCase(java.util.Locale.ROOT), value);
                }
            }
        } catch (IOException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    public Path home() {
        return home;
    }

    public String text(String key) {
        String value = values.get(key);
        return value == null || value.isBlank() ? null : value;
    }

    public int number(String key, int fallback, int min, int max) {
        String value = text(key);
        if (value == null) {
            return fallback;
        }
        try {
            int number = Integer.parseInt(value);
            if (number < min || number > max) {
                log.warn("{}={} is outside {} to {}; {} is used.", key, value, min, max, fallback);
                return fallback;
            }
            return number;
        } catch (NumberFormatException e) {
            log.warn("{}={} is not a number; {} is used.", key, value, fallback);
            return fallback;
        }
    }

    /** A folder setting, resolved against the project folder. */
    public Path folder(String key, String fallback) {
        String value = text(key);
        return home.resolve(value == null ? fallback : value.replace('\\', '/')).normalize();
    }

    /** A host:port setting, or null when empty or malformed. */
    public HostPort hostPort(String key) {
        String value = text(key);
        if (value == null) {
            return null;
        }
        int colon = value.lastIndexOf(':');
        try {
            int port = Integer.parseInt(value.substring(colon + 1));
            String host = value.substring(0, colon).strip();
            if (colon > 0 && port > 0 && port < 65536 && !host.isEmpty()) {
                return new HostPort(host, port);
            }
        } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
            // Reported below.
        }
        log.warn("{}={} is not host:port; it is not used.", key, value);
        return null;
    }

    public record HostPort(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
