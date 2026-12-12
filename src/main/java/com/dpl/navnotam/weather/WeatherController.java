package com.dpl.navnotam.weather;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** Weather and sea-state forecasts from the GRIB2 files in the weather folder, for anyone signed in. */
@RestController
public class WeatherController {

    private final WeatherService weather;

    public WeatherController(WeatherService weather) {
        this.weather = weather;
    }

    @GetMapping("/api/weather")
    public Map<String, Object> catalog() {
        return weather.catalog();
    }

    @GetMapping("/api/weather/grid")
    public Map<String, Object> grid(@RequestParam String layer, @RequestParam String time, @RequestParam String bbox,
                                    @RequestParam(defaultValue = "60") int max) throws IOException {
        if (!layer.matches("[a-z0-9]{1,20}")) {
            throw new IllegalArgumentException("Unknown weather layer.");
        }
        Instant at;
        try {
            at = Instant.parse(time);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The time must be an ISO date and time.");
        }
        String[] parts = bbox.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("bbox must be west,south,east,north.");
        }
        double[] b = new double[4];
        try {
            for (int i = 0; i < 4; i++) {
                b[i] = Double.parseDouble(parts[i]);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("bbox must contain numbers.");
        }
        if (Math.abs(b[1]) > 90 || Math.abs(b[3]) > 90 || b[1] > b[3] || !Double.isFinite(b[0]) || !Double.isFinite(b[2])) {
            throw new IllegalArgumentException("bbox is not a valid area.");
        }
        return weather.grid(layer, at, b[0], b[1], b[2], b[3], max);
    }
}
