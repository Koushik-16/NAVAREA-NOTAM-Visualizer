package com.dpl.navnotam.ais;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Ships heard from the local AIS receiver, and their past voyages, for anyone signed in. */
@RestController
public class AisController {

    static final Duration MAX_SPAN = Duration.ofDays(400);

    private final AisService ais;
    private final AisHistory history;

    public AisController(AisService ais, AisHistory history) {
        this.ais = ais;
        this.history = history;
    }

    @GetMapping("/api/ais")
    public Map<String, Object> ships() {
        return ais.snapshot();
    }

    /** Ships with stored positions. */
    @GetMapping("/api/ais/history")
    public Map<String, Object> history(@RequestParam(defaultValue = "") String q) {
        if (q.length() > 40) {
            throw new IllegalArgumentException("The search is too long.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", history.enabled());
        out.put("ships", history.enabled() ? history.ships(q, 200) : List.of());
        return out;
    }

    /** A ship's voyages between two times (default: the last 30 days). */
    @GetMapping("/api/ais/history/{mmsi:\\d{1,9}}")
    public Map<String, Object> voyages(@PathVariable long mmsi, @RequestParam(required = false) String from,
                                       @RequestParam(required = false) String to) {
        Instant end = to == null || to.isBlank() ? Instant.now() : parse(to);
        Instant start = from == null || from.isBlank() ? end.minus(Duration.ofDays(30)) : parse(from);
        if (!start.isBefore(end) || Duration.between(start, end).compareTo(MAX_SPAN) > 0) {
            throw new IllegalArgumentException("Choose a period of up to 400 days, the start before the end.");
        }
        return history.voyages(mmsi, start, end);
    }

    private static Instant parse(String text) {
        try {
            return Instant.parse(text.strip());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Times are ISO date-times such as 2026-01-31T12:00:00Z.");
        }
    }
}
