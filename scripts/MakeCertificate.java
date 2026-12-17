import java.io.IOException;
import java.io.Writer;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Makes a certificate so that the application can be used over HTTPS on a network of one's own, without buying one:
 *
 *   java scripts/MakeCertificate.java [names and addresses of this computer ...]
 *
 * Without arguments it is made for this computer's name and all its addresses. It writes secrets/https-cert.pem and
 * secrets/https-key.pem (kept out of Git) in the project folder; put both in services.ini:
 *
 *   APP_HTTPS_CERT=secrets/https-cert.pem
 *   APP_HTTPS_KEY=secrets/https-key.pem
 *
 * Browsers warn about a certificate nobody vouches for. To stop that, install https-cert.pem (never the key) on the
 * computers that use the application, under "Trusted root certification authorities". Needs only a JDK; no network.
 */
public class MakeCertificate {

    public static void main(String[] args) throws Exception {
        Path folder = Path.of("secrets").toAbsolutePath();
        if (!Files.isRegularFile(Path.of("services.ini"))) {
            System.err.println("Run this in the project folder (the one with services.ini).");
            System.exit(1);
        }
        Path cert = folder.resolve("https-cert.pem");
        Path key = folder.resolve("https-key.pem");
        if (Files.exists(cert) || Files.exists(key)) {
            System.err.println("There is a certificate already: " + cert + ". Delete https-cert.pem and https-key.pem to make a new one.");
            System.exit(1);
        }
        Set<String> names = new LinkedHashSet<>(List.of(args));
        if (names.isEmpty()) {
            names.add(InetAddress.getLocalHost().getHostName());
            for (NetworkInterface card : NetworkInterface.networkInterfaces().toList()) {
                card.inetAddresses().filter(a -> !a.isLinkLocalAddress()).map(a -> a.getHostAddress().replaceAll("%.*", "")).forEach(names::add);
            }
        }
        names.add("localhost");
        names.add("127.0.0.1");
        List<String> entries = new ArrayList<>();
        for (String name : names) {
            if (!name.matches("[A-Za-z0-9.:-]{1,253}")) {
                System.err.println("Not a computer name or address: " + name);
                System.exit(1);
            }
            entries.add((name.matches("[0-9.]+") || name.contains(":") ? "ip:" : "dns:") + name);
        }

        Files.createDirectories(folder);
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        Path work = Files.createTempDirectory(folder, "cert");
        Path store = work.resolve("store.p12");
        try {
            ProcessBuilder keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "app",
                    "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "1095", "-dname", "CN=" + names.iterator().next() + ", O=NAVAREA NOTAM Visualizer",
                    "-ext", "san=" + String.join(",", entries), "-ext", "eku=serverAuth", "-ext", "bc:c=ca:true,pathlen:0", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass:env", "STORE_PASSWORD").redirectErrorStream(true);
            keytool.environment().put("STORE_PASSWORD", password);
            Process process = keytool.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0) {
                throw new IOException("keytool: " + output);
            }
            KeyStore keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
            write(key, "PRIVATE KEY", keys.getKey("app", password.toCharArray()).getEncoded(), true);
            write(cert, "CERTIFICATE", keys.getCertificate("app").getEncoded(), false);
        } finally {
            Files.deleteIfExists(store);
            Files.deleteIfExists(work);
        }
        System.out.println("Certificate for " + String.join(", ", names) + ", valid for 3 years:");
        System.out.println("  " + cert);
        System.out.println("  " + key + "  (keep this one to yourself)");
        System.out.println("In services.ini: APP_HTTPS_CERT=secrets/https-cert.pem and APP_HTTPS_KEY=secrets/https-key.pem");
    }

    private static void write(Path file, String kind, byte[] data, boolean secret) throws IOException {
        Files.createFile(file);
        if (secret && Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        try (Writer out = Files.newBufferedWriter(file)) {
            out.write("-----BEGIN " + kind + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(data) + "\n-----END " + kind + "-----\n");
        }
    }
}
