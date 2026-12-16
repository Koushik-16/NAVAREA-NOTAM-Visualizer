package com.dpl.navnotam.flight;

import com.dpl.navnotam.security.AuditLog;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Flight planning for everyone signed in: places, quick legs, aircraft profiles, plans, saved and flown flights. */
@RestController
public class FlightController {

    static final long MAX_TRACK_BYTES = 30L * 1024 * 1024;

    private final NavData nav;
    private final FlightPlanner planner;
    private final FlightService flights;
    private final AircraftProfiles profiles;
    private final Wmm wmm;
    private final AuditLog audit;
    private final com.dpl.navnotam.parse.AerodromeDirectory aerodromes;
    static final int MAX_AERODROMES_SHOWN = 1500;
    static final int MAX_AIRWAYS_SHOWN = 4000;

    public FlightController(NavData nav, FlightPlanner planner, FlightService flights, AircraftProfiles profiles, Wmm wmm, AuditLog audit,
                            com.dpl.navnotam.parse.AerodromeDirectory aerodromes) {
        this.aerodromes = aerodromes;
        this.nav = nav;
        this.planner = planner;
        this.flights = flights;
        this.profiles = profiles;
        this.wmm = wmm;
        this.audit = audit;
    }

    // ---- Places and legs ----

    /** Aerodromes in the view, for the aerodromes layer: large and medium only unless small is asked for. */
    @GetMapping("/api/aerodromes/map")
    public List<com.dpl.navnotam.parse.AerodromeDirectory.Aerodrome> aerodromesIn(@RequestParam double west, @RequestParam double south,
                                                                                @RequestParam double east, @RequestParam double north,
                                                                                @RequestParam(defaultValue = "false") boolean small) {
        com.dpl.navnotam.lanes.LanesController.checkBox(west, south, east, north);
        return aerodromes.within(west, south, east, north, small, MAX_AERODROMES_SHOWN);
    }

    /** Airway segments in the view, from the imported navigation data. */
    @GetMapping("/api/airways/map")
    public List<NavData.Segment> airwaysIn(@RequestParam double west, @RequestParam double south, @RequestParam double east,
                                           @RequestParam double north) {
        com.dpl.navnotam.lanes.LanesController.checkBox(west, south, east, north);
        return nav.airwaysIn(west, south, east, north, MAX_AIRWAYS_SHOWN);
    }

    @GetMapping("/api/nav/search")
    public List<NavData.Point> search(@RequestParam(defaultValue = "") String q) {
        if (q.length() > 40) {
            throw new IllegalArgumentException("The search is too long.");
        }
        return nav.search(q, 25);
    }

    /**
     * The shortest way between two places (aerodromes, navaids, waypoints or positions): great-circle distance,
     * initial and final true course, magnetic course, the rhumb line for comparison, the time at a speed, and the
     * curved path for the chart.
     */
    @GetMapping("/api/nav/leg")
    public Map<String, Object> leg(@RequestParam String from, @RequestParam String to, @RequestParam(required = false) Double speedKn) {
        NavData.Point a = planner.place(from, "start", true);
        NavData.Point b = planner.place(to, "end", true);
        if (speedKn != null && !(speedKn > 0 && speedKn <= 2000)) {
            throw new IllegalArgumentException("The speed must be more than 0 and at most 2000 knots.");
        }
        double distance = FlightGeo.distanceNm(a.lat(), a.lon(), b.lat(), b.lon());
        double initial = FlightGeo.course(a.lat(), a.lon(), b.lat(), b.lon());
        double fin = FlightGeo.norm360(FlightGeo.course(b.lat(), b.lon(), a.lat(), a.lon()) + 180);
        java.time.Instant now = java.time.Instant.now();
        double varStart = wmm.declination(a.lat(), a.lon(), 0, now);
        double varEnd = wmm.declination(b.lat(), b.lon(), 0, now);
        // Rhumb line (constant course).
        double p1 = Math.toRadians(a.lat());
        double p2 = Math.toRadians(b.lat());
        double dl = Math.toRadians(FlightGeo.unwrap(b.lon(), a.lon()) - a.lon());
        double dpsi = Math.log(Math.tan(Math.PI / 4 + p2 / 2) / Math.tan(Math.PI / 4 + p1 / 2));
        double q = Math.abs(dpsi) > 1e-12 ? (p2 - p1) / dpsi : Math.cos(p1);
        double rhumbNm = Math.sqrt((p2 - p1) * (p2 - p1) + q * q * dl * dl) * FlightGeo.EARTH_NM;
        double rhumbCourse = FlightGeo.norm360(Math.toDegrees(Math.atan2(dl, dpsi)));
        List<double[]> path = new ArrayList<>();
        for (double[] p : FlightGeo.greatCircle(a.lat(), a.lon(), b.lat(), b.lon(), Math.max(5, distance / 200))) {
            path.add(new double[] {Math.round(p[0] * 1e5) / 1e5, Math.round(p[1] * 1e5) / 1e5});
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", a);
        out.put("to", b);
        out.put("distanceNm", Math.round(distance * 10) / 10.0);
        out.put("distanceKm", Math.round(distance * 1.852 * 10) / 10.0);
        out.put("initialTrueCourse", Math.round(initial * 10) / 10.0);
        out.put("finalTrueCourse", Math.round(fin * 10) / 10.0);
        out.put("variationStart", Double.isNaN(varStart) ? null : Math.round(varStart * 10) / 10.0);
        out.put("initialMagneticCourse", Double.isNaN(varStart) ? null : Math.round(FlightGeo.norm360(initial - varStart) * 10) / 10.0);
        out.put("finalMagneticCourse", Double.isNaN(varEnd) ? null : Math.round(FlightGeo.norm360(fin - varEnd) * 10) / 10.0);
        out.put("rhumbLineNm", Math.round(rhumbNm * 10) / 10.0);
        out.put("rhumbLineCourse", Math.round(rhumbCourse * 10) / 10.0);
        if (speedKn != null) {
            out.put("speedKn", speedKn);
            out.put("minutes", Math.round(distance / speedKn * 60));
        }
        out.put("path", path);
        return out;
    }

    // ---- Aircraft ----

    @GetMapping("/api/aircraft")
    public List<AircraftProfiles.Profile> aircraft(Authentication user) {
        return profiles.list(user.getName());
    }

    @PostMapping("/api/aircraft")
    public AircraftProfiles.Profile addAircraft(@RequestBody AircraftProfiles.ProfileInput input, Authentication user) {
        AircraftProfiles.Profile saved = profiles.create(input, user.getName());
        audit.record(user.getName(), "AIRCRAFT_SAVED", saved.name(), "aircraft profile " + saved.id());
        return saved;
    }

    @DeleteMapping("/api/aircraft/{id:\\d{1,18}}")
    public Map<String, Object> deleteAircraft(@PathVariable long id, Authentication user) {
        String name = profiles.delete(id, user.getName());
        audit.record(user.getName(), "AIRCRAFT_DELETED", name, "aircraft profile " + id);
        return Map.of("deleted", id);
    }

    // ---- Plans ----

    /** The full plan for a flight as it stands on the page. Nothing is stored. */
    @PostMapping("/api/flights/plan")
    public Map<String, Object> plan(@RequestBody FlightPlanner.FlightInput input, Authentication user) {
        return planner.plan(input, user.getName());
    }

    /** The operational flight plan as a PDF. */
    @PostMapping(value = "/api/flights/ofp", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<byte[]> ofp(@RequestBody FlightPlanner.FlightInput input, Authentication user) throws IOException {
        FlightPlanner.Checked checked = planner.check(input, user.getName(), false);
        byte[] pdf = FlightOfp.build(checked.name(), planner.plan(checked), user.getName());
        String name = "ofp-" + checked.departure().ident().replaceAll("[^A-Z0-9]", "") + "-"
                + checked.destination().ident().replaceAll("[^A-Z0-9]", "") + ".pdf";
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .body(pdf);
    }

    // ---- Saved flights ----

    @GetMapping("/api/flights")
    public List<Map<String, Object>> list(Authentication user) {
        return flights.list(user.getName());
    }

    @GetMapping("/api/flights/{id:\\d{1,18}}")
    public Map<String, Object> get(@PathVariable long id, Authentication user) {
        return flights.get(id, user.getName(), isAdmin(user));
    }

    @PostMapping("/api/flights")
    public Map<String, Object> create(@RequestBody FlightPlanner.FlightInput input, Authentication user) {
        Map<String, Object> saved = flights.createPlanned(input, user.getName());
        audit.record(user.getName(), "FLIGHT_SAVED", String.valueOf(saved.get("name")), "new flight " + saved.get("id"));
        return saved;
    }

    @PutMapping("/api/flights/{id:\\d{1,18}}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody FlightPlanner.FlightInput input, Authentication user) {
        Map<String, Object> saved = flights.updatePlanned(id, input, user.getName());
        audit.record(user.getName(), "FLIGHT_SAVED", String.valueOf(saved.get("name")), "flight " + id + ", version " + saved.get("version"));
        return saved;
    }

    @DeleteMapping("/api/flights/{id:\\d{1,18}}")
    public Map<String, Object> delete(@PathVariable long id, Authentication user) {
        String name = flights.delete(id, user.getName(), isAdmin(user));
        audit.record(user.getName(), "FLIGHT_DELETED", name, "flight " + id);
        return Map.of("deleted", id);
    }

    /** A flown track from a GPX, KML, IGC or CSV file, stored as a past flight. */
    @PostMapping("/api/flights/import")
    public Map<String, Object> importTrack(@RequestParam MultipartFile file, @RequestParam(required = false) String name,
                                           @RequestParam(defaultValue = "false") boolean shared, Authentication user) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose a GPX, KML, IGC or CSV file.");
        }
        if (file.getSize() > MAX_TRACK_BYTES) {
            throw new IllegalArgumentException("The track file is larger than 30 MB.");
        }
        if (name != null && name.length() > 120) {
            throw new IllegalArgumentException("The name can be at most 120 characters.");
        }
        Map<String, Object> saved = flights.importFlown(file.getOriginalFilename(), file.getBytes(), name, shared, user.getName());
        audit.record(user.getName(), "FLIGHT_IMPORTED", String.valueOf(saved.get("name")), "flight " + saved.get("id"));
        return saved;
    }

    private static boolean isAdmin(Authentication user) {
        return user.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
