package com.dpl.navnotam.security;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The security log: sign-ins, failures, lockouts, account changes and database updates. It is kept in
 * the auth schema, where the database view cannot reach it, and shown to administrators only.
 */
@Service
public class AuditLog {

    private static final Logger log = LoggerFactory.getLogger("security");
    private static final int MAX_TEXT = 500;

    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String actor, String event, String target, String detail) {
        String address = currentAddress();
        // The log line has no user input past these fixed fields, and each is cut and cleaned, so it cannot forge entries.
        log.info("{} actor={} target={} address={} {}", event, clean(actor), clean(target), address, clean(detail));
        try {
            jdbc.update("INSERT INTO auth.audit_event (actor, address, event, target, detail) VALUES (?, ?, ?, ?, ?)",
                    cut(actor), address, event, cut(target), cut(detail));
        } catch (RuntimeException e) {
            log.error("Could not write the security log", e);
        }
    }

    /** Newest first, a page at a time. */
    public List<Map<String, Object>> recent(int limit, Long beforeId) {
        int size = Math.max(1, Math.min(limit, 500));
        String sql = "SELECT id, at, actor, address, event, target, detail FROM auth.audit_event "
                + (beforeId == null ? "" : "WHERE id < ? ") + "ORDER BY id DESC LIMIT " + size;
        Object[] args = beforeId == null ? new Object[0] : new Object[] {beforeId};
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            Timestamp at = rs.getTimestamp("at");
            row.put("at", at == null ? null : at.toInstant().toString());
            row.put("actor", rs.getString("actor"));
            row.put("address", rs.getString("address"));
            row.put("event", rs.getString("event"));
            row.put("target", rs.getString("target"));
            row.put("detail", rs.getString("detail"));
            return row;
        }, args);
    }

    static String currentAddress() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            return request.getRemoteAddr();
        }
        return null;
    }

    private static String cut(String value) {
        return value == null ? null : value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value;
    }

    private static String clean(String value) {
        return value == null ? "-" : cut(value).replaceAll("[\\p{Cntrl}]", "_");
    }
}
