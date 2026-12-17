package com.dpl.navnotam.ingest;

import com.dpl.navnotam.extract.TextExtractor;
import com.dpl.navnotam.parse.ParsedArea;
import com.dpl.navnotam.parse.ParsedWarning;
import com.dpl.navnotam.parse.WarningParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Extracts, parses and stores one uploaded file. CPU-heavy work runs outside any transaction. The
 * write phase holds an advisory lock so concurrent uploads of overlapping files cannot race on the
 * deduplication check, including across several application instances.
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final long INGEST_LOCK = 0x4E41564E4F54L;

    private record Existing(long id, String contentHash, int revision, Instant sourceDate) {
    }

    /** What storing a previewed file would do with one of its warnings. */
    public enum StoreAction { NEW, UPDATE, UNCHANGED, OLDER }

    /**
     * A file read without storing anything. storedDocumentId is set when the same file, or the same text
     * in another file, is already in the database, in which case storing it would add nothing.
     */
    public record Preview(String filename, String status, String message, Long storedDocumentId, int found,
                          int newCount, int updateCount, int unchangedCount, List<Map<String, Object>> warnings) {

        static Preview problem(String filename, IngestResult.Status status, String message) {
            return new Preview(filename, status.name(), message, null, 0, 0, 0, 0, List.of());
        }
    }

    private static final int MAX_PREVIEW_WARNINGS = 5000;
    private static final int SNIPPET_CHARS = 160;

    private final TextExtractor extractor;
    private final WarningParser parser;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;
    private final OriginalFileStore originals;

    public IngestService(TextExtractor extractor, WarningParser parser, JdbcTemplate jdbc, TransactionTemplate transactions,
                         PlatformTransactionManager transactionManager, OriginalFileStore originals) {
        this.extractor = extractor;
        this.parser = parser;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.originals = originals;
    }

    public IngestResult ingest(String filename, byte[] bytes) {
        return ingest(filename, bytes, null, null, null, null);
    }

    private static final int STORE_ATTEMPTS = 3;

    /**
     * Runs the storing transaction again when it failed for a passing reason: a deadlock with another upload,
     * a lock wait that timed out, or a database connection lost or not yet available. The transaction rolled
     * back completely and repeats its duplicate checks under the lock, so a second attempt can never store
     * anything twice. Other failures are not retried.
     */
    static IngestResult storeWithRetry(java.util.function.Supplier<IngestResult> attempt) {
        for (int i = 1; ; i++) {
            try {
                return attempt.get();
            } catch (org.springframework.dao.TransientDataAccessException | org.springframework.dao.RecoverableDataAccessException
                     | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
                if (i >= STORE_ATTEMPTS) {
                    throw e;
                }
                log.warn("Storing failed for a passing reason, attempt {} of {}: {}", i, STORE_ATTEMPTS, e.getMessage());
                try {
                    Thread.sleep(500L * i);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Stores the warnings and then the original file. Repeats of a file with no saved original fill that gap. */
    public IngestResult ingest(String filename, byte[] bytes, String source, String sourceUrl, String uploadedBy) {
        return ingest(filename, bytes, source, sourceUrl, uploadedBy, null);
    }

    /**
     * As above, for a file that was part of a folder uploaded whole: folderPath is where it sat in that folder,
     * such as "2026/July/HA16.txt", and is kept with the document.
     */
    public IngestResult ingest(String filename, byte[] bytes, String source, String sourceUrl, String uploadedBy, String folderPath) {
        IngestResult result = process(filename, bytes, uploadedBy);
        String folder = folderPath == null ? null : cleanFolderPath(folderPath);
        if (result.documentId() != null && folder != null && !folder.isEmpty() && result.status() == IngestResult.Status.INGESTED) {
            jdbc.update("UPDATE source_document SET folder_path = ? WHERE id = ? AND folder_path IS NULL", folder, result.documentId());
        }
        if (result.documentId() == null) {
            return result;
        }
        try {
            String missing = jdbc.queryForObject("SELECT stored_path FROM source_document WHERE id = ?", String.class, result.documentId());
            if (missing == null || originals.find(missing).isEmpty()) {
                String sourceName = OriginalFileStore.cleanSource(source);
                String path = originals.save(sourceName, result.filename(), bytes);
                jdbc.update("UPDATE source_document SET stored_path = ?, source_name = ?, source_url = COALESCE(?, source_url) WHERE id = ?",
                        path, sourceName, sourceUrl, result.documentId());
            }
        } catch (java.io.IOException | RuntimeException e) {
            log.error("Could not keep the original of {}", result.filename(), e);
            return new IngestResult(result.filename(), result.status(), "The warnings were stored, but the original file could not be saved. See the server log.",
                    result.documentId(), result.found(), result.created(), result.updated(), result.duplicates());
        }
        return result;
    }

    /**
     * Reads a file exactly as {@link #ingest} would and says, for each warning, what storing it would do.
     * Nothing is written: the database is only read, inside a read-only transaction that PostgreSQL itself
     * enforces, and the file is not kept.
     */
    public Preview preview(String filename, byte[] bytes) {
        String name = cleanName(filename);
        try {
            TextExtractor.Extraction extraction = extractor.extract(name, bytes);
            if (extraction.text() == null || extraction.text().isBlank()) {
                return Preview.problem(name, IngestResult.Status.NO_TEXT,
                        "No text found. This looks like a scan, and OCR found no text in it (or OCR is not set up: .dev\\tessdata\\eng.traineddata).");
            }
            WarningParser.ParsedDocument document = extraction.format() == TextExtractor.Format.S124
                    ? parser.parseS124(extraction.text()) : parser.parse(extraction.text());
            if (document.warnings().isEmpty()) {
                return Preview.problem(name, IngestResult.Status.NO_WARNINGS,
                        "The text was read, but no NAVAREA or NOTAM warning was recognised in it.");
            }
            String fileHash = WarningParser.sha256(bytes);
            String textHash = WarningParser.sha256(document.normalizedText());
            return readOnly.execute(status -> describe(name, fileHash, textHash, document));
        } catch (TextExtractor.UnsupportedFileException e) {
            return Preview.problem(name, IngestResult.Status.UNSUPPORTED, e.getMessage());
        } catch (Exception e) {
            log.error("Preview failed for {}", name, e);
            return Preview.problem(name, IngestResult.Status.FAILED, "The file could not be read. See the server log.");
        }
    }

    private Preview describe(String name, String fileHash, String textHash, WarningParser.ParsedDocument document) {
        Long storedDocument = findDocument("file_sha256", fileHash);
        if (storedDocument == null) {
            storedDocument = findDocument("text_sha256", textHash);
        }
        Map<String, ParsedWarning> unique = new LinkedHashMap<>();
        for (ParsedWarning warning : document.warnings()) {
            unique.putIfAbsent(warning.naturalKey, warning);
        }
        Map<String, Existing> existing = loadExisting(unique.keySet());
        List<ParsedWarning> shown = new ArrayList<>(unique.values());
        if (shown.size() > MAX_PREVIEW_WARNINGS) {
            shown = shown.subList(0, MAX_PREVIEW_WARNINGS);
        }

        List<String> wkts = new ArrayList<>();
        for (ParsedWarning warning : shown) {
            for (ParsedArea area : warning.areas) {
                wkts.add(area.wkt());
            }
        }
        List<Object[]> shapes = shapes(wkts);

        Instant now = Instant.now();
        int newCount = 0;
        int updateCount = 0;
        int unchangedCount = 0;
        int nextId = -1;
        int shapeIndex = 0;
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (ParsedWarning warning : unique.values()) {
            Existing known = existing.get(warning.naturalKey);
            StoreAction action = known == null ? StoreAction.NEW
                    : known.contentHash().equals(warning.contentHash) ? StoreAction.UNCHANGED
                    : isNewer(document.documentDate(), warning, known) ? StoreAction.UPDATE : StoreAction.OLDER;
            switch (action) {
                case NEW -> newCount++;
                case UPDATE -> updateCount++;
                default -> unchangedCount++;
            }
            if (warnings.size() >= shown.size()) {
                continue;
            }
            Map<String, Object> item = previewItem(warning, now, nextId--);
            item.put("storeAction", action.name());
            item.put("storedId", known == null ? null : known.id());
            List<Map<String, Object>> areas = new ArrayList<>();
            double[] extent = null;
            for (ParsedArea area : warning.areas) {
                Object[] shape = shapes.get(shapeIndex++);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", nextId--);
                out.put("label", area.label());
                out.put("shape", area.shape().name());
                out.put("radiusNm", area.radiusNm());
                out.put("locationSource", area.source().name());
                out.put("vertices", verticesJson(area));
                out.put("geometry", shape[0]);
                out.put("areaKm2", area.shape() == ParsedArea.Shape.POLYGON || area.shape() == ParsedArea.Shape.CIRCLE ? shape[1] : null);
                areas.add(out);
                double[] box = (double[]) shape[2];
                extent = extent == null ? box.clone() : new double[] {Math.min(extent[0], box[0]), Math.min(extent[1], box[1]),
                        Math.max(extent[2], box[2]), Math.max(extent[3], box[3])};
            }
            item.put("areas", areas);
            item.put("areaCount", areas.size());
            item.put("extent", extent == null ? null : Arrays.asList(extent[0], extent[1], extent[2], extent[3]));
            warnings.add(item);
        }
        String status = storedDocument != null ? "ALREADY_STORED" : "READY";
        String message = storedDocument != null ? "This content is already in the database, so storing it would add nothing."
                : unique.size() > shown.size() ? "Only the first " + shown.size() + " of " + unique.size() + " warnings are shown." : null;
        return new Preview(name, status, message, storedDocument, unique.size(), newCount, updateCount, unchangedCount, warnings);
    }

    /** GeoJSON, area in km² and bounding box for each WKT, made valid exactly as storing would make them. */
    private List<Object[]> shapes(List<String> wkts) {
        if (wkts.isEmpty()) {
            return List.of();
        }
        return jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    SELECT ST_AsGeoJSON(g.geom, 6) AS geometry, ST_Area(g.geom::geography) / 1000000 AS area_km2,
                           ST_XMin(g.geom) AS w, ST_YMin(g.geom) AS s, ST_XMax(g.geom) AS e, ST_YMax(g.geom) AS n
                    FROM unnest(?::text[]) WITH ORDINALITY AS t(wkt, ord)
                    CROSS JOIN LATERAL (SELECT """ + ParsedArea.geometrySql("t.wkt") + """
                     AS geom) g
                    ORDER BY t.ord
                    """);
            ps.setArray(1, textArray(ps, wkts));
            return ps;
        }, (rs, i) -> new Object[] {rs.getString("geometry"), rs.getDouble("area_km2"),
                new double[] {rs.getDouble("w"), rs.getDouble("s"), rs.getDouble("e"), rs.getDouble("n")}});
    }

    /** The same fields as a stored warning's details, so the page shows both the same way. */
    private static Map<String, Object> previewItem(ParsedWarning w, Instant now, int id) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("preview", true);
        item.put("type", w.warningType);
        item.put("identifier", w.identifier);
        item.put("severity", w.severity == null ? "INFO" : w.severity.name());
        item.put("category", w.category);
        item.put("subject", w.subject);
        item.put("place", w.place);
        item.put("generalArea", w.generalArea);
        item.put("locationIcao", w.locationIcao);
        item.put("locationName", w.locationName);
        item.put("navarea", w.navarea);
        item.put("issuingCountry", w.issuingCountry);
        item.put("countries", w.countries);
        item.put("issuedAt", text(w.issuedAt));
        item.put("validFrom", text(w.validFrom));
        item.put("validTo", text(w.validTo));
        item.put("validToEstimated", w.validToEstimated);
        item.put("permanent", w.permanent);
        item.put("cancelledBy", w.endedAtSource);
        item.put("status", status(w, now));
        String body = w.body == null ? "" : w.body;
        item.put("snippet", body.length() > SNIPPET_CHARS ? body.substring(0, SNIPPET_CHARS) : body);
        item.put("body", body);
        item.put("fir", w.fir);
        item.put("series", w.series);
        item.put("qCode", w.qCode);
        item.put("schedule", w.schedule);
        item.put("lowerLimit", w.lowerLimit);
        item.put("upperLimit", w.upperLimit);
        item.put("navtexIds", w.navtexIds);
        item.put("charts", w.charts);
        item.put("cancelledAt", null);
        item.put("revision", 0);
        item.put("sources", List.of());
        item.put("revisions", List.of());
        return item;
    }

    /** The same rules as WarningFilter.STATUS_SQL, for a warning not yet stored. */
    static String status(ParsedWarning w, Instant now) {
        if (w.endedAtSource != null) {
            return "CANCELLED";
        }
        if (w.validFrom != null && w.validFrom.isAfter(now)) {
            return "UPCOMING";
        }
        if (w.permanent) {
            return "PERMANENT";
        }
        if (w.validTo != null && w.validTo.isBefore(now)) {
            return "EXPIRED";
        }
        if (w.validFrom == null && w.validTo == null) {
            return "UNDATED";
        }
        return "ACTIVE";
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private IngestResult process(String filename, byte[] bytes, String uploadedBy) {
        String name = cleanName(filename);
        try {
            String fileHash = WarningParser.sha256(bytes);
            if (findDocument("file_sha256", fileHash) != null) {
                return duplicateFile(name, fileHash, "file_sha256");
            }

            TextExtractor.Extraction extraction = extractor.extract(name, bytes);
            if (extraction.text() == null || extraction.text().isBlank()) {
                return IngestResult.problem(name, IngestResult.Status.NO_TEXT,
                        "No text found. This looks like a scan, and OCR found no text in it (or OCR is not set up: .dev\\tessdata\\eng.traineddata).");
            }

            WarningParser.ParsedDocument document = extraction.format() == TextExtractor.Format.S124
                    ? parser.parseS124(extraction.text()) : parser.parse(extraction.text());
            if (document.warnings().isEmpty()) {
                return IngestResult.problem(name, IngestResult.Status.NO_WARNINGS,
                        "The text was read, but no NAVAREA or NOTAM warning was recognised in it.");
            }

            String textHash = WarningParser.sha256(document.normalizedText());
            return storeWithRetry(() -> transactions.execute(status -> store(name, bytes.length, extraction.format(), fileHash, textHash, document, uploadedBy)));
        } catch (TextExtractor.UnsupportedFileException e) {
            return IngestResult.problem(name, IngestResult.Status.UNSUPPORTED, e.getMessage());
        } catch (Exception e) {
            log.error("Ingest failed for {}", name, e);
            return IngestResult.problem(name, IngestResult.Status.FAILED, "The file could not be processed. See the server log.");
        }
    }

    private IngestResult store(String name, long size, TextExtractor.Format format, String fileHash, String textHash,
                               WarningParser.ParsedDocument document, String uploadedBy) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, INGEST_LOCK);

        // Checked again under the lock: another upload may have stored the same file meanwhile.
        if (findDocument("file_sha256", fileHash) != null) {
            return duplicateFile(name, fileHash, "file_sha256");
        }
        if (findDocument("text_sha256", textHash) != null) {
            return duplicateFile(name, textHash, "text_sha256");
        }

        Map<String, ParsedWarning> unique = new LinkedHashMap<>();
        for (ParsedWarning warning : document.warnings()) {
            unique.putIfAbsent(warning.naturalKey, warning);
        }
        int repeatsInFile = document.warnings().size() - unique.size();

        Map<String, Existing> existing = loadExisting(unique.keySet());
        List<ParsedWarning> toInsert = new ArrayList<>();
        List<ParsedWarning> toUpdate = new ArrayList<>();
        List<ParsedWarning> unchanged = new ArrayList<>();
        Instant now = Instant.now();
        Instant documentDate = document.documentDate();
        for (ParsedWarning warning : unique.values()) {
            Existing known = existing.get(warning.naturalKey);
            if (known == null) {
                toInsert.add(warning);
            } else if (known.contentHash().equals(warning.contentHash)) {
                unchanged.add(warning);
            } else if (isNewer(documentDate, warning, known)) {
                toUpdate.add(warning);
            } else {
                // Uploading an older document must not roll a warning back to its earlier text.
                unchanged.add(warning);
            }
        }

        Long documentId = jdbc.queryForObject("""
                INSERT INTO source_document (filename, file_format, file_size, file_sha256, text_sha256, document_date,
                                             raw_text, found_count, new_count, updated_count, duplicate_count, uploaded_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, name, format.name(), size, fileHash, textHash, timestamp(documentDate),
                document.normalizedText(), document.warnings().size(), toInsert.size(), toUpdate.size(),
                unchanged.size() + repeatsInFile, uploadedBy);

        Map<String, Long> idsByKey = new HashMap<>();
        insertWarnings(toInsert, documentDate, idsByKey);
        updateWarnings(toUpdate, existing, documentDate, idsByKey);
        for (ParsedWarning warning : unchanged) {
            idsByKey.put(warning.naturalKey, existing.get(warning.naturalKey).id());
        }
        touchUnchanged(unchanged, idsByKey, now);
        extendConfirmed(unchanged, idsByKey);
        insertAreas(toInsert, toUpdate, idsByKey);
        insertSources(unique.values(), idsByKey, documentId);
        applyCancellations(toInsert, toUpdate, idsByKey);
        markEndedAtSource(toInsert, toUpdate);

        return new IngestResult(name, IngestResult.Status.INGESTED, null, documentId, document.warnings().size(),
                toInsert.size(), toUpdate.size(), unchanged.size() + repeatsInFile);
    }

    private static boolean isNewer(Instant documentDate, ParsedWarning warning, Existing known) {
        Instant incoming = documentDate != null ? documentDate : warning.issuedAt;
        return incoming == null || known.sourceDate() == null || !incoming.isBefore(known.sourceDate());
    }

    private IngestResult duplicateFile(String name, String hash, String column) {
        Long id = findDocument(column, hash);
        return new IngestResult(name, IngestResult.Status.DUPLICATE_FILE,
                "This content is already in the database, so nothing was added.", id, 0, 0, 0, 0);
    }

    private Long findDocument(String column, String hash) {
        // Each column has its own fixed statement, so no text from anywhere becomes part of the SQL.
        String sql = switch (column) {
            case "file_sha256" -> "SELECT id FROM source_document WHERE file_sha256 = ?";
            case "text_sha256" -> "SELECT id FROM source_document WHERE text_sha256 = ?";
            default -> throw new IllegalArgumentException("Unknown hash column.");
        };
        List<Long> ids = jdbc.queryForList(sql, Long.class, hash);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private Map<String, Existing> loadExisting(java.util.Collection<String> keys) {
        Map<String, Existing> out = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "SELECT id, natural_key, content_hash, revision, source_date FROM warning WHERE natural_key = ANY(?)");
            ps.setArray(1, con.createArrayOf("text", keys.toArray()));
            return ps;
        }, rs -> {
            Timestamp source = rs.getTimestamp("source_date");
            out.put(rs.getString("natural_key"), new Existing(rs.getLong("id"), rs.getString("content_hash"),
                    rs.getInt("revision"), source == null ? null : source.toInstant()));
        });
        return out;
    }

    private void insertWarnings(List<ParsedWarning> warnings, Instant documentDate, Map<String, Long> idsByKey) {
        if (warnings.isEmpty()) {
            return;
        }
        List<Long> ids = jdbc.queryForList("SELECT nextval('warning_id_seq') FROM generate_series(1, ?)", Long.class, warnings.size());
        jdbc.batchUpdate("""
                INSERT INTO warning (id, natural_key, warning_type, identifier, series, navarea, fir, location_icao, location_name,
                    issuing_country, countries, severity, severity_rank, category, subject, q_code, place, general_area,
                    issued_at, valid_from, valid_to, valid_to_estimated, permanent, schedule, lower_limit, upper_limit,
                    body, content_hash, cancel_keys, area_count, navtex_ids, charts, source_date)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                ParsedWarning w = warnings.get(i);
                ps.setLong(1, ids.get(i));
                ps.setString(2, w.naturalKey);
                ps.setString(3, w.warningType);
                ps.setString(4, w.identifier);
                int next = bindAttributes(ps, 5, w);
                ps.setTimestamp(next, timestamp(sourceDate(documentDate, w)));
                idsByKey.put(w.naturalKey, ids.get(i));
            }

            @Override
            public int getBatchSize() {
                return warnings.size();
            }
        });
    }

    private void updateWarnings(List<ParsedWarning> warnings, Map<String, Existing> existing, Instant documentDate, Map<String, Long> idsByKey) {
        for (ParsedWarning warning : warnings) {
            Existing known = existing.get(warning.naturalKey);
            jdbc.update("""
                    INSERT INTO warning_revision (warning_id, revision, body, valid_from, valid_to)
                    SELECT id, revision, body, valid_from, valid_to FROM warning WHERE id = ?
                    """, known.id());
            jdbc.update("DELETE FROM warning_area WHERE warning_id = ?", known.id());
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        UPDATE warning SET series = ?, navarea = ?, fir = ?, location_icao = ?, location_name = ?,
                            issuing_country = ?, countries = ?, severity = ?, severity_rank = ?, category = ?, subject = ?, q_code = ?,
                            place = ?, general_area = ?, issued_at = ?, valid_from = ?, valid_to = ?, valid_to_estimated = ?, permanent = ?,
                            schedule = ?, lower_limit = ?, upper_limit = ?, body = ?, content_hash = ?, cancel_keys = ?, area_count = ?,
                            navtex_ids = ?, charts = ?, source_date = ?, revision = revision + 1, last_seen = now()
                        WHERE id = ?
                        """);
                int next = bindAttributes(ps, 1, warning);
                ps.setTimestamp(next, timestamp(sourceDate(documentDate, warning)));
                ps.setLong(next + 1, known.id());
                return ps;
            });
            idsByKey.put(warning.naturalKey, known.id());
        }
    }

    /** Binds series through charts, in the column order shared by INSERT and UPDATE. */
    private static int bindAttributes(PreparedStatement ps, int start, ParsedWarning w) throws SQLException {
        int i = start;
        ps.setString(i++, w.series);
        ps.setString(i++, w.navarea);
        ps.setString(i++, w.fir);
        ps.setString(i++, w.locationIcao);
        ps.setString(i++, w.locationName);
        ps.setString(i++, w.issuingCountry);
        ps.setArray(i++, textArray(ps, w.countries));
        ps.setString(i++, w.severity.name());
        ps.setInt(i++, w.severity.rank);
        ps.setString(i++, w.category);
        ps.setString(i++, w.subject);
        ps.setString(i++, w.qCode);
        ps.setString(i++, w.place);
        ps.setString(i++, w.generalArea);
        ps.setTimestamp(i++, timestamp(w.issuedAt));
        ps.setTimestamp(i++, timestamp(w.validFrom));
        ps.setTimestamp(i++, timestamp(w.validTo));
        ps.setBoolean(i++, w.validToEstimated);
        ps.setBoolean(i++, w.permanent);
        ps.setString(i++, w.schedule);
        ps.setString(i++, w.lowerLimit);
        ps.setString(i++, w.upperLimit);
        ps.setString(i++, w.body);
        ps.setString(i++, w.contentHash);
        ps.setArray(i++, textArray(ps, w.cancelKeys));
        ps.setInt(i++, w.areas.size());
        ps.setString(i++, w.navtexIds);
        ps.setString(i++, w.charts);
        return i;
    }

    private void touchUnchanged(List<ParsedWarning> unchanged, Map<String, Long> idsByKey, Instant now) {
        if (unchanged.isEmpty()) {
            return;
        }
        Long[] ids = unchanged.stream().map(w -> idsByKey.get(w.naturalKey)).toArray(Long[]::new);
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("UPDATE warning SET last_seen = ? WHERE id = ANY(?)");
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setArray(2, con.createArrayOf("bigint", ids));
            return ps;
        });
    }

    /**
     * A later NAVTEX listing of warnings in force that still lists a warning with no stated end confirms it is in
     * force, so its estimated end moves out to the later estimate. The text is unchanged, so this is not a revision.
     */
    private void extendConfirmed(List<ParsedWarning> unchanged, Map<String, Long> idsByKey) {
        List<Object[]> rows = new ArrayList<>();
        for (ParsedWarning warning : unchanged) {
            if ("NAVTEX".equals(warning.warningType) && warning.validToEstimated && warning.validTo != null) {
                Timestamp end = Timestamp.from(warning.validTo);
                rows.add(new Object[] {end, idsByKey.get(warning.naturalKey), end});
            }
        }
        if (!rows.isEmpty()) {
            jdbc.batchUpdate("""
                    UPDATE warning SET valid_to = ?
                    WHERE id = ? AND valid_to_estimated AND cancelled_by IS NULL AND valid_to < ?
                    """, rows);
        }
    }

    private void insertAreas(List<ParsedWarning> inserted, List<ParsedWarning> updated, Map<String, Long> idsByKey) {
        List<Object[]> rows = new ArrayList<>();
        for (List<ParsedWarning> list : List.of(inserted, updated)) {
            for (ParsedWarning warning : list) {
                int seq = 0;
                for (ParsedArea area : warning.areas) {
                    rows.add(new Object[] {idsByKey.get(warning.naturalKey), seq++, area.label(), area.shape().name(), area.radiusNm(),
                            area.source().name(), verticesJson(area), area.note(), area.wkt()});
                }
            }
        }
        if (rows.isEmpty()) {
            return;
        }
        int[] types = {Types.BIGINT, Types.INTEGER, Types.VARCHAR, Types.VARCHAR, Types.DOUBLE, Types.VARCHAR, Types.VARCHAR, Types.VARCHAR, Types.VARCHAR};
        jdbc.batchUpdate("""
                INSERT INTO warning_area (warning_id, seq, label, shape, radius_nm, location_source, vertices, note, geom)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, """ + ParsedArea.GEOMETRY_OF_PARAMETER + ")", rows, types);
    }

    private void insertSources(java.util.Collection<ParsedWarning> warnings, Map<String, Long> idsByKey, long documentId) {
        List<Object[]> rows = new ArrayList<>();
        for (ParsedWarning warning : warnings) {
            rows.add(new Object[] {idsByKey.get(warning.naturalKey), documentId, warning.startOffset, warning.endOffset});
        }
        jdbc.batchUpdate("""
                INSERT INTO warning_source (warning_id, document_id, start_offset, end_offset) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, rows);
    }

    /**
     * Marks warnings cancelled, whichever arrived first: a new warning may cancel a stored one, or a
     * newly stored warning may already have been cancelled by something ingested earlier.
     */
    private void applyCancellations(List<ParsedWarning> inserted, List<ParsedWarning> updated, Map<String, Long> idsByKey) {
        List<Long> changed = new ArrayList<>();
        for (List<ParsedWarning> list : List.of(inserted, updated)) {
            for (ParsedWarning warning : list) {
                changed.add(idsByKey.get(warning.naturalKey));
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        Long[] ids = changed.toArray(Long[]::new);
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    UPDATE warning target
                    SET cancelled_by = canceller.identifier,
                        cancelled_at = COALESCE(canceller.issued_at, canceller.valid_from, now())
                    FROM warning canceller
                    WHERE target.natural_key = ANY(canceller.cancel_keys)
                      AND target.id <> canceller.id
                      AND target.cancelled_by IS NULL
                      AND (canceller.id = ANY(?) OR target.id = ANY(?))
                    """);
            Array array = con.createArrayOf("bigint", ids);
            ps.setArray(1, array);
            ps.setArray(2, array);
            return ps;
        });
    }

    /** A source can say a warning has ended without saying when. That must not leave it looking active. */
    private void markEndedAtSource(List<ParsedWarning> inserted, List<ParsedWarning> updated) {
        List<Object[]> rows = new ArrayList<>();
        for (List<ParsedWarning> list : List.of(inserted, updated)) {
            for (ParsedWarning warning : list) {
                if (warning.endedAtSource != null) {
                    rows.add(new Object[] {warning.endedAtSource, warning.naturalKey});
                }
            }
        }
        if (!rows.isEmpty()) {
            jdbc.batchUpdate("""
                    UPDATE warning SET cancelled_by = ?, cancelled_at = COALESCE(valid_to, issued_at, valid_from, now())
                    WHERE natural_key = ? AND cancelled_by IS NULL
                    """, rows);
        }
    }

    private static Instant sourceDate(Instant documentDate, ParsedWarning warning) {
        if (documentDate != null) {
            return documentDate;
        }
        return warning.issuedAt;
    }

    static String verticesJson(ParsedArea area) {
        StringJoiner joiner = new StringJoiner(",", "[", "]");
        for (double[] vertex : area.vertices()) {
            joiner.add(String.format(Locale.ROOT, "[%.7f,%.7f]", vertex[0], vertex[1]));
        }
        return joiner.toString();
    }

    private static Array textArray(PreparedStatement ps, List<String> values) throws SQLException {
        return ps.getConnection().createArrayOf("text", values.toArray());
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    /** A relative path of at most 500 characters, with forward slashes, no control characters and no way out of its folder. */
    static String cleanFolderPath(String path) {
        StringBuilder out = new StringBuilder();
        for (String part : path.replace('\\', '/').replaceAll("\\p{Cntrl}", "").split("/")) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) {
                continue;
            }
            out.append(out.isEmpty() ? "" : "/").append(part.strip());
        }
        return out.length() > 500 ? out.substring(out.length() - 500) : out.toString();
    }

    private static String cleanName(String filename) {
        if (filename == null || filename.isBlank()) {
            return "unnamed";
        }
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

}
