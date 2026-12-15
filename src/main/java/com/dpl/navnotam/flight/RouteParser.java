package com.dpl.navnotam.flight;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads an ICAO route (item 15): waypoints, navaids, positions, DCT, and airways between two points, such as
 * "DCT GUDUM W15 AKTIV DCT 2830N07712E". Speed and level groups (N0450F350, GUDUM/N0450F350) are read for the
 * flight plan message but do not change the planned level. A name with several places is taken as the one nearest
 * the point before it.
 */
final class RouteParser {

    static final int MAX_TOKENS = 200;
    static final int MAX_POINTS = 500;
    private static final Pattern AIRWAY = Pattern.compile("^[A-Z]{1,3}\\d{1,4}[A-Z]?$");
    private static final Pattern SPEED_LEVEL = Pattern.compile("^(N\\d{4}|K\\d{4}|M\\d{3})(F\\d{3}|A\\d{3}|S\\d{4}|M\\d{4}|VFR)$");
    private static final Pattern IDENT = Pattern.compile("^[A-Z0-9]{2,8}$");

    /** A point of the route and how it is reached: DCT or an airway's name. */
    record Leg(NavData.Point point, String via) {
    }

    record Result(List<Leg> legs, List<String> notes) {
    }

    private final NavData nav;

    RouteParser(NavData nav) {
        this.nav = nav;
    }

    Result parse(String text, NavData.Point departure, NavData.Point destination) {
        List<String> notes = new ArrayList<>();
        List<Leg> legs = new ArrayList<>();
        String route = text == null ? "" : text.strip().toUpperCase(Locale.ROOT);
        String[] tokens = route.isEmpty() ? new String[0] : route.split("\\s+");
        if (tokens.length > MAX_TOKENS) {
            throw new IllegalArgumentException("The route has more than " + MAX_TOKENS + " items.");
        }
        NavData.Point previous = departure;
        String pendingAirway = null;
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            String bare = token.contains("/") ? token.substring(0, token.indexOf('/')) : token;
            if (bare.isEmpty() || bare.equals("DCT") || SPEED_LEVEL.matcher(bare).matches()
                    || bare.equals("SID") || bare.equals("STAR") || bare.equals("IFR") || bare.equals("VFR")) {
                continue;
            }
            if ((i == 0 && bare.equals(departure.ident())) || (i == tokens.length - 1 && bare.equals(destination.ident()))) {
                continue;
            }
            NavData.Point position = NavData.position(bare);
            if (position != null) {
                if (pendingAirway != null) {
                    throw new IllegalArgumentException("Airway " + pendingAirway + " must end at a named point on it, not a position.");
                }
                legs.add(new Leg(position, "DCT"));
                previous = position;
                continue;
            }
            if (!IDENT.matcher(bare).matches()) {
                throw new IllegalArgumentException("\"" + cut(token) + "\" is not a waypoint, navaid, airway or position.");
            }
            boolean nextIsPoint = i + 1 < tokens.length;
            if (pendingAirway == null && AIRWAY.matcher(bare).matches() && nextIsPoint && nav.airwayExists(bare)) {
                pendingAirway = bare;
                continue;
            }
            if (pendingAirway != null) {
                List<NavData.Point> along = followAirway(pendingAirway, previous, bare);
                for (NavData.Point p : along) {
                    legs.add(new Leg(p, pendingAirway));
                }
                previous = along.get(along.size() - 1);
                pendingAirway = null;
                continue;
            }
            List<NavData.Point> candidates = nav.candidates(bare);
            if (candidates.isEmpty()) {
                String hint = AIRWAY.matcher(bare).matches() ? " (no airway of that name has been imported, see Admin > Navigation data)" : "";
                throw new IllegalArgumentException("\"" + cut(bare) + "\" is not a known waypoint, navaid or aerodrome" + hint + ".");
            }
            NavData.Point chosen = nearest(candidates, previous);
            if (candidates.size() > 1) {
                double d = distance(previous, chosen);
                if (d > 1500) {
                    notes.add(bare + ": the nearest place with that name is " + Math.round(d) + " NM from the point before it.");
                }
            }
            legs.add(new Leg(chosen, "DCT"));
            previous = chosen;
        }
        if (pendingAirway != null) {
            throw new IllegalArgumentException("Airway " + pendingAirway + " needs a point to leave it at.");
        }
        legs.add(new Leg(destination, "DCT"));
        if (legs.size() > MAX_POINTS) {
            throw new IllegalArgumentException("The route has more than " + MAX_POINTS + " points.");
        }
        return new Result(legs, notes);
    }

    /** The points along an airway after the entry point, up to and including the exit point named. */
    private List<NavData.Point> followAirway(String airway, NavData.Point entry, String exitIdent) {
        List<NavData.Segment> segments = nav.airway(airway);
        // Nodes: ident and position; edges in the directions the airway may be flown.
        Map<String, double[]> places = new LinkedHashMap<>();
        Map<String, List<String>> next = new HashMap<>();
        for (NavData.Segment s : segments) {
            String a = key(s.fromIdent(), s.fromLat(), s.fromLon());
            String b = key(s.toIdent(), s.toLat(), s.toLon());
            places.putIfAbsent(a, new double[] {s.fromLat(), s.fromLon()});
            places.putIfAbsent(b, new double[] {s.toLat(), s.toLon()});
            next.computeIfAbsent(a, k -> new ArrayList<>()).add(b);
            if (!"F".equals(s.direction())) {
                next.computeIfAbsent(b, k -> new ArrayList<>()).add(a);
            }
        }
        String start = null;
        double best = 50;
        for (Map.Entry<String, double[]> e : places.entrySet()) {
            if (identOf(e.getKey()).equals(entry.ident())) {
                double d = FlightGeo.distanceNm(entry.lat(), entry.lon(), e.getValue()[0], e.getValue()[1]);
                if (d < best) {
                    best = d;
                    start = e.getKey();
                }
            }
        }
        if (start == null) {
            throw new IllegalArgumentException(entry.ident() + " is not on airway " + airway + ".");
        }
        // Breadth-first along the airway to the exit point.
        Map<String, String> cameFrom = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(start);
        cameFrom.put(start, start);
        String end = null;
        while (!queue.isEmpty()) {
            String u = queue.poll();
            if (!u.equals(start) && identOf(u).equals(exitIdent)) {
                end = u;
                break;
            }
            for (String v : next.getOrDefault(u, List.of())) {
                if (!cameFrom.containsKey(v)) {
                    cameFrom.put(v, u);
                    queue.add(v);
                }
            }
        }
        if (end == null) {
            throw new IllegalArgumentException(exitIdent + " cannot be reached from " + entry.ident() + " along airway " + airway
                    + " (it is not on it, or the airway is one-way the other way).");
        }
        List<NavData.Point> out = new ArrayList<>();
        for (String v = end; !v.equals(start); v = cameFrom.get(v)) {
            double[] p = places.get(v);
            out.add(new NavData.Point(identOf(v), null, "FIX", p[0], p[1], null, airway));
        }
        Collections.reverse(out);
        // Use the richer description of the exit point when it is a navaid or aerodrome.
        NavData.Point last = out.get(out.size() - 1);
        for (NavData.Point c : nav.candidates(exitIdent)) {
            if (FlightGeo.distanceNm(c.lat(), c.lon(), last.lat(), last.lon()) < 2) {
                out.set(out.size() - 1, c);
                break;
            }
        }
        return out;
    }

    private static String key(String ident, double lat, double lon) {
        return ident + "|" + Math.round(lat * 1000) + "|" + Math.round(lon * 1000);
    }

    private static String identOf(String key) {
        return key.substring(0, key.indexOf('|'));
    }

    private static NavData.Point nearest(List<NavData.Point> candidates, NavData.Point to) {
        NavData.Point best = candidates.get(0);
        double bestD = Double.MAX_VALUE;
        for (NavData.Point c : candidates) {
            double d = distance(to, c);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best;
    }

    private static double distance(NavData.Point a, NavData.Point b) {
        return FlightGeo.distanceNm(a.lat(), a.lon(), b.lat(), b.lon());
    }

    private static String cut(String s) {
        return s.length() > 20 ? s.substring(0, 20) + "..." : s;
    }

}
