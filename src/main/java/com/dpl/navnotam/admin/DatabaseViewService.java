package com.dpl.navnotam.admin;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Read-only view of this application's database schema. Every query runs in a read-only transaction,
 * so PostgreSQL itself refuses any write. Table and column names only reach SQL after being matched
 * against the catalog, and there is no way to submit SQL text.
 */
@Service
public class DatabaseViewService {

    private static final int MAX_CELL_CHARS = 2000;
    private static final int MAX_PAGE = 200;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate readOnly;

    public DatabaseViewService(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    private <T> T read(Supplier<T> query) {
        return readOnly.execute(status -> query.get());
    }

    public Map<String, Object> overview() {
        return read(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("schema", schema());
            body.put("database", jdbc.getJdbcTemplate().queryForObject("SELECT current_database()", String.class));
            body.put("version", jdbc.getJdbcTemplate().queryForObject("SELECT split_part(version(), ' on ', 1)", String.class));
            body.put("size", jdbc.getJdbcTemplate().queryForObject("SELECT pg_size_pretty(pg_database_size(current_database()))", String.class));
            List<Map<String, Object>> tables = new ArrayList<>();
            for (Map<String, Object> row : jdbc.queryForList("""
                    SELECT t.table_name AS name, t.table_type AS kind,
                           CASE WHEN t.table_type = 'BASE TABLE' THEN pg_size_pretty(pg_total_relation_size(quote_ident(t.table_schema) || '.' || quote_ident(t.table_name))) END AS size,
                           (SELECT count(*) FROM information_schema.columns c WHERE c.table_schema = t.table_schema AND c.table_name = t.table_name) AS columns
                    FROM information_schema.tables t WHERE t.table_schema = current_schema() ORDER BY t.table_type, t.table_name
                    """, Map.of())) {
                Map<String, Object> table = new LinkedHashMap<>(row);
                table.put("rows", countRows((String) row.get("name")));
                tables.add(table);
            }
            body.put("tables", tables);
            return body;
        });
    }

    public Map<String, Object> structure(String table) {
        return read(() -> {
            requireTable(table);
            MapSqlParameterSource params = new MapSqlParameterSource("table", table);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", table);
            body.put("columns", jdbc.queryForList("""
                    SELECT c.ordinal_position AS position, c.column_name AS name,
                           CASE WHEN c.data_type = 'USER-DEFINED' THEN c.udt_name WHEN c.data_type = 'ARRAY' THEN substr(c.udt_name, 2) || '[]' ELSE c.data_type END AS type,
                           c.character_maximum_length AS length, c.is_nullable AS nullable, c.column_default AS default_value,
                           c.is_generated AS generated, c.generation_expression AS expression,
                           (SELECT string_agg(kind, ', ') FROM (
                                SELECT CASE con.contype WHEN 'p' THEN 'Primary key' WHEN 'u' THEN 'Unique'
                                       WHEN 'f' THEN 'References ' || confrelid::regclass::text END AS kind
                                FROM pg_constraint con JOIN pg_attribute att ON att.attrelid = con.conrelid AND att.attnum = ANY(con.conkey)
                                WHERE con.conrelid = (quote_ident(c.table_schema) || '.' || quote_ident(c.table_name))::regclass
                                  AND att.attname = c.column_name AND con.contype IN ('p', 'u', 'f')) k) AS key_info
                    FROM information_schema.columns c
                    WHERE c.table_schema = current_schema() AND c.table_name = :table ORDER BY c.ordinal_position
                    """, params));
            body.put("indexes", jdbc.queryForList(
                    "SELECT indexname AS name, indexdef AS definition FROM pg_indexes WHERE schemaname = current_schema() AND tablename = :table ORDER BY indexname", params));
            body.put("constraints", jdbc.queryForList("""
                    SELECT conname AS name, pg_get_constraintdef(oid) AS definition FROM pg_constraint
                    WHERE conrelid = (quote_ident(current_schema()) || '.' || quote_ident(:table))::regclass ORDER BY conname
                    """, params));
            body.put("viewDefinition", jdbc.queryForList("""
                    SELECT view_definition FROM information_schema.views WHERE table_schema = current_schema() AND table_name = :table
                    """, params, String.class).stream().findFirst().orElse(null));
            return body;
        });
    }

    public Map<String, Object> rows(String table, int offset, int limit, String sort, boolean descending, String filterColumn, String filterText) {
        return read(() -> {
            requireTable(table);
            List<Map<String, Object>> columns = jdbc.queryForList("""
                    SELECT column_name AS name, udt_name AS type FROM information_schema.columns
                    WHERE table_schema = current_schema() AND table_name = :table ORDER BY ordinal_position
                    """, new MapSqlParameterSource("table", table));
            List<String> names = columns.stream().map(c -> (String) c.get("name")).toList();
            List<String> selects = new ArrayList<>();
            for (Map<String, Object> column : columns) {
                String quoted = quote((String) column.get("name"));
                String asText = "geometry".equals(column.get("type")) ? "ST_AsText(" + quoted + ", 5)" : quoted + "::text";
                selects.add("left(" + asText + ", " + (MAX_CELL_CHARS + 1) + ")");
            }

            MapSqlParameterSource params = new MapSqlParameterSource();
            String where = "";
            if (filterText != null && !filterText.isBlank()) {
                String literal = filterText.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
                params.addValue("text", "%" + literal + "%");
                if (filterColumn != null && !filterColumn.isBlank()) {
                    requireIn(names, filterColumn);
                    where = " WHERE " + quote(filterColumn) + "::text ILIKE :text";
                } else {
                    where = " WHERE t::text ILIKE :text";
                }
            }
            String order = "";
            if (sort != null && !sort.isBlank()) {
                requireIn(names, sort);
                order = " ORDER BY " + quote(sort) + (descending ? " DESC" : " ASC") + " NULLS LAST";
            }
            int pageSize = Math.max(1, Math.min(limit, MAX_PAGE));
            params.addValue("limit", pageSize).addValue("offset", Math.max(offset, 0));
            List<List<String>> rows = jdbc.query(
                    "SELECT " + String.join(", ", selects) + " FROM " + quote(table) + " t" + where + order + " LIMIT :limit OFFSET :offset",
                    params, (rs, n) -> {
                        List<String> row = new ArrayList<>(names.size());
                        for (int i = 1; i <= names.size(); i++) {
                            row.add(rs.getString(i));
                        }
                        return row;
                    });
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("columns", names);
            body.put("rows", rows);
            body.put("total", jdbc.queryForObject("SELECT count(*) FROM " + quote(table) + " t" + where, params, Long.class));
            body.put("offset", Math.max(offset, 0));
            body.put("limit", pageSize);
            body.put("maxCellChars", MAX_CELL_CHARS);
            return body;
        });
    }

    private String schema() {
        return jdbc.getJdbcTemplate().queryForObject("SELECT current_schema()", String.class);
    }

    private long countRows(String table) {
        Long count = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM " + quote(table), Long.class);
        return count == null ? 0 : count;
    }

    private void requireTable(String table) {
        Long found = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = :table",
                new MapSqlParameterSource("table", table), Long.class);
        if (found == null || found == 0) {
            throw new IllegalArgumentException("No such table.");
        }
    }

    private static void requireIn(List<String> names, String name) {
        if (!names.contains(name)) {
            throw new IllegalArgumentException("No such column.");
        }
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}
