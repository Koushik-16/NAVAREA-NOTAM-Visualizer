package com.dpl.navnotam.security;

import com.dpl.navnotam.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.List;

/**
 * The one-time password of an administrator account created by the server itself. It is written to a
 * file only the server's own operating-system account can read, never to a log, and the file is removed
 * as soon as that administrator chooses their own password.
 */
@Component
public class InitialAdminPassword {

    private static final Logger log = LoggerFactory.getLogger(InitialAdminPassword.class);
    // No easily confused characters, such as 0 and O or 1 and l.
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path file;

    public InitialAdminPassword(AppProperties properties) {
        this.file = Path.of(properties.security().initialPasswordFile()).toAbsolutePath().normalize();
    }

    public Path file() {
        return file;
    }

    /** A random password that meets the password rules for this account. */
    static String generateFor(String username) {
        while (true) {
            String candidate = generate();
            try {
                PasswordPolicy.check(candidate, username);
                return candidate;
            } catch (IllegalArgumentException e) {
                // Vanishingly rare, for example when the random text happens to contain the user name.
            }
        }
    }

    private static String generate() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 5 == 0) {
                out.append('-');
            }
            out.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return out.toString();
    }

    void write(String username, String password) throws IOException {
        Files.createDirectories(file.getParent());
        Files.deleteIfExists(file);
        Files.createFile(file);
        restrictToOwner(file);
        String text = "NAVAREA / NOTAM first sign-in\r\n\r\nUser name: " + username + "\r\nPassword:  " + password
                + "\r\n\r\nYou will be asked to choose your own password, and this file is then deleted.\r\n";
        Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        log.warn("Administrator account '{}' gets a one-time password, kept in {}", username, file);
    }

    /** Called when an administrator sets their own password. */
    public void discardFor(String username) {
        try {
            if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).contains("User name: " + username + "\r\n")) {
                Files.delete(file);
                log.info("Removed the one-time password file {}", file);
            }
        } catch (IOException e) {
            log.warn("Could not remove the one-time password file {}: {}", file, e.getMessage());
        }
    }

    private static void restrictToOwner(Path path) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("rw-------"));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl != null) {
            // The account the server runs as, not the file's owner: on Windows the owner can be the
            // Administrators group, which a process without elevation cannot act as.
            UserPrincipal self = path.getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(System.getProperty("user.name"));
            AclEntry onlyServer = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(self)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .build();
            // Replacing the whole list also drops the entries inherited from the folder.
            acl.setAcl(List.of(onlyServer));
        }
    }
}
