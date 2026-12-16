package com.dpl.navnotam.terrain;

/**
 * Universal Transverse Mercator on the WGS 84 ellipsoid, both ways, with Krüger's series to the third order
 * (well under a millimetre inside a zone). Angles are degrees, distances metres.
 */
public final class Utm {

    private static final double A = 6378137.0;
    private static final double F = 1 / 298.257223563;
    private static final double K0 = 0.9996;
    private static final double E0 = 500000;
    private static final double N0_SOUTH = 10000000;

    private static final double N = F / (2 - F);
    private static final double AA = A / (1 + N) * (1 + N * N / 4 + N * N * N * N / 64);
    private static final double[] ALPHA = {N / 2 - 2 * N * N / 3 + 5 * N * N * N / 16, 13 * N * N / 48 - 3 * N * N * N / 5, 61 * N * N * N / 240};
    private static final double[] BETA = {N / 2 - 2 * N * N / 3 + 37 * N * N * N / 96, N * N / 48 + N * N * N / 15, 17 * N * N * N / 480};
    private static final double[] DELTA = {2 * N - 2 * N * N / 3 - 2 * N * N * N, 7 * N * N / 3 - 8 * N * N * N / 5, 56 * N * N * N / 15};
    private static final double TWO_ROOT_N = 2 * Math.sqrt(N) / (1 + N);

    private Utm() {
    }

    static double centralMeridian(int zone) {
        return zone * 6 - 183;
    }

    /** Latitude and longitude to {easting, northing} in the given zone. */
    public static double[] forward(double lat, double lon, int zone, boolean south) {
        double phi = Math.toRadians(lat);
        double lambda = Math.toRadians(lon - centralMeridian(zone));
        double sinPhi = Math.sin(phi);
        double t = Math.sinh(atanh(sinPhi) - TWO_ROOT_N * atanh(TWO_ROOT_N * sinPhi));
        double xiP = Math.atan2(t, Math.cos(lambda));
        double etaP = atanh(Math.sin(lambda) / Math.sqrt(1 + t * t));
        double xi = xiP;
        double eta = etaP;
        for (int j = 1; j <= 3; j++) {
            xi += ALPHA[j - 1] * Math.sin(2 * j * xiP) * Math.cosh(2 * j * etaP);
            eta += ALPHA[j - 1] * Math.cos(2 * j * xiP) * Math.sinh(2 * j * etaP);
        }
        return new double[]{E0 + K0 * AA * eta, (south ? N0_SOUTH : 0) + K0 * AA * xi};
    }

    /** Easting and northing in the given zone to {latitude, longitude}. */
    public static double[] inverse(double easting, double northing, int zone, boolean south) {
        double xi = (northing - (south ? N0_SOUTH : 0)) / (K0 * AA);
        double eta = (easting - E0) / (K0 * AA);
        double xiP = xi;
        double etaP = eta;
        for (int j = 1; j <= 3; j++) {
            xiP -= BETA[j - 1] * Math.sin(2 * j * xi) * Math.cosh(2 * j * eta);
            etaP -= BETA[j - 1] * Math.cos(2 * j * xi) * Math.sinh(2 * j * eta);
        }
        double chi = Math.asin(Math.sin(xiP) / Math.cosh(etaP));
        double phi = chi;
        for (int j = 1; j <= 3; j++) {
            phi += DELTA[j - 1] * Math.sin(2 * j * chi);
        }
        double lambda = Math.atan2(Math.sinh(etaP), Math.cos(xiP));
        return new double[]{Math.toDegrees(phi), centralMeridian(zone) + Math.toDegrees(lambda)};
    }

    private static double atanh(double x) {
        return 0.5 * Math.log((1 + x) / (1 - x));
    }
}
