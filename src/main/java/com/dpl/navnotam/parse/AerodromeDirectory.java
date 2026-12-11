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

    public record Aerodrome(String icao, String name, double lat, double lon, String country) {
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
                Aerodrome aerodrome = new Aerodrome(f[0], f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3]), f[4]);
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
