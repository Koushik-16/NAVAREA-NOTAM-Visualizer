package com.dpl.navnotam.lanes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/** Sea ports by UN/LOCODE (UNECE, via the open datasets/un-locode extract): the places with a port function. */
@Component
public class PortDirectory {

    private static final Logger log = LoggerFactory.getLogger(PortDirectory.class);

    public record Port(String locode, String name, String country, double lat, double lon) {
    }

    private final List<Port> ports = new ArrayList<>();
    private final List<String> searchNames = new ArrayList<>();
    private final Map<String, Port> byCode = new HashMap<>();

    public PortDirectory() {
        ClassPathResource resource = new ClassPathResource("data/ports.tsv.gz");
        if (!resource.exists()) {
            log.warn("No port list (data/ports.tsv.gz); scripts/get-route-data.py makes it.");
            return;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(resource.getInputStream()),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 5) {
                    continue;
                }
                try {
                    Port port = new Port(f[0], f[1], f[2], Double.parseDouble(f[3]), Double.parseDouble(f[4]));
                    ports.add(port);
                    searchNames.add(fold(port.name()));
                    byCode.put(port.locode(), port);
                } catch (NumberFormatException ignored) {
                    // A broken row is left out.
                }
            }
        } catch (IOException e) {
            log.warn("Cannot read the port list: {}", e.getMessage());
        }
    }

    public int size() {
        return ports.size();
    }

    public Optional<Port> find(String locode) {
        return locode == null ? Optional.empty() : Optional.ofNullable(byCode.get(locode.strip().toUpperCase(Locale.ROOT).replace(" ", "")));
    }

    /** Ports whose LOCODE starts with, or whose name contains, the query; exact codes and name starts first. */
    public List<Port> search(String query, int max) {
        String q = query == null ? "" : query.strip();
        if (q.length() < 2) {
            return List.of();
        }
        String code = q.toUpperCase(Locale.ROOT).replace(" ", "");
        String name = fold(q);
        List<Port> exact = new ArrayList<>();
        List<Port> starts = new ArrayList<>();
        List<Port> contains = new ArrayList<>();
        for (int i = 0; i < ports.size(); i++) {
            Port p = ports.get(i);
            String n = searchNames.get(i);
            if (p.locode().equals(code) || n.equals(name)) {
                exact.add(p);
            } else if (p.locode().startsWith(code) || n.startsWith(name)) {
                starts.add(p);
            } else if (name.length() >= 3 && n.contains(name)) {
                contains.add(p);
            }
        }
        List<Port> out = new ArrayList<>(exact);
        out.addAll(starts);
        out.addAll(contains);
        return out.size() > max ? out.subList(0, max) : out;
    }

    /** Ports inside a box, at most max of them (spread through the box when there are more). */
    public List<Port> within(double west, double south, double east, double north, int max) {
        List<Port> out = new ArrayList<>();
        for (Port p : ports) {
            if (p.lat() >= south && p.lat() <= north && lonWithin(p.lon(), west, east)) {
                out.add(p);
            }
        }
        if (out.size() <= max) {
            return out;
        }
        List<Port> spread = new ArrayList<>(max);
        double step = (double) out.size() / max;
        for (int i = 0; i < max; i++) {
            spread.add(out.get((int) (i * step)));
        }
        return spread;
    }

    /** Whether a longitude is inside a west-east span, which may cross the 180th meridian (west > east). */
    static boolean lonWithin(double lon, double west, double east) {
        return west <= east ? lon >= west && lon <= east : lon >= west || lon <= east;
    }

    static String fold(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }
}
