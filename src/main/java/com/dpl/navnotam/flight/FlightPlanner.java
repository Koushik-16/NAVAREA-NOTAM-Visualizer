package com.dpl.navnotam.flight;

import com.dpl.navnotam.search.WarningFilter;
import com.dpl.navnotam.weather.WeatherService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Operational flight plans: the route as flown (climb, cruise, descent), headings and ground speeds with the winds
 * aloft at the times and levels the aircraft is there, magnetic courses from the World Magnetic Model, the ICAO fuel
 * breakdown, the NOTAMs and warnings that touch the flight at its levels and times, and the ICAO flight plan message.
 * Nothing here is stored; FlightService keeps flights.
 */
@Service
public class FlightPlanner {

    static final double CHUNK_NM = 50;
    static final double TAXI_OUT_MIN = 10;
    static final double HOLD_FLOW_SHARE = 0.8;
    static final int MAX_NOTAMS = 500;
    static final int MAX_STOPS = 8;
    static final double SOON_HOURS = com.dpl.navnotam.route.RouteService.SOON_HOURS;
    static final int MAX_GROUND_MINUTES = 24 * 60;
    static final int MAX_HOLDS = 20;
    static final int MAX_HOLD_MINUTES = 240;
    /** Ground time at a stop when none is given: a typical turnaround. */
    static final int DEFAULT_GROUND_MINUTES = 45;

    /**
     * A flight as the page sends it. Fuel figures are in the aircraft profile's unit. stops: landings on the way, each
     * with the route to it and the time on the ground there (the route field is then the last sector's). holds:
     * holding at fixes on the route, as "PAXIM 15, AKTIV 10" (minutes).
     */
    public record FlightInput(String name, String departure, String destination, String alternate, String route,
                              String departureTime, String aircraft, Integer cruiseFl, Double cruiseTasKn, String flightRules,
                              String flightType, String callsign, Double extraFuel, Double contingencyPct, Double corridorNm,
                              Integer persons, String remarks, Boolean shared, Integer version, List<StopInput> stops, String holds) {
    }

    /** A landing on the way: the aerodrome, the route to it from the previous one, and the minutes on the ground there. */
    public record StopInput(String place, String route, Integer groundMinutes) {
    }

    record Stop(NavData.Point place, String text, String route, int groundMinutes) {
    }

    record Checked(String name, NavData.Point departure, NavData.Point destination, NavData.Point alternate, String route,
                   Instant offBlock, AircraftProfiles.Profile aircraft, int cruiseFl, double cruiseTas, String rules, String type,
                   String callsign, double extraFuel, double contingencyPct, double corridorNm, Integer persons, String remarks,
                   List<Stop> stops, Map<String, Double> holds, String holdsText) {

        /** One sector of a flight with stops: from one place to the next, with no stops of its own. */
        Checked sector(NavData.Point from, NavData.Point to, NavData.Point alternateHere, String routeHere, Instant offBlockHere) {
            return new Checked(name, from, to, alternateHere, routeHere, offBlockHere, aircraft, cruiseFl, cruiseTas, rules, type, callsign,
                    extraFuel, contingencyPct, corridorNm, persons, remarks, List.of(), holds, holdsText);
        }
    }

    /** A point of the planned flight, including the top of climb and top of descent. */
    private record Node(String ident, String name, String kind, double lat, double lon, double along, String via, Double elevationFt) {
    }

    /** One computed piece of a segment. */
    private record Chunk(double startNm, double endNm, double startH, double endH, double lat, double lon, double altFt,
                         String phase, double tc, double tas, double windFrom, double windKn, Double tempC, Double isaDev,
                         double wca, double gs, double fuel, double var) {
    }

    private final NavData nav;
    private final AircraftProfiles profiles;
    private final WeatherService weather;
    private final Wmm wmm;
    private final NamedParameterJdbcTemplate jdbc;

    public FlightPlanner(NavData nav, AircraftProfiles profiles, WeatherService weather, Wmm wmm, NamedParameterJdbcTemplate jdbc) {
        this.nav = nav;
        this.profiles = profiles;
        this.weather = weather;
        this.wmm = wmm;
        this.jdbc = jdbc;
    }

    // ---- Checking what the page sent ----

    Checked check(FlightInput in, String user, boolean needName) {
        if (in == null) {
            throw new IllegalArgumentException("No flight was sent.");
        }
        String name = in.name() == null ? "" : in.name().strip();
        if (needName && name.isEmpty()) {
            throw new IllegalArgumentException("Give the flight a name.");
        }
        if (name.length() > 120) {
            throw new IllegalArgumentException("The flight name can be at most 120 characters.");
        }
        NavData.Point departure = place(in.departure(), "departure", true);
        NavData.Point destination = place(in.destination(), "destination", true);
        NavData.Point alternate = in.alternate() == null || in.alternate().isBlank() ? null : place(in.alternate(), "alternate", true);
        String route = routeText(in.route(), "The route");
        List<StopInput> givenStops = in.stops() == null ? List.of() : in.stops();
        if (givenStops.size() > MAX_STOPS) {
            throw new IllegalArgumentException("A flight can have at most " + MAX_STOPS + " stops.");
        }
        List<Stop> stops = new ArrayList<>();
        for (int i = 0; i < givenStops.size(); i++) {
            StopInput s = givenStops.get(i);
            String label = "Stop " + (i + 1);
            if (s == null) {
                throw new IllegalArgumentException(label + " is empty.");
            }
            NavData.Point at = place(s.place(), label.toLowerCase(Locale.ROOT), true);
            int ground = s.groundMinutes() == null ? DEFAULT_GROUND_MINUTES : s.groundMinutes();
            if (ground < 0 || ground > MAX_GROUND_MINUTES) {
                throw new IllegalArgumentException(label + ": the time on the ground must be 0 to " + MAX_GROUND_MINUTES + " minutes.");
            }
            stops.add(new Stop(at, s.place().strip().toUpperCase(Locale.ROOT), routeText(s.route(), label + ": the route"), ground));
        }
        Map<String, Double> holds = new LinkedHashMap<>();
        String holdsText = in.holds() == null ? "" : in.holds().strip().toUpperCase(Locale.ROOT);
        if (holdsText.length() > 400) {
            throw new IllegalArgumentException("The holds can be at most 400 characters.");
        }
        for (String item : holdsText.split("[,;\\n]+")) {
            String h = item.strip();
            if (h.isEmpty()) {
                continue;
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([A-Z0-9]{2,11})[ /]+(\\d{1,3})(?:\\s*MIN)?").matcher(h);
            if (!m.matches()) {
                throw new IllegalArgumentException("Give each hold as a fix and minutes, such as PAXIM 15.");
            }
            int minutes = Integer.parseInt(m.group(2));
            if (minutes < 1 || minutes > MAX_HOLD_MINUTES) {
                throw new IllegalArgumentException("A hold is 1 to " + MAX_HOLD_MINUTES + " minutes.");
            }
            holds.merge(m.group(1), (double) minutes, Double::sum);
            if (holds.size() > MAX_HOLDS) {
                throw new IllegalArgumentException("At most " + MAX_HOLDS + " holds.");
            }
        }
        Instant offBlock;
        if (in.departureTime() == null || in.departureTime().isBlank()) {
            offBlock = Instant.now().truncatedTo(ChronoUnit.MINUTES).plus(30, ChronoUnit.MINUTES);
        } else {
            try {
                offBlock = OffsetDateTime.parse(in.departureTime().strip()).toInstant();
            } catch (DateTimeParseException e) {
                try {
                    offBlock = Instant.parse(in.departureTime().strip());
                } catch (DateTimeParseException again) {
                    throw new IllegalArgumentException("The departure time is not a date and time.");
                }
            }
        }
        AircraftProfiles.Profile aircraft = profiles.get(in.aircraft(), user);
        int fl = in.cruiseFl() == null ? Math.min(aircraft.ceilingFl(), 100) : in.cruiseFl();
        if (fl < 5 || fl > 600) {
            throw new IllegalArgumentException("The cruising level must be FL005 to FL600.");
        }
        if (fl > aircraft.ceilingFl()) {
            throw new IllegalArgumentException("FL" + fl + " is above the ceiling of the " + aircraft.name() + " (FL" + aircraft.ceilingFl() + ").");
        }
        double tas = in.cruiseTasKn() == null ? aircraft.cruiseTasKn() : in.cruiseTasKn();
        if (!(tas >= 40 && tas <= 700)) {
            throw new IllegalArgumentException("The cruise true airspeed must be 40 to 700 knots.");
        }
        String rules = in.flightRules() == null || in.flightRules().isBlank() ? "I" : in.flightRules().strip().toUpperCase(Locale.ROOT);
        if (!rules.matches("[IVYZ]")) {
            throw new IllegalArgumentException("Flight rules are I, V, Y or Z.");
        }
        String type = in.flightType() == null || in.flightType().isBlank() ? "G" : in.flightType().strip().toUpperCase(Locale.ROOT);
        if (!type.matches("[SNGMX]")) {
            throw new IllegalArgumentException("The type of flight is S, N, G, M or X.");
        }
        String callsign = in.callsign() == null || in.callsign().isBlank() ? "ZZZZZ" : in.callsign().strip().toUpperCase(Locale.ROOT);
        if (!callsign.matches("[A-Z0-9]{2,7}")) {
            throw new IllegalArgumentException("The aircraft identification is 2 to 7 letters and digits, such as AIC101 or VTABC.");
        }
        double extra = in.extraFuel() == null ? 0 : in.extraFuel();
        if (!(extra >= 0 && extra <= aircraft.maxFuel())) {
            throw new IllegalArgumentException("Extra fuel must be 0 to the usable fuel of the aircraft.");
        }
        double contingency = in.contingencyPct() == null ? 5 : in.contingencyPct();
        if (!(contingency >= 0 && contingency <= 20)) {
            throw new IllegalArgumentException("Contingency fuel must be 0 to 20 % of the trip fuel.");
        }
        double corridor = in.corridorNm() == null ? 10 : in.corridorNm();
        if (!(corridor >= 1 && corridor <= 50)) {
            throw new IllegalArgumentException("The NOTAM corridor must be 1 to 50 NM each side.");
        }
        if (in.persons() != null && (in.persons() < 0 || in.persons() > 999)) {
            throw new IllegalArgumentException("Persons on board must be 0 to 999.");
        }
        String remarks = in.remarks() == null ? "" : in.remarks().strip().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (remarks.length() > 300 || !remarks.matches("[A-Z0-9 /.,+-]*")) {
            throw new IllegalArgumentException("Remarks are at most 300 letters, digits, spaces and / . , + -");
        }
        return new Checked(name, departure, destination, alternate, route, offBlock, aircraft, fl, tas, rules, type, callsign, extra,
                contingency, corridor, in.persons(), remarks, List.copyOf(stops), holds, String.join(", ", holds.entrySet().stream()
                .map(e -> e.getKey() + " " + Math.round(e.getValue())).toList()));
    }

    private static String routeText(String text, String what) {
        String route = text == null ? "" : text.strip().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (route.length() > 2000) {
            throw new IllegalArgumentException(what + " can be at most 2000 characters.");
        }
        if (!route.matches("[A-Z0-9 /.,+-]*")) {
            throw new IllegalArgumentException(what + " has characters a flight plan cannot carry.");
        }
        return route;
    }

    /** An aerodrome by its ICAO code, a navaid or waypoint, or a position. */
    NavData.Point place(String text, String what, boolean preferAerodrome) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Give the " + what + ": an aerodrome's ICAO code, a navaid, or a position such as 2830N07712E.");
        }
        String t = text.strip().toUpperCase(Locale.ROOT);
        if (t.length() > 40) {
            throw new IllegalArgumentException("The " + what + " is too long.");
        }
        NavData.Point position = NavData.position(t);
        if (position != null) {
            return position;
        }
        List<NavData.Point> found = nav.candidates(t);
        if (found.isEmpty() && t.matches("[A-Z0-9]{3}")) {
            // An IATA code.
            List<com.dpl.navnotam.parse.AerodromeDirectory.Aerodrome> byIata = nav.aerodromes().search(t, 1);
            if (!byIata.isEmpty() && t.equals(byIata.get(0).iata())) {
                return NavData.aerodrome(byIata.get(0));
            }
        }
        if (found.isEmpty()) {
            throw new IllegalArgumentException("The " + what + " \"" + (t.length() > 20 ? t.substring(0, 20) : t) + "\" is not a known aerodrome, navaid, waypoint or position.");
        }
        if (preferAerodrome) {
            for (NavData.Point p : found) {
                if (p.kind().equals("AERODROME")) {
                    return p;
                }
            }
        }
        return found.get(0);
    }

    // ---- Planning ----

    public Map<String, Object> plan(FlightInput input, String user) {
        return plan(check(input, user, false));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> plan(Checked f) {
        if (!f.stops().isEmpty()) {
            return journey(f);
        }
        Map<String, Object> plan = planSector(f);
        noteUnusedHolds(f, List.of(plan), (List<String>) plan.get("notes"));
        return plan;
    }

    /**
     * A flight with stops: each sector planned on its own (its own fuel, flight plan and NOTAMs), the next one leaving
     * after the time on the ground; then the whole journey put together for the chart, the nav log and the list of
     * NOTAMs. The alternate is for the last sector.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> journey(Checked f) {
        List<Map<String, Object>> sectors = new ArrayList<>();
        NavData.Point from = f.departure();
        Instant offBlock = f.offBlock();
        for (int k = 0; k <= f.stops().size(); k++) {
            boolean last = k == f.stops().size();
            NavData.Point to = last ? f.destination() : f.stops().get(k).place();
            String route = last ? f.route() : f.stops().get(k).route();
            Map<String, Object> sector = planSector(f.sector(from, to, last ? f.alternate() : null, route, offBlock));
            sector.put("sector", k + 1);
            if (!last) {
                int ground = f.stops().get(k).groundMinutes();
                sector.put("groundMinutesAfter", ground);
                offBlock = Instant.parse((String) sector.get("landing")).plus(Duration.ofMinutes(ground));
                from = to;
            }
            sectors.add(sector);
        }
        Map<String, Object> first = sectors.get(0);
        Map<String, Object> lastSector = sectors.get(sectors.size() - 1);
        Instant takeOff = Instant.parse((String) first.get("takeOff"));
        double distance = 0;
        long flightMinutes = 0;
        double windSum = 0;
        List<Map<String, Object>> log = new ArrayList<>();
        List<double[]> path = new ArrayList<>();
        Map<Long, Map<String, Object>> notams = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        List<String> fpls = new ArrayList<>();
        double burn = 0;
        double fuelUsed = 0;
        for (Map<String, Object> s : sectors) {
            int number = (int) s.get("sector");
            double offsetNm = distance;
            double offsetH = (Instant.parse((String) s.get("takeOff")).toEpochMilli() - takeOff.toEpochMilli()) / 3_600_000.0;
            double sectorNm = ((Number) s.get("distanceNm")).doubleValue();
            distance += sectorNm;
            flightMinutes += ((Number) s.get("flightMinutes")).longValue();
            windSum += sectorNm * ((Number) s.get("averageWindComponentKn")).doubleValue();
            Map<String, Object> fuel = (Map<String, Object>) s.get("fuel");
            burn += ((Number) fuel.get("trip")).doubleValue() + ((Number) fuel.get("taxi")).doubleValue();
            double usedBefore = fuelUsed;
            for (Map<String, Object> row : (List<Map<String, Object>>) s.get("navLog")) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                copy.put("sector", number);
                copy.put("cumulativeNm", round(((Number) row.get("cumulativeNm")).doubleValue() + offsetNm, 1));
                copy.put("fuelUsed", round(((Number) row.get("fuelUsed")).doubleValue() + usedBefore, 1));
                fuelUsed = ((Number) copy.get("fuelUsed")).doubleValue();
                log.add(copy);
            }
            Object ground = s.get("groundMinutesAfter");
            if (ground != null) {
                Map<String, Object> destination = (Map<String, Object>) s.get("destination");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sector", number);
                row.put("from", destination.get("ident"));
                row.put("to", destination.get("ident"));
                row.put("toName", destination.get("name"));
                row.put("toKind", "STOP");
                row.put("via", "GROUND");
                row.put("lat", destination.get("lat"));
                row.put("lon", destination.get("lon"));
                row.put("phase", "GROUND");
                row.put("altitudeFt", destination.get("elevationFt") == null ? 0 : Math.round(((Number) destination.get("elevationFt")).doubleValue()));
                row.put("distanceNm", 0.0);
                row.put("cumulativeNm", round(distance, 1));
                row.put("legMinutes", ((Number) ground).doubleValue());
                row.put("eta", Instant.parse((String) s.get("landing")).plus(Duration.ofMinutes(((Number) ground).longValue())).toString());
                row.put("legFuel", 0.0);
                row.put("fuelUsed", round(fuelUsed, 1));
                log.add(row);
            }
            for (double[] point : (List<double[]>) s.get("path")) {
                path.add(new double[] {point[0], point[1], point[2], round(point[3] + offsetNm, 1), round(point[4] + offsetH, 4)});
            }
            for (Map<String, Object> n : (List<Map<String, Object>>) s.get("notams")) {
                Map<String, Object> copy = new LinkedHashMap<>(n);
                copy.put("sector", number);
                if (copy.get("alongNm") != null) {
                    copy.put("alongNm", round(((Number) copy.get("alongNm")).doubleValue() + offsetNm, 1));
                }
                Map<String, Object> known = notams.get((Long) n.get("id"));
                // A warning met on several sectors is listed once: where it affects the flight, or else where first met.
                if (known == null || (!Boolean.TRUE.equals(known.get("affects")) && Boolean.TRUE.equals(copy.get("affects")))) {
                    notams.put((Long) n.get("id"), copy);
                }
            }
            for (String n : (List<String>) s.get("notes")) {
                notes.add("Sector " + number + ": " + n);
            }
            fpls.add((String) s.get("fpl"));
        }
        // Keep the journey's ground stops apart from the waypoints of each sector on the path for the chart.
        List<Map<String, Object>> notamList = new ArrayList<>(notams.values());
        notamList.sort((x, y) -> {
            int a = Boolean.compare((boolean) y.get("affects"), (boolean) x.get("affects"));
            if (a != 0) {
                return a;
            }
            return String.valueOf(x.get("eta")).compareTo(String.valueOf(y.get("eta")));
        });
        Map<String, Object> fuel = new LinkedHashMap<>((Map<String, Object>) first.get("fuel"));
        fuel.put("journeyBurn", round(burn, 1));
        Map<String, Object> weather = new LinkedHashMap<>((Map<String, Object>) first.get("weather"));
        Map<String, Object> lastWeather = (Map<String, Object>) lastSector.get("weather");
        weather.put("destination", lastWeather.get("destination"));
        weather.put("alternate", lastWeather.get("alternate"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("departure", first.get("departure"));
        out.put("destination", lastSector.get("destination"));
        out.put("alternate", lastSector.get("alternate"));
        out.put("aircraft", f.aircraft());
        out.put("cruiseFl", f.cruiseFl());
        out.put("topOfClimbNm", first.get("topOfClimbNm"));
        out.put("topOfDescentNm", lastSector.get("topOfDescentNm"));
        out.put("highestFt", sectors.stream().mapToLong(s -> ((Number) s.get("highestFt")).longValue()).max().orElse(0));
        out.put("distanceNm", round(distance, 1));
        out.put("directNm", round(FlightGeo.distanceNm(f.departure().lat(), f.departure().lon(), f.destination().lat(), f.destination().lon()), 1));
        out.put("offBlock", first.get("offBlock"));
        out.put("takeOff", first.get("takeOff"));
        out.put("landing", lastSector.get("landing"));
        out.put("flightMinutes", flightMinutes);
        out.put("journeyMinutes", Math.round((Instant.parse((String) lastSector.get("landing")).toEpochMilli()
                - Instant.parse((String) first.get("offBlock")).toEpochMilli()) / 60_000.0));
        out.put("alternateNm", lastSector.get("alternateNm"));
        out.put("alternateMinutes", lastSector.get("alternateMinutes"));
        out.put("averageWindComponentKn", distance == 0 ? 0 : Math.round(windSum / distance));
        out.put("navLog", log);
        out.put("fuel", fuel);
        out.put("path", path);
        out.put("weather", weather);
        out.put("notams", notamList);
        out.put("fpl", String.join("\n\n", fpls));
        out.put("magneticModel", first.get("magneticModel"));
        noteUnusedHolds(f, sectors, notes);
        out.put("notes", notes);
        out.put("sectors", sectors);
        return out;
    }

    private Map<String, Object> planSector(Checked f) {
        List<String> notes = new ArrayList<>();
        RouteParser.Result parsed = new RouteParser(nav).parse(f.route(), f.departure(), f.destination());
        notes.addAll(parsed.notes());
        AircraftProfiles.Profile ac = f.aircraft();

        // The points in order, with the distance flown to each.
        List<Node> points = new ArrayList<>();
        points.add(new Node(f.departure().ident(), f.departure().name(), f.departure().kind(), f.departure().lat(), f.departure().lon(), 0,
                null, f.departure().elevationFt()));
        double along = 0;
        for (RouteParser.Leg leg : parsed.legs()) {
            Node last = points.get(points.size() - 1);
            NavData.Point p = leg.point();
            double d = FlightGeo.distanceNm(last.lat(), last.lon(), p.lat(), p.lon());
            if (d < 0.01 && points.size() > 1) {
                continue;
            }
            along += d;
            points.add(new Node(p.ident(), p.name(), p.kind(), p.lat(), p.lon(), along, leg.via(), p.elevationFt()));
        }
        double total = along;
        if (total < 1) {
            throw new IllegalArgumentException("The departure and destination are the same place.");
        }

        // Vertical profile: straight climb to the top of climb, cruise, straight descent from the top of descent.
        double depElev = f.departure().elevationFt() == null ? 0 : f.departure().elevationFt();
        double destElev = f.destination().elevationFt() == null ? 0 : f.destination().elevationFt();
        double cruiseFt = f.cruiseFl() * 100.0;
        double climbNmPerFt = ac.climbTasKn() / 60.0 / ac.climbFpm();
        double descentNmPerFt = ac.descentTasKn() / 60.0 / ac.descentFpm();
        double climbNm = Math.max(0, cruiseFt - depElev) * climbNmPerFt;
        double descentNm = Math.max(0, cruiseFt - destElev) * descentNmPerFt;
        if (climbNm + descentNm > total) {
            double best = (total + depElev * climbNmPerFt + destElev * descentNmPerFt) / (climbNmPerFt + descentNmPerFt);
            notes.add(String.format(Locale.ROOT, "The flight is too short to reach FL%03d: the highest level reached is about %.0f ft.",
                    f.cruiseFl(), best));
            cruiseFt = Math.max(Math.max(depElev, destElev), best);
            climbNm = Math.max(0, cruiseFt - depElev) * climbNmPerFt;
            descentNm = Math.max(0, total - climbNm);
        }
        double toc = Math.min(total, climbNm);
        double tod = Math.max(toc, total - descentNm);
        final double topFt = cruiseFt;

        List<Node> nodes = withPseudoPoints(points, toc, tod, total);

        // Flying it, a piece at a time.
        Instant takeOff = f.offBlock().plus(Duration.ofMinutes((long) TAXI_OUT_MIN));
        List<Chunk> chunks = new ArrayList<>();
        java.util.Set<String> heldAt = new java.util.HashSet<>();
        boolean windMissing = false;
        boolean windFound = false;
        boolean strongCrosswind = false;
        double hours = 0;
        for (int i = 1; i < nodes.size(); i++) {
            Node a = nodes.get(i - 1);
            Node b = nodes.get(i);
            double length = b.along() - a.along();
            if (length <= 0) {
                continue;
            }
            int pieces = Math.max(1, (int) Math.ceil(length / CHUNK_NM));
            for (int k = 0; k < pieces; k++) {
                double f0 = (double) k / pieces;
                double f1 = (double) (k + 1) / pieces;
                double[] p0 = FlightGeo.intermediate(a.lat(), a.lon(), b.lat(), b.lon(), f0);
                double[] p1 = FlightGeo.intermediate(a.lat(), a.lon(), b.lat(), b.lon(), f1);
                double[] mid = FlightGeo.intermediate(a.lat(), a.lon(), b.lat(), b.lon(), (f0 + f1) / 2);
                double s0 = a.along() + length * f0;
                double s1 = a.along() + length * f1;
                double midNm = (s0 + s1) / 2;
                String phase = midNm < toc ? "CLIMB" : midNm > tod ? "DESCENT" : "CRUISE";
                double alt = altitudeAt(midNm, toc, tod, total, depElev, destElev, topFt);
                double tas = phase.equals("CLIMB") ? ac.climbTasKn() : phase.equals("DESCENT") ? ac.descentTasKn() : f.cruiseTas();
                double flow = phase.equals("CLIMB") ? ac.climbFuelH() : phase.equals("DESCENT") ? ac.descentFuelH() : ac.cruiseFuelH();
                if (phase.equals("CRUISE") && f.cruiseTas() != ac.cruiseTasKn()) {
                    // Fuel flow with the cube of the speed, as an estimate for a speed other than the book one.
                    flow = flow * Math.pow(f.cruiseTas() / ac.cruiseTasKn(), 3);
                }
                double tc = FlightGeo.course(p0[0], p0[1], p1[0], p1[1]);
                Instant at = takeOff.plusSeconds(Math.round(hours * 3600));
                WeatherService.Aloft wind = weather.aloft(mid[0], mid[1], at, alt);
                double windFrom = 0;
                double windKn = 0;
                Double temp = null;
                Double isa = null;
                if (wind != null) {
                    windFound = true;
                    windFrom = wind.directionFrom();
                    windKn = wind.speedKn();
                    temp = Double.isNaN(wind.temperatureC()) ? null : wind.temperatureC();
                    isa = Double.isNaN(wind.isaDeviation()) ? null : wind.isaDeviation();
                } else {
                    windMissing = true;
                }
                double rel = Math.toRadians(windFrom - tc);
                double cross = windKn * Math.sin(rel);
                double ratio = cross / tas;
                if (Math.abs(ratio) > 0.9) {
                    strongCrosswind = true;
                    ratio = Math.signum(ratio) * 0.9;
                }
                double wca = Math.asin(ratio);
                double gs = Math.max(20, tas * Math.cos(wca) - windKn * Math.cos(rel));
                double h = (s1 - s0) / gs;
                double var = wmm.declination(mid[0], mid[1], alt, at);
                chunks.add(new Chunk(s0, s1, hours, hours + h, mid[0], mid[1], alt, phase, tc, tas, windFrom, windKn, temp, isa,
                        Math.toDegrees(wca), gs, flow * h, var));
                hours += h;
            }
            // Holding at this fix: time and fuel at the holding fuel flow, at the level the flight is at there.
            Double holdMinutes = "PSEUDO".equals(b.kind()) ? null : f.holds().get(b.ident());
            if (holdMinutes != null && !heldAt.contains(b.ident())) {
                heldAt.add(b.ident());
                double h = holdMinutes / 60.0;
                double alt = altitudeAt(b.along(), toc, tod, total, depElev, destElev, topFt);
                double holdTas = Math.min(f.cruiseTas(), ac.descentTasKn());
                chunks.add(new Chunk(b.along(), b.along(), hours, hours + h, b.lat(), b.lon(), alt, "HOLD", 0, holdTas, 0, 0, null, null,
                        0, 0, ac.cruiseFuelH() * HOLD_FLOW_SHARE * h, Double.NaN));
                hours += h;
            }
        }

        if (!windFound) {
            notes.add("No upper-air forecast covers this flight (Layers > Weather, upper levels): headings and times are for still air.");
        } else if (windMissing) {
            notes.add("Upper winds are missing for part of the flight; that part is planned in still air.");
        }
        if (strongCrosswind) {
            notes.add("The wind is very strong across the track on part of the route; the drift there is capped at 64 degrees.");
        }
        if (!wmm.available()) {
            notes.add("No magnetic model is installed: magnetic courses are not given.");
        } else if (!wmm.valid(f.offBlock())) {
            notes.add("The magnetic model " + wmm.model() + " is outside its five years for this date; magnetic courses may be off by a degree or more.");
        }

        // The nav log: one row for each segment between the points.
        List<Map<String, Object>> log = new ArrayList<>();
        double fuelSoFar = 0;
        for (int i = 1; i < nodes.size(); i++) {
            Node a = nodes.get(i - 1);
            Node b = nodes.get(i);
            List<Chunk> in = new ArrayList<>();
            Chunk hold = null;
            for (Chunk c : chunks) {
                if (c.phase().equals("HOLD")) {
                    if (Math.abs(c.startNm() - b.along()) < 1e-6 && hold == null && !"PSEUDO".equals(b.kind())) {
                        hold = c;
                    }
                    continue;
                }
                if (c.startNm() >= a.along() - 1e-6 && c.endNm() <= b.along() + 1e-6) {
                    in.add(c);
                }
            }
            if (in.isEmpty()) {
                continue;
            }
            double dist = b.along() - a.along();
            double legH = in.get(in.size() - 1).endH() - in.get(0).startH();
            double legFuel = in.stream().mapToDouble(Chunk::fuel).sum();
            fuelSoFar += legFuel;
            // Mean wind as a vector, weighted by distance.
            double wx = 0;
            double wy = 0;
            double wca = 0;
            double tempSum = 0;
            int tempCount = 0;
            for (Chunk c : in) {
                double w = c.endNm() - c.startNm();
                wx += w * c.windKn() * Math.sin(Math.toRadians(c.windFrom()));
                wy += w * c.windKn() * Math.cos(Math.toRadians(c.windFrom()));
                wca += w * c.wca();
                if (c.tempC() != null) {
                    tempSum += c.tempC();
                    tempCount++;
                }
            }
            wx /= dist;
            wy /= dist;
            wca /= dist;
            Chunk first = in.get(0);
            Chunk middle = in.get(in.size() / 2);
            double tc = FlightGeo.course(a.lat(), a.lon(), b.lat(), b.lon());
            double var = middle.var();
            double th = FlightGeo.norm360(tc + wca);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("from", a.ident());
            row.put("to", b.ident());
            row.put("toName", b.name());
            row.put("toKind", b.kind());
            row.put("via", b.via() == null ? "DCT" : b.via());
            row.put("lat", round(b.lat(), 5));
            row.put("lon", round(FlightGeo.normalized(b.lon()), 5));
            row.put("phase", phaseOf(in));
            row.put("altitudeFt", Math.round(altitudeAt(b.along(), toc, tod, total, depElev, destElev, topFt) / 10.0) * 10);
            row.put("trueCourse", Math.round(tc) % 360);
            row.put("variation", Double.isNaN(var) ? null : round(var, 1));
            row.put("magneticCourse", Double.isNaN(var) ? null : Math.round(FlightGeo.norm360(tc - var)) % 360);
            row.put("windFrom", Math.round(FlightGeo.norm360(Math.toDegrees(Math.atan2(wx, wy)))) % 360);
            row.put("windKn", Math.round(Math.hypot(wx, wy)));
            row.put("temperatureC", tempCount == 0 ? null : Math.round(tempSum / tempCount));
            row.put("isaDeviation", first.isaDev() == null ? null : Math.round(first.isaDev()));
            row.put("tasKn", Math.round(in.stream().mapToDouble(c -> c.tas() * (c.endNm() - c.startNm())).sum() / dist));
            row.put("windCorrection", Math.round(wca));
            row.put("trueHeading", Math.round(th) % 360);
            row.put("magneticHeading", Double.isNaN(var) ? null : Math.round(FlightGeo.norm360(th - var)) % 360);
            row.put("groundSpeedKn", Math.round(dist / legH));
            row.put("distanceNm", round(dist, 1));
            row.put("cumulativeNm", round(b.along(), 1));
            row.put("legMinutes", round(legH * 60, 1));
            row.put("eta", takeOff.plusSeconds(Math.round((first.startH() + legH) * 3600)).toString());
            row.put("legFuel", round(legFuel, 1));
            row.put("fuelUsed", round(fuelSoFar, 1));
            log.add(row);
            if (hold != null) {
                fuelSoFar += hold.fuel();
                Map<String, Object> held = new LinkedHashMap<>();
                held.put("from", b.ident());
                held.put("to", b.ident());
                held.put("toName", "Holding at " + b.ident());
                held.put("toKind", "HOLD");
                held.put("via", "HOLD");
                held.put("lat", round(b.lat(), 5));
                held.put("lon", round(FlightGeo.normalized(b.lon()), 5));
                held.put("phase", "HOLD");
                held.put("altitudeFt", Math.round(hold.altFt() / 10.0) * 10);
                held.put("tasKn", Math.round(hold.tas()));
                held.put("distanceNm", 0.0);
                held.put("cumulativeNm", round(b.along(), 1));
                held.put("legMinutes", round((hold.endH() - hold.startH()) * 60, 1));
                held.put("eta", takeOff.plusSeconds(Math.round(hold.endH() * 3600)).toString());
                held.put("legFuel", round(hold.fuel(), 1));
                held.put("fuelUsed", round(fuelSoFar, 1));
                log.add(held);
            }
        }

        // Fuel (ICAO Annex 6 / Doc 9976 headings).
        double trip = chunks.stream().mapToDouble(Chunk::fuel).sum();
        double holdFlow = ac.cruiseFuelH() * HOLD_FLOW_SHARE;
        double contingency = Math.max(trip * f.contingencyPct() / 100.0, holdFlow * 5 / 60.0);
        double alternateNm = 0;
        double alternateFuel = 0;
        double alternateH = 0;
        if (f.alternate() != null) {
            alternateNm = FlightGeo.distanceNm(f.destination().lat(), f.destination().lon(), f.alternate().lat(), f.alternate().lon());
            alternateH = 0.15 + alternateNm / (0.9 * ac.cruiseTasKn());
            alternateFuel = alternateH * ac.cruiseFuelH() * 1.05;
        }
        double finalReserve = holdFlow * ac.reserveMin() / 60.0;
        double minimum = ac.taxiFuel() + trip + contingency + alternateFuel + finalReserve;
        double block = minimum + f.extraFuel();
        double enduranceH = (block - ac.taxiFuel()) / ac.cruiseFuelH();
        Map<String, Object> fuel = new LinkedHashMap<>();
        fuel.put("unit", ac.fuelUnit());
        fuel.put("taxi", round(ac.taxiFuel(), 1));
        fuel.put("trip", round(trip, 1));
        fuel.put("contingency", round(contingency, 1));
        fuel.put("contingencyPct", f.contingencyPct());
        fuel.put("alternate", round(alternateFuel, 1));
        fuel.put("finalReserve", round(finalReserve, 1));
        fuel.put("finalReserveMinutes", ac.reserveMin());
        fuel.put("minimumRequired", round(minimum, 1));
        fuel.put("extra", round(f.extraFuel(), 1));
        fuel.put("block", round(block, 1));
        fuel.put("usable", ac.maxFuel());
        fuel.put("enduranceMinutes", Math.round(enduranceH * 60));
        fuel.put("landing", round(block - ac.taxiFuel() - trip, 1));
        if (block > ac.maxFuel()) {
            notes.add(String.format(Locale.ROOT, "The fuel needed (%.0f %s) is more than the aircraft holds (%.0f %s): plan a fuel stop.",
                    block, ac.fuelUnit(), ac.maxFuel(), ac.fuelUnit()));
        }

        // The path for the chart and the times along it.
        List<double[]> path = new ArrayList<>();
        double previousLon = f.departure().lon();
        for (int i = 1; i < nodes.size(); i++) {
            Node a = nodes.get(i - 1);
            Node b = nodes.get(i);
            List<double[]> arc = FlightGeo.greatCircle(a.lat(), a.lon(), b.lat(), b.lon(), 25);
            for (int j = i == 1 ? 0 : 1; j < arc.size(); j++) {
                double[] p = arc.get(j);
                double lon = FlightGeo.unwrap(p[1], previousLon);
                previousLon = lon;
                double s = a.along() + FlightGeo.distanceNm(a.lat(), a.lon(), p[0], p[1]);
                double alt = altitudeAt(s, toc, tod, total, depElev, destElev, topFt);
                path.add(new double[] {round(p[0], 5), round(lon, 5), Math.round(alt), round(s, 1), round(hoursAt(chunks, s), 4)});
            }
            for (Chunk c : chunks) {
                if (c.phase().equals("HOLD") && Math.abs(c.startNm() - b.along()) < 1e-6 && !"PSEUDO".equals(b.kind())) {
                    double[] here = path.get(path.size() - 1);
                    path.add(new double[] {here[0], here[1], here[2], here[3], round(c.endH(), 4)});
                    break;
                }
            }
        }
        double flightH = hours;
        Instant landing = takeOff.plusSeconds(Math.round(flightH * 3600));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("departure", point(f.departure()));
        out.put("destination", point(f.destination()));
        out.put("alternate", f.alternate() == null ? null : point(f.alternate()));
        out.put("aircraft", ac);
        out.put("cruiseFl", f.cruiseFl());
        out.put("topOfClimbNm", round(toc, 1));
        out.put("topOfDescentNm", round(tod, 1));
        out.put("highestFt", Math.round(topFt));
        out.put("distanceNm", round(total, 1));
        out.put("directNm", round(FlightGeo.distanceNm(f.departure().lat(), f.departure().lon(), f.destination().lat(), f.destination().lon()), 1));
        out.put("offBlock", f.offBlock().toString());
        out.put("takeOff", takeOff.toString());
        out.put("landing", landing.toString());
        out.put("flightMinutes", Math.round(flightH * 60));
        out.put("alternateNm", round(alternateNm, 1));
        out.put("alternateMinutes", Math.round(alternateH * 60));
        out.put("averageWindComponentKn", averageWindComponent(chunks));
        out.put("navLog", log);
        out.put("fuel", fuel);
        out.put("path", path);
        out.put("weather", weatherSummary(f, takeOff, landing));
        out.put("notams", notams(f, path, takeOff, landing, alternateH));
        out.put("fpl", fplMessage(f, flightH, enduranceH));
        out.put("magneticModel", wmm.available() ? wmm.model() : null);
        out.put("notes", notes);
        out.put("heldAt", List.copyOf(heldAt));
        return out;
    }

    /** A note for each hold asked for at a fix the flight does not pass. */
    @SuppressWarnings("unchecked")
    private static void noteUnusedHolds(Checked f, List<Map<String, Object>> plans, List<String> notes) {
        java.util.Set<String> used = new java.util.HashSet<>();
        for (Map<String, Object> plan : plans) {
            used.addAll((List<String>) plan.get("heldAt"));
        }
        for (String fix : f.holds().keySet()) {
            if (!used.contains(fix)) {
                notes.add("Holding at " + fix + " is not counted: " + fix + " is not on the route of this flight.");
            }
        }
    }

    private static String phaseOf(List<Chunk> in) {
        Set<String> phases = new LinkedHashSet<>();
        for (Chunk c : in) {
            phases.add(c.phase());
        }
        return String.join("/", phases);
    }

    /** The original points with TOC and TOD put in where they fall. */
    private static List<Node> withPseudoPoints(List<Node> points, double toc, double tod, double total) {
        List<Node> out = new ArrayList<>();
        out.add(points.get(0));
        double[] marks = {toc, tod};
        String[] names = {"TOC", "TOD"};
        boolean[] placed = {toc <= 0.5 || toc >= total - 0.5, tod >= total - 0.5 || tod <= 0.5 || Math.abs(tod - toc) < 0.5};
        for (int i = 1; i < points.size(); i++) {
            Node a = points.get(i - 1);
            Node b = points.get(i);
            for (int m = 0; m < 2; m++) {
                if (!placed[m] && marks[m] > a.along() + 0.5 && marks[m] < b.along() - 0.5) {
                    double fr = (marks[m] - a.along()) / (b.along() - a.along());
                    double[] p = FlightGeo.intermediate(a.lat(), a.lon(), b.lat(), b.lon(), fr);
                    out.add(new Node(names[m], m == 0 ? "Top of climb" : "Top of descent", "PSEUDO", p[0], p[1], marks[m], b.via(), null));
                    placed[m] = true;
                }
            }
            out.add(b);
        }
        return out;
    }

    static double altitudeAt(double s, double toc, double tod, double total, double depElev, double destElev, double top) {
        if (s <= toc) {
            return toc <= 0 ? top : depElev + (top - depElev) * (s / toc);
        }
        if (s >= tod) {
            double span = total - tod;
            return span <= 0 ? top : top - (top - destElev) * ((s - tod) / span);
        }
        return top;
    }

    private static double hoursAt(List<Chunk> chunks, double s) {
        for (Chunk c : chunks) {
            if (s <= c.endNm() + 1e-9) {
                double span = c.endNm() - c.startNm();
                double t = span <= 0 ? 0 : Math.max(0, Math.min(1, (s - c.startNm()) / span));
                return c.startH() + (c.endH() - c.startH()) * t;
            }
        }
        return chunks.isEmpty() ? 0 : chunks.get(chunks.size() - 1).endH();
    }

    private static long averageWindComponent(List<Chunk> chunks) {
        double sum = 0;
        double dist = 0;
        for (Chunk c : chunks) {
            double d = c.endNm() - c.startNm();
            sum += d * (c.gs() - c.tas());
            dist += d;
        }
        return dist == 0 ? 0 : Math.round(sum / dist);
    }

    private static Map<String, Object> point(NavData.Point p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ident", p.ident());
        m.put("name", p.name());
        m.put("kind", p.kind());
        m.put("lat", p.lat());
        m.put("lon", p.lon());
        m.put("elevationFt", p.elevationFt());
        return m;
    }

    // ---- Weather at the ends ----

    private Map<String, Object> weatherSummary(Checked f, Instant takeOff, Instant landing) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upperWinds", weather.hasUpperWinds());
        out.put("departure", surface(f.departure(), takeOff));
        out.put("destination", surface(f.destination(), landing));
        if (f.alternate() != null) {
            out.put("alternate", surface(f.alternate(), landing.plus(Duration.ofMinutes(30))));
        }
        return out;
    }

    private Map<String, Object> surface(NavData.Point p, Instant at) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", at.toString());
        WeatherService.Sample wind = weather.sample("wind10m", at, p.lat(), p.lon());
        WeatherService.Sample gust = weather.sample("gust", at, p.lat(), p.lon());
        WeatherService.Sample temp = weather.sample("t2m", at, p.lat(), p.lon());
        WeatherService.Sample mslp = weather.sample("mslp", at, p.lat(), p.lon());
        m.put("windFrom", wind == null ? null : wind.directionFrom());
        m.put("windKn", wind == null ? null : wind.value());
        m.put("gustKn", gust == null ? null : gust.value());
        m.put("temperatureC", temp == null ? null : temp.value());
        m.put("pressureHpa", mslp == null ? null : mslp.value());
        return m;
    }

    // ---- NOTAMs and warnings ----

    private List<Map<String, Object>> notams(Checked f, List<double[]> path, Instant takeOff, Instant landing, double alternateH) {
        StringJoiner line = new StringJoiner(", ", "LINESTRING(", ")");
        int step = Math.max(1, path.size() / 1500);
        for (int i = 0; i < path.size(); i += step) {
            line.add(String.format(Locale.ROOT, "%.5f %.5f", FlightGeo.normalized(path.get(i)[1]), path.get(i)[0]));
        }
        double[] last = path.get(path.size() - 1);
        line.add(String.format(Locale.ROOT, "%.5f %.5f", FlightGeo.normalized(last[1]), last[0]));
        double maxLat = path.stream().mapToDouble(p -> Math.abs(p[0])).max().orElse(0);
        double pad = f.corridorNm() / 60.0 / Math.max(0.05, Math.cos(Math.toRadians(Math.min(85, maxLat + 1)))) + 0.01;
        Instant from = takeOff.minus(Duration.ofHours(1));
        Instant to = landing.plus(Duration.ofMinutes(Math.round(alternateH * 60) + 60)).plus(Duration.ofMinutes(Math.round(SOON_HOURS * 60)));
        List<String> aerodromes = new ArrayList<>();
        for (NavData.Point p : new NavData.Point[] {f.departure(), f.destination(), f.alternate()}) {
            if (p != null && p.kind().equals("AERODROME")) {
                aerodromes.add(p.ident());
            }
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("wkt", line.toString())
                .addValue("pad", pad)
                .addValue("metres", f.corridorNm() * 1852.0)
                .addValue("from", from.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("to", to.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("ads", aerodromes.isEmpty() ? List.of("----") : aerodromes)
                .addValue("limit", MAX_NOTAMS);
        List<Map<String, Object>> rows = jdbc.query("""
                WITH r AS (SELECT ST_GeomFromText(:wkt, 4326) AS g),
                near AS (
                    SELECT a.warning_id, ST_Distance(a.geom::geography, r.g::geography) AS metres, ST_ClosestPoint(r.g, a.geom) AS closest
                    FROM warning_area a, r
                    WHERE a.geom && ST_Expand(r.g, :pad) AND ST_DWithin(a.geom::geography, r.g::geography, :metres)
                ),
                best AS (SELECT DISTINCT ON (warning_id) warning_id, metres, closest FROM near ORDER BY warning_id, metres),
                hits AS (
                    SELECT warning_id, metres, closest FROM best
                    UNION ALL
                    SELECT w.id, NULL, NULL FROM warning w
                    WHERE w.location_icao IN (:ads) AND NOT EXISTS (SELECT 1 FROM best b WHERE b.warning_id = w.id)
                )
                SELECT w.id, w.identifier, w.warning_type, w.severity, w.severity_rank, w.category, w.subject, w.q_code,
                       w.location_icao, w.fir, w.lower_limit, w.upper_limit, w.valid_from, w.valid_to, w.permanent, w.schedule,
                       left(w.body, 300) AS snippet, """ + WarningFilter.STATUS_SQL + """
                        AS status, h.metres, ST_Y(h.closest) AS lat, ST_X(h.closest) AS lon
                FROM hits h JOIN warning w ON w.id = h.warning_id
                WHERE w.cancelled_by IS NULL
                  AND (w.permanent OR w.valid_to IS NULL OR w.valid_to >= :from)
                  AND (w.valid_from IS NULL OR w.valid_from <= :to)
                ORDER BY w.severity_rank DESC
                LIMIT :limit
                """, params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("identifier", rs.getString("identifier"));
            row.put("type", rs.getString("warning_type"));
            row.put("severity", rs.getString("severity"));
            row.put("category", rs.getString("category"));
            row.put("subject", rs.getString("subject"));
            row.put("qCode", rs.getString("q_code"));
            row.put("location", rs.getString("location_icao"));
            row.put("fir", rs.getString("fir"));
            row.put("lowerLimit", rs.getString("lower_limit"));
            row.put("upperLimit", rs.getString("upper_limit"));
            row.put("validFrom", instant(rs.getTimestamp("valid_from")));
            row.put("validTo", instant(rs.getTimestamp("valid_to")));
            row.put("permanent", rs.getBoolean("permanent"));
            row.put("schedule", rs.getString("schedule"));
            row.put("status", rs.getString("status"));
            row.put("snippet", rs.getString("snippet"));
            Object metres = rs.getObject("metres");
            row.put("distanceNm", metres == null ? null : round(((Number) metres).doubleValue() / 1852.0, 1));
            row.put("lat", metres == null ? null : rs.getDouble("lat"));
            row.put("lon", metres == null ? null : rs.getDouble("lon"));
            return row;
        });

        for (Map<String, Object> row : rows) {
            Instant validFrom = row.get("validFrom") == null ? null : Instant.parse((String) row.get("validFrom"));
            Instant validTo = row.get("validTo") == null ? null : Instant.parse((String) row.get("validTo"));
            boolean permanent = Boolean.TRUE.equals(row.get("permanent"));
            Instant when;
            Instant leaves = null;
            Double altitude = null;
            String reason;
            if (row.get("distanceNm") != null) {
                double lat = (double) row.get("lat");
                double lon = (double) row.get("lon");
                int nearestIndex = 0;
                double best = Double.MAX_VALUE;
                for (int i = 0; i < path.size(); i++) {
                    double[] p = path.get(i);
                    double d = FlightGeo.distanceNm(lat, lon, p[0], p[1]);
                    if (d < best) {
                        best = d;
                        nearestIndex = i;
                    }
                }
                double[] nearest = path.get(nearestIndex);
                when = takeOff.plusSeconds(Math.round(nearest[4] * 3600));
                // Holding there keeps the flight there until the hold ends.
                for (int i = nearestIndex + 1; i < path.size() && Math.abs(path.get(i)[3] - nearest[3]) < 1e-6; i++) {
                    leaves = takeOff.plusSeconds(Math.round(path.get(i)[4] * 3600));
                }
                altitude = nearest[2];
                row.put("alongNm", nearest[3]);
                row.put("altitudeFt", Math.round(nearest[2]));
                reason = "ROUTE";
            } else {
                String at = (String) row.get("location");
                if (at != null && at.equals(f.departure().ident())) {
                    when = takeOff;
                    reason = "DEPARTURE";
                } else if (at != null && at.equals(f.destination().ident())) {
                    when = landing;
                    reason = "DESTINATION";
                } else {
                    when = landing.plusSeconds(Math.round(alternateH * 3600));
                    reason = "ALTERNATE";
                }
            }
            long margin = 30 * 60;
            Instant until = leaves == null ? when : leaves;
            boolean inForce = (validFrom == null || !validFrom.isAfter(until.plusSeconds(margin)))
                    && (permanent || validTo == null || !validTo.isBefore(when.minusSeconds(margin)));
            Double startsIn = com.dpl.navnotam.route.RouteService.startsAfterPass(inForce, validFrom, until);
            if (startsIn != null) {
                row.put("startsInHours", startsIn);
            }
            Boolean atLevel = null;
            if (altitude != null) {
                AltitudeLimit lower = AltitudeLimit.parse((String) row.get("lowerLimit"));
                AltitudeLimit upper = AltitudeLimit.parse((String) row.get("upperLimit"));
                if (lower != null || upper != null) {
                    double lo = lower == null ? 0 : lower.feet();
                    double hi = upper == null ? AltitudeLimit.UNLIMITED : upper.feet();
                    atLevel = altitude >= lo - 500 && altitude <= hi + 500;
                }
            }
            row.put("reason", reason);
            row.put("eta", when.toString());
            row.put("inForceAtPass", inForce);
            row.put("atLevel", atLevel);
            row.put("affects", inForce && !Boolean.FALSE.equals(atLevel));
        }
        rows.sort((x, y) -> {
            int a = Boolean.compare((boolean) y.get("affects"), (boolean) x.get("affects"));
            if (a != 0) {
                return a;
            }
            Object ax = x.get("alongNm");
            Object ay = y.get("alongNm");
            double dx = ax == null ? ("DEPARTURE".equals(x.get("reason")) ? -1 : 1e9) : (double) ax;
            double dy = ay == null ? ("DEPARTURE".equals(y.get("reason")) ? -1 : 1e9) : (double) ay;
            return Double.compare(dx, dy);
        });
        return rows;
    }

    // ---- The ICAO flight plan message (PANS-ATM, Doc 4444 Appendix 2) ----

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HHmm").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DOF = DateTimeFormatter.ofPattern("yyMMdd").withZone(ZoneOffset.UTC);

    String fplMessage(Checked f, double flightH, double enduranceH) {
        AircraftProfiles.Profile ac = f.aircraft();
        String dep = icaoOrZzzz(f.departure());
        String dest = icaoOrZzzz(f.destination());
        String alt = f.alternate() == null ? null : icaoOrZzzz(f.alternate());
        String speed = String.format(Locale.ROOT, "N%04d", Math.round(f.cruiseTas()));
        String level = f.rules().equals("V") ? "VFR" : String.format(Locale.ROOT, "F%03d", f.cruiseFl());
        String route = routeItem(f);
        StringJoiner item18 = new StringJoiner(" ");
        if (dep.equals("ZZZZ")) {
            item18.add("DEP/" + other(f.departure()));
        }
        if (dest.equals("ZZZZ")) {
            item18.add("DEST/" + other(f.destination()));
        }
        if (alt != null && alt.equals("ZZZZ")) {
            item18.add("ALTN/" + other(f.alternate()));
        }
        item18.add("DOF/" + DOF.format(f.offBlock()));
        if (!f.remarks().isEmpty()) {
            item18.add("RMK/" + f.remarks());
        }
        StringBuilder m = new StringBuilder();
        m.append("(FPL-").append(f.callsign()).append('-').append(f.rules()).append(f.type()).append('\n');
        m.append("-1").append(ac.typeDesignator()).append('/').append(ac.wake()).append('-').append(ac.equipment()).append('/')
                .append(ac.surveillance().isEmpty() ? "N" : ac.surveillance()).append('\n');
        m.append('-').append(dep).append(HHMM.format(f.offBlock())).append('\n');
        m.append('-').append(speed).append(level).append(' ').append(route).append('\n');
        m.append('-').append(dest).append(hhmm(flightH));
        if (alt != null) {
            m.append(' ').append(alt);
        }
        m.append('\n');
        m.append('-').append(item18).append(')');
        StringBuilder supplementary = new StringBuilder("E/").append(hhmm(enduranceH));
        if (f.persons() != null) {
            supplementary.append(" P/").append(String.format(Locale.ROOT, "%03d", f.persons()));
        }
        return m + "\n\nSupplementary (item 19, not sent): " + supplementary;
    }

    private static String routeItem(Checked f) {
        String r = f.route();
        if (r.isEmpty()) {
            return "DCT";
        }
        List<String> tokens = new ArrayList<>(List.of(r.split(" ")));
        if (!tokens.isEmpty() && tokens.get(0).equals(f.departure().ident())) {
            tokens.remove(0);
        }
        if (!tokens.isEmpty() && tokens.get(tokens.size() - 1).equals(f.destination().ident())) {
            tokens.remove(tokens.size() - 1);
        }
        if (tokens.isEmpty()) {
            return "DCT";
        }
        // Points written as decimal degrees go into the ICAO form.
        List<String> out = new ArrayList<>();
        for (String t : tokens) {
            NavData.Point p = t.matches(".*[.,].*") ? NavData.position(t) : null;
            out.add(p != null ? p.ident() : t);
        }
        return String.join(" ", out);
    }

    private static String icaoOrZzzz(NavData.Point p) {
        return p.kind().equals("AERODROME") && p.ident().matches("[A-Z]{4}") ? p.ident() : "ZZZZ";
    }

    private static String other(NavData.Point p) {
        String name = p.name() == null ? "" : p.name().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9 ]", "").strip();
        if (name.length() > 30) {
            name = name.substring(0, 30).strip();
        }
        return (name.isEmpty() ? "" : name + " ") + NavData.icaoPosition(p.lat(), p.lon());
    }

    private static String hhmm(double hours) {
        long minutes = Math.round(hours * 60);
        return String.format(Locale.ROOT, "%02d%02d", Math.min(99, minutes / 60), minutes % 60);
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    private static String instant(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
