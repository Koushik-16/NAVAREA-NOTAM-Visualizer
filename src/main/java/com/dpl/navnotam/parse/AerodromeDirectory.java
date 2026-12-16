package com.dpl.navnotam.parse;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * ICAO location indicators and their positions, from the bundled OurAirports extract.
 * Lets a NOTAM that names only an aerodrome reach the map and resolve to a country. The two-letter
 * prefix table is derived from the same data, so FIR codes such as VOMF also resolve.
 */
@Component
public class AerodromeDirectory {

    /** elevationFt is null when not known; type is the OurAirports type (large_airport, small_airport, heliport, ...). */
    public record Aerodrome(String icao, String name, double lat, double lon, String country, Double elevationFt, String type,
                            String iata) {
    }

    private final Map<String, Aerodrome> byIcao = new HashMap<>();
    private final Map<String, String> countryByPrefix = new HashMap<>();

    public AerodromeDirectory() {
        Map<String, Map<String, Integer>> prefixVotes = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ClassPathResource("data/aerodromes.tsv.gz").getInputStream()),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 5) {
                    continue;
                }
                Double elevation = null;
                if (f.length > 5 && !f[5].isBlank()) {
                    try {
                        elevation = Double.parseDouble(f[5]);
                    } catch (NumberFormatException ignored) {
                        // Unknown elevation.
                    }
                }
                Aerodrome aerodrome = new Aerodrome(f[0], f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3]), f[4], elevation,
                        f.length > 6 ? f[6] : "", f.length > 7 && !f[7].isBlank() ? f[7] : null);
                byIcao.put(aerodrome.icao(), aerodrome);
                prefixVotes.computeIfAbsent(aerodrome.icao().substring(0, 2), k -> new HashMap<>())
                        .merge(aerodrome.country(), 1, Integer::sum);
                prefixVotes.computeIfAbsent(aerodrome.icao().substring(0, 1), k -> new HashMap<>())
                        .merge(aerodrome.country(), 1, Integer::sum);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read bundled aerodrome data", e);
        }
        prefixVotes.forEach((prefix, votes) -> votes.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .ifPresent(best -> countryByPrefix.put(prefix, best.getKey())));
    }

    public Optional<Aerodrome> find(String icao) {
        return icao == null ? Optional.empty() : Optional.ofNullable(byIcao.get(icao.toUpperCase(Locale.ROOT)));
    }

    /** Aerodromes by ICAO or IATA code, or by name; exact codes first, then larger aerodromes. */
    public java.util.List<Aerodrome> search(String query, int max) {
        String q = query == null ? "" : query.strip().toUpperCase(Locale.ROOT);
        if (q.length() < 2) {
            return java.util.List.of();
        }
        java.util.List<Aerodrome> exact = new java.util.ArrayList<>();
        java.util.List<Aerodrome> other = new java.util.ArrayList<>();
        for (Aerodrome a : byIcao.values()) {
            if (a.icao().equals(q) || q.equals(a.iata())) {
                exact.add(a);
            } else if (q.length() >= 3 && (a.icao().startsWith(q) || a.name().toUpperCase(Locale.ROOT).contains(q))) {
                other.add(a);
            }
        }
        other.sort(java.util.Comparator.comparingInt((Aerodrome a) -> rank(a.type())).thenComparing(Aerodrome::icao));
        exact.addAll(other);
        return exact.size() > max ? exact.subList(0, max) : exact;
    }

    private static int rank(String type) {
        return switch (type) {
            case "large_airport" -> 0;
            case "medium_airport" -> 1;
            case "small_airport" -> 2;
            default -> 3;
        };
    }

    /**
     * Aerodromes inside a box, larger ones first, at most max. small: include small airfields, heliports and
     * seaplane bases; otherwise only large and medium airports.
     */
    public java.util.List<Aerodrome> within(double west, double south, double east, double north, boolean small, int max) {
        java.util.List<Aerodrome> out = new java.util.ArrayList<>();
        for (Aerodrome a : byIcao.values()) {
            if (a.lat() < south || a.lat() > north || !(west <= east ? a.lon() >= west && a.lon() <= east : a.lon() >= west || a.lon() <= east)) {
                continue;
            }
            if (small || rank(a.type()) <= 1) {
                out.add(a);
            }
        }
        out.sort(java.util.Comparator.comparingInt((Aerodrome a) -> rank(a.type())).thenComparing(Aerodrome::icao));
        return out.size() > max ? out.subList(0, max) : out;
    }

    /** The aerodrome nearest a position within maxNm (heliports last), or empty. */
    public Optional<Aerodrome> nearest(double lat, double lon, double maxNm) {
        Aerodrome best = null;
        double bestScore = Double.MAX_VALUE;
        double cos = Math.max(0.05, Math.cos(Math.toRadians(lat)));
        for (Aerodrome a : byIcao.values()) {
            double dy = (a.lat() - lat) * 60;
            double dlon = Math.abs(a.lon() - lon);
            double dx = Math.min(dlon, 360 - dlon) * 60 * cos;
            double d = Math.hypot(dx, dy);
            if (d > maxNm) {
                continue;
            }
            double score = d + ("heliport".equals(a.type()) ? 1 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = a;
            }
        }
        return Optional.ofNullable(best);
    }

    public boolean contains(String icao) {
        return byIcao.containsKey(icao);
    }

    /** Country of a location indicator or FIR, by exact aerodrome match and then by ICAO prefix. */
    public Optional<String> countryOf(String icao) {
        if (icao == null || icao.length() < 2) {
            return Optional.empty();
        }
        String code = icao.toUpperCase(Locale.ROOT);
        Aerodrome exact = byIcao.get(code);
        if (exact != null) {
            return Optional.of(exact.country());
        }
        String byTwo = countryByPrefix.get(code.substring(0, 2));
        return Optional.ofNullable(byTwo != null ? byTwo : countryByPrefix.get(code.substring(0, 1)));
    }
}
