package com.dpl.navnotam.tiles;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which way round a tile folder is: {z}/{x}/{y} (QGIS, gdal2tiles, most downloaders) or {z}/{y}/{x} (the order of
 * ArcGIS REST and WMTS addresses, level/row/column, which some downloaders keep), and whether rows count from the
 * top (XYZ) or the bottom (TMS). Folder names alone cannot tell, so the pictures do: neighbouring tiles of a map
 * continue each other across their shared edge, and only the right reading puts matching edges side by side.
 */
final class TileLayout {

    /** columnsFirst: the folders are columns ({z}/{x}/{y}); xyz: rows count from the top. detected: the pictures decided it. */
    record Layout(boolean columnsFirst, boolean xyz, boolean detected, String evidence) {
    }

    private static final Pattern TILE_NAME = Pattern.compile("(\\d{1,8})(@\\d(?:\\.\\d+)?x)?\\.([A-Za-z]+)");
    private static final Pattern NUMBER = Pattern.compile("\\d{1,8}");
    private static final int MAX_FOLDERS = 600;
    private static final int MAX_FILES_PER_FOLDER = 600;
    private static final int MAX_PAIRS = 30;
    /** The best reading must beat the next by this factor to be trusted. */
    private static final double MARGIN = 0.8;
    /** Tiles flatter than this (mean step between neighbouring edge pixels) say nothing: open sea, blank paper. */
    private static final double MIN_TEXTURE = 1.5;

    private TileLayout() {
    }

    /**
     * Reads the folder's tiles at one zoom. fallbackXyz is used when the pictures cannot decide the row direction
     * (from metadata.json or tilemapresource.xml); a folder that cannot be judged is taken as {z}/{x}/{y}.
     */
    static Layout detect(Path zoomDir, String extension, String suffix, boolean fallbackXyz) {
        try {
            Set<Long> present = new HashSet<>();
            Map<Long, Path> files = new HashMap<>();
            list(zoomDir, extension, suffix, present, files);
            List<long[]> alongFirst = new ArrayList<>();
            List<long[]> alongSecond = new ArrayList<>();
            for (long key : present) {
                long a = key >>> 32;
                long b = key & 0xffffffffL;
                if (present.contains(key(a + 1, b))) {
                    alongFirst.add(new long[] {a, b});
                }
                if (present.contains(key(a, b + 1))) {
                    alongSecond.add(new long[] {a, b});
                }
            }
            Map<Long, BufferedImage> images = new HashMap<>();
            // Scores, lower is better: [as columns, as rows from the top, as rows from the bottom].
            double[] first = score(spread(alongFirst), true, files, images);
            double[] second = score(spread(alongSecond), false, files, images);
            return decide(first, second, fallbackXyz);
        } catch (IOException | RuntimeException e) {
            return new Layout(true, fallbackXyz, false, "not judged: " + e.getMessage());
        }
    }

    static Layout decide(double[] first, double[] second, boolean fallbackXyz) {
        boolean haveFirst = first != null;
        boolean haveSecond = second != null;
        if (haveFirst && haveSecond) {
            // Each reading puts one level as columns and the other as rows.
            double[] costs = {first[0] + second[1], first[0] + second[2], first[1] + second[0], first[2] + second[0]};
            int best = argMin(costs);
            if (!confident(costs, best)) {
                return new Layout(true, fallbackXyz, false, "the tile edges do not settle it");
            }
            String evidence = String.format(java.util.Locale.ROOT, "edge mismatch %.1f against %.1f for the next reading", costs[best], secondBest(costs, best));
            return switch (best) {
                case 0 -> new Layout(true, true, true, evidence);
                case 1 -> new Layout(true, false, true, evidence);
                case 2 -> new Layout(false, true, true, evidence);
                default -> new Layout(false, false, true, evidence);
            };
        }
        if (haveFirst || haveSecond) {
            // Only one level has neighbours (a single row or column of tiles): that level's role is still clear.
            double[] s = haveFirst ? first : second;
            int best = argMin(s);
            if (!confident(s, best)) {
                return new Layout(true, fallbackXyz, false, "the tile edges do not settle it");
            }
            String evidence = "one line of tiles";
            boolean firstIsColumns = haveFirst ? best == 0 : best != 0;
            boolean xyz = best == 0 ? fallbackXyz : best == 1;
            return new Layout(firstIsColumns, xyz, true, evidence);
        }
        return new Layout(true, fallbackXyz, false, "no neighbouring tiles to compare");
    }

    private static boolean confident(double[] costs, int best) {
        double next = secondBest(costs, best);
        return costs[best] < next * MARGIN;
    }

    private static double secondBest(double[] costs, int best) {
        double next = Double.MAX_VALUE;
        for (int i = 0; i < costs.length; i++) {
            if (i != best) {
                next = Math.min(next, costs[i]);
            }
        }
        return next;
    }

    private static int argMin(double[] values) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (values[i] < values[best]) {
                best = i;
            }
        }
        return best;
    }

    private static void list(Path zoomDir, String extension, String suffix, Set<Long> present, Map<Long, Path> files) throws IOException {
        int folders = 0;
        try (DirectoryStream<Path> outer = Files.newDirectoryStream(zoomDir)) {
            for (Path folder : outer) {
                String name = folder.getFileName().toString();
                if (!Files.isDirectory(folder) || !NUMBER.matcher(name).matches()) {
                    continue;
                }
                if (++folders > MAX_FOLDERS) {
                    break;
                }
                long a = Long.parseLong(name);
                int count = 0;
                try (DirectoryStream<Path> inner = Files.newDirectoryStream(folder)) {
                    for (Path file : inner) {
                        Matcher m = TILE_NAME.matcher(file.getFileName().toString());
                        String fileSuffix = m.matches() && m.group(2) != null ? m.group(2) : "";
                        if (!m.matches() || !m.group(3).equalsIgnoreCase(extension) || !fileSuffix.equals(suffix)) {
                            continue;
                        }
                        if (++count > MAX_FILES_PER_FOLDER) {
                            break;
                        }
                        long k = key(a, Long.parseLong(m.group(1)));
                        present.add(k);
                        files.put(k, file);
                    }
                }
            }
        }
    }

    private static long key(long a, long b) {
        return (a << 32) | (b & 0xffffffffL);
    }

    /** Up to MAX_PAIRS pairs, taken evenly through the list so that one corner of the map does not decide alone. */
    private static List<long[]> spread(List<long[]> pairs) {
        pairs.sort((p, q) -> p[0] != q[0] ? Long.compare(p[0], q[0]) : Long.compare(p[1], q[1]));
        if (pairs.size() <= MAX_PAIRS * 4) {
            return pairs;
        }
        List<long[]> out = new ArrayList<>();
        double step = (double) pairs.size() / (MAX_PAIRS * 4);
        for (int i = 0; i < MAX_PAIRS * 4; i++) {
            out.add(pairs.get((int) (i * step)));
        }
        return out;
    }

    /**
     * Mean edge mismatch of neighbouring tiles (a, b) and (a + 1, b) along the first level, or (a, b) and (a, b + 1)
     * along the second, under three readings of that level: columns (the second tile is east), rows counted from the
     * top (it is south) and rows counted from the bottom (it is north). Null if no pair had enough detail to judge.
     */
    private static double[] score(List<long[]> pairs, boolean alongFirst, Map<Long, Path> files, Map<Long, BufferedImage> images) {
        double[] sums = new double[3];
        int used = 0;
        for (long[] p : pairs) {
            if (used >= MAX_PAIRS) {
                break;
            }
            long k1 = key(p[0], p[1]);
            long k2 = alongFirst ? key(p[0] + 1, p[1]) : key(p[0], p[1] + 1);
            BufferedImage one = image(k1, files, images);
            BufferedImage two = image(k2, files, images);
            if (one == null || two == null || one.getWidth() != two.getWidth() || one.getHeight() != two.getHeight()
                    || one.getWidth() != one.getHeight()) {
                continue;
            }
            int[] right = column(one, one.getWidth() - 1);
            int[] left = column(two, 0);
            int[] bottom = row(one, one.getHeight() - 1);
            int[] top = row(two, 0);
            int[] topOfFirst = row(one, 0);
            int[] bottomOfSecond = row(two, two.getHeight() - 1);
            if (texture(right) + texture(left) + texture(bottom) + texture(top) < 4 * MIN_TEXTURE) {
                continue;
            }
            sums[0] += mismatch(right, left);
            sums[1] += mismatch(bottom, top);
            sums[2] += mismatch(topOfFirst, bottomOfSecond);
            used++;
        }
        if (used < 2) {
            return null;
        }
        return new double[] {sums[0] / used, sums[1] / used, sums[2] / used};
    }

    private static BufferedImage image(long key, Map<Long, Path> files, Map<Long, BufferedImage> images) {
        if (images.containsKey(key)) {
            return images.get(key);
        }
        BufferedImage image = null;
        Path file = files.get(key);
        if (file != null) {
            try {
                image = ImageIO.read(file.toFile());
            } catch (IOException | RuntimeException e) {
                image = null;
            }
        }
        images.put(key, image);
        return image;
    }

    private static int[] column(BufferedImage image, int x) {
        int[] out = new int[image.getHeight()];
        for (int y = 0; y < out.length; y++) {
            out[y] = image.getRGB(x, y);
        }
        return out;
    }

    private static int[] row(BufferedImage image, int y) {
        int[] out = new int[image.getWidth()];
        for (int x = 0; x < out.length; x++) {
            out[x] = image.getRGB(x, y);
        }
        return out;
    }

    /** Mean difference of two lines of pixels, over red, green and blue (0 to 255). */
    static double mismatch(int[] a, int[] b) {
        long sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += channelDiff(a[i], b[i]);
        }
        return sum / (3.0 * a.length);
    }

    /** How much a line of pixels changes along itself: low for open sea or blank areas. */
    private static double texture(int[] line) {
        long sum = 0;
        for (int i = 1; i < line.length; i++) {
            sum += channelDiff(line[i - 1], line[i]);
        }
        return line.length < 2 ? 0 : sum / (3.0 * (line.length - 1));
    }

    private static int channelDiff(int p, int q) {
        return Math.abs(((p >> 16) & 0xff) - ((q >> 16) & 0xff)) + Math.abs(((p >> 8) & 0xff) - ((q >> 8) & 0xff)) + Math.abs((p & 0xff) - (q & 0xff));
    }
}
