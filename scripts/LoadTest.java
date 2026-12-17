import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load test: many people using the application at once, each signed in separately and each with the 3D globe open.
 * Needs only the JDK:
 *
 *   NAVNOTAM_USER=admin NAVNOTAM_PASSWORD=... java scripts/LoadTest.java [http://127.0.0.1:8095/navnotam] [clients=200] [seconds=40]
 *
 * Use an account made for the test, on a test copy or outside working hours: the server is kept fully busy meanwhile.
 * Every client signs in, opens the page and the globe (map, terrain, 3D scene), then keeps moving the view, opening
 * warnings and playing a route, with a short pause between steps as a person has. Prints response times by kind.
 */
public class LoadTest {

    static final Map<String, List<Integer>> TIMES = new ConcurrentHashMap<>();
    static final Map<String, Integer> FAILURES = new ConcurrentHashMap<>();
    static final AtomicLong BYTES = new AtomicLong();
    static String base;
    static String map;
    static String terrainVersion = "0";

    public static void main(String[] args) throws Exception {
        base = args.length > 0 ? args[0].replaceAll("/+$", "") : "http://127.0.0.1:8095/navnotam";
        int clients = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 40;
        String user = System.getenv("NAVNOTAM_USER");
        String password = System.getenv("NAVNOTAM_PASSWORD");
        if (user == null || password == null) {
            System.err.println("Set NAVNOTAM_USER and NAVNOTAM_PASSWORD.");
            System.exit(2);
        }
        Client first = new Client(0);
        if (!first.signIn(user, password)) {
            System.err.println("Could not sign in. " + FAILURES);
            System.exit(1);
        }
        String maps = first.text("maps list", "/api/maps");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([a-z0-9-]+)\"[^}]*?\"format\"\\s*:\\s*\"(?!VECTOR|IMAGE)").matcher(maps);
        map = m.find() ? m.group(1) : null;
        java.util.regex.Matcher v = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*(\\d+)").matcher(first.text("terrain info", "/api/terrain"));
        if (v.find()) {
            terrainVersion = v.group(1);
        }
        TIMES.clear();

        CountDownLatch signedIn = new CountDownLatch(clients);
        CountDownLatch done = new CountDownLatch(clients);
        long[] end = new long[1];
        long start = System.nanoTime();
        for (int i = 0; i < clients; i++) {
            int n = i;
            Thread t = new Thread(() -> {
                try {
                    Client c = new Client(n);
                    Thread.sleep(n * 15L);      // people do not all press the button in the same instant
                    boolean in = c.signIn(user, password);
                    signedIn.countDown();
                    signedIn.await();
                    synchronized (end) {
                        if (end[0] == 0) {
                            end[0] = System.nanoTime() + seconds * 1_000_000_000L;
                            System.out.printf(Locale.ROOT, "%d clients signed in after %.1f s; working for %d s%n", clients, (System.nanoTime() - start) / 1e9, seconds);
                        }
                    }
                    if (in) {
                        c.open();
                        while (System.nanoTime() < end[0]) {
                            c.step();
                        }
                    }
                } catch (Exception e) {
                    FAILURES.merge("client stopped: " + e, 1, Integer::sum);
                } finally {
                    done.countDown();
                }
            }, "client-" + n);
            t.setDaemon(true);
            t.start();
        }
        done.await();
        report(seconds);
        System.exit(FAILURES.isEmpty() ? 0 : 1);
    }

    static void report(int seconds) {
        System.out.printf("%n%-24s %8s %7s %7s %7s %7s%n", "request (ms)", "count", "median", "95 %", "99 %", "worst");
        long all = 0;
        for (Map.Entry<String, List<Integer>> e : new TreeMap<>(TIMES).entrySet()) {
            int[] t;
            synchronized (e.getValue()) {
                t = e.getValue().stream().mapToInt(Integer::intValue).sorted().toArray();
            }
            all += t.length;
            System.out.printf("%-24s %8d %7d %7d %7d %7d%n", e.getKey(), t.length, t[t.length / 2], t[(int) (t.length * 0.95)], t[(int) (t.length * 0.99)], t[t.length - 1]);
        }
        System.out.printf(Locale.ROOT, "%nabout %.0f requests/s, %.1f MB/s%n", (double) all / seconds, BYTES.get() / 1e6 / seconds);
        System.out.println(FAILURES.isEmpty() ? "No failed requests." : "FAILED: " + new TreeMap<>(FAILURES));
    }

    /** One person's browser. */
    static final class Client {

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(20)).executor(Runnable::run).build();
        private final Random random;
        private double lon;
        private double lat;

        Client(int n) {
            random = new Random(n);
            lon = 60 + random.nextDouble() * 35;
            lat = 5 + random.nextDouble() * 25;
        }

        boolean signIn(String user, String password) throws Exception {
            text("sign-in page", "/login.html");
            text("sign-in page", "/api/auth/me");
            String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8) + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            HttpResponse<byte[]> r = send("sign in", request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build());
            text("sign-in page", "/api/auth/me");
            return r != null && r.statusCode() == 200;
        }

        void open() {
            for (String file : List.of("/", "/css/app.css", "/js/app.js", "/js/globe.js", "/js/routes.js", "/js/flights.js")) {
                text("page files", file);
            }
            text("maps list", "/api/maps");
            text("warnings list", "/api/warnings?size=50");
            text("facets", "/api/warnings/facets");
            text("warnings on the chart", "/api/warnings/geojson");
            text("Cesium.js", "/vendor/cesium/Cesium.js");
            text("terrain info", "/api/terrain");
            scene();
            view(4);
            view(6);
        }

        void scene() {
            text("3D scene", "/api/scene/warnings?v=1");
            text("3D models", "/models/ship.glb");
        }

        /** Looks somewhere: the map and terrain tiles of one view. */
        void view(int level) {
            double tiles = Math.pow(2, level);
            int x = (int) ((lon + 180) / 360 * tiles);
            double r = Math.toRadians(lat);
            int y = (int) ((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * tiles);
            for (int i = 0; i < 9; i++) {
                if (map != null) {
                    text("map tile", "/maps/" + map + "/" + level + "/" + Math.floorMod(x + i % 3 - 1, (int) tiles) + "/" + Math.max(0, Math.min((int) tiles - 1, y + i / 3 - 1)));
                }
            }
            int tx = (int) ((lon + 180) / 360 * tiles * 2);
            int ty = (int) ((90 - lat) / 180 * tiles);
            for (int i = 0; i < 4; i++) {
                text("terrain tile", "/api/terrain/" + level + "/" + Math.floorMod(tx + i % 2, (int) tiles * 2) + "/" + Math.min((int) tiles - 1, ty + i / 2) + "?v=" + terrainVersion);
            }
        }

        void step() throws InterruptedException {
            lon = Math.max(40, Math.min(110, lon + random.nextDouble() * 6 - 3));
            lat = Math.max(-5, Math.min(35, lat + random.nextDouble() * 4 - 2));
            double action = random.nextDouble();
            if (action < 0.6) {
                view(5 + random.nextInt(5));
            } else if (action < 0.75) {
                text("warnings list", "/api/warnings?size=50&severity=" + List.of("CRITICAL", "HIGH", "MEDIUM").get(random.nextInt(3)));
            } else if (action < 0.85) {
                text("warnings on the chart", "/api/warnings/geojson");
            } else if (action < 0.95) {
                scene();
            } else {
                post("route plan", "/api/routes/auto", "{\"from\":{\"port\":\"INBOM\"},\"to\":{\"port\":\"" + List.of("LKCMB", "SGSIN", "AEDXB", "INMAA").get(random.nextInt(4)) + "\"}}");
            }
            Thread.sleep(300 + random.nextInt(900));
        }

        String text(String kind, String path) {
            HttpResponse<byte[]> r = send(kind, request(path).GET().build());
            return r == null ? "" : new String(r.body(), StandardCharsets.UTF_8);
        }

        void post(String kind, String path, String json) {
            send(kind, request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build());
        }

        private HttpRequest.Builder request(String path) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60)).header("Accept-Encoding", "gzip");
            cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("XSRF-TOKEN")).findFirst()
                    .ifPresent(c -> b.header("X-XSRF-TOKEN", c.getValue()));
            return b;
        }

        private HttpResponse<byte[]> send(String kind, HttpRequest request) {
            long t = System.nanoTime();
            try {
                HttpResponse<byte[]> r = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                TIMES.computeIfAbsent(kind, k -> java.util.Collections.synchronizedList(new ArrayList<>())).add((int) ((System.nanoTime() - t) / 1_000_000));
                BYTES.addAndGet(r.body().length);
                if (r.statusCode() >= 400) {
                    FAILURES.merge(kind + " " + r.statusCode(), 1, Integer::sum);
                }
                if ("gzip".equals(r.headers().firstValue("Content-Encoding").orElse("")) && kind.matches("maps list|terrain info")) {
                    return new Unzipped(r);
                }
                return r;
            } catch (Exception e) {
                FAILURES.merge(kind + " " + e.getClass().getSimpleName(), 1, Integer::sum);
                return null;
            }
        }
    }

    record Unzipped(HttpResponse<byte[]> r) implements HttpResponse<byte[]> {
        public int statusCode() { return r.statusCode(); }
        public HttpRequest request() { return r.request(); }
        public java.util.Optional<HttpResponse<byte[]>> previousResponse() { return r.previousResponse(); }
        public java.net.http.HttpHeaders headers() { return r.headers(); }
        public byte[] body() {
            try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(r.body()))) {
                return in.readAllBytes();
            } catch (java.io.IOException e) {
                return r.body();
            }
        }
        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() { return r.sslSession(); }
        public URI uri() { return r.uri(); }
        public HttpClient.Version version() { return r.version(); }
    }
}
