package com.dpl.navnotam.parse;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Derives severity and category. Neither is a published field in NAVAREA or NOTAM text, so these
 * are rule-based judgements. Rules match whole words, so "SERVICE" never counts as ICE and "BEGUN"
 * never counts as GUN. The first matching rule wins.
 */
public final class Classifier {

    public enum Severity {
        CRITICAL(5), HIGH(4), MEDIUM(3), LOW(2), INFO(1);

        public final int rank;

        Severity(int rank) {
            this.rank = rank;
        }
    }

    public record Result(Severity severity, String category) {
    }

    private static final Map<Severity, Pattern> SEVERITY_RULES = new LinkedHashMap<>();
    private static final Map<String, Pattern> CATEGORY_RULES = new LinkedHashMap<>();

    static {
        SEVERITY_RULES.put(Severity.CRITICAL, words(
                "实弹", "导弹", "火箭", "水雷", "爆破",
                "MISSILES?", "ROCKETS?", "SPACE DEBRIS", "RE-?ENTRY", "TORPEDO(?:ES)?", "MINEFIELDS?", "MINES?",
                "UNEXPLODED", "EXPLOSIVES?", "NUCLEAR", "TSUNAMI", "PIRACY", "PIRATES?", "ARMED ATTACK",
                "VOLCANIC ASH", "PROHIBITED AREA", "LIVE FIRING", "ROCKET LAUNCH", "SPACE LAUNCH"));
        SEVERITY_RULES.put(Severity.HIGH, words(
                "射击", "军事", "演习", "禁止驶入", "禁航", "沉没", "沉船", "碍航", "漂航", "漂浮", "失控", "搜救", "遇险",
                "FIRING", "FRNG", "GUNNERY", "GUN", "WEAPONS?", "DANGER AREAS?", "MILITARY EXERCISE", "NAVAL EXERCISE", "EXERCISE",
                "RESTRICTED AREA", "DERELICT", "DRIFTING", "ADRIFT", "WRECKS?", "SUNKEN", "SUNK", "CAPSIZED", "MISSING", "DISTRESS",
                "SEARCH AND RESCUE", "SAR", "(?<!PAPI )(?<!FOR )(?<!OF )(?<!LGT )(?<!ILS )(?<!LIGHTS )RWY [0-9LRC/ ]+(?:CLSD|CLOSED|NOT AVBL)", "AD CLSD", "AERODROME CLOSED",
                "AIRSPACE CLOSED", "GPS (?:JAMMING|INTERFERENCE)", "JAMMING", "GNSS (?:INTERFERENCE|JAMMING|OUTAGE)"));
        SEVERITY_RULES.put(Severity.MEDIUM, words(
                "拖带", "拖轮", "试航", "调查", "勘探", "测量", "打桩", "疏浚", "施工", "作业", "潜水", "水下", "钻井", "敷设", "海缆", "电缆", "管道", "航标", "灯浮",
                "TOWING", "TOW", "TUG", "SEA TRIAL",
                "SURVEY", "SEISMIC", "CABLES?", "PIPELINES?", "DRILLING", "DRILL", "RIGS?", "DREDGING", "DREDGER",
                "SALVAGE", "DIVING", "DIVERS?", "BUOYS?", "UNLIT", "OBST(?:ACLES?)?", "CRANES?", "DRONES?", "UAS", "UAV",
                "BALLOONS?", "PARAGLIDING", "PARACHUTE", "TWY [A-Z0-9, ]+NOT AVBL", "ILS", "VOR", "DME", "NDB", "U/S",
                "UNSERVICEABLE", "BIRD ACT", "BAT ACT", "MIGRATORY BIRD", "SHOALS?", "ICE", "ICEBERGS?", "REEF"));
        SEVERITY_RULES.put(Severity.LOW, words(
                "WIP", "MAINT(?:ENANCE)?", "NOT AVBL", "LIGHTS?", "LGT", "PRKG", "STAND", "HOURS? OF", "HR OF SER",
                "FREQ", "LIGHTHOUSE", "BEACON", "RACON", "CLOSED", "CLSD"));

        CATEGORY_RULES.put("MILITARY", words(
                "军事", "射击", "实弹", "演习", "导弹", "火箭", "水雷",
                "MILITARY", "NAVY", "NAVAL", "FIRING", "FRNG", "EXERCISE", "MISSILES?", "ROCKETS?", "SPACE DEBRIS", "RE-?ENTRY",
                "GUNNERY", "GUN", "TORPEDO(?:ES)?", "WEAPONS?", "DANGER AREAS?", "MINES?", "MINEFIELDS?", "PROHIBITED AREA"));
        CATEGORY_RULES.put("HAZARD", words(
                "沉没", "沉船", "碍航", "漂航", "漂浮", "失控",
                "ADRIFT", "DRIFTING", "DERELICT", "WRECKS?", "SUNKEN", "SUNK", "CAPSIZED", "SUBMERGED", "REEF", "SHOALS?", "ICE", "ICEBERGS?",
                "VOLCANO", "VOLCANIC", "TSUNAMI", "PIRACY", "PIRATES?", "HAZARD"));
        CATEGORY_RULES.put("OFFSHORE", words(
                "施工", "作业", "拖带", "拖轮", "试航", "调查", "勘探", "测量", "打桩", "疏浚", "钻井", "敷设", "海缆", "电缆", "管道", "潜水", "TOWING", "TOW", "TUG", "SEA TRIAL",
                "SEISMIC", "SURVEY", "CABLES?", "PIPELINES?", "OFFSHORE", "RIGS?", "DRILLING", "DRILL", "DIVING", "DIVERS?", "SALVAGE"));
        CATEGORY_RULES.put("PORT_SAR", words(
                "搜救", "遇险",
                "SEARCH AND RESCUE", "SAR", "RESCUE", "DISTRESS", "MISSING", "DREDGING", "DREDGER", "PORT CLOSED", "VESSEL", "DHOW"));
        CATEGORY_RULES.put("NAV_AID", words(
                "航标", "灯浮", "灯塔",
                "BUOYS?", "LIGHTHOUSE", "BEACON", "RACON", "AIS", "DGPS", "GPS", "GNSS", "ILS", "VOR", "DME", "NDB", "UNLIT"));
        CATEGORY_RULES.put("AIRSPACE", words(
                "AIRSPACE", "FIR", "TMA", "CTA", "CTR", "ATS", "ROUTE", "RTE", "UAS", "UAV", "DRONES?", "BALLOONS?",
                "PARAGLIDING", "PARACHUTE", "FL\\d{2,3}", "SECT", "RESTRICTED AREA"));
        CATEGORY_RULES.put("AERODROME", words(
                "RWY", "TWY", "APN", "AD", "AERODROME", "AIRPORT", "ACFT STAND", "STAND", "PRKG", "ATC", "TWR", "BIRD ACT", "BAT ACT"));
    }

    /** Names of places, which mention a hazard word without describing a hazard. */
    private static final Pattern NOT_A_HAZARD = Pattern.compile(
            "ROCKET LAUNCHING (?:STN|STATION)"
                    // The usual closing advice of a warning, not a military exercise.
                    + "|(?:MARINERS|VESSELS|SHIPS)?\\s*(?:ARE\\s+)?(?:ADVISED\\s+|REQUESTED\\s+)?TO\\s+EXERCISE\\s+(?:EXTREME\\s+|GREAT\\s+|DUE\\s+)?CAUTION"
                    + "|EXERCISE\\s+(?:EXTREME\\s+|GREAT\\s+|DUE\\s+)?CAUTION");

    private Classifier() {
    }

    public static Result classify(String subject, String qCode, String body) {
        String text = NOT_A_HAZARD.matcher(((subject == null ? "" : subject) + " " + body).toUpperCase(Locale.ROOT)).replaceAll(" ");
        Severity fromText = Severity.INFO;
        for (Map.Entry<Severity, Pattern> rule : SEVERITY_RULES.entrySet()) {
            if (rule.getValue().matcher(text).find()) {
                fromText = rule.getKey();
                break;
            }
        }
        Severity fromCode = severityFromQCode(qCode);
        Severity severity = fromCode != null && fromCode.rank > fromText.rank ? fromCode : fromText;

        String category = categoryFromQCode(qCode);
        if (category == null) {
            category = "GENERAL";
            for (Map.Entry<String, Pattern> rule : CATEGORY_RULES.entrySet()) {
                if (rule.getValue().matcher(text).find()) {
                    category = rule.getKey();
                    break;
                }
            }
        }
        return new Result(severity, category);
    }

    /** Second and third letters of a Q code name the subject: QRTCA is RT, temporary restricted. */
    private static Severity severityFromQCode(String qCode) {
        if (qCode == null || qCode.length() < 3) {
            return null;
        }
        String subject = qCode.substring(1, 3);
        return switch (subject) {
            case "RP", "WM", "WU" -> Severity.CRITICAL;
            case "RD", "RR", "RT", "RA", "WE", "WF", "WW", "WG", "FA", "LC" -> Severity.HIGH;
            default -> switch (subject.charAt(0)) {
                case 'W', 'R', 'M', 'N', 'I', 'G', 'O' -> Severity.MEDIUM;
                case 'L', 'P', 'S', 'C', 'F' -> Severity.LOW;
                default -> null;
            };
        };
    }

    private static String categoryFromQCode(String qCode) {
        if (qCode == null || qCode.length() < 3) {
            return null;
        }
        return switch (qCode.charAt(1)) {
            case 'R', 'A', 'S', 'P', 'C' -> "AIRSPACE";
            case 'W' -> qCode.startsWith("WM", 1) || qCode.startsWith("WE", 1) || qCode.startsWith("WF", 1)
                    ? "MILITARY" : "AIRSPACE";
            case 'M', 'F', 'L' -> "AERODROME";
            case 'N', 'I', 'G' -> "NAV_AID";
            case 'O' -> "HAZARD";
            default -> null;
        };
    }

    private static Pattern words(String... terms) {
        return Pattern.compile("(?<![A-Z0-9])(?:" + String.join("|", terms) + ")(?![A-Z0-9])");
    }
}
