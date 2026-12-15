package com.dpl.navnotam.flight;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Aircraft performance for flight plans: a few generic built-in types, and profiles each account makes for itself
 * (seen and used only by that account). Figures are typical book values for planning, not for any one airframe.
 */
@Service
public class AircraftProfiles {

    static final int MAX_PER_ACCOUNT = 100;
    static final Set<String> UNITS = Set.of("KG", "LB", "L", "USG");

    /** id: "builtin:C172" or the number of a stored profile, as text. Fuel figures are per hour, in fuelUnit. */
    public record Profile(String id, String name, String typeDesignator, String wake, String equipment, String surveillance,
                          String fuelUnit, double cruiseTasKn, double cruiseFuelH, double climbTasKn, double climbFpm,
                          double climbFuelH, double descentTasKn, double descentFpm, double descentFuelH, double taxiFuel,
                          double maxFuel, int ceilingFl, int reserveMin, boolean builtIn) {
    }

    /** A profile as the page sends it. */
    public record ProfileInput(String name, String typeDesignator, String wake, String equipment, String surveillance,
                               String fuelUnit, Double cruiseTasKn, Double cruiseFuelH, Double climbTasKn, Double climbFpm,
                               Double climbFuelH, Double descentTasKn, Double descentFpm, Double descentFuelH, Double taxiFuel,
                               Double maxFuel, Integer ceilingFl, Integer reserveMin) {
    }

    static final List<Profile> BUILT_IN = List.of(
            builtIn("C172", "Cessna 172 (piston)", "L", "SDFGY", "C", "USG", 110, 8.5, 75, 700, 11, 120, 500, 6, 1.1, 53, 140, 45),
            builtIn("P28A", "Piper PA-28 (piston)", "L", "SDFGY", "C", "USG", 120, 10, 80, 650, 12, 125, 500, 7, 1, 48, 140, 45),
            builtIn("DA42", "Diamond DA42 (twin diesel)", "L", "SDFGRY", "S", "USG", 150, 10, 90, 1000, 16, 160, 700, 8, 1.5, 50, 180, 45),
            builtIn("PC12", "Pilatus PC-12 (turboprop)", "L", "SDFGRWY", "S", "KG", 270, 180, 160, 1500, 260, 250, 1500, 120, 15, 1200, 300, 30),
            builtIn("BE20", "King Air 200 (turboprop)", "L", "SDFGRWY", "S", "KG", 280, 300, 170, 2000, 420, 260, 1500, 200, 25, 1650, 350, 30),
            builtIn("AT76", "ATR 72-600 (turboprop)", "M", "SDE2E3FGHIRWY", "SB1", "KG", 275, 650, 170, 1500, 900, 260, 1500, 400, 60, 5000, 250, 30),
            builtIn("DH8D", "Dash 8 Q400 (turboprop)", "M", "SDE2E3FGHIRWY", "SB1", "KG", 340, 1000, 200, 2000, 1500, 300, 2000, 500, 70, 5300, 270, 30),
            builtIn("C56X", "Citation Excel (business jet)", "M", "SDE2E3FGHIRWY", "SB1", "KG", 430, 700, 280, 3000, 1100, 350, 2500, 350, 50, 3100, 450, 30),
            builtIn("A320", "Airbus A320 (jet)", "M", "SDE2E3FGHIJ1RWXY", "LB1", "KG", 450, 2500, 330, 2500, 4000, 380, 2500, 900, 200, 18700, 390, 30),
            builtIn("B738", "Boeing 737-800 (jet)", "M", "SDE2E3FGHIJ1RWXY", "LB1", "KG", 455, 2550, 330, 2500, 4200, 380, 2500, 900, 200, 20800, 410, 30),
            builtIn("A359", "Airbus A350-900 (jet)", "H", "SDE2E3FGHIJ1RWXY", "LB1", "KG", 488, 6000, 340, 2000, 9500, 400, 2500, 2200, 400, 110000, 430, 30),
            builtIn("B77W", "Boeing 777-300ER (jet)", "H", "SDE2E3FGHIJ1RWXY", "LB1", "KG", 490, 7500, 340, 2000, 11000, 400, 2500, 2500, 500, 145000, 430, 30));

    private static Profile builtIn(String type, String name, String wake, String equipment, String surveillance, String unit,
                                   double cruiseTas, double cruiseFuel, double climbTas, double climbFpm, double climbFuel,
                                   double descentTas, double descentFpm, double descentFuel, double taxi, double max, int ceiling,
                                   int reserve) {
        return new Profile("builtin:" + type, name, type, wake, equipment, surveillance, unit, cruiseTas, cruiseFuel, climbTas,
                climbFpm, climbFuel, descentTas, descentFpm, descentFuel, taxi, max, ceiling, reserve, true);
    }

    private final NamedParameterJdbcTemplate jdbc;

    public AircraftProfiles(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Profile> list(String user) {
        List<Profile> out = new ArrayList<>(BUILT_IN);
        out.addAll(jdbc.query("SELECT * FROM aircraft_profile WHERE owner = :owner ORDER BY name LIMIT :limit",
                new MapSqlParameterSource("owner", user).addValue("limit", MAX_PER_ACCOUNT), (rs, n) -> row(rs)));
        return out;
    }

    /** A built-in profile, or one of the account's own; another account's profile is reported as missing. */
    public Profile get(String id, String user) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Choose an aircraft.");
        }
        for (Profile p : BUILT_IN) {
            if (p.id().equals(id)) {
                return p;
            }
        }
        if (id.matches("\\d{1,18}")) {
            try {
                return jdbc.queryForObject("SELECT * FROM aircraft_profile WHERE id = :id AND owner = :owner",
                        new MapSqlParameterSource("id", Long.parseLong(id)).addValue("owner", user), (rs, n) -> row(rs));
            } catch (EmptyResultDataAccessException e) {
                // Reported below.
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such aircraft profile.");
    }

    private static Profile row(ResultSet rs) throws SQLException {
        return new Profile(String.valueOf(rs.getLong("id")), rs.getString("name"), rs.getString("type_designator"), rs.getString("wake"),
                rs.getString("equipment"), rs.getString("surveillance"), rs.getString("fuel_unit"), rs.getDouble("cruise_tas_kn"),
                rs.getDouble("cruise_fuel_h"), rs.getDouble("climb_tas_kn"), rs.getDouble("climb_fpm"), rs.getDouble("climb_fuel_h"),
                rs.getDouble("descent_tas_kn"), rs.getDouble("descent_fpm"), rs.getDouble("descent_fuel_h"), rs.getDouble("taxi_fuel"),
                rs.getDouble("max_fuel"), rs.getInt("ceiling_fl"), rs.getInt("reserve_min"), false);
    }

    public Profile create(ProfileInput in, String user) {
        if (in == null) {
            throw new IllegalArgumentException("No profile was sent.");
        }
        String name = text(in.name(), "a name", 1, 60);
        String type = text(in.typeDesignator(), "the ICAO type designator", 2, 4).toUpperCase(Locale.ROOT);
        if (!type.matches("[A-Z0-9]{2,4}")) {
            throw new IllegalArgumentException("The ICAO type designator is 2 to 4 letters and digits, such as C172 or A320.");
        }
        String wake = text(in.wake(), "the wake category", 1, 1).toUpperCase(Locale.ROOT);
        if (!wake.matches("[LMHJ]")) {
            throw new IllegalArgumentException("The wake category is L, M, H or J.");
        }
        String equipment = in.equipment() == null || in.equipment().isBlank() ? "S" : in.equipment().strip().toUpperCase(Locale.ROOT);
        String surveillance = in.surveillance() == null ? "" : in.surveillance().strip().toUpperCase(Locale.ROOT);
        if (!equipment.matches("[A-Z0-9]{1,40}") || !surveillance.matches("[A-Z0-9]{0,20}")) {
            throw new IllegalArgumentException("Equipment and surveillance codes are letters and digits, as in item 10 of the flight plan.");
        }
        String unit = in.fuelUnit() == null ? "KG" : in.fuelUnit().strip().toUpperCase(Locale.ROOT);
        if (!UNITS.contains(unit)) {
            throw new IllegalArgumentException("The fuel unit is KG, LB, L or USG.");
        }
        double cruiseTas = range(in.cruiseTasKn(), "cruise TAS", 40, 700);
        double cruiseFuel = range(in.cruiseFuelH(), "cruise fuel flow", 0.1, 20000);
        double climbTas = range(in.climbTasKn(), "climb TAS", 40, 600);
        double climbFpm = range(in.climbFpm(), "climb rate", 100, 8000);
        double climbFuel = range(in.climbFuelH(), "climb fuel flow", 0.1, 30000);
        double descentTas = range(in.descentTasKn(), "descent TAS", 40, 600);
        double descentFpm = range(in.descentFpm(), "descent rate", 100, 8000);
        double descentFuel = range(in.descentFuelH(), "descent fuel flow", 0.1, 20000);
        double taxi = range(in.taxiFuel() == null ? 0.0 : in.taxiFuel(), "taxi fuel", 0, 5000);
        double max = range(in.maxFuel(), "usable fuel", 1, 400000);
        int ceiling = (int) range(in.ceilingFl() == null ? null : in.ceilingFl().doubleValue(), "ceiling (flight level)", 10, 600);
        int reserve = (int) range(in.reserveMin() == null ? 30.0 : in.reserveMin().doubleValue(), "final reserve (minutes)", 10, 120);
        Long count = jdbc.queryForObject("SELECT count(*) FROM aircraft_profile WHERE owner = :owner", new MapSqlParameterSource("owner", user), Long.class);
        if (count != null && count >= MAX_PER_ACCOUNT) {
            throw new IllegalArgumentException("An account can keep at most " + MAX_PER_ACCOUNT + " aircraft profiles.");
        }
        try {
            Long id = jdbc.queryForObject("""
                    INSERT INTO aircraft_profile (owner, name, type_designator, wake, equipment, surveillance, fuel_unit, cruise_tas_kn,
                        cruise_fuel_h, climb_tas_kn, climb_fpm, climb_fuel_h, descent_tas_kn, descent_fpm, descent_fuel_h, taxi_fuel,
                        max_fuel, ceiling_fl, reserve_min)
                    VALUES (:owner, :name, :type, :wake, :equipment, :surveillance, :unit, :cruiseTas, :cruiseFuel, :climbTas, :climbFpm,
                        :climbFuel, :descentTas, :descentFpm, :descentFuel, :taxi, :max, :ceiling, :reserve)
                    RETURNING id
                    """, new MapSqlParameterSource("owner", user).addValue("name", name).addValue("type", type).addValue("wake", wake)
                    .addValue("equipment", equipment).addValue("surveillance", surveillance).addValue("unit", unit)
                    .addValue("cruiseTas", cruiseTas).addValue("cruiseFuel", cruiseFuel).addValue("climbTas", climbTas)
                    .addValue("climbFpm", climbFpm).addValue("climbFuel", climbFuel).addValue("descentTas", descentTas)
                    .addValue("descentFpm", descentFpm).addValue("descentFuel", descentFuel).addValue("taxi", taxi).addValue("max", max)
                    .addValue("ceiling", ceiling).addValue("reserve", reserve), Long.class);
            return get(String.valueOf(id), user);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("You already have a profile with that name.");
        }
    }

    /** The profile's name, for the security log. Only the account that made it can delete it. */
    public String delete(long id, String user) {
        MapSqlParameterSource params = new MapSqlParameterSource("id", id).addValue("owner", user);
        List<String> names = jdbc.queryForList("DELETE FROM aircraft_profile WHERE id = :id AND owner = :owner RETURNING name", params, String.class);
        if (names.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such aircraft profile.");
        }
        return names.get(0);
    }

    private static String text(String value, String what, int min, int max) {
        String v = value == null ? "" : value.strip();
        if (v.length() < min || v.length() > max) {
            throw new IllegalArgumentException("Give " + what + " (" + min + " to " + max + " characters).");
        }
        return v;
    }

    private static double range(Double value, String what, double min, double max) {
        if (value == null || !Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException("The " + what + " must be " + fmt(min) + " to " + fmt(max) + ".");
        }
        return value;
    }

    private static String fmt(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
