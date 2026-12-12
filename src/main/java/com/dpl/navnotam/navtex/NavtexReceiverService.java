package com.dpl.navnotam.navtex;

import com.dpl.navnotam.config.LocalSettings;
import com.dpl.navnotam.ingest.AfterStore;
import com.dpl.navnotam.ingest.IngestResult;
import com.dpl.navnotam.ingest.IngestService;
import com.dpl.navnotam.parse.NavtexParser;
import com.fazecast.jSerialComm.SerialPort;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Messages straight from a NAVTEX receiver, with no internet: from a serial (COM) port (NAVTEX_SERIAL_PORT and
 * NAVTEX_BAUD in devices.ini) or from a receiver or program that serves them over TCP (NAVTEX_TCP). Every complete
 * message, from ZCZC to NNNN, is stored like an uploaded file (source "navtex-receiver"), so the same NAVTEX reading,
 * duplicate checks and alerts apply; a receiver repeating a message adds nothing the second time.
 */
@Service
public class NavtexReceiverService {

    private static final Logger log = LoggerFactory.getLogger(NavtexReceiverService.class);
    private static final Pattern START = Pattern.compile("ZCZC\\s+([A-Z]{2}\\d{2})");
    /** A message longer than this without NNNN is damaged and dropped. */
    private static final int MAX_MESSAGE_CHARS = 20_000;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final IngestService ingest;
    private final AfterStore afterStore;
    private final String serialPort;
    private final int baud;
    private final LocalSettings.HostPort tcp;
    private final AtomicLong received = new AtomicLong();
    private final AtomicLong stored = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    /**
     * The subject letters (B2) stored as warnings. A receiver hears every broadcast, forecasts and "no message on
     * hand" included; by default only navigational and meteorological warnings, ice reports and search and rescue
     * information are kept (A, B, C, D and L). NAVTEX_SUBJECTS in devices.ini changes this.
     */
    private final String subjects;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private volatile boolean running = true;
    private volatile String serialState = "off";
    private volatile String tcpState = "off";
    private volatile SerialPort openPort;
    private volatile Socket socket;

    public NavtexReceiverService(IngestService ingest, AfterStore afterStore, LocalSettings settings) {
        this.ingest = ingest;
        this.afterStore = afterStore;
        this.serialPort = settings.text("NAVTEX_SERIAL_PORT");
        this.baud = settings.number("NAVTEX_BAUD", 9600, 300, 115200);
        this.tcp = settings.hostPort("NAVTEX_TCP");
        String wanted = settings.text("NAVTEX_SUBJECTS");
        this.subjects = wanted == null ? "ABCDL" : wanted.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z]", "");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startListening() {
        if (serialPort != null) {
            start("navtex-serial", this::readSerial);
        }
        if (tcp != null) {
            start("navtex-tcp", this::readTcp);
        }
    }

    private static void start(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (openPort != null) {
            openPort.closePort();
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException e) {
            // Closing anyway.
        }
    }

    private void readSerial() {
        long wait = 5000;
        while (running) {
            SerialPort port = SerialPort.getCommPort(serialPort);
            port.setComPortParameters(baud, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
            port.setComPortTimeouts(SerialPort.TIMEOUT_READ_BLOCKING, 0, 0);
            if (port.openPort()) {
                openPort = port;
                serialState = "reading " + serialPort + " at " + baud + " baud";
                log.info("NAVTEX: reading {} at {} baud", serialPort, baud);
                wait = 5000;
                try (InputStream in = port.getInputStream()) {
                    read(in, "serial " + serialPort);
                } catch (IOException | RuntimeException e) {
                    serialState = serialPort + " stopped: " + e.getMessage();
                } finally {
                    port.closePort();
                }
            } else {
                serialState = "cannot open " + serialPort + ", trying again";
            }
            if (!pause(wait)) {
                return;
            }
            wait = Math.min(wait * 2, 60_000);
        }
    }

    private void readTcp() {
        long wait = 2000;
        while (running) {
            try (Socket s = new Socket()) {
                socket = s;
                tcpState = "connecting to " + tcp;
                s.connect(new InetSocketAddress(tcp.host(), tcp.port()), 10_000);
                tcpState = "connected to " + tcp;
                log.info("NAVTEX: connected to {}", tcp);
                wait = 2000;
                read(s.getInputStream(), "TCP " + tcp);
                tcpState = "disconnected from " + tcp;
            } catch (IOException e) {
                tcpState = "cannot reach " + tcp + " (" + e.getMessage() + "), trying again";
            }
            if (!pause(wait)) {
                return;
            }
            wait = Math.min(wait * 2, 60_000);
        }
    }

    private boolean pause(long ms) {
        if (!running) {
            return false;
        }
        try {
            Thread.sleep(ms);
            return running;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Collects lines from ZCZC to NNNN and stores each complete message. */
    void read(InputStream in, String from) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
        StringBuilder message = null;
        String id = null;
        String line;
        while (running && (line = reader.readLine()) != null) {
            // Receivers mark characters they could not read; control characters are dropped.
            String clean = line.replaceAll("[\\x00-\\x08\\x0B-\\x1F\\x7F]", "");
            Matcher start = START.matcher(clean);
            if (start.find()) {
                message = new StringBuilder(clean.substring(start.start())).append('\n');
                id = start.group(1);
                continue;
            }
            if (message == null) {
                continue;
            }
            message.append(clean).append('\n');
            if (clean.strip().startsWith("NNNN")) {
                store(id, message.toString(), from);
                message = null;
            } else if (message.length() > MAX_MESSAGE_CHARS) {
                message = null;
            }
        }
    }

    void store(String id, String text, String from) {
        received.incrementAndGet();
        char subject = id.length() >= 2 ? Character.toUpperCase(id.charAt(1)) : '?';
        if (subjects.indexOf(subject) < 0) {
            skipped.incrementAndGet();
            String meaning = NavtexParser.subjectName(subject);
            remember(id, from, "SKIPPED", 0, "subject " + subject + (meaning != null ? ": " + meaning : "") + ", not in NAVTEX_SUBJECTS=" + subjects);
            log.info("NAVTEX {} from {}: skipped, subject {} is not stored", id, from, subject);
            return;
        }
        String name = "navtex-" + id + "-" + STAMP.format(Instant.now()) + ".txt";
        IngestResult result = ingest.ingest(name, text.getBytes(StandardCharsets.UTF_8), "navtex-receiver", null, "navtex-receiver");
        boolean changed = result.status() == IngestResult.Status.INGESTED && result.created() + result.updated() > 0;
        if (changed) {
            stored.incrementAndGet();
            afterStore.run();
        }
        remember(id, from, result.status().name(), result.created() + result.updated(), null);
        log.info("NAVTEX {} from {}: {}", id, from, result.status());
    }

    private void remember(String id, String from, String result, int newOrUpdated, String note) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("at", Instant.now().toString());
        entry.put("id", id);
        entry.put("from", from);
        entry.put("result", result);
        entry.put("newOrUpdated", newOrUpdated);
        entry.put("note", note);
        synchronized (recent) {
            recent.addFirst(entry);
            while (recent.size() > 20) {
                recent.removeLast();
            }
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serial", serialState);
        out.put("tcp", tcpState);
        out.put("received", received.get());
        out.put("stored", stored.get());
        out.put("skipped", skipped.get());
        out.put("subjectsStored", subjects);
        List<Map<String, Object>> last;
        synchronized (recent) {
            last = new ArrayList<>(recent);
        }
        out.put("recent", last);
        List<String> ports = new ArrayList<>();
        for (SerialPort p : SerialPort.getCommPorts()) {
            ports.add(p.getSystemPortName() + " (" + p.getDescriptivePortName() + ")");
        }
        out.put("serialPortsOnThisComputer", ports);
        return out;
    }
}
