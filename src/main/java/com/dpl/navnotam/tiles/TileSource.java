package com.dpl.navnotam.tiles;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * One base map, whatever holds it: an MBTiles or PMTiles file, a folder of z/x/y tiles, or a single
 * georeferenced picture. Tiles are returned exactly as stored; the web layer works out their type.
 */
interface TileSource extends Closeable {

    /** Raster tiles missing from a map are filled from a coarser tile, at most this many levels up. */
    int MAX_LEVELS_TO_ENLARGE = 6;

    MapInfo info();

    /** The tile at z/x/y, with rows counted from the top (XYZ), or empty when the map has none there. */
    Optional<byte[]> tile(int z, int x, int y) throws IOException;

    default boolean isVector() {
        return MapInfo.VECTOR.equals(info().format());
    }

    /** The picture of a single-image map, served whole; empty for tiled maps. */
    default Optional<Path> imageFile() {
        return Optional.empty();
    }

    /**
     * The tile, or if the map has a hole there, the nearest coarser tile cut down and enlarged. Maps often hold
     * fine detail in only part of their area, and a gap would look like a broken map.
     */
    default Optional<byte[]> tileOrCoarser(int z, int x, int y) throws IOException {
        MapInfo info = info();
        if (z < info.minZoom() || z > info.maxZoom()) {
            return Optional.empty();
        }
        Optional<byte[]> exact = tile(z, x, y);
        // A vector tile cannot be cut from a coarser one here. The browser draws past the top zoom itself.
        if (exact.isPresent() || isVector()) {
            return exact;
        }
        for (int up = 1; up <= MAX_LEVELS_TO_ENLARGE && z - up >= info.minZoom(); up++) {
            Optional<byte[]> coarser = tile(z - up, x >> up, y >> up);
            if (coarser.isPresent()) {
                return MbtilesFile.cropAndEnlarge(coarser.get(), up, x, y);
            }
        }
        return Optional.empty();
    }

    @Override
    void close();
}
