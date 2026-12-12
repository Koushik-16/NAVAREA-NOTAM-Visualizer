package com.dpl.navnotam.inbox;

import com.dpl.navnotam.config.LocalSettings;
import com.dpl.navnotam.ingest.AfterStore;
import com.dpl.navnotam.ingest.IngestResult;
import com.dpl.navnotam.ingest.IngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * The inbox: warning files put into the inbox folder (INBOX_DIR in devices.ini) are read and stored automatically,
 * with no one signed in and no network, as an administrator's upload would be. A file is taken once it has stopped
 * changing (a copy in progress is left alone), then moved to inbox/done/DATE/ or, with a .reason.txt beside it,
 * to inbox/failed/DATE/. Subfolders are read too, and where a file sat is kept with the stored document.
 */
@Service
public class InboxService {

    private static final Logger log = LoggerFactory.getLogger(InboxService.class);
    static final Set<String> READABLE = Set.of("pdf", "docx", "txt", "text", "msg", "notam", "navtex", "nav", "tlx",
            "xml", "gml", "png", "jpg", "jpeg", "tif", "tiff");
    static final long MAX_BYTES = 50L * 1024 * 1024;
    static final int MAX_FILES_PER_ROUND = 200;

    private record Seen(long size, long modified) {
    }

    private final IngestService ingest;
    private final AfterStore afterStore;
    private final Path inbox;
    private final Map<Path, Seen> waiting = new HashMap<>();
    private final AtomicLong storedFiles = new AtomicLong();
    private final AtomicLong failedFiles = new AtomicLong();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private volatile String state = "starting";

    public InboxService(IngestService ingest, AfterStore afterStore, LocalSettings settings) {
        this.ingest = ingest;
        this.afterStore = afterStore;
        this.inbox = settings.folder("INBOX_DIR", "inbox");
    }

    @Scheduled(initialDelay = 15_000, fixedDelay = 15_000)
    public synchronized void scan() {
        try {
            Files.createDirectories(inbox);
        } catch (IOException e) {
            state = "cannot create " + inbox + ": " + e.getMessage();
            return;
        }
        Path done = inbox.resolve("done");
        Path failed = inbox.resolve("failed");
        List<Path> ready = new ArrayList<>();
        try (Stream<Path> files = Files.walk(inbox, 6)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                if (ready.size() >= MAX_FILES_PER_ROUND) {
                    break;
                }
                if (file.startsWith(done) || file.startsWith(failed) || !Files.isRegularFile(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                if (name.startsWith(".") || name.startsWith("~$") || name.endsWith(".part") || name.endsWith(".tmp")) {
                    continue;
                }
                BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                Seen now = new Seen(attributes.size(), attributes.lastModifiedTime().toMillis());
                // Taken on the second look, when it has not changed in between: a copy still being written waits.
                if (now.equals(waiting.put(file, now))) {
                    ready.add(file);
                }
            }
        } catch (IOException | RuntimeException e) {
            state = "cannot read " + inbox + ": " + e.getMessage();
            return;
        }
        waiting.keySet().removeIf(p -> !Files.exists(p));
        state = "watching " + inbox;
        boolean changed = false;
        for (Path file : ready) {
            waiting.remove(file);
            changed |= take(file, done, failed);
        }
        if (changed) {
            afterStore.run();
        }
    }

    private boolean take(Path file, Path done, Path failed) {
        String relative = inbox.relativize(file).toString().replace('\\', '/');
        String extension = relative.contains(".") ? relative.substring(relative.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        IngestResult result = null;
        String reason = null;
        try {
            if (!READABLE.contains(extension)) {
                reason = "Not a warning file this application reads (." + extension + ").";
            } else if (Files.size(file) > MAX_BYTES) {
                reason = "Larger than 50 MB.";
            } else {
                result = ingest.ingest(file.getFileName().toString(), Files.readAllBytes(file), "inbox", null, "inbox", relative);
                if (result.status() != IngestResult.Status.INGESTED && result.status() != IngestResult.Status.DUPLICATE_FILE) {
                    reason = result.message();
                }
            }
        } catch (IOException | RuntimeException e) {
            reason = "Could not be read: " + e.getMessage();
        }
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        Path target = (reason == null ? done : failed).resolve(day).resolve(relative).normalize();
        try {
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                target = target.resolveSibling(System.currentTimeMillis() + "-" + target.getFileName());
            }
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
            if (reason != null) {
                Files.writeString(target.resolveSibling(target.getFileName() + ".reason.txt"), reason, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            log.warn("Inbox: could not move {}: {}", file, e.getMessage());
        }
        if (reason == null) {
            storedFiles.incrementAndGet();
        } else {
            failedFiles.incrementAndGet();
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("at", Instant.now().toString());
        entry.put("file", relative);
        entry.put("result", result == null ? "FAILED" : result.status().name());
        entry.put("newOrUpdated", result == null ? 0 : result.created() + result.updated());
        entry.put("reason", reason);
        synchronized (recent) {
            recent.addFirst(entry);
            while (recent.size() > 30) {
                recent.removeLast();
            }
        }
        log.info("Inbox: {} -> {}", relative, reason == null ? (result == null ? "?" : result.status()) : "failed: " + reason);
        return result != null && result.status() == IngestResult.Status.INGESTED && result.created() + result.updated() > 0;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder", inbox.toString());
        out.put("state", state);
        out.put("stored", storedFiles.get());
        out.put("failed", failedFiles.get());
        out.put("waiting", waiting.size());
        List<Map<String, Object>> last;
        synchronized (recent) {
            last = new ArrayList<>(recent);
        }
        out.put("recent", last);
        return out;
    }
}
