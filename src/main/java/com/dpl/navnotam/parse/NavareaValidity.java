package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.date.DateTimeParser;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the validity period out of NAVAREA prose, where dates are written many different ways. */
final class NavareaValidity {

    record Result(Instant from, Instant to, String schedule) {
    }

    private static final String MON = "(JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUNE?|JULY?|AUG(?:UST)?|SEP(?:T(?:EMBER)?)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?)";
    private static final String YEAR = "(\\d{4}|\\d{2})(?!\\d)";
    private static final int FLAGS = Pattern.CASE_INSENSITIVE;

    /** 290930 TO 300330 UTC SEP 26 */
    private static final Pattern DTG_RANGE_SHARED_MONTH = Pattern.compile(
            "(?<!\\d)(\\d{2})(\\d{2})(\\d{2})Z?\\s*(?:UTC\\s+)?(?:TO|THRU|UNTIL|-)\\s*(\\d{2})(\\d{2})(\\d{2})Z?\\s*(?:UTC\\s+)?" + MON + "\\s+" + YEAR, FLAGS);

    /** 290930 UTC SEP TO 020330 UTC OCT 26 */
    private static final Pattern DTG_RANGE_TWO_MONTHS = Pattern.compile(
            "(?<!\\d)(\\d{2})(\\d{2})(\\d{2})Z?\\s*(?:UTC\\s+)?" + MON + "(?:\\s+" + YEAR + ")?\\s+(?:TO|THRU|UNTIL|-)\\s*(\\d{2})(\\d{2})(\\d{2})Z?\\s*(?:UTC\\s+)?" + MON + "\\s+" + YEAR, FLAGS);

    /** 30 SEP TO 02 OCT 26, 30 SEP 26 TO 02 OCT 26 */
    private static final Pattern DAY_RANGE_TWO_MONTHS = Pattern.compile(
            "(?<![\\d.\\-])(\\d{1,2})\\s+" + MON + "(?:\\s+" + YEAR + ")?\\s+(?:TO|THRU|UNTIL|-)\\s*(\\d{1,2})\\s+" + MON + "\\s+" + YEAR, FLAGS);

    /** 01 TO 31 AUG 26, 01-15 OCT 2026 */
    private static final Pattern DAY_RANGE_SHARED_MONTH = Pattern.compile(
            "(?<![\\d.\\-/])(\\d{1,2})\\s*(?:TO|THRU|-)\\s*(\\d{1,2})\\s+" + MON + "\\s+" + YEAR, FLAGS);

    /** ON 01-03, 06-10, 13-17 AND 27-31 JUL 26: a list of days in one month. */
    private static final Pattern DAY_LIST = Pattern.compile(
            "\\bON\\s+((?:\\d{1,2}(?:\\s*-\\s*\\d{1,2})?(?:\\s*,\\s*|\\s+AND\\s+))*\\d{1,2}(?:\\s*-\\s*\\d{1,2})?)\\s+" + MON + "\\s+" + YEAR, FLAGS);

    /** 0030 TO 1030 UTC [DAILY], a time window for the days in the range. */
    private static final Pattern TIME_WINDOW = Pattern.compile(
            "(?<![\\d.\\-/])(\\d{4})\\s*(?:TO|-)\\s*(\\d{4})\\s*(?:UTC|Z|GMT)(\\s+DAILY)?", FLAGS);

    private static final Pattern CANCEL_AT = Pattern.compile(
            "\\bCANCEL\\s+(?:[A-Z0-9/ ]+?\\s+AND\\s+)?THIS\\s+(?:MSG|MESSAGE|WARNING|NOTICE)\\s+(\\d{2})(\\d{2})(\\d{2})Z?\\s*(?:UTC\\s+)?" + MON + "\\s+" + YEAR, FLAGS);

    private NavareaValidity() {
    }

    static Result extract(String body) {
        Instant from = null;
        Instant to = null;
        String schedule = null;
        int[] window = null;

        Matcher time = TIME_WINDOW.matcher(body);
        if (time.find()) {
            window = new int[] {Integer.parseInt(time.group(1)), Integer.parseInt(time.group(2))};
            schedule = time.group(1) + "-" + time.group(2) + " UTC" + (time.group(3) != null ? " DAILY" : "");
        }

        Matcher m = DTG_RANGE_SHARED_MONTH.matcher(body);
        Matcher twoDtg = DTG_RANGE_TWO_MONTHS.matcher(body);
        Matcher twoDays = DAY_RANGE_TWO_MONTHS.matcher(body);
        Matcher oneMonth = DAY_RANGE_SHARED_MONTH.matcher(body);
        Matcher list = DAY_LIST.matcher(body);
        if (m.find()) {
            int month = DateTimeParser.month(m.group(7));
            int year = DateTimeParser.year(m.group(8));
            int startDay = Integer.parseInt(m.group(1));
            int endDay = Integer.parseInt(m.group(4));
            // "290930 TO 020330 UTC OCT 26": the start day belongs to the month before.
            boolean rolls = startDay > endDay;
            int startMonth = rolls ? (month == 1 ? 12 : month - 1) : month;
            int startYear = rolls && month == 1 ? year - 1 : year;
            from = at(startYear, startMonth, startDay, m.group(2), m.group(3));
            to = at(year, month, endDay, m.group(5), m.group(6));
        } else if (twoDtg.find()) {
            int endYear = DateTimeParser.year(twoDtg.group(10));
            int startMonth = DateTimeParser.month(twoDtg.group(4));
            int endMonth = DateTimeParser.month(twoDtg.group(9));
            int startYear = twoDtg.group(5) != null ? DateTimeParser.year(twoDtg.group(5)) : yearBefore(startMonth, endMonth, endYear);
            from = at(startYear, startMonth, Integer.parseInt(twoDtg.group(1)), twoDtg.group(2), twoDtg.group(3));
            to = at(endYear, endMonth, Integer.parseInt(twoDtg.group(6)), twoDtg.group(7), twoDtg.group(8));
        } else if (twoDays.find()) {
            int endYear = DateTimeParser.year(twoDays.group(6));
            int startMonth = DateTimeParser.month(twoDays.group(2));
            int endMonth = DateTimeParser.month(twoDays.group(5));
            int startYear = twoDays.group(3) != null ? DateTimeParser.year(twoDays.group(3)) : yearBefore(startMonth, endMonth, endYear);
            from = dayStart(startYear, startMonth, Integer.parseInt(twoDays.group(1)), window);
            to = dayEnd(endYear, endMonth, Integer.parseInt(twoDays.group(4)), window);
        } else if (list.find()) {
            int month = DateTimeParser.month(list.group(2));
            int year = DateTimeParser.year(list.group(3));
            int lowest = 32;
            int highest = 0;
            Matcher days = Pattern.compile("\\d{1,2}").matcher(list.group(1));
            while (days.find()) {
                int day = Integer.parseInt(days.group());
                lowest = Math.min(lowest, day);
                highest = Math.max(highest, day);
            }
            from = dayStart(year, month, lowest, window);
            to = dayEnd(year, month, highest, window);
        } else if (oneMonth.find()) {
            int month = DateTimeParser.month(oneMonth.group(3));
            int year = DateTimeParser.year(oneMonth.group(4));
            from = dayStart(year, month, Integer.parseInt(oneMonth.group(1)), window);
            to = dayEnd(year, month, Integer.parseInt(oneMonth.group(2)), window);
        }

        Matcher cancel = CANCEL_AT.matcher(body);
        if (cancel.find()) {
            Instant cancelAt = at(DateTimeParser.year(cancel.group(5)), DateTimeParser.month(cancel.group(4)),
                    Integer.parseInt(cancel.group(1)), cancel.group(2), cancel.group(3));
            if (cancelAt != null) {
                to = cancelAt;
            }
        }
        return new Result(from, to, schedule);
    }

    private static int yearBefore(int startMonth, int endMonth, int endYear) {
        return startMonth > endMonth ? endYear - 1 : endYear;
    }

    private static Instant at(int year, int month, int day, String hour, String minute) {
        return build(year, month, day, Integer.parseInt(hour), Integer.parseInt(minute));
    }

    private static Instant dayStart(int year, int month, int day, int[] window) {
        return window == null ? build(year, month, day, 0, 0) : build(year, month, day, window[0] / 100, window[0] % 100);
    }

    private static Instant dayEnd(int year, int month, int day, int[] window) {
        return window == null ? build(year, month, day, 23, 59) : build(year, month, day, window[1] / 100, window[1] % 100);
    }

    private static Instant build(int year, int month, int day, int hour, int minute) {
        Optional<Instant> built = DateTimeParser.build(year, month, day, hour, minute, 0, ZoneOffset.UTC);
        return built.orElse(null);
    }
}
