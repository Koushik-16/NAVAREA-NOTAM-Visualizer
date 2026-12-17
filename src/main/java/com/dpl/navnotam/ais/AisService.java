package com.dpl.navnotam.ais;

import com.dpl.navnotam.config.LocalSettings;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ships from a local AIS receiver, with no internet: NMEA sentences arrive over UDP (AIS_UDP_PORT in services.ini) or
 * from a receiver serving them over TCP (AIS_TCP in services.ini). The latest state of each ship is kept in memory for
 * 30 minutes, with its last few positions, and every 20 seconds the ships are checked against the warning areas in
 * force: a ship inside one is flagged. Positions are also kept in the database for past voyages (AisHistory).
 */
@Service
public class AisService {

    private static final Logger log = LoggerFactory.getLogger(AisService.class);
    static final long KEEP_MS = 30 * 60 * 1000L;
    static final int TRACK_POINTS = 20;
    static final int MAX_SHIPS = 20_000;

    /** One ship as last heard. Fields are written by the receiving thread and read by requests. */
    static final class Ship {
        final int mmsi;
        volatile Double lat;
        volatile Double lon;
        volatile Double sog;
        volatile Double cog;
        volatile Integer heading;
        volatile Integer navStatus;
        volatile String name;
        volatile String callsign;
        volatile Integer shipType;
        volatile String destination;
        volatile long positionAt;
        volatile long heardAt;
        volatile List<Long> inWarnings = List.of();
        final Deque<double[]> track = new ArrayDeque<>();

        Ship(int mmsi) {
            this.mmsi = mmsi;
        }
    }

    private final Map<Integer, Ship> ships = new ConcurrentHashMap<>();
    private final AtomicLong messages = new AtomicLong();
    private final NamedParameterJdbcTemplate jdbc;
    private final AisHistory history;
    private final int udpPort;
    private final LocalSettings.HostPort tcp;
    private volatile boolean running = true;
    private volatile String udpState = "off";
    private volatile String tcpState = "off";
    private volatile long lastMessageAt;
    private DatagramSocket udpSocket;
    private Socket tcpSocket;

    public AisService(NamedParameterJdbcTemplate jdbc, LocalSettings settings, AisHistory history) {
        this.jdbc = jdbc;
        this.history = history;
        this.udpPort = settings.number("AIS_UDP_PORT", 0, 0, 65535);
        this.tcp = settings.hostPort("AIS_TCP");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startListening() {
        if (udpPort > 0) {
            Thread thread = new Thread(this::listenUdp, "ais-udp");
            thread.setDaemon(true);
            thread.start();
        }
        if (tcp != null) {
            Thread thread = new Thread(this::listenTcp, "ais-tcp");
            thread.setDaemon(true);
            thread.start();
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (udpSocket != null) {
            udpSocket.close();
        }
        try {
            if (tcpSocket != null) {
                tcpSocket.close();
            }
        } catch (IOException e) {
            // Closing anyway.
        }
    }

    private void listenUdp() {
        AisDecoder decoder = new AisDecoder();
        try (DatagramSocket socket = new DatagramSocket(udpPort)) {
            udpSocket = socket;
            udpState = "listening on UDP " + udpPort;
            log.info("AIS: listening for NMEA sentences on UDP port {}", udpPort);
            byte[] buffer = new byte[4096];
            while (running) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
                for (String line : text.split("\\r?\\n")) {
                    accept(decoder, line);
                }
            }
        } catch (IOException e) {
            if (running) {
                udpState = "stopped: " + e.getMessage();
                log.warn("AIS UDP listener stopped: {}", e.getMessage());
            }
        }
    }

    private void listenTcp() {
        AisDecoder decoder = new AisDecoder();
        long wait = 2000;
        while (running) {
            try (Socket socket = new Socket()) {
                tcpSocket = socket;
                tcpState = "connecting to " + tcp;
                socket.connect(new InetSocketAddress(tcp.host(), tcp.port()), 10_000);
                socket.setSoTimeout(120_000);
                tcpState = "connected to " + tcp;
                log.info("AIS: connected to {}", tcp);
                wait = 2000;
                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while (running && (line = reader.readLine()) != null) {
                    if (line.length() <= 500) {
                        accept(decoder, line);
                    }
                }
                tcpState = "disconnected from " + tcp;
            } catch (IOException e) {
                tcpState = "cannot reach " + tcp + " (" + e.getMessage() + "), trying again";
            }
            if (!running) {
                return;
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            wait = Math.min(wait * 2, 60_000);
        }
    }

    /** One NMEA line. Public for tests and for other inputs. */
    public void accept(AisDecoder decoder, String line) {
        AisDecoder.Report report = decoder.accept(line);
        if (report == null || report.mmsi() <= 0) {
            return;
        }
        messages.incrementAndGet();
        long now = System.currentTimeMillis();
        lastMessageAt = now;
        if (!ships.containsKey(report.mmsi()) && ships.size() >= MAX_SHIPS) {
            return;
        }
        Ship ship = ships.computeIfAbsent(report.mmsi(), Ship::new);
        ship.heardAt = now;
        if (report.lat() != null && report.lon() != null) {
            ship.lat = report.lat();
            ship.lon = report.lon();
            ship.positionAt = now;
            ship.sog = report.sog();
            ship.cog = report.cog();
            ship.heading = report.heading();
            if (report.navStatus() != null) {
                ship.navStatus = report.navStatus();
            }
            synchronized (ship.track) {
                double[] last = ship.track.peekLast();
                if (last == null || Math.abs(last[0] - report.lat()) > 1e-5 || Math.abs(last[1] - report.lon()) > 1e-5) {
                    ship.track.addLast(new double[] {report.lat(), report.lon()});
                    while (ship.track.size() > TRACK_POINTS) {
                        ship.track.removeFirst();
                    }
                }
            }
            history.position(report.mmsi(), now, report.lat(), report.lon(), report.sog(), report.cog(), ship.navStatus);
        }
        if (report.name() != null) {
            ship.name = report.name();
        }
        if (report.callsign() != null) {
            ship.callsign = report.callsign();
        }
        if (report.shipType() != null) {
            ship.shipType = report.shipType();
        }
        if (report.destination() != null) {
            ship.destination = report.destination();
        }
        if (report.name() != null || report.callsign() != null || report.shipType() != null || report.destination() != null) {
            history.details(report.mmsi(), ship.name, ship.callsign, ship.shipType, ship.destination);
        }
    }

    /** Every 20 seconds: ships no longer heard go, and those with a position are checked against warning areas in force. */
    @Scheduled(initialDelay = 15_000, fixedDelay = 20_000)
    public void checkWarnings() {
        long now = System.currentTimeMillis();
        ships.values().removeIf(s -> now - s.heardAt > KEEP_MS);
        List<Ship> placed = ships.values().stream().filter(s -> s.lat != null && s.lon != null).toList();
        if (placed.isEmpty()) {
            return;
        }
        Integer[] ids = placed.stream().map(s -> s.mmsi).toArray(Integer[]::new);
        Double[] lats = placed.stream().map(s -> s.lat).toArray(Double[]::new);
        Double[] lons = placed.stream().map(s -> s.lon).toArray(Double[]::new);
        Map<Integer, List<Long>> inside = new java.util.HashMap<>();
        jdbc.query("""
                SELECT s.mmsi, w.id
                FROM unnest(:ids::int[], :lats::float8[], :lons::float8[]) AS s(mmsi, lat, lon)
                JOIN warning_area a ON a.geom && ST_SetSRID(ST_MakePoint(s.lon, s.lat), 4326)
                     AND ST_Intersects(a.geom, ST_SetSRID(ST_MakePoint(s.lon, s.lat), 4326))
                JOIN warning w ON w.id = a.warning_id
                WHERE a.shape IN ('POLYGON', 'CIRCLE') AND w.cancelled_at IS NULL
                  AND (w.valid_from IS NULL OR w.valid_from <= now())
                  AND (w.permanent OR w.valid_to IS NULL OR w.valid_to >= now())
                """, new MapSqlParameterSource().addValue("ids", ids).addValue("lats", lats).addValue("lons", lons),
                rs -> {
                    inside.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>()).add(rs.getLong(2));
                });
        for (Ship ship : placed) {
            List<Long> found = inside.getOrDefault(ship.mmsi, List.of());
            ship.inWarnings = List.copyOf(new java.util.LinkedHashSet<>(found));
        }
    }

    public Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> list = new ArrayList<>();
        ships.values().stream().filter(s -> s.lat != null && now - s.heardAt <= KEEP_MS)
                .sorted(Comparator.comparingInt(s -> s.mmsi)).forEach(s -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("mmsi", s.mmsi);
                    row.put("name", s.name);
                    row.put("callsign", s.callsign);
                    row.put("shipType", s.shipType);
                    row.put("destination", s.destination);
                    row.put("lat", s.lat);
                    row.put("lon", s.lon);
                    row.put("sog", s.sog);
                    row.put("cog", s.cog);
                    row.put("heading", s.heading);
                    row.put("navStatus", s.navStatus);
                    row.put("positionAt", Instant.ofEpochMilli(s.positionAt).toString());
                    row.put("inWarnings", s.inWarnings);
                    synchronized (s.track) {
                        row.put("track", new ArrayList<>(s.track));
                    }
                    list.add(row);
                });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status());
        out.put("ships", list);
        return out;
    }

    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("udp", udpState);
        status.put("tcp", tcpState);
        status.put("messages", messages.get());
        status.put("ships", ships.size());
        status.put("lastMessageAt", lastMessageAt == 0 ? null : Instant.ofEpochMilli(lastMessageAt).toString());
        return status;
    }
}
