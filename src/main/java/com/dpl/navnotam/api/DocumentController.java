package com.dpl.navnotam.api;

import com.dpl.navnotam.ingest.AfterStore;
import com.dpl.navnotam.ingest.IngestResult;
import com.dpl.navnotam.ingest.IngestService;
import com.dpl.navnotam.ingest.OriginalFileStore;
import com.dpl.navnotam.parse.ParsedArea;
import com.dpl.navnotam.parse.WarningParser;
import com.dpl.navnotam.search.WarningQueryService;
import com.dpl.navnotam.security.AuditLog;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api")
public class DocumentController {

    private static final int MAX_FILES_PER_REQUEST = 20;
    private static final int MAX_PASTED_CHARS = 200_000;
    private static final int MAX_URL_CHARS = 2000;

    private final IngestService ingest;
    private final WarningQueryService queries;
    private final WarningParser parser;
    private final OriginalFileStore originals;
    private final AuditLog audit;
    /** Reading files is the heaviest work here. Only this many run at once, so a burst cannot starve the server. */
    private final Semaphore fileWork = new Semaphore(Math.max(2, Runtime.getRuntime().availableProcessors() / 2), true);

    private final AfterStore afterStore;

    public DocumentController(IngestService ingest, WarningQueryService queries, WarningParser parser, OriginalFileStore originals,
                              AuditLog audit, AfterStore afterStore) {
        this.ingest = ingest;
        this.queries = queries;
        this.parser = parser;
        this.originals = originals;
        this.audit = audit;
        this.afterStore = afterStore;
    }

    /**
     * Reads files and shows what they contain, for anyone signed in. Nothing is stored: not the warnings,
     * not the file. An administrator can then store the same files with the upload below.
     */
    @PostMapping("/documents/preview")
    public List<IngestService.Preview> preview(@RequestParam("files") List<MultipartFile> files) throws IOException, InterruptedException {
        checkCount(files);
        List<IngestService.Preview> results = new ArrayList<>(files.size());
        for (MultipartFile file : files) {
            withFileWork(() -> results.add(ingest.preview(file.getOriginalFilename(), file.getBytes())));
        }
        return results;
    }

    /** Stores files in the database. Each is parsed and stored independently, with its own outcome. Administrators only. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents")
    public List<IngestResult> upload(@RequestParam("files") List<MultipartFile> files,
                                     @RequestParam(required = false) String source,
                                     @RequestParam(required = false) String sourceUrl,
                                     @RequestParam(required = false) List<String> paths,
                                     Authentication actor) throws IOException, InterruptedException {
        checkCount(files);
        String url = checkedUrl(sourceUrl);
        if (paths != null && paths.size() != files.size()) {
            throw new IllegalArgumentException("Send one folder path for each file, or none.");
        }
        List<IngestResult> results = new ArrayList<>(files.size());
        for (int index = 0; index < files.size(); index++) {
            MultipartFile file = files.get(index);
            // Where the file sat in a folder that was uploaded whole, such as "2026/July/HA16.txt".
            String folderPath = paths == null ? null : paths.get(index);
            withFileWork(() -> {
                IngestResult result = ingest.ingest(file.getOriginalFilename(), file.getBytes(), source, url, actor.getName(), folderPath);
                results.add(result);
                if (result.status() == IngestResult.Status.INGESTED) {
                    audit.record(actor.getName(), "DATABASE_UPDATED", result.filename(),
                            result.created() + " new, " + result.updated() + " updated, " + result.duplicates() + " already stored");
                }
            });
        }
        // New or changed shapes: bring the GeoServer map layer up to date now, say whether it is, and check the watches.
        if (results.stream().anyMatch(r -> r.status() == IngestResult.Status.INGESTED && r.created() + r.updated() > 0)) {
            String layer = afterStore.run();
            results.replaceAll(r -> r.status() == IngestResult.Status.INGESTED ? r.withMapLayer(layer) : r);
        }
        return results;
    }

    @GetMapping("/documents")
    public Map<String, Object> documents(@RequestParam(required = false) String cursor,
                                         @RequestParam(defaultValue = "30") int size,
                                         @RequestParam(required = false) String q) {
        WarningQueryService.Page page = queries.documents(cursor, size, q);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", page.items());
        body.put("nextCursor", page.nextCursor());
        return body;
    }

    @GetMapping("/documents/{id:\\d+}")
    public ResponseEntity<Map<String, Object>> document(@PathVariable long id) {
        return queries.documentText(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    /** Lets the map show just what a set of uploaded documents contained. */
    @GetMapping("/documents/warning-ids")
    public List<Long> warningIds(@RequestParam List<Long> ids) {
        if (ids.size() > 1000) {
            throw new IllegalArgumentException("Too many documents at once.");
        }
        return ids.isEmpty() ? List.of() : queries.warningIdsIn(ids);
    }

    /**
     * The file exactly as it was uploaded or downloaded, always as a download. Only PDF, Word and plain
     * text keep their own type; anything else is sent as plain bytes, so no stored file can run as a page here.
     */
    @GetMapping("/documents/{id:\\d+}/original")
    public ResponseEntity<Resource> original(@PathVariable long id) {
        Optional<String[]> stored = queries.originalFile(id);
        Optional<Path> path = stored.flatMap(s -> originals.find(s[0]));
        if (path.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Resource file = new FileSystemResource(path.get());
        return ResponseEntity.ok()
                .contentType(downloadType(stored.get()[1]))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(stored.get()[1], StandardCharsets.UTF_8).build().toString())
                .body(file);
    }

    /** Plots pasted coordinates without storing anything. */
    @PostMapping("/preview")
    public List<Map<String, Object>> preview(@RequestBody Map<String, String> request) {
        String text = request.getOrDefault("text", "");
        if (text != null && text.length() > MAX_PASTED_CHARS) {
            throw new IllegalArgumentException("The pasted text is too long. Paste at most " + MAX_PASTED_CHARS + " characters.");
        }
        List<Map<String, Object>> areas = new ArrayList<>();
        for (ParsedArea area : parser.parseAreas(text == null ? "" : text)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("label", area.label());
            item.put("shape", area.shape().name());
            item.put("radiusNm", area.radiusNm());
            item.put("vertices", area.vertices());
            item.put("wkt", area.wkt());
            areas.add(item);
        }
        return areas;
    }

    private interface FileTask {
        void run() throws IOException;
    }

    private void withFileWork(FileTask task) throws IOException, InterruptedException {
        if (!fileWork.tryAcquire(30, TimeUnit.SECONDS)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The server is busy reading other files. Try again in a minute.");
        }
        try {
            task.run();
        } finally {
            fileWork.release();
        }
    }

    private static void checkCount(List<MultipartFile> files) {
        if (files.isEmpty() || files.size() > MAX_FILES_PER_REQUEST) {
            throw new IllegalArgumentException("Send between 1 and " + MAX_FILES_PER_REQUEST + " files at a time.");
        }
    }

    /** A source page address must be an ordinary web address, so it can never become a script link on the page. */
    static String checkedUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (value.length() <= MAX_URL_CHARS && (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null) {
                return value;
            }
        } catch (URISyntaxException e) {
            // Falls through to the refusal below.
        }
        throw new IllegalArgumentException("The source address must be an http or https web address.");
    }

    private static MediaType downloadType(String filename) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf")) {
            return MediaType.APPLICATION_PDF;
        }
        if (name.endsWith(".docx")) {
            return MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        }
        if (name.endsWith(".txt")) {
            return new MediaType("text", "plain", StandardCharsets.UTF_8);
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
