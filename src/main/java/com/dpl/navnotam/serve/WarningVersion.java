package com.dpl.navnotam.serve;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A short text that changes whenever the stored warnings do, so answers made from them can be kept until then. It is
 * read from the database at most once a second, whoever changed it (this server or another one on the same database).
 */
@Component
public class WarningVersion {

    private static final long CHECK_EVERY_MS = 1000;

    private final JdbcTemplate jdbc;
    private volatile String version = "";
    private volatile long checked;

    public WarningVersion(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String current() {
        if (System.currentTimeMillis() - checked > CHECK_EVERY_MS) {
            synchronized (this) {
                if (System.currentTimeMillis() - checked > CHECK_EVERY_MS) {
                    read();
                }
            }
        }
        return version;
    }

    /** Called after this server stored something, so that the next answer is already the new one. */
    public synchronized void changed() {
        read();
    }

    private void read() {
        version = jdbc.queryForObject("""
                SELECT concat_ws('-', (SELECT count(*) FROM warning), (SELECT coalesce(sum(revision), 0) FROM warning),
                    (SELECT extract(epoch FROM max(greatest(last_seen, cancelled_at)))::numeric(16, 3) FROM warning),
                    (SELECT count(valid_to) FROM warning), (SELECT count(*) FROM warning_area), (SELECT coalesce(max(id), 0) FROM warning_area))
                """, String.class);
        checked = System.currentTimeMillis();
    }
}
