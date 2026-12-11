package db.migration;

import com.dpl.navnotam.parse.ParsedArea;
import com.dpl.navnotam.parse.ParsedArea.LocationSource;
import com.dpl.navnotam.parse.ParsedArea.Shape;
import com.dpl.navnotam.parse.coord.CoordinateParser;
import com.dpl.navnotam.parse.coord.CoordinateParser.Position;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redraws every stored line, polygon and circle so that its edges follow great circles, as new files now
 * do. The published vertices are untouched; only the drawn and queried geometry gains points along each
 * edge. Areas given as a band of latitudes and longitudes keep their edges along parallels, recognised by
 * reading the warning's text again.
 */
public class V4__Great_circle_edges extends BaseJavaMigration {

    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?");

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        List<Object[]> updates = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT a.id, a.shape, a.label, a.radius_nm, a.location_source, a.vertices::text, w.body
                FROM navnotam.warning_area a JOIN navnotam.warning w ON w.id = a.warning_id
                WHERE a.shape IN ('POLYGON', 'LINE', 'CIRCLE')
                ORDER BY a.warning_id
                """);
             ResultSet rs = select.executeQuery()) {
            long lastBodyOf = -1;
            String lastBody = null;
            List<List<double[]>> bands = List.of();
            while (rs.next()) {
                Shape shape = Shape.valueOf(rs.getString(2));
                List<double[]> vertices = vertices(rs.getString(6));
                if (vertices.isEmpty()) {
                    continue;
                }
                double radius = rs.getDouble(4);
                Double radiusNm = rs.wasNull() ? null : radius;
                if (shape == Shape.CIRCLE && radiusNm == null) {
                    continue;
                }
                String body = rs.getString(7);
                if (!body.equals(lastBody)) {
                    lastBody = body;
                    bands = bands(body);
                }
                boolean alongParallels = shape == Shape.POLYGON && bands.stream().anyMatch(band -> sameCorners(band, vertices));
                ParsedArea area = new ParsedArea(rs.getString(3), shape, vertices, radiusNm,
                        LocationSource.valueOf(rs.getString(5)), alongParallels);
                updates.add(new Object[] {area.wkt(), rs.getLong(1)});
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE navnotam.warning_area SET geom = ST_MakeValid(ST_GeomFromText(?, 4326)) WHERE id = ?")) {
            int pending = 0;
            for (Object[] row : updates) {
                update.setString(1, (String) row[0]);
                update.setLong(2, (Long) row[1]);
                update.addBatch();
                if (++pending == 500) {
                    update.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) {
                update.executeBatch();
            }
        }
    }

    /** Stored vertices are [[lat, lon], ...]. */
    static List<double[]> vertices(String json) {
        List<Double> numbers = new ArrayList<>();
        Matcher m = NUMBER.matcher(json);
        while (m.find()) {
            numbers.add(Double.parseDouble(m.group()));
        }
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i + 1 < numbers.size(); i += 2) {
            out.add(new double[] {numbers.get(i), numbers.get(i + 1)});
        }
        return out;
    }

    /** The corner sets of every latitude and longitude band written in the text. */
    private static List<List<double[]>> bands(String body) {
        List<List<double[]>> bands = new ArrayList<>();
        List<double[]> current = new ArrayList<>();
        for (Position p : CoordinateParser.extract(body)) {
            if (!p.boxCorner()) {
                current.clear();
                continue;
            }
            current.add(new double[] {p.lat(), p.lon()});
            if (current.size() == 4) {
                bands.add(current);
                current = new ArrayList<>();
            }
        }
        return bands;
    }

    private static boolean sameCorners(List<double[]> band, List<double[]> vertices) {
        if (vertices.size() != 4) {
            return false;
        }
        for (double[] corner : band) {
            boolean found = vertices.stream().anyMatch(v -> Math.abs(v[0] - corner[0]) < 1e-6
                    && Math.abs(((v[1] - corner[1]) % 360 + 540) % 360 - 180) < 1e-6);
            if (!found) {
                return false;
            }
        }
        return true;
    }
}
