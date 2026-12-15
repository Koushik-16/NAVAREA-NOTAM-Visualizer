package com.dpl.navnotam.flight;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * The World Magnetic Model (NOAA NCEI and BGS, public domain), from the bundled WMM.COF: magnetic variation
 * (declination) anywhere on Earth for turning true courses into magnetic ones. The model is valid for five years from
 * its epoch; outside that it is still used, and {@link #valid} says so.
 */
@Component
public class Wmm {

    private static final Logger log = LoggerFactory.getLogger(Wmm.class);
    private static final int MAXORD = 12;

    private final double[][] c = new double[13][13];
    private final double[][] cd = new double[13][13];
    private final double[][] k = new double[13][13];
    private final double[] fn = new double[13];
    private final double[] fm = new double[13];
    private double epoch = Double.NaN;
    private String model = "";

    public Wmm() {
        ClassPathResource resource = new ClassPathResource("data/WMM.COF");
        if (!resource.exists()) {
            log.warn("No magnetic model (data/WMM.COF): magnetic courses use the variation given with each navaid, or none.");
            return;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource.getInputStream(), StandardCharsets.US_ASCII))) {
            load(reader);
        } catch (IOException | RuntimeException e) {
            epoch = Double.NaN;
            log.warn("Magnetic model not read: {}", e.getMessage());
        }
    }

    Wmm(BufferedReader reader) throws IOException {
        load(reader);
    }

    private void load(BufferedReader reader) throws IOException {
        String header = reader.readLine();
        if (header == null) {
            throw new IOException("empty WMM.COF");
        }
        String[] h = header.trim().split("\\s+");
        epoch = Double.parseDouble(h[0]);
        model = h.length > 1 ? h[1] : "WMM";
        String line;
        while ((line = reader.readLine()) != null) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6) {
                break;
            }
            int n = Integer.parseInt(f[0]);
            int m = Integer.parseInt(f[1]);
            if (n > MAXORD) {
                break;
            }
            double gnm = Double.parseDouble(f[2]);
            double hnm = Double.parseDouble(f[3]);
            double dgnm = Double.parseDouble(f[4]);
            double dhnm = Double.parseDouble(f[5]);
            if (m <= n) {
                c[m][n] = gnm;
                cd[m][n] = dgnm;
                if (m != 0) {
                    c[n][m - 1] = hnm;
                    cd[n][m - 1] = dhnm;
                }
            }
        }
        // Schmidt quasi-normalised coefficients to unnormalised ones.
        double[][] snorm = new double[13][13];
        snorm[0][0] = 1;
        fn[0] = 1;
        fm[0] = 0;
        for (int n = 1; n <= MAXORD; n++) {
            snorm[0][n] = snorm[0][n - 1] * (2.0 * n - 1) / n;
            int j = 2;
            for (int m = 0; m <= n; m++) {
                k[m][n] = (double) ((n - 1) * (n - 1) - m * m) / ((2.0 * n - 1) * (2.0 * n - 3));
                if (m > 0) {
                    double flnmj = (double) ((n - m + 1) * j) / (n + m);
                    snorm[m][n] = snorm[m - 1][n] * Math.sqrt(flnmj);
                    j = 1;
                    c[n][m - 1] = snorm[m][n] * c[n][m - 1];
                    cd[n][m - 1] = snorm[m][n] * cd[n][m - 1];
                }
                c[m][n] = snorm[m][n] * c[m][n];
                cd[m][n] = snorm[m][n] * cd[m][n];
            }
            fn[n] = n + 1;
            fm[n] = n;
        }
        k[1][1] = 0;
        log.info("Magnetic model {} (epoch {}) loaded", model, epoch);
    }

    public boolean available() {
        return !Double.isNaN(epoch);
    }

    public String model() {
        return model;
    }

    /** Whether the time is within the five years the model is made for. */
    public boolean valid(Instant time) {
        double year = decimalYear(time);
        return available() && year >= epoch && year < epoch + 5;
    }

    /** Magnetic variation in degrees, east positive, or NaN without a model. Altitude in feet above mean sea level. */
    public double declination(double lat, double lon, double altitudeFt, Instant time) {
        if (!available()) {
            return Double.NaN;
        }
        return field(lat, lon, altitudeFt * 0.0003048, decimalYear(time))[0];
    }

    static double decimalYear(Instant time) {
        ZonedDateTime t = time.atZone(ZoneOffset.UTC);
        int year = t.getYear();
        double days = t.toLocalDate().lengthOfYear();
        double dayOfYear = t.getDayOfYear() - 1 + (t.toLocalTime().toSecondOfDay() / 86400.0);
        return year + dayOfYear / days;
    }

    /** [declination, inclination, total intensity nT]. Altitude in km above the WGS 84 ellipsoid. */
    double[] field(double glat, double glon, double altKm, double year) {
        double dt = year - epoch;
        double a = 6378.137;
        double b = 6356.7523142;
        double re = 6371.2;
        double a2 = a * a;
        double b2 = b * b;
        double c2 = a2 - b2;
        double a4 = a2 * a2;
        double b4 = b2 * b2;
        double c4 = a4 - b4;

        double rlon = Math.toRadians(glon);
        double rlat = Math.toRadians(glat);
        double srlon = Math.sin(rlon);
        double srlat = Math.sin(rlat);
        double crlon = Math.cos(rlon);
        double crlat = Math.cos(rlat);
        double srlat2 = srlat * srlat;
        double crlat2 = crlat * crlat;
        double[] sp = new double[13];
        double[] cp = new double[13];
        sp[0] = 0;
        cp[0] = 1;
        sp[1] = srlon;
        cp[1] = crlon;

        // Geodetic to spherical coordinates.
        double q = Math.sqrt(a2 - c2 * srlat2);
        double q1 = altKm * q;
        double q2 = ((q1 + a2) / (q1 + b2)) * ((q1 + a2) / (q1 + b2));
        double ct = srlat / Math.sqrt(q2 * crlat2 + srlat2);
        double st = Math.sqrt(1.0 - ct * ct);
        double r2 = altKm * altKm + 2.0 * q1 + (a4 - c4 * srlat2) / (q * q);
        double r = Math.sqrt(r2);
        double d = Math.sqrt(a2 * crlat2 + b2 * srlat2);
        double ca = (altKm + d) / r;
        double sa = c2 * crlat * srlat / (r * d);
        for (int m = 2; m <= MAXORD; m++) {
            sp[m] = sp[1] * cp[m - 1] + cp[1] * sp[m - 1];
            cp[m] = cp[1] * cp[m - 1] - sp[1] * sp[m - 1];
        }
        double aor = re / r;
        double ar = aor * aor;
        double br = 0;
        double bt = 0;
        double bp = 0;
        double bpp = 0;
        double[][] p = new double[13][13];
        double[][] dp = new double[13][13];
        double[][] tc = new double[13][13];
        double[] pp = new double[13];
        p[0][0] = 1;
        dp[0][0] = 0;
        pp[0] = 1;
        for (int n = 1; n <= MAXORD; n++) {
            ar = ar * aor;
            for (int m = 0; m <= n; m++) {
                if (n == m) {
                    p[m][n] = st * p[m - 1][n - 1];
                    dp[m][n] = st * dp[m - 1][n - 1] + ct * p[m - 1][n - 1];
                } else if (n == 1 && m == 0) {
                    p[m][n] = ct * p[m][n - 1];
                    dp[m][n] = ct * dp[m][n - 1] - st * p[m][n - 1];
                } else if (n > 1) {
                    if (m > n - 2) {
                        p[m][n - 2] = 0;
                        dp[m][n - 2] = 0;
                    }
                    p[m][n] = ct * p[m][n - 1] - k[m][n] * p[m][n - 2];
                    dp[m][n] = ct * dp[m][n - 1] - st * p[m][n - 1] - k[m][n] * dp[m][n - 2];
                }
                tc[m][n] = c[m][n] + dt * cd[m][n];
                if (m != 0) {
                    tc[n][m - 1] = c[n][m - 1] + dt * cd[n][m - 1];
                }
                double par = ar * p[m][n];
                double temp1;
                double temp2;
                if (m == 0) {
                    temp1 = tc[m][n] * cp[m];
                    temp2 = tc[m][n] * sp[m];
                } else {
                    temp1 = tc[m][n] * cp[m] + tc[n][m - 1] * sp[m];
                    temp2 = tc[m][n] * sp[m] - tc[n][m - 1] * cp[m];
                }
                bt = bt - ar * temp1 * dp[m][n];
                bp += fm[m] * temp2 * par;
                br += fn[n] * temp1 * par;
                // At the geographic poles.
                if (st == 0.0 && m == 1) {
                    if (n == 1) {
                        pp[n] = pp[n - 1];
                    } else {
                        pp[n] = ct * pp[n - 1] - k[m][n] * pp[n - 2];
                    }
                    double parp = ar * pp[n];
                    bpp += fm[m] * temp2 * parp;
                }
            }
        }
        if (st == 0.0) {
            bp = bpp;
        } else {
            bp /= st;
        }
        // Spherical to geodetic components.
        double bx = -bt * ca - br * sa;
        double by = bp;
        double bz = bt * sa - br * ca;
        double bh = Math.sqrt(bx * bx + by * by);
        double ti = Math.sqrt(bh * bh + bz * bz);
        double dec = Math.toDegrees(Math.atan2(by, bx));
        double dip = Math.toDegrees(Math.atan2(bz, bh));
        return new double[] {dec, dip, ti};
    }
}
