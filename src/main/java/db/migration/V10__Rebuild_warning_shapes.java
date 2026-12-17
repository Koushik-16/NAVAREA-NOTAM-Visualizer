package db.migration;

import com.dpl.navnotam.parse.GeometryBuilder;
import com.dpl.navnotam.parse.ParsedArea;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Draws the stored warnings again with the corrected reading of their texts: several labelled areas are no longer
 * joined into one outline, corners labelled A. B. C. make an area, positions broken over a line or run into their
 * number are read right, and crossed outlines are put in order, with a note. A warning whose shapes come out the same
 * keeps them as they are, and so does one whose text gives no positions (placed by its aerodrome, or by S-124 data).
 */
public class V10__Rebuild_warning_shapes extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        try (Statement s = connection.createStatement()) {
            s.execute("ALTER TABLE navnotam.warning_area ADD COLUMN IF NOT EXISTS note TEXT");
        }
        Map<Long, String> stored = new LinkedHashMap<>();
        try (Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery("SELECT warning_id, shape, radius_nm, vertices::text FROM navnotam.warning_area ORDER BY warning_id, seq")) {
            while (rs.next()) {
                double radius = rs.getDouble(3);
                stored.merge(rs.getLong(1), key(rs.getString(2), rs.wasNull() ? null : radius, V4__Great_circle_edges.vertices(rs.getString(4))), String::concat);
            }
        }
        Map<Long, List<ParsedArea>> redrawn = new LinkedHashMap<>();
        try (Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT w.id, w.body FROM navnotam.warning w
                     WHERE NOT EXISTS (SELECT 1 FROM navnotam.warning_source x JOIN navnotam.source_document d ON d.id = x.document_id
                                       WHERE x.warning_id = w.id AND d.file_format ILIKE ANY (ARRAY['%124%', '%gml%', '%xml%']))
                     """)) {
            while (rs.next()) {
                List<ParsedArea> areas = GeometryBuilder.build(rs.getString(2));
                StringBuilder now = new StringBuilder();
                areas.forEach(a -> now.append(key(a.shape().name(), a.radiusNm(), a.vertices())));
                if (!areas.isEmpty() && !now.toString().equals(stored.get(rs.getLong(1)))) {
                    redrawn.put(rs.getLong(1), areas);
                }
            }
        }
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM navnotam.warning_area WHERE warning_id = ?");
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO navnotam.warning_area (warning_id, seq, label, shape, radius_nm, location_source, vertices, note, geom)
                     VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, """ + ParsedArea.GEOMETRY_OF_PARAMETER + ")")) {
            for (Map.Entry<Long, List<ParsedArea>> entry : redrawn.entrySet()) {
                delete.setLong(1, entry.getKey());
                delete.executeUpdate();
                int seq = 0;
                for (ParsedArea area : entry.getValue()) {
                    insert.setLong(1, entry.getKey());
                    insert.setInt(2, seq++);
                    insert.setString(3, area.label());
                    insert.setString(4, area.shape().name());
                    insert.setObject(5, area.radiusNm(), Types.DOUBLE);
                    insert.setString(6, area.source().name());
                    insert.setString(7, json(area.vertices()));
                    insert.setString(8, area.note());
                    insert.setString(9, area.wkt());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
    }

    private static String key(String shape, Double radius, List<double[]> vertices) {
        StringBuilder out = new StringBuilder(shape).append(radius == null ? "" : String.format(Locale.ROOT, "%.4f", radius));
        vertices.forEach(v -> out.append(String.format(Locale.ROOT, " %.5f,%.5f", v[0], v[1])));
        return out.append(';').toString();
    }

    private static String json(List<double[]> vertices) {
        List<String> out = new ArrayList<>();
        vertices.forEach(v -> out.add(String.format(Locale.ROOT, "[%.7f, %.7f]", v[0], v[1])));
        return "[" + String.join(", ", out) + "]";
    }
}
