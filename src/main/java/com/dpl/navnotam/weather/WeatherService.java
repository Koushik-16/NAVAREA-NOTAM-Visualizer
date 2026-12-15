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

    /** Pressure levels (hPa) of the winds and temperatures aloft that flight plans use, as GFS gives them. */
    static final int[] LEVELS_HPA = {925, 850, 700, 600, 500, 400, 300, 250, 200, 150, 100};

    private static List<Layer> layers() {
        List<Layer> list = new ArrayList<>(SURFACE_LAYERS);
        for (int hpa : LEVELS_HPA) {
            list.add(new Layer("wind" + hpa, "Wind at " + hpa + " hPa (" + flightLevelOf(hpa) + ")", "kn", 0, 2, 2, 100, hpa * 100.0, 0, 2, 3));
            list.add(new Layer("t" + hpa, "Air temperature at " + hpa + " hPa (" + flightLevelOf(hpa) + ")", "°C", 0, 0, 0, 100, hpa * 100.0, -1, -1, -1));
        }
        return List.copyOf(list);
    }

    /** The flight level of a pressure in the standard atmosphere, for layer names: FL390 for 200 hPa. */
    static String flightLevelOf(int hpa) {
        double feet = pressureAltitudeFt(hpa);
        return String.format(Locale.ROOT, "FL%03d", Math.round(feet / 100.0));
    }

    /** Pressure altitude in feet of a pressure in hPa (ICAO standard atmosphere, troposphere and lower stratosphere). */
    public static double pressureAltitudeFt(double hpa) {
        if (hpa >= 226.32) {
            return (1 - Math.pow(hpa / 1013.25, 0.190263)) / 6.8756e-6;
        }
        return 36089.24 + Math.log(226.32 / hpa) / 4.80634e-5;
    }

    /** Pressure in hPa at a pressure altitude in feet (the inverse of pressureAltitudeFt). */
    public static double pressureAt(double feet) {
        if (feet <= 36089.24) {
            return 1013.25 * Math.pow(1 - 6.8756e-6 * feet, 5.255876);
        }
        return 226.32 * Math.exp(-4.80634e-5 * (feet - 36089.24));
    }

    /** Standard-atmosphere temperature in degrees Celsius at a pressure altitude in feet. */
    public static double isaTemperature(double feet) {
        return feet <= 36089.24 ? 15 - 0.0019812 * feet : -56.5;
    }

    static final List<Layer> SURFACE_LAYERS = List.of(
            new Layer("wind10m", "Wind at 10 m", "kn", 0, 2, 2, 103, 10.0, 0, 2, 3),
            new Layer("gust", "Wind gusts", "kn", 0, 2, 22, 1, null, -1, -1, -1),
            new Layer("mslp", "Pressure at sea level", "hPa", 0, 3, 1, 101, null, -1, -1, -1),
            new Layer("t2m", "Air temperature at 2 m", "°C", 0, 0, 0, 103, 2.0, -1, -1, -1),
            new Layer("waves", "Significant wave height (wind waves and swell)", "m", 10, 0, 3, 1, null, -1, -1, -1),
            new Layer("windwaves", "Wind wave height", "m", 10, 0, 5, 1, null, -1, -1, -1),
            new Layer("period", "Primary wave period", "s", 10, 0, 11, 1, null, -1, -1, -1),
            new Layer("wavedir", "Primary wave direction", "°", 10, 0, 10, 1, null, -1, -1, -1));

    /** Every layer: the surface ones, then wind and temperature at each pressure level. After SURFACE_LAYERS. */
    static final List<Layer> LAYERS = layers();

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
        double v;
        if (layer.key().equals("gust") || layer.key().startsWith("wind")) {
            v = value * 1.943844;
        } else if (layer.key().equals("mslp")) {
            v = value / 100.0;
        } else if (layer.key().equals("t2m") || layer.key().matches("t\\d+")) {
            v = value - 273.15;
        } else {
            v = value;
        }
        return round(v, 2);
    }

    // ---- Values at one place and time: for routes and flight plans ----

    /** A value at a point: for wind, the direction it blows from (degrees true) and its speed in knots. */
    public record Sample(double value, Double directionFrom, Instant validAt, boolean interpolatedInTime) {
    }

    /** Whether any upper-air (pressure level) winds are loaded. */
    public boolean hasUpperWinds() {
        for (int hpa : LEVELS_HPA) {
            if (has("wind" + hpa)) {
                return true;
            }
        }
        return false;
    }

    /** Whether there is any data for a layer. */
    public boolean has(String key) {
        Layer layer = LAYERS.stream().filter(l -> l.key().equals(key)).findFirst().orElse(null);
        return layer != null && fields.stream().anyMatch(f -> layer.matches(f, false));
    }

    /**
     * A layer's value at a position and time, bilinear between grid points and linear between the two forecast times
     * either side (the nearest time when outside them, if within 6 hours). Null when there is no data there and then.
     */
    public Sample sample(String key, Instant time, double lat, double lon) {
        Layer layer = LAYERS.stream().filter(l -> l.key().equals(key)).findFirst().orElse(null);
        if (layer == null) {
            return null;
        }
        TreeSet<Instant> times = new TreeSet<>();
        for (Grib2Reader.Field f : fields) {
            if (layer.matches(f, false)) {
                times.add(f.valid());
            }
        }
        if (times.isEmpty()) {
            return null;
        }
        Instant before = times.floor(time);
        Instant after = times.ceiling(time);
        long maxGap = 6 * 3600;
        if (before == null && after.getEpochSecond() - time.getEpochSecond() > maxGap) {
            return null;
        }
        if (after == null && time.getEpochSecond() - before.getEpochSecond() > maxGap) {
            return null;
        }
        try {
            if (before == null || after == null || before.equals(after)) {
                Instant at = before != null ? before : after;
                double[] v = pointValue(layer, at, lat, lon);
                return v == null ? null : toSample(layer, v, at, false);
            }
            double[] a = pointValue(layer, before, lat, lon);
            double[] b = pointValue(layer, after, lat, lon);
            if (a == null || b == null) {
                Instant at = a != null ? before : after;
                double[] v = a != null ? a : b;
                return v == null ? null : toSample(layer, v, at, false);
            }
            double t = (time.getEpochSecond() - before.getEpochSecond()) / (double) (after.getEpochSecond() - before.getEpochSecond());
            double[] mixed = new double[a.length];
            for (int k = 0; k < a.length; k++) {
                mixed[k] = a[k] + (b[k] - a[k]) * t;
            }
            return toSample(layer, mixed, time, true);
        } catch (IOException e) {
            log.warn("Weather value not read: {}", e.getMessage());
            return null;
        }
    }

    private Sample toSample(Layer layer, double[] raw, Instant at, boolean interpolated) {
        if (layer.isVector()) {
            double u = raw[0];
            double v = raw[1];
            double speed = Math.hypot(u, v) * 1.943844;
            double from = (Math.toDegrees(Math.atan2(-u, -v)) + 360) % 360;
            return new Sample(round(speed, 1), round(from, 0), at, interpolated);
        }
        Double converted = convert(layer, (float) raw[0]);
        return converted == null ? null : new Sample(converted, null, at, interpolated);
    }

    /** Raw value(s) at a point from the field(s) valid at one time: [value] or [u, v]. */
    private double[] pointValue(Layer layer, Instant valid, double lat, double lon) throws IOException {
        Grib2Reader.Field field = find(layer, valid, false);
        if (field == null) {
            return null;
        }
        Double a = bilinear(field, lat, lon);
        if (a == null) {
            return null;
        }
        if (!layer.isVector()) {
            return new double[] {a};
        }
        Grib2Reader.Field vField = find(layer, valid, true);
        Double b = vField == null ? null : bilinear(vField, lat, lon);
        return b == null ? null : new double[] {a, b};
    }

    private Double bilinear(Grib2Reader.Field field, double lat, double lon) throws IOException {
        Grib2Reader.Grid g = field.grid();
        double fj = (g.scan() & 0x40) != 0 ? (lat - Math.min(g.la1(), g.la2())) / g.dj() : (Math.max(g.la1(), g.la2()) - lat) / g.dj();
        double west = (g.scan() & 0x80) != 0 ? g.lo2() : g.lo1();
        boolean global = g.ni() * g.di() >= 359.5;
        double fi = (((lon - west) % 360) + 360) % 360 / g.di();
        if (fj < 0 || fj > g.nj() - 1 || (!global && fi > g.ni() - 1)) {
            return null;
        }
        int j0 = (int) Math.floor(fj);
        int i0 = (int) Math.floor(fi);
        int j1 = Math.min(j0 + 1, g.nj() - 1);
        int i1 = global ? (i0 + 1) % g.ni() : Math.min(i0 + 1, g.ni() - 1);
        double tj = fj - j0;
        double ti = fi - i0;
        float[] values = values(field);
        double sum = 0;
        double weight = 0;
        int[][] corners = {{j0, i0}, {j0, i1}, {j1, i0}, {j1, i1}};
        double[] weights = {(1 - tj) * (1 - ti), (1 - tj) * ti, tj * (1 - ti), tj * ti};
        for (int k = 0; k < 4; k++) {
            int index = corners[k][0] * g.ni() + (corners[k][1] % g.ni());
            if (index < 0 || index >= values.length || Float.isNaN(values[index])) {
                continue;
            }
            sum += values[index] * weights[k];
            weight += weights[k];
        }
        return weight < 1e-9 ? null : sum / weight;
    }

    /** Wind and temperature aloft at a pressure altitude, from the pressure levels either side (log-pressure). */
    public record Aloft(double directionFrom, double speedKn, double temperatureC, double isaDeviation) {
    }

    /** Null when there are no upper-air winds for that place and time. */
    public Aloft aloft(double lat, double lon, Instant time, double pressureAltitudeFt) {
        double p = pressureAt(Math.max(0, pressureAltitudeFt));
        Integer lower = null;
        Integer upper = null;
        for (int hpa : LEVELS_HPA) {
            if (!has("wind" + hpa)) {
                continue;
            }
            if (hpa >= p && (lower == null || hpa < lower)) {
                lower = hpa;
            }
            if (hpa <= p && (upper == null || hpa > upper)) {
                upper = hpa;
            }
        }
        if (lower == null && upper == null) {
            return null;
        }
        if (lower == null) {
            lower = upper;
        }
        if (upper == null) {
            upper = lower;
        }
        double[] a = windAndTemperature(lower, lat, lon, time);
        double[] b = upper.equals(lower) ? a : windAndTemperature(upper, lat, lon, time);
        if (a == null || b == null) {
            double[] one = a != null ? a : b;
            if (one == null) {
                return null;
            }
            a = one;
            b = one;
        }
        double t = upper.equals(lower) ? 0 : (Math.log(lower) - Math.log(p)) / (Math.log(lower) - Math.log(upper));
        t = Math.max(0, Math.min(1, t));
        double u = a[0] + (b[0] - a[0]) * t;
        double v = a[1] + (b[1] - a[1]) * t;
        double temperature = Double.isNaN(a[2]) || Double.isNaN(b[2]) ? isaTemperature(pressureAltitudeFt) : a[2] + (b[2] - a[2]) * t;
        double speed = Math.hypot(u, v);
        double from = (Math.toDegrees(Math.atan2(-u, -v)) + 360) % 360;
        return new Aloft(round(from, 0), round(speed, 1), round(temperature, 1), round(temperature - isaTemperature(pressureAltitudeFt), 1));
    }

    /** [u kn, v kn, temperature C or NaN] at one pressure level. */
    private double[] windAndTemperature(int hpa, double lat, double lon, Instant time) {
        Sample wind = sample("wind" + hpa, time, lat, lon);
        if (wind == null) {
            return null;
        }
        double from = Math.toRadians(wind.directionFrom());
        double u = -wind.value() * Math.sin(from);
        double v = -wind.value() * Math.cos(from);
        Sample temperature = sample("t" + hpa, time, lat, lon);
        return new double[] {u, v, temperature == null ? Double.NaN : temperature.value()};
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
