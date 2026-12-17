package com.dpl.navnotam.search;

import com.dpl.navnotam.config.AppProperties;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Read side. Results are served from indexes, and map GeoJSON is assembled inside PostgreSQL. */
@Service
public class WarningQueryService {

    public enum Sort { RECENT, SEVERITY }

    public record Page(List<Map<String, Object>> items, String nextCursor) {
    }

    private static final String LIST_COLUMNS = """
            w.id, w.warning_type, w.identifier, w.severity, w.category, w.subject, w.place, w.general_area,
            w.location_icao, w.location_name, w.navarea, w.issuing_country, w.countries, w.issued_at, w.valid_from, w.valid_to,
            w.valid_to_estimated, w.permanent, w.cancelled_by, w.area_count, w.severity_rank, w.sort_time, w.navtex_ids,
            left(w.body, 220) AS snippet,
            (SELECT ST_Extent(wa.geom)::text FROM warning_area wa WHERE wa.warning_id = w.id) AS extent_box,
            """ + WarningFilter.STATUS_SQL + " AS status";

    private final NamedParameterJdbcTemplate jdbc;
    private final AppProperties properties;

    /** For the health check: whether the database answers at all. */
    public boolean databaseReachable() {
        try {
            Integer one = jdbc.getJdbcTemplate().queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (org.springframework.dao.DataAccessException e) {
            return false;
        }
    }

    public WarningQueryService(NamedParameterJdbcTemplate jdbc, AppProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Keyset pagination: going deeper costs the same as the first page, unlike OFFSET. */
    public Page list(WarningFilter filter, Sort sort, String cursor, int size) {
        int limit = Math.max(1, Math.min(size, properties.query().maxPageSize()));
        MapSqlParameterSource params = new MapSqlParameterSource("limit", limit + 1);
        String where = filter.toSql(params);
        String after = cursor == null || cursor.isBlank() ? "" : " AND " + cursorCondition(cursor, sort, params);
        String order = sort == Sort.SEVERITY
                ? "w.severity_rank DESC, w.sort_time DESC NULLS LAST, w.id DESC"
                : "w.sort_time DESC NULLS LAST, w.id DESC";
        String sql = "SELECT " + LIST_COLUMNS + " FROM warning w WHERE " + where + after
                + " ORDER BY " + order + " LIMIT :limit";

        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> cursors = new ArrayList<>();
        jdbc.query(sql, params, (RowCallbackHandler) rs -> {
            rows.add(listItem(rs));
            cursors.add(encodeCursor(rs.getInt("severity_rank"), instant(rs, "sort_time"), rs.getLong("id")));
        });
        if (rows.size() > limit) {
            rows.remove(limit);
            return new Page(rows, cursors.get(limit - 1));
        }
        return new Page(rows, null);
    }

    /**
     * Counts per filter option. A dimension with a selection is counted as if that selection were
     * off, so choosing "High" still shows how many a second choice such as "Critical" would add.
     */
    public Map<String, Object> facets(WarningFilter filter, MapExclusions exclusions) {
        Map<String, Map<String, Long>> grouped = facetCounts(filter);
        if (exclusions.mapBounds() != null) {
            MapExclusions boundsOnly = new MapExclusions(List.of(), List.of(), null, exclusions.mapBounds(), List.of());
            MapSqlParameterSource params = new MapSqlParameterSource();
            String where = filter.toSql(params);
            Long inside = jdbc.queryForObject("SELECT count(*) FROM warning w WHERE " + where
                    + " AND EXISTS (SELECT 1 FROM warning_area a WHERE a.warning_id = w.id" + boundsOnly.sql("w", "a") + ")", params, Long.class);
            grouped.get("total").put("mapped", inside);
        }
        Map<String, List<String>> selections = Map.of("type", filter.types(), "country", filter.countries(),
                "severity", filter.severities(), "category", filter.categories(), "status", filter.statuses());
        selections.forEach((facet, selected) -> {
            if (!selected.isEmpty()) {
                grouped.put(facet, facetCounts(filter.without(facet)).get(facet));
            }
        });
        return new LinkedHashMap<>(grouped);
    }

    /** The bounding box of every shape matching the filter, as [west, south, east, north]. */
    public Optional<double[]> extent(WarningFilter filter, MapExclusions exclusions) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = filter.toSql(params);
        List<double[]> rows = jdbc.query("""
                SELECT ST_XMin(e) AS west, ST_YMin(e) AS south, ST_XMax(e) AS east, ST_YMax(e) AS north
                FROM (SELECT ST_Extent(a.geom) AS e FROM warning w JOIN warning_area a ON a.warning_id = w.id WHERE """
                + " " + where + exclusions.sql("w", "a") + ") x WHERE e IS NOT NULL", params, (rs, n) -> new double[] {
                rs.getDouble("west"), rs.getDouble("south"), rs.getDouble("east"), rs.getDouble("north")});
        return rows.stream().findFirst();
    }

    private Map<String, Map<String, Long>> facetCounts(WarningFilter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = filter.toSql(params);
        String sql = "WITH f AS MATERIALIZED (SELECT w.warning_type, w.severity, w.category, w.countries, w.area_count, ("
                + WarningFilter.STATUS_SQL + ") AS status FROM warning w WHERE " + where + """
                )
                SELECT 'total' AS facet, 'all' AS value, count(*) AS n FROM f
                UNION ALL SELECT 'total', 'mapped', count(*) FROM f WHERE area_count > 0
                UNION ALL SELECT 'type', warning_type, count(*) FROM f GROUP BY 2
                UNION ALL SELECT 'severity', severity, count(*) FROM f GROUP BY 2
                UNION ALL SELECT 'category', category, count(*) FROM f GROUP BY 2
                UNION ALL SELECT 'status', status, count(*) FROM f GROUP BY 2
                UNION ALL SELECT 'country', c, count(*) FROM f, unnest(countries) AS c GROUP BY 2
                """;
        Map<String, Map<String, Long>> grouped = new LinkedHashMap<>();
        for (String facet : List.of("total", "type", "severity", "category", "status", "country")) {
            grouped.put(facet, new LinkedHashMap<>());
        }
        jdbc.query(sql, params, (RowCallbackHandler) rs ->
                grouped.get(rs.getString("facet")).put(rs.getString("value"), rs.getLong("n")));
        return grouped;
    }

    /** All countries ever stored, for the filter's options. */
    public List<String> knownCountries() {
        return jdbc.getJdbcTemplate().queryForList(
                "SELECT DISTINCT unnest(countries) AS c FROM warning ORDER BY c", String.class);
    }

    public Optional<Map<String, Object>> detail(long id) {
        MapSqlParameterSource params = new MapSqlParameterSource("id", id);
        List<Map<String, Object>> found = jdbc.query("SELECT " + LIST_COLUMNS + """
                , w.body, w.fir, w.series, w.q_code, w.schedule, w.lower_limit, w.upper_limit, w.cancelled_at, w.revision, w.charts,
                  w.first_seen, w.last_seen
                FROM warning w WHERE w.id = :id
                """, params, (rs, n) -> {
            Map<String, Object> item = listItem(rs);
            item.remove("snippet");
            item.put("body", rs.getString("body"));
            item.put("fir", rs.getString("fir"));
            item.put("series", rs.getString("series"));
            item.put("qCode", rs.getString("q_code"));
            item.put("schedule", rs.getString("schedule"));
            item.put("lowerLimit", rs.getString("lower_limit"));
            item.put("upperLimit", rs.getString("upper_limit"));
            item.put("charts", rs.getString("charts"));
            item.put("cancelledAt", instant(rs, "cancelled_at"));
            item.put("revision", rs.getInt("revision"));
            item.put("firstSeen", instant(rs, "first_seen"));
            item.put("lastSeen", instant(rs, "last_seen"));
            return item;
        });
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> warning = found.get(0);
        warning.put("areas", jdbc.query("""
                SELECT id, label, shape, radius_nm, location_source, note, vertices::text AS vertices, ST_AsGeoJSON(geom, 6) AS geometry,
                       CASE WHEN shape IN ('POLYGON', 'CIRCLE') THEN ST_Area(geom::geography) / 1000000 END AS area_km2
                FROM warning_area WHERE warning_id = :id ORDER BY seq
                """, params, (rs, n) -> {
            Map<String, Object> area = new LinkedHashMap<>();
            area.put("id", rs.getLong("id"));
            area.put("label", rs.getString("label"));
            area.put("shape", rs.getString("shape"));
            area.put("radiusNm", rs.getObject("radius_nm"));
            area.put("locationSource", rs.getString("location_source"));
            area.put("vertices", rs.getString("vertices"));
            area.put("note", rs.getString("note"));
            area.put("geometry", rs.getString("geometry"));
            area.put("areaKm2", rs.getObject("area_km2"));
            return area;
        }));
        warning.put("sources", jdbc.query("""
                SELECT d.id, d.filename, d.document_date, d.ingested_at, s.start_offset, s.end_offset, d.stored_path, d.source_name, d.folder_path
                FROM warning_source s JOIN source_document d ON d.id = s.document_id
                WHERE s.warning_id = :id ORDER BY d.document_date DESC NULLS LAST, d.id DESC
                """, params, (rs, n) -> {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("documentId", rs.getLong("id"));
            source.put("filename", rs.getString("filename"));
            source.put("documentDate", instant(rs, "document_date"));
            source.put("ingestedAt", instant(rs, "ingested_at"));
            source.put("startOffset", rs.getInt("start_offset"));
            source.put("endOffset", rs.getInt("end_offset"));
            source.put("hasOriginal", rs.getString("stored_path") != null);
            source.put("source", rs.getString("source_name"));
            source.put("folderPath", rs.getString("folder_path"));
            return source;
        }));
        warning.put("revisions", jdbc.query("""
                SELECT revision, body, valid_from, valid_to, replaced_at FROM warning_revision
                WHERE warning_id = :id ORDER BY revision DESC
                """, params, (rs, n) -> {
            Map<String, Object> revision = new LinkedHashMap<>();
            revision.put("revision", rs.getInt("revision"));
            revision.put("body", rs.getString("body"));
            revision.put("validFrom", instant(rs, "valid_from"));
            revision.put("validTo", instant(rs, "valid_to"));
            revision.put("replacedAt", instant(rs, "replaced_at"));
            return revision;
        }));
        return Optional.of(warning);
    }

    /** Warnings under a map click, shared by the WMS and vector display modes. */
    public List<Map<String, Object>> at(WarningFilter filter, MapExclusions exclusions, double lon, double lat, double toleranceDegrees) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("lon", lon).addValue("lat", lat).addValue("tolerance", Math.min(Math.max(toleranceDegrees, 0), 5));
        String where = filter.toSql(params);
        String sql = "SELECT " + LIST_COLUMNS + " FROM warning w WHERE " + where + """
                 AND EXISTS (SELECT 1 FROM warning_area a WHERE a.warning_id = w.id AND
                     a.geom && ST_Expand(ST_SetSRID(ST_MakePoint(:lon, :lat), 4326), :tolerance) AND
                     ST_DWithin(a.geom, ST_SetSRID(ST_MakePoint(:lon, :lat), 4326), :tolerance)
                """ + exclusions.sql("w", "a") + """
                     )
                ORDER BY w.severity_rank DESC, w.sort_time DESC NULLS LAST LIMIT 25
                """;
        return jdbc.query(sql, params, (rs, n) -> listItem(rs));
    }

    public String geoJson(WarningFilter filter, MapExclusions exclusions, int maxFeatures) {
        MapSqlParameterSource params = new MapSqlParameterSource("limit", maxFeatures);
        String where = filter.toSql(params);
        String sql = """
                SELECT json_build_object('type', 'FeatureCollection', 'features', COALESCE(json_agg(f.feature), '[]'::json))::text
                FROM (
                    SELECT json_build_object(
                        'type', 'Feature', 'id', a.id,
                        'geometry', ST_AsGeoJSON(a.geom, 5)::json,
                        'properties', json_build_object(
                            'warningId', w.id, 'identifier', w.identifier, 'type', w.warning_type, 'severity', w.severity,
                            'category', w.category, 'label', a.label, 'shape', a.shape, 'radiusNm', a.radius_nm,
                            'locationSource', a.location_source, 'validFrom', w.valid_from, 'validTo', w.valid_to,
                            'place', w.place, 'countries', w.countries,
                            'lowerLimit', w.lower_limit, 'upperLimit', w.upper_limit)
                    ) AS feature
                    FROM warning w JOIN warning_area a ON a.warning_id = w.id
                    WHERE """ + " " + where + exclusions.sql("w", "a") + """
                    ORDER BY w.severity_rank, w.sort_time NULLS FIRST, a.id
                    LIMIT :limit
                ) f
                """;
        return jdbc.queryForObject(sql, params, String.class);
    }

    /** Streams rows to the handler so a large export is not held in memory. */
    public void export(WarningFilter filter, RowCallbackHandler handler) {
        MapSqlParameterSource params = new MapSqlParameterSource("limit", properties.query().maxExportFeatures());
        String where = filter.toSql(params);
        jdbc.query("SELECT w.identifier, w.warning_type, w.severity, w.category, w.place, w.location_icao, w.countries, "
                + "w.issued_at, w.valid_from, w.valid_to, w.permanent, w.lower_limit, w.upper_limit, w.body, "
                + "(SELECT SUM(ST_Area(wa.geom::geography)) / 1000000 FROM warning_area wa WHERE wa.warning_id = w.id AND wa.shape IN ('POLYGON', 'CIRCLE')) AS area_km2, ("
                + WarningFilter.STATUS_SQL + ") AS status FROM warning w WHERE " + where
                + " ORDER BY w.sort_time DESC NULLS LAST, w.id DESC LIMIT :limit", params, handler);
    }

    public Page documents(String cursor, int size, String nameContains) {
        int limit = Math.max(1, Math.min(size, properties.query().maxPageSize()));
        MapSqlParameterSource params = new MapSqlParameterSource("limit", limit + 1);
        List<String> conditions = new ArrayList<>();
        if (cursor != null && !cursor.isBlank()) {
            params.addValue("beforeId", parseDocumentCursor(cursor));
            conditions.add("id < :beforeId");
        }
        if (nameContains != null && !nameContains.isBlank()) {
            String literal = nameContains.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            params.addValue("name", "%" + literal + "%");
            conditions.add("(filename ILIKE :name OR folder_path ILIKE :name)");
        }
        String where = conditions.isEmpty() ? "" : "WHERE " + String.join(" AND ", conditions);
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, filename, file_format, file_size, document_date, found_count, new_count, updated_count, duplicate_count, ingested_at,
                       source_name, source_url, stored_path, folder_path
                FROM source_document """ + " " + where + " ORDER BY id DESC LIMIT :limit", params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("filename", rs.getString("filename"));
            row.put("format", rs.getString("file_format"));
            row.put("size", rs.getLong("file_size"));
            row.put("documentDate", instant(rs, "document_date"));
            row.put("found", rs.getInt("found_count"));
            row.put("created", rs.getInt("new_count"));
            row.put("updated", rs.getInt("updated_count"));
            row.put("duplicates", rs.getInt("duplicate_count"));
            row.put("ingestedAt", instant(rs, "ingested_at"));
            row.put("source", rs.getString("source_name"));
            row.put("sourceUrl", rs.getString("source_url"));
            row.put("hasOriginal", rs.getString("stored_path") != null);
            row.put("folderPath", rs.getString("folder_path"));
            return row;
        });
        if (rows.size() > limit) {
            rows = new ArrayList<>(rows.subList(0, limit));
            return new Page(rows, String.valueOf(rows.get(limit - 1).get("id")));
        }
        return new Page(rows, null);
    }

    private static long parseDocumentCursor(String cursor) {
        try {
            return Long.parseLong(cursor);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid cursor.");
        }
    }

    /** The stored path and display name of a document's original file: [path, filename]. */
    public Optional<String[]> originalFile(long id) {
        return jdbc.query("SELECT stored_path, filename FROM source_document WHERE id = :id AND stored_path IS NOT NULL",
                new MapSqlParameterSource("id", id), (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).stream().findFirst();
    }

    /** The warnings found in these documents, whether they were new or already stored. */
    public List<Long> warningIdsIn(List<Long> documentIds) {
        return jdbc.queryForList("SELECT DISTINCT warning_id FROM warning_source WHERE document_id IN (:ids)",
                new MapSqlParameterSource("ids", documentIds), Long.class);
    }

    public Optional<Map<String, Object>> documentText(long id) {
        try {
            return Optional.ofNullable(jdbc.queryForObject(
                    "SELECT id, filename, raw_text FROM source_document WHERE id = :id",
                    new MapSqlParameterSource("id", id), (rs, n) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", rs.getLong("id"));
                        row.put("filename", rs.getString("filename"));
                        row.put("text", rs.getString("raw_text"));
                        return row;
                    }));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> listItem(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getLong("id"));
        item.put("type", rs.getString("warning_type"));
        item.put("identifier", rs.getString("identifier"));
        item.put("severity", rs.getString("severity"));
        item.put("category", rs.getString("category"));
        item.put("subject", rs.getString("subject"));
        item.put("place", rs.getString("place"));
        item.put("generalArea", rs.getString("general_area"));
        item.put("locationIcao", rs.getString("location_icao"));
        item.put("locationName", rs.getString("location_name"));
        item.put("navarea", rs.getString("navarea"));
        item.put("issuingCountry", rs.getString("issuing_country"));
        Array countries = rs.getArray("countries");
        item.put("countries", countries == null ? List.of() : Arrays.asList((Object[]) countries.getArray()));
        item.put("issuedAt", instant(rs, "issued_at"));
        item.put("validFrom", instant(rs, "valid_from"));
        item.put("validTo", instant(rs, "valid_to"));
        item.put("validToEstimated", rs.getBoolean("valid_to_estimated"));
        item.put("permanent", rs.getBoolean("permanent"));
        item.put("cancelledBy", rs.getString("cancelled_by"));
        item.put("areaCount", rs.getInt("area_count"));
        item.put("navtexIds", rs.getString("navtex_ids"));
        item.put("status", rs.getString("status"));
        item.put("snippet", rs.getString("snippet"));
        item.put("extent", parseBox(rs.getString("extent_box")));
        return item;
    }

    /** PostGIS writes extents as BOX(west south,east north). */
    private static double[] parseBox(String box) {
        if (box == null) {
            return null;
        }
        String[] n = box.replaceAll("[^0-9.\\-e, ]", "").trim().split("[ ,]+");
        return new double[] {Double.parseDouble(n[0]), Double.parseDouble(n[1]), Double.parseDouble(n[2]), Double.parseDouble(n[3])};
    }

    private static String encodeCursor(int rank, Instant time, long id) {
        String raw = rank + "|" + (time == null ? "" : time.toString()) + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String cursorCondition(String cursor, Sort sort, MapSqlParameterSource params) {
        String[] parts;
        int rank;
        long id;
        try {
            parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
            rank = Integer.parseInt(parts[0]);
            id = Long.parseLong(parts[2]);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid cursor.");
        }
        params.addValue("cursorId", id);
        String timeCondition;
        if (parts[1].isEmpty()) {
            timeCondition = "(w.sort_time IS NULL AND w.id < :cursorId)";
        } else {
            OffsetDateTime time;
            try {
                time = Instant.parse(parts[1]).atOffset(ZoneOffset.UTC);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid cursor.");
            }
            params.addValue("cursorTime", time, Types.TIMESTAMP_WITH_TIMEZONE);
            timeCondition = "(w.sort_time < :cursorTime OR (w.sort_time = :cursorTime AND w.id < :cursorId) OR w.sort_time IS NULL)";
        }
        if (sort == Sort.SEVERITY) {
            params.addValue("cursorRank", rank);
            return "(w.severity_rank < :cursorRank OR (w.severity_rank = :cursorRank AND " + timeCondition + "))";
        }
        return timeCondition;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        java.sql.Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
