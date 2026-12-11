package com.dpl.navnotam.parse;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Map.entry;

/**
 * Resolves countries from the NAVAREA coordinator, the ICAO location indicator and the names
 * mentioned in the text. Covers all ISO 3166 countries using the JDK's own country list.
 */
@Component
public class CountryResolver {

    /** The coordinator of each of the 21 IMO/IHO NAVAREAs. */
    public static final Map<String, String> NAVAREA_COORDINATORS = Map.ofEntries(
            entry("I", "GB"), entry("II", "FR"), entry("III", "ES"), entry("IV", "US"), entry("V", "BR"),
            entry("VI", "AR"), entry("VII", "ZA"), entry("VIII", "IN"), entry("IX", "PK"), entry("X", "AU"),
            entry("XI", "JP"), entry("XII", "US"), entry("XIII", "RU"), entry("XIV", "NZ"), entry("XV", "CL"),
            entry("XVI", "PE"), entry("XVII", "CA"), entry("XVIII", "CA"), entry("XIX", "NO"), entry("XX", "RU"),
            entry("XXI", "RU"));

    private static final Map<String, String> ALIASES = Map.ofEntries(
            entry("USA", "US"), entry("U\\.S\\.A\\.?", "US"), entry("UNITED STATES OF AMERICA", "US"),
            entry("UK", "GB"), entry("BRITAIN", "GB"), entry("GREAT BRITAIN", "GB"), entry("ENGLAND", "GB"), entry("SCOTLAND", "GB"),
            entry("UAE", "AE"), entry("U\\.A\\.E\\.?", "AE"), entry("RUSSIA", "RU"), entry("RUSSIAN FEDERATION", "RU"),
            entry("IRAN", "IR"), entry("ISLAMIC REPUBLIC OF IRAN", "IR"), entry("SYRIA", "SY"), entry("VIETNAM", "VN"),
            entry("VIET NAM", "VN"), entry("BURMA", "MM"), entry("MYANMAR", "MM"), entry("SOUTH KOREA", "KR"),
            entry("REPUBLIC OF KOREA", "KR"), entry("NORTH KOREA", "KP"), entry("DPRK", "KP"), entry("TURKIYE", "TR"),
            entry("TÜRKİYE", "TR"), entry("TAIWAN", "TW"), entry("LAOS", "LA"), entry("TANZANIA", "TZ"), entry("BOLIVIA", "BO"),
            entry("VENEZUELA", "VE"), entry("MOLDOVA", "MD"), entry("IVORY COAST", "CI"), entry("COTE D'IVOIRE", "CI"),
            entry("CONGO", "CG"), entry("DR CONGO", "CD"), entry("EAST TIMOR", "TL"), entry("TIMOR-LESTE", "TL"),
            entry("CAPE VERDE", "CV"), entry("CZECH REPUBLIC", "CZ"), entry("HOLLAND", "NL"), entry("BRUNEI", "BN"),
            entry("MICRONESIA", "FM"), entry("PALESTINE", "PS"), entry("VATICAN", "VA"), entry("SRI LANKAN", "LK"),
            entry("BANGLADESHI", "BD"), entry("PAKISTANI", "PK"), entry("INDIAN NAVY", "IN"), entry("INDIAN WEST COAST", "IN"),
            entry("INDIAN EAST COAST", "IN"), entry("INDIAN COAST", "IN"), entry("BANGLADESH NAVY", "BD"));

    private static final Set<String> EXCLUDED_NAMES = Set.of("BELARUS");

    private final Pattern gazetteer;
    private final Map<String, String> codeByName = new java.util.HashMap<>();
    private final AerodromeDirectory aerodromes;

    public CountryResolver(AerodromeDirectory aerodromes) {
        this.aerodromes = aerodromes;
        List<String> names = new ArrayList<>();
        for (String code : Locale.getISOCountries()) {
            String name = new Locale("", code).getDisplayCountry(Locale.ENGLISH).toUpperCase(Locale.ROOT);
            if (!name.isBlank() && !name.equals(code) && !EXCLUDED_NAMES.contains(name)) {
                codeByName.put(name, code);
                names.add(Pattern.quote(name));
            }
        }
        ALIASES.forEach((alias, code) -> {
            names.add(alias);
            codeByName.put(alias.replace("\\.", ".").replace("?", ""), code);
        });
        // Longest first, so PAPUA NEW GUINEA and NIGERIA beat GUINEA and NIGER.
        names.sort(Comparator.comparingInt(String::length).reversed());
        gazetteer = Pattern.compile("(?<![A-Z0-9])(?:" + String.join("|", names) + ")(?![A-Z0-9])");
    }

    public String displayName(String code) {
        return new Locale("", code).getDisplayCountry(Locale.ENGLISH);
    }

    /** Every ISO 3166 country code, so any country can be chosen in the filter. */
    public List<String> allCodes() {
        return List.of(Locale.getISOCountries());
    }

    public Optional<String> issuingCountry(String navarea, String firOrLocation) {
        if (navarea != null && NAVAREA_COORDINATORS.containsKey(navarea)) {
            return Optional.of(NAVAREA_COORDINATORS.get(navarea));
        }
        return aerodromes.countryOf(firOrLocation);
    }

    /** All countries concerned: issuer first, then the aerodrome's country, then names in the text. */
    public List<String> countries(String issuing, String locationIcao, String text) {
        Set<String> found = new LinkedHashSet<>();
        if (issuing != null) {
            found.add(issuing);
        }
        aerodromes.countryOf(locationIcao).ifPresent(found::add);
        Matcher m = gazetteer.matcher(text.toUpperCase(Locale.ROOT));
        while (m.find()) {
            String code = codeByName.get(m.group());
            if (code != null) {
                found.add(code);
            }
        }
        return new ArrayList<>(found);
    }
}
