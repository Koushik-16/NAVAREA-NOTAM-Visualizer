package com.dpl.navnotam.route;

import com.dpl.navnotam.parse.GeoMath;
import com.dpl.navnotam.weather.WeatherService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Weather along a voyage at the times the ship is there, and the fuel it needs.
 *
 * <p>Fuel: the consumption at design speed, scaled with the cube of the speed (the propeller law), plus a weather
 * allowance for wind and waves against the ship. The allowance is a rough rule of thumb, not a ship model: added power
 * of about 4 % x Hs^2 (Hs, significant wave height in metres) in head seas, less as the seas come round to the beam
 * and astern, plus about 0.01 % per knot squared of head wind. It is capped at doubling the calm-water consumption.
 */
final class VoyageWeather {

    /** Weather is looked at about this often along the route, hours. */
    static final double SAMPLE_HOURS = 1.0;
    static final int MAX_SAMPLES = 400;

    private VoyageWeather() {
    }

    static Map<String, Object> assess(RouteGeometry.Result geometry, Instant start, WeatherService weather, Double fuelPerDay,
                                      Double designSpeedKn) {
        boolean haveWind = weather != null && weather.has("wind10m");
        boolean haveWaves = weather != null && weather.has("waves");
        boolean fuel = fuelPerDay != null && designSpeedKn != null;
        List<RouteGeometry.PathPoint> path = geometry.path();
        int legCount = geometry.legs().size();
        double[] legFuel = new double[legCount];
        double[] legCalm = new double[legCount];
        double[] legMaxWind = new double[legCount];
        double[] legMaxWave = new double[legCount];
        boolean[] legHasWeather = new boolean[legCount];
        List<Map<String, Object>> samples = new ArrayList<>();

        double nextSample = 0;
        double allowance = 0;
        double lastSampleHours = -1;
        for (int i = 1; i < path.size(); i++) {
            RouteGeometry.PathPoint a = path.get(i - 1);
            RouteGeometry.PathPoint b = path.get(i);
            double hours = b.hours() - a.hours();
            double nm = b.nm() - a.nm();
            int leg = Math.max(0, Math.min(legCount - 1, a.leg()));
            if (hours <= 0 || nm <= 0) {
                continue;
            }
            double speed = nm / hours;
            double course = GeoMath.bearing(new double[] {a.lat(), a.lon()}, new double[] {b.lat(), b.lon()});
            if ((haveWind || haveWaves) && a.hours() >= nextSample) {
                Instant at = start.plusSeconds(Math.round(a.hours() * 3600));
                WeatherService.Sample wind = haveWind ? weather.sample("wind10m", at, a.lat(), a.lon()) : null;
                WeatherService.Sample waves = haveWaves ? weather.sample("waves", at, a.lat(), a.lon()) : null;
                WeatherService.Sample waveDir = haveWaves ? weather.sample("wavedir", at, a.lat(), a.lon()) : null;
                allowance = allowance(course, wind, waves, waveDir);
                if (wind != null || waves != null) {
                    legHasWeather[leg] = true;
                    if (wind != null) {
                        legMaxWind[leg] = Math.max(legMaxWind[leg], wind.value());
                    }
                    if (waves != null) {
                        legMaxWave[leg] = Math.max(legMaxWave[leg], waves.value());
                    }
                    if (samples.size() < MAX_SAMPLES) {
                        Map<String, Object> s = new LinkedHashMap<>();
                        s.put("alongNm", round(a.nm(), 1));
                        s.put("eta", at.toString());
                        s.put("lat", round(a.lat(), 4));
                        s.put("lon", round(a.lon(), 4));
                        s.put("leg", leg);
                        s.put("courseDeg", Math.round(course));
                        s.put("windKn", wind == null ? null : wind.value());
                        s.put("windFrom", wind == null ? null : wind.directionFrom());
                        s.put("waveM", waves == null ? null : waves.value());
                        s.put("waveFrom", waveDir == null ? null : waveDir.value());
                        s.put("allowancePct", Math.round(allowance * 100));
                        samples.add(s);
                    }
                } else {
                    allowance = 0;
                }
                lastSampleHours = a.hours();
                nextSample = a.hours() + SAMPLE_HOURS;
            }
            if (fuel) {
                double calm = fuelPerDay / 24.0 * hours * Math.pow(speed / designSpeedKn, 3);
                legCalm[leg] += calm;
                legFuel[leg] += calm * (1 + allowance);
            }
        }

        List<Map<String, Object>> legs = new ArrayList<>();
        double total = 0;
        double totalCalm = 0;
        for (int i = 0; i < legCount; i++) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("leg", i);
            l.put("maxWindKn", legHasWeather[i] && haveWind ? round(legMaxWind[i], 0) : null);
            l.put("maxWaveM", legHasWeather[i] && haveWaves ? round(legMaxWave[i], 1) : null);
            if (fuel) {
                l.put("fuelT", round(legFuel[i], 2));
                l.put("calmFuelT", round(legCalm[i], 2));
                total += legFuel[i];
                totalCalm += legCalm[i];
            }
            legs.add(l);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("weatherAvailable", haveWind || haveWaves);
        out.put("weatherSamples", samples);
        out.put("legs", legs);
        if (fuel) {
            out.put("fuelT", round(total, 2));
            out.put("calmFuelT", round(totalCalm, 2));
            out.put("weatherAllowanceT", round(total - totalCalm, 2));
            out.put("fuelTPerDay", fuelPerDay);
            out.put("designSpeedKn", designSpeedKn);
        }
        out.put("lastSampleHours", lastSampleHours);
        return out;
    }

    /** Extra share of calm-water fuel for the wind and seas met on a course. */
    static double allowance(double course, WeatherService.Sample wind, WeatherService.Sample waves, WeatherService.Sample waveDir) {
        double extra = 0;
        if (waves != null) {
            double hs = Math.max(0, waves.value());
            // Without a wave direction, assume the seas come from where the wind blows from, else from the bow.
            Double from = waveDir != null ? Double.valueOf(waveDir.value()) : wind != null ? wind.directionFrom() : null;
            double factor = from == null ? 0.6 : directional(angleDiff(course, from));
            extra += 0.04 * hs * hs * factor;
        }
        if (wind != null && wind.directionFrom() != null) {
            double head = wind.value() * Math.cos(Math.toRadians(angleDiff(course, wind.directionFrom())));
            if (head > 0) {
                extra += 0.0001 * head * head;
            }
        }
        return Math.min(1.0, extra);
    }

    /** Share of the head-sea added resistance for seas this many degrees off the bow (0 head, 180 astern). */
    static double directional(double offBow) {
        if (offBow <= 30) {
            return 1.0;
        }
        if (offBow <= 60) {
            return 0.8;
        }
        if (offBow <= 120) {
            return 0.45;
        }
        if (offBow <= 150) {
            return 0.25;
        }
        return 0.15;
    }

    /** The smallest angle between two directions, 0 to 180. */
    static double angleDiff(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }
}
