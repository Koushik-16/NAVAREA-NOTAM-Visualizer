package com.dpl.navnotam.tiles;

/**
 * What the map client needs to know about one base map. Zoom range, tile size and format come from the
 * tiles themselves, because a file's metadata is often missing or wrong.
 *
 * @param container   where the map is kept: MBTILES, PMTILES, FOLDER (a z/x/y tile folder) or IMAGE (one
 *                    georeferenced picture with its world file)
 * @param format      PNG, JPEG, WEBP, GIF or AVIF for pictures, VECTOR for vector tiles, IMAGE for a single picture
 * @param projection  for a single picture, the projection of its world file (EPSG:4326 or EPSG:3857); otherwise null
 * @param imageExtent for a single picture, its corners in that projection [minX, minY, maxX, maxY]; otherwise null
 * @param note        something the administrator should know about the map (missing tiles, a layout found from the
 *                    pictures), or null
 */
public record MapInfo(
        String id,
        String name,
        String filename,
        long sizeBytes,
        int minZoom,
        int maxZoom,
        int tileSize,
        String format,
        double[] bounds,
        boolean xyzScheme,
        String container,
        String projection,
        double[] imageExtent,
        String note) {

    public static final String VECTOR = "VECTOR";
    public static final String IMAGE = "IMAGE";

    /** A tiled map. */
    public MapInfo(String id, String name, String filename, long sizeBytes, int minZoom, int maxZoom, int tileSize,
                   String format, double[] bounds, boolean xyzScheme, String container) {
        this(id, name, filename, sizeBytes, minZoom, maxZoom, tileSize, format, bounds, xyzScheme, container, null, null, null);
    }

    /** A single placed picture. */
    public MapInfo(String id, String name, String filename, long sizeBytes, int minZoom, int maxZoom, int tileSize,
                   String format, double[] bounds, boolean xyzScheme, String container, String projection, double[] imageExtent) {
        this(id, name, filename, sizeBytes, minZoom, maxZoom, tileSize, format, bounds, xyzScheme, container, projection, imageExtent, null);
    }
}
