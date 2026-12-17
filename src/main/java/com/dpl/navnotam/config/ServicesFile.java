package com.dpl.navnotam.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * services.ini: the address and port of every service, in one file, read the same way on Windows and Linux. It becomes
 * the application's settings here, before anything starts. An environment variable (DB_URL, SERVER_PORT and the others
 * in README.md) still wins over the file, so containers and older installations keep working. Passwords are not read
 * from here: they never belong in the project folder's settings.
 */
public class ServicesFile implements EnvironmentPostProcessor {

    static final String SOURCE = "services.ini";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, String> file = read(home(environment.getProperty("APP_HOME")));
        Map<String, Object> settings = settings(home(environment.getProperty("APP_HOME")), file, Runtime.getRuntime().maxMemory() / 1024 / 1024, Runtime.getRuntime().availableProcessors());
        if (environment.getPropertySources().contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            environment.getPropertySources().addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new MapPropertySource(SOURCE, settings));
        } else {
            environment.getPropertySources().addLast(new MapPropertySource(SOURCE, settings));
        }
    }

    static Path home(String appHome) {
        return Path.of(appHome != null && !appHome.isBlank() ? appHome : System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    /** services.ini, and for an installation from before it, ports.ini. The lines of both look like NAME=value. */
    public static Map<String, String> read(Path home) {
        Map<String, String> values = new HashMap<>();
        for (String name : new String[] {"ports.ini", "services.ini"}) {
            Path path = home.resolve(name);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    String text = line.replace("\uFEFF", "").strip();
                    int equals = text.indexOf('=');
                    if (equals > 0 && text.charAt(0) != ';' && text.charAt(0) != '#') {
                        String value = text.substring(equals + 1).strip();
                        if (!value.isEmpty()) {
                            values.put(text.substring(0, equals).strip().toUpperCase(Locale.ROOT), value);
                        }
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read " + path + ": " + e.getMessage(), e);
            }
        }
        return values;
    }

    /** The file's lines as the settings application.yml asks for. */
    static Map<String, Object> settings(Path home, Map<String, String> file, long heapMb, int processors) {
        Map<String, Object> out = new LinkedHashMap<>();
        String appHost = host(file, "APP_HOST", "127.0.0.1");
        out.put("SERVER_ADDRESS", appHost);
        out.put("SERVER_PORT", String.valueOf(port(file, "APP_PORT", 8095)));
        if (yes(file, "APP_BEHIND_PROXY")) {
            out.put("server.forward-headers-strategy", "native");
        }
        if (yes(file, "APP_ALLOW_HTTP")) {
            out.put("ALLOW_INSECURE_HTTP", "true");
        }
        if (file.containsKey("APP_HTTPS_CERT")) {
            out.put("server.ssl.certificate", home.resolve(file.get("APP_HTTPS_CERT")).toUri().toString());
            out.put("server.ssl.certificate-private-key", home.resolve(file.getOrDefault("APP_HTTPS_KEY", "secrets/https-key.pem")).toUri().toString());
            out.put("server.http2.enabled", "true");
        }

        String dbHost = host(file, "POSTGRES_HOST", "127.0.0.1");
        int dbPort = port(file, "POSTGRES_PORT", 5433);
        String dbName = word(file, "POSTGRES_DATABASE", "navnotam");
        out.put("DB_URL", "jdbc:postgresql://" + bracket(dbHost) + ":" + dbPort + "/" + dbName + "?currentSchema=navnotam,public");
        out.put("DB_USER", word(file, "POSTGRES_USER", "navnotam"));

        out.put("GEOSERVER_ENABLED", String.valueOf(!no(file, "GEOSERVER_ENABLED")));
        out.put("GEOSERVER_URL", "http://" + bracket(host(file, "GEOSERVER_HOST", "127.0.0.1")) + ":" + port(file, "GEOSERVER_PORT", 8600) + "/geoserver");
        // GeoServer signs in to the database itself, and may know it by another address.
        out.put("GEOSERVER_DB_HOST", host(file, "POSTGRES_HOST_FOR_GEOSERVER", dbHost));
        out.put("GEOSERVER_DB_PORT", String.valueOf(dbPort));
        out.put("GEOSERVER_DB_NAME", dbName);

        // How much of the computer to use. AUTO goes by the memory Java was given.
        String size = file.getOrDefault("SIZE", "AUTO").toUpperCase(Locale.ROOT);
        if ("AUTO".equals(size)) {
            size = heapMb < 900 || processors <= 2 ? "SMALL" : heapMb > 3000 && processors >= 8 ? "LARGE" : "NORMAL";
        }
        int[] s = switch (size) {
            case "SMALL" -> new int[] {60, 8, 24, 64, 2};
            case "NORMAL" -> new int[] {200, 16, 64, 200, 4};
            case "LARGE" -> new int[] {400, 30, 192, 400, 8};
            default -> throw new IllegalStateException("services.ini: SIZE must be AUTO, SMALL, NORMAL or LARGE (it is '" + size + "').");
        };
        out.put("SERVER_THREADS", String.valueOf(s[0]));
        out.put("DB_POOL_SIZE", String.valueOf(s[1]));
        out.put("CACHE_MB", String.valueOf(s[2]));
        out.put("SERVER_QUEUE", String.valueOf(s[3]));
        out.put("MAP_POOL_SIZE", String.valueOf(s[4]));
        out.put("app.size", size);
        return out;
    }

    private static boolean yes(Map<String, String> file, String key) {
        return file.getOrDefault(key, "").toLowerCase(Locale.ROOT).matches("yes|true|on|1");
    }

    private static boolean no(Map<String, String> file, String key) {
        return file.getOrDefault(key, "").toLowerCase(Locale.ROOT).matches("no|false|off|0");
    }

    private static int port(Map<String, String> file, String key, int fallback) {
        String value = file.get(key);
        if (value == null) {
            return fallback;
        }
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        throw new IllegalStateException("services.ini: " + key + " must be a port number from 1 to 65535 (it is '" + value + "').");
    }

    /** An IP address or a computer name; nothing else can get into an address built from it. */
    private static String host(Map<String, String> file, String key, String fallback) {
        String value = file.getOrDefault(key, fallback);
        if (value.matches("[A-Za-z0-9]([A-Za-z0-9.-]{0,252}[A-Za-z0-9])?") || value.matches("\\[?[0-9A-Fa-f:]{2,45}\\]?")) {
            return value.replace("[", "").replace("]", "");
        }
        throw new IllegalStateException("services.ini: " + key + " must be an IP address or a computer name (it is '" + value + "').");
    }

    private static String bracket(String host) {
        return host.contains(":") ? "[" + host + "]" : host;
    }

    private static String word(Map<String, String> file, String key, String fallback) {
        String value = file.getOrDefault(key, fallback);
        if (!value.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw new IllegalStateException("services.ini: " + key + " may hold only letters, digits and _ (it is '" + value + "').");
        }
        return value;
    }
}
