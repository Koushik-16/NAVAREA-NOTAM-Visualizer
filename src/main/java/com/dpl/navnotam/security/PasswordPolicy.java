package com.dpl.navnotam.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a password must be: 12 to 64 characters with at least one capital letter, one small letter, one
 * number and one special character; at least 5 different characters; not a common password; not the user
 * name. The byte limit exists because bcrypt ignores everything past 72 bytes.
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 64;
    private static final int MAX_BYTES = 72;
    private static final int MIN_DISTINCT = 5;

    private static final Set<String> COMMON = Set.of(
            "password", "password1", "password123", "passw0rd", "qwerty", "qwertyuiop", "123456789012", "1234567890",
            "letmein", "welcome", "welcome123", "iloveyou", "admin", "administrator", "changeme", "monkey", "dragon",
            "football", "baseball", "sunshine", "trustno1", "abc123", "abcdefghijkl", "navarea", "notam", "navnotam",
            "qwerty123", "admin123", "administrator1", "changeme123", "letmein123", "welcome1", "p@ssw0rd", "p@ssword");

    private PasswordPolicy() {
    }

    /** Throws with a reason a person can act on, or returns quietly when the password is acceptable. */
    public static void check(String password, String username) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Enter a password.");
        }
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH) {
            throw new IllegalArgumentException("The password must have at least " + MIN_LENGTH + " characters.");
        }
        if (length > MAX_LENGTH || password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("The password is too long. Use at most " + MAX_LENGTH + " characters, fewer if they are not plain letters and digits.");
        }
        if (password.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("The password cannot contain control characters such as tabs or line breaks.");
        }
        List<String> missing = missingKinds(password);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("The password needs at least one capital letter, one small letter, one number and one "
                    + "special character such as ! @ # - or _. It has no " + String.join(", no ", missing) + ".");
        }
        if (password.codePoints().distinct().count() < MIN_DISTINCT) {
            throw new IllegalArgumentException("The password repeats too few characters. Use at least " + MIN_DISTINCT + " different ones.");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        if (username != null && username.length() >= 3 && lower.contains(username.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("The password cannot contain the user name.");
        }
        if (isCommon(lower)) {
            throw new IllegalArgumentException("This password is too common. Choose a less guessable one.");
        }
    }

    /** Whether a password meets every rule, for example one chosen before the rules were tightened. */
    public static boolean meets(String password, String username) {
        try {
            check(password, username);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The character kinds a password lacks, in words: "capital letter", "small letter", "number", "special character". */
    static List<String> missingKinds(String password) {
        boolean upper = false;
        boolean lower = false;
        boolean digit = false;
        boolean special = false;
        for (int cp : password.codePoints().toArray()) {
            if (Character.isUpperCase(cp) || Character.isTitleCase(cp)) {
                upper = true;
            } else if (Character.isLowerCase(cp)) {
                lower = true;
            } else if (Character.isDigit(cp)) {
                digit = true;
            } else if (!Character.isLetter(cp) && !Character.isWhitespace(cp)) {
                special = true;
            }
        }
        List<String> missing = new ArrayList<>();
        if (!upper) {
            missing.add("capital letter");
        }
        if (!lower) {
            missing.add("small letter");
        }
        if (!digit) {
            missing.add("number");
        }
        if (!special) {
            missing.add("special character");
        }
        return missing;
    }

    /** Common passwords, also with the usual decorations: digits or symbols added, or letters swapped for look-alikes. */
    static boolean isCommon(String lower) {
        // "P@ssw0rd123!" -> "p@ssw0rd" -> "password"
        String trimmed = lower.replaceAll("^[^\\p{L}]+|[^\\p{L}]+$", "");
        String unleet = trimmed.replace('@', 'a').replace('0', 'o').replace('1', 'l').replace('3', 'e')
                .replace('$', 's').replace('!', 'i').replace('4', 'a').replace('5', 's').replace('7', 't');
        String letters = unleet.replaceAll("[^a-z]", "");
        return COMMON.contains(lower) || COMMON.contains(trimmed) || COMMON.contains(unleet) || COMMON.contains(letters);
    }
}
