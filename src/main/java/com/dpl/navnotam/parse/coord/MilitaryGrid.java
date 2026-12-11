package com.dpl.navnotam.parse.coord;

import java.util.Optional;

/**
 * Inverse conversions from military grid references to WGS84: UTM, MGRS/USNG, UPS, GEOREF and GARS.
 */
public final class MilitaryGrid {

    private static final double A = 6378137.0;
    private static final double F = 1.0 / 298.257223563;
    private static final double E2 = F * (2 - F);
    private static final double E = Math.sqrt(E2);
    private static final double K0_UTM = 0.9996;
    private static final double K0_UPS = 0.994;
    private static final double FALSE_EASTING = 500_000.0;
    private static final double FALSE_NORTHING_SOUTH = 10_000_000.0;
    private static final double UPS_FALSE = 2_000_000.0;

    private static final String BANDS = "CDEFGHJKLMNPQRSTUVWX";
    private static final String GRID_COLUMNS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String GRID_ROWS = "ABCDEFGHJKLMNPQRSTUV";

    private static final String[] UPS_COLUMNS = {"JKLPQRSTUXYZ", "ABCFGHJKLPQR", "RSTUXYZ", "ABCFGHJ"};
    private static final int[] UPS_EASTING_BASE = {8, 20, 13, 20};
    private static final String UPS_ROWS_SOUTH = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String UPS_ROWS_NORTH = "ABCDEFGHJKLMNP";
    private static final int UPS_NORTHING_BASE_SOUTH = 8;
    private static final int UPS_NORTHING_BASE_NORTH = 13;

    private static final String GEOREF_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String GARS_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ";

    private MilitaryGrid() {
    }

    public static Optional<double[]> utmToLatLon(int zone, char band, double easting, double northing) {
        if (zone < 1 || zone > 60 || BANDS.indexOf(band) < 0) {
            return Optional.empty();
        }
        if (easting < 100_000 || easting > 900_000 || northing < 0 || northing > 10_000_000) {
            return Optional.empty();
        }
        boolean north = band >= 'N';
        return Optional.of(inverseUtm(zone, north, easting, northing));
    }

    /** Accepts a reference with or without spaces, such as 43PFP1234567890 or 43P FP 12345 67890. */
    public static Optional<double[]> mgrsToLatLon(String reference) {
        String s = reference.replaceAll("\\s+", "").toUpperCase();
        if (s.length() >= 3 && !Character.isDigit(s.charAt(0))) {
            return upsMgrsToLatLon(s);
        }
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) {
            i++;
        }
        if (i == 0 || i > 2 || s.length() < i + 3) {
            return Optional.empty();
        }
        int zone = Integer.parseInt(s.substring(0, i));
        char band = s.charAt(i);
        char column = s.charAt(i + 1);
        char row = s.charAt(i + 2);
        String digits = s.substring(i + 3);
        if (zone < 1 || zone > 60 || BANDS.indexOf(band) < 0 || digits.length() % 2 != 0
                || digits.length() > 10 || !digits.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }

        // Column letter sets repeat every 3 zones, row letter sets alternate every 2.
        int columnSet = (zone - 1) % 3;
        int columnStart = columnSet * 8;
        int columnIndex = GRID_COLUMNS.indexOf(column);
        if (columnIndex < columnStart || columnIndex >= columnStart + 8) {
            return Optional.empty();
        }
        int rowIndex = GRID_ROWS.indexOf(row);
        if (rowIndex < 0) {
            return Optional.empty();
        }
        double[] offsets = gridOffsets(digits);
        double easting = (columnIndex - columnStart + 1) * 100_000.0 + offsets[0];
        int rowOffset = zone % 2 == 0 ? 5 : 0;
        double northing = Math.floorMod(rowIndex - rowOffset, 20) * 100_000.0 + offsets[1];

        // The row letters repeat every 2000 km. The latitude band picks the right cycle.
        boolean north = band >= 'N';
        double bandSouth = (BANDS.indexOf(band) - 10) * 8.0;
        double minNorthing = approximateNorthing(bandSouth, north);
        double candidate = northing + Math.floor((minNorthing - northing) / 2_000_000.0) * 2_000_000.0;
        while (candidate < minNorthing - 100_000.0) {
            candidate += 2_000_000.0;
        }
        if (candidate > 10_000_000 || candidate < 0) {
            return Optional.empty();
        }
        double[] latLon = inverseUtm(zone, north, easting, candidate);

        // A reference whose decoded latitude falls outside its band is not a real grid reference.
        double bandNorth = band == 'X' ? 84.0 : bandSouth + 8.0;
        if (latLon[0] < bandSouth - 0.5 || latLon[0] > bandNorth + 0.5) {
            return Optional.empty();
        }
        return Optional.of(latLon);
    }

    private static Optional<double[]> upsMgrsToLatLon(String s) {
        char zone = s.charAt(0);
        int zoneIndex = "ABYZ".indexOf(zone);
        if (zoneIndex < 0 || s.length() < 3) {
            return Optional.empty();
        }
        String digits = s.substring(3);
        if (digits.length() % 2 != 0 || digits.length() > 10 || !digits.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        boolean north = zoneIndex >= 2;
        int columnIndex = UPS_COLUMNS[zoneIndex].indexOf(s.charAt(1));
        int rowIndex = (north ? UPS_ROWS_NORTH : UPS_ROWS_SOUTH).indexOf(s.charAt(2));
        if (columnIndex < 0 || rowIndex < 0) {
            return Optional.empty();
        }
        double[] offsets = gridOffsets(digits);
        double easting = (columnIndex + UPS_EASTING_BASE[zoneIndex]) * 100_000.0 + offsets[0];
        int rowBase = north ? UPS_NORTHING_BASE_NORTH : UPS_NORTHING_BASE_SOUTH;
        double northing = (rowIndex + rowBase) * 100_000.0 + offsets[1];
        return Optional.of(inverseUps(north, easting, northing));
    }

    /** Georef: 4 letters, then optional minute pairs (longitude first), such as MKQG 5250. */
    public static Optional<double[]> georefToLatLon(String reference) {
        String s = reference.replaceAll("\\s+", "").toUpperCase();
        if (s.length() < 4) {
            return Optional.empty();
        }
        int lonBand = GEOREF_LETTERS.indexOf(s.charAt(0));
        int latBand = GEOREF_LETTERS.indexOf(s.charAt(1));
        int lonDegree = GEOREF_LETTERS.indexOf(s.charAt(2));
        int latDegree = GEOREF_LETTERS.indexOf(s.charAt(3));
        if (lonBand < 0 || latBand < 0 || latBand >= 12 || lonDegree < 0 || lonDegree >= 15
                || latDegree < 0 || latDegree >= 15) {
            return Optional.empty();
        }
        String digits = s.substring(4);
        if (digits.length() % 2 != 0 || !digits.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        double lon = -180.0 + lonBand * 15.0 + lonDegree;
        double lat = -90.0 + latBand * 15.0 + latDegree;
        if (digits.isEmpty()) {
            return Optional.of(new double[] {lat + 0.5, lon + 0.5});
        }
        int half = digits.length() / 2;
        double lonMinutes = minutesFromDigits(digits.substring(0, half));
        double latMinutes = minutesFromDigits(digits.substring(half));
        if (lonMinutes >= 60 || latMinutes >= 60) {
            return Optional.empty();
        }
        return Optional.of(new double[] {lat + latMinutes / 60.0, lon + lonMinutes / 60.0});
    }

    private static double minutesFromDigits(String digits) {
        return digits.length() <= 2
                ? Double.parseDouble(digits)
                : Double.parseDouble(digits.substring(0, 2) + "." + digits.substring(2));
    }

    /** GARS: 3 digits, 2 letters, optional quadrant 1-4, optional key 1-9. Returns the cell centre. */
    public static Optional<double[]> garsToLatLon(String reference) {
        String s = reference.replaceAll("\\s+", "").toUpperCase();
        if (s.length() < 5 || s.length() > 7) {
            return Optional.empty();
        }
        int lonBand;
        try {
            lonBand = Integer.parseInt(s.substring(0, 3));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        int first = GARS_LETTERS.indexOf(s.charAt(3));
        int second = GARS_LETTERS.indexOf(s.charAt(4));
        if (lonBand < 1 || lonBand > 720 || first < 0 || second < 0) {
            return Optional.empty();
        }
        int latBand = first * 24 + second;
        if (latBand >= 360) {
            return Optional.empty();
        }
        double west = -180.0 + (lonBand - 1) * 0.5;
        double south = -90.0 + latBand * 0.5;
        double size = 0.5;
        if (s.length() >= 6) {
            int quadrant = s.charAt(5) - '1';
            if (quadrant < 0 || quadrant > 3) {
                return Optional.empty();
            }
            size = 0.25;
            west += quadrant % 2 * size;
            south += quadrant < 2 ? size : 0;
        }
        if (s.length() == 7) {
            int key = s.charAt(6) - '1';
            if (key < 0 || key > 8) {
                return Optional.empty();
            }
            double cell = size / 3.0;
            west += key % 3 * cell;
            south += (2 - key / 3) * cell;
            size = cell;
        }
        return Optional.of(new double[] {south + size / 2.0, west + size / 2.0});
    }

    private static double[] gridOffsets(String digits) {
        if (digits.isEmpty()) {
            return new double[] {50_000.0, 50_000.0};
        }
        int half = digits.length() / 2;
        double scale = Math.pow(10, 5 - half);
        // The centre of the stated precision is the fairest position for a truncated reference.
        double centre = half == 5 ? 0 : scale / 2.0;
        return new double[] {
            Integer.parseInt(digits.substring(0, half)) * scale + centre,
            Integer.parseInt(digits.substring(half)) * scale + centre
        };
    }

    private static double approximateNorthing(double latitude, boolean north) {
        // Meridian arc on the central meridian, using the rectifying radius series.
        double phi = Math.toRadians(latitude);
        double m = A * ((1 - E2 / 4 - 3 * E2 * E2 / 64) * phi
                - (3 * E2 / 8 + 3 * E2 * E2 / 32) * Math.sin(2 * phi)
                + (15 * E2 * E2 / 256) * Math.sin(4 * phi));
        double northing = m * K0_UTM;
        return north ? northing : northing + FALSE_NORTHING_SOUTH;
    }

    /** Krueger series inverse transverse Mercator. */
    private static double[] inverseUtm(int zone, boolean north, double easting, double northing) {
        double n = F / (2 - F);
        double n2 = n * n;
        double n3 = n2 * n;
        double rectifying = A / (1 + n) * (1 + n2 / 4 + n2 * n2 / 64);
        double xi = (north ? northing : northing - FALSE_NORTHING_SOUTH) / (K0_UTM * rectifying);
        double eta = (easting - FALSE_EASTING) / (K0_UTM * rectifying);

        double[] beta = {n / 2 - 2 * n2 / 3 + 37 * n3 / 96, n2 / 48 + n3 / 15, 17 * n3 / 480};
        double xiPrime = xi;
        double etaPrime = eta;
        for (int j = 1; j <= 3; j++) {
            xiPrime -= beta[j - 1] * Math.sin(2 * j * xi) * Math.cosh(2 * j * eta);
            etaPrime -= beta[j - 1] * Math.cos(2 * j * xi) * Math.sinh(2 * j * eta);
        }
        double chi = Math.asin(Math.sin(xiPrime) / Math.cosh(etaPrime));
        double[] delta = {2 * n - 2 * n2 / 3 - 2 * n3, 7 * n2 / 3 - 8 * n3 / 5, 56 * n3 / 15};
        double phi = chi;
        for (int j = 1; j <= 3; j++) {
            phi += delta[j - 1] * Math.sin(2 * j * chi);
        }
        double lambda0 = Math.toRadians(zone * 6.0 - 183.0);
        double lambda = lambda0 + Math.atan2(Math.sinh(etaPrime), Math.cos(xiPrime));
        return new double[] {Math.toDegrees(phi), normalizeLongitude(Math.toDegrees(lambda))};
    }

    /** Polar stereographic inverse (Snyder 21-33 onward) with the UPS scale and false origin. */
    private static double[] inverseUps(boolean north, double easting, double northing) {
        double x = (easting - UPS_FALSE) / K0_UPS;
        double y = (northing - UPS_FALSE) / K0_UPS;
        double rho = Math.hypot(x, y);
        double c = 2 * A / Math.sqrt(1 - E2) * Math.pow((1 - E) / (1 + E), E / 2);
        double t = rho / c;
        double chi = Math.PI / 2 - 2 * Math.atan(t);
        double e4 = E2 * E2;
        double e6 = e4 * E2;
        double e8 = e6 * E2;
        double phi = chi
                + (E2 / 2 + 5 * e4 / 24 + e6 / 12 + 13 * e8 / 360) * Math.sin(2 * chi)
                + (7 * e4 / 48 + 29 * e6 / 240 + 811 * e8 / 11520) * Math.sin(4 * chi)
                + (7 * e6 / 120 + 81 * e8 / 1120) * Math.sin(6 * chi)
                + (4279 * e8 / 161280) * Math.sin(8 * chi);
        double lambda = north ? Math.atan2(x, -y) : Math.atan2(x, y);
        double lat = Math.toDegrees(phi);
        return new double[] {north ? lat : -lat, normalizeLongitude(Math.toDegrees(lambda))};
    }

    private static double normalizeLongitude(double lon) {
        double value = lon;
        while (value > 180) {
            value -= 360;
        }
        while (value < -180) {
            value += 360;
        }
        return value;
    }
}
