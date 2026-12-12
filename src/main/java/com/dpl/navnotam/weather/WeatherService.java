package com.dpl.navnotam.weather;

import com.dpl.navnotam.config.LocalSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Weather and sea-state forecasts from GRIB2 files in the weather folder (WEATHER_DIR in devices.ini), offline.
 * Fields are named and grouped into layers: wind at 10 m (from its east and north parts), gusts, pressure at sea level,
 * air temperature at 2 m, wave height, wave period and direction. A layer at one forecast time is sent as a grid cut to
 * the map view and thinned to at most a set number of points, so a global file stays light in the browser.
 */
@Service
public class WeatherService {

    private static final Logger log = LoggerFactory.getLogger(WeatherService.class);
    static final int MAX_POINTS_PER_SIDE = 120;
    private static final int CACHE_FIELDS = 12;

    /** A layer people choose: one field (or the two halves of wind), with its unit. */
    record Layer(String key, String name, String unit, int discipline, int category, int number, int surfaceType,
                 Double surfaceValue, int vDiscipline, int vCategory, int vNumber) {

        boolean isVector() {
            return vNumber >= 0;
        }

        boolean matches(Grib2Reader.Field f, boolean vPart) {
            int d = vPart ? vDiscipline : discipline;
            int c = vPart ? vCategory : category;
            int n = vPart ? vNumber : number;
            return f.discipline() == d && f.category() == c && f.number() == n && f.surfaceType() == surfaceType
                    && (surfaceValue == null || Math.abs(f.surfaceValue() - surfaceValue) < 0.01);
        }
    }

    static final List<Layer> LAYERS = List.of(
            new Layer("wind10m", "Wind at 10 m", "kn", 0, 2, 2, 103, 10.0, 0, 2, 3),
            new Layer("gust", "Wind gusts", "kn", 0, 2, 22, 1, null, -1, -1, -1),
            new Layer("mslp", "Pressure at sea level", "hPa", 0, 3, 1, 101, null, -1, -1, -1),
            new Layer("t2m", "Air temperature at 2 m", "°C", 0, 0, 0, 103, 2.0, -1, -1, -1),
            new Layer("waves", "Significant wave height (wind waves and swell)", "m", 10, 0, 3, 1, null, -1, -1, -1),
            new Layer("windwaves", "Wind wave height", "m", 10, 0, 5, 1, null, -1, -1, -1),
            new Layer("period", "Primary wave period", "s", 10, 0, 11, 1, null, -1, -1, -1),
            new Layer("wavedir", "Primary wave direction", "°", 10, 0, 10, 1, null, -1, -1, -1));

    private final Path folder;
    private volatile List<Grib2Reader.Field> fields = List.of();
    private volatile Map<Path, Long> seen = Map.of();
    private final Map<String, float[]> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
            return size() > CACHE_FIELDS;
        }
    };

    public WeatherService(LocalSettings settings) {
        this.folder = settings.folder("WEATHER_DIR", "weather");
        refresh();
    }

    /** Files added, replaced or removed in the weather folder are picked up within a minute. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public synchronized void refresh() {
        if (!Files.isDirectory(folder)) {
            fields = List.of();
            return;
        }
        Map<Path, Long> now = new LinkedHashMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isRegularFile(file) && (name.endsWith(".grb2") || name.endsWith(".grib2") || name.endsWith(".grb") || name.endsWith(".grib"))) {
                    now.put(file, Files.getLastModifiedTime(file).toMillis() ^ Files.size(file));
                }
            }
        } catch (IOException e) {
            log.warn("Cannot read the weather folder {}: {}", folder, e.getMessage());
            return;
        }
        if (now.equals(seen)) {
            return;
        }
        List<Grib2Reader.Field> all = new ArrayList<>();
        for (Path file : now.keySet()) {
            try {
                List<Grib2Reader.Field> found = Grib2Reader.index(file);
                all.addAll(found);
                log.info("Weather: {} fields in {}", found.size(), file.getFileName());
            } catch (IOException | RuntimeException e) {
                log.warn("Weather file {} not read: {}", file.getFileName(), e.getMessage());
            }
        }
        fields = List.copyOf(all);
        seen = now;
        synchronized (cache) {
            cache.clear();
        }
    }

    /** The layers there is data for, each with its forecast times. */
    public Map<String, Object> catalog() {
        List<Map<String, Object>> layers = new ArrayList<>();
        for (Layer layer : LAYERS) {
            TreeSet<Instant> times = new TreeSet<>();
            for (Grib2Reader.Field f : fields) {
                if (layer.matches(f, false) && (!layer.isVector() || find(layer, f.valid(), true) != null)) {
                    times.add(f.valid());
                }
            }
            if (!times.isEmpty()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", layer.key());
                row.put("name", layer.name());
                row.put("unit", layer.unit());
                row.put("vector", layer.isVector());
                row.put("times", times.stream().map(Instant::toString).toList());
                layers.add(row);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder", folder.toString());
        out.put("files", seen.size());
        out.put("layers", layers);
        return out;
    }

    private Grib2Reader.Field find(Layer layer, Instant valid, boolean vPart) {
        return fields.stream().filter(f -> layer.matches(f, vPart) && f.valid().equals(valid))
                .max(Comparator.comparing(Grib2Reader.Field::reference)).orElse(null);
    }

    /**
     * One layer at one time over the view (west, south, east, north), thinned to at most MAX_POINTS_PER_SIDE points
     * across. Values are in the layer's unit (wind in knots, pressure in hPa, temperature in degrees Celsius).
     */
    public Map<String, Object> grid(String key, Instant time, double west, double south, double east, double north, int maxPoints) throws IOException {
        Layer layer = LAYERS.stream().filter(l -> l.key().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown weather layer: " + key));
        Grib2Reader.Field field = find(layer, time, false);
        if (field == null) {
            throw new IllegalArgumentException("No " + layer.name().toLowerCase(Locale.ROOT) + " for that time.");
        }
        Grib2Reader.Field vField = layer.isVector() ? find(layer, time, true) : null;
        float[] values = values(field);
        float[] vValues = vField == null ? null : values(vField);
        Grib2Reader.Grid g = field.grid();
        int side = Math.max(10, Math.min(maxPoints, MAX_POINTS_PER_SIDE));

        // Rows and columns of the grid inside the view (longitudes compared on the grid's own 0..360 or -180..180 span).
        List<Integer> rows = new ArrayList<>();
        for (int j = 0; j < g.nj(); j++) {
            double lat = g.lat(j);
            if (lat >= south - g.dj() && lat <= north + g.dj()) {
                rows.add(j);
            }
        }
        List<Integer> columns = new ArrayList<>();
        List<Double> lons = new ArrayList<>();
        for (int i = 0; i < g.ni(); i++) {
            double lon = normalise(g.lon(i));
            if (inSpan(lon, west - g.di(), east + g.di())) {
                columns.add(i);
                lons.add(lon);
            }
        }
        int rowStep = Math.max(1, (int) Math.ceil(rows.size() / (double) side));
        int colStep = Math.max(1, (int) Math.ceil(columns.size() / (double) side));
        List<Double> outLats = new ArrayList<>();
        List<Double> outLons = new ArrayList<>();
        List<List<Double>> grid = new ArrayList<>();
        List<List<Double>> vGrid = vValues == null ? null : new ArrayList<>();
        for (int c = 0; c < columns.size(); c += colStep) {
            outLons.add(round(lons.get(c), 4));
        }
        for (int r = 0; r < rows.size(); r += rowStep) {
            int j = rows.get(r);
            outLats.add(round(g.lat(j), 4));
            List<Double> line = new ArrayList<>();
            List<Double> vLine = vGrid == null ? null : new ArrayList<>();
            for (int c = 0; c < columns.size(); c += colStep) {
                int index = j * g.ni() + columns.get(c);
                line.add(convert(layer, values[index]));
                if (vLine != null) {
                    vLine.add(convert(layer, vValues[index]));
                }
            }
            grid.add(line);
            if (vGrid != null) {
                vGrid.add(vLine);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", layer.key());
        out.put("name", layer.name());
        out.put("unit", layer.unit());
        out.put("time", time.toString());
        out.put("reference", field.reference().toString());
        out.put("lats", outLats);
        out.put("lons", outLons);
        out.put(layer.isVector() ? "u" : "values", grid);
        if (vGrid != null) {
            out.put("v", vGrid);
        }
        out.put("stepDegrees", round(Math.max(rowStep * g.dj(), colStep * g.di()), 4));
        return out;
    }

    private float[] values(Grib2Reader.Field f) throws IOException {
        String cacheKey = f.file() + "@" + f.dataAt();
        synchronized (cache) {
            float[] cached = cache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        float[] decoded = Grib2Reader.values(f);
        synchronized (cache) {
            cache.put(cacheKey, decoded);
        }
        return decoded;
    }

    /** Units people use at sea: knots for wind, hectopascals for pressure, degrees Celsius for temperature. */
    private static Double convert(Layer layer, float value) {
        if (Float.isNaN(value)) {
            return null;
        }
        double v = switch (layer.key()) {
            case "wind10m", "gust" -> value * 1.943844;
            case "mslp" -> value / 100.0;
            case "t2m" -> value - 273.15;
            default -> value;
        };
        return round(v, 2);
    }

    private static double normalise(double lon) {
        double value = ((lon + 180) % 360 + 360) % 360 - 180;
        return value == -180 && lon > 0 ? 180 : value;
    }

    private static boolean inSpan(double lon, double west, double east) {
        if (east - west >= 360) {
            return true;
        }
        double w = normalise(west);
        double e = normalise(east);
        return w <= e ? lon >= w && lon <= e : lon >= w || lon <= e;
    }

    private static double round(double value, int places) {
        double scale = Math.pow(10, places);
        return Math.round(value * scale) / scale;
    }
}
