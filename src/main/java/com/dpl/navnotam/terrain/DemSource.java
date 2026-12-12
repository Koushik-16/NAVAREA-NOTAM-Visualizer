package com.dpl.navnotam.terrain;

import java.io.Closeable;
import java.io.IOException;

/**
 * A height grid read from an elevation file, before it is stored in the terrain folder. Row 0 is the northern
 * (top) row; positions are cell centres. Heights are metres; NaN marks a cell without data.
 */
interface DemSource extends Closeable {

    /** Where the grid's numbers are: degrees of longitude and latitude, or metres of one UTM zone (WGS 84). */
    record Crs(boolean geographic, int utmZone, boolean south) {
        static final Crs GEOGRAPHIC = new Crs(true, 0, false);

        static Crs utm(int zone, boolean south) {
            if (zone < 1 || zone > 60) {
                throw new IllegalArgumentException("UTM zone " + zone + " does not exist.");
            }
            return new Crs(false, zone, south);
        }

        String label() {
            return geographic ? "longitude/latitude" : "UTM zone " + utmZone + (south ? "S" : "N");
        }
    }

    int cols();

    int rows();

    /** Centre of the first column: longitude, or easting in metres. */
    double x0();

    /** Centre of the first (northern) row: latitude, or northing in metres. */
    double y0();

    /** Distance between column centres (positive). */
    double dx();

    /** Distance between row centres (positive; rows go south). */
    double dy();

    Crs crs();

    /** What the file is, for the description of the stored grid, such as "GeoTIFF, float32, Deflate". */
    String format();

    /** Fills out (length cols) with row y. Rows are asked for from top to bottom, but any order must work. */
    void readRow(int y, float[] out) throws IOException;

    @Override
    default void close() throws IOException {
    }
}
