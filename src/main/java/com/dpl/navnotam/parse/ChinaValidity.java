package com.dpl.navnotam.parse;

import com.dpl.navnotam.parse.date.DateTimeParser;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validity periods in Chinese coastal warnings. These usually omit the year, and times with no zone
 * are Beijing time: the same warning reads 1600 in Chinese and 0800 UTC in the official English.
 */
final class ChinaValidity {

    record Result(Instant from, Instant to, String schedule) {
    }

    private static final ZoneOffset BEIJING = ZoneOffset.ofHours(8);

    private static final String ZH_DATE = "(?:(\\d{2,4})年)?(\\d{1,2})月(\\d{1,2})日";
    private static final String ZH_TIME = "(?:约?(\\d{2})(\\d{2})?时?)?";

    /** 26年11月1日0600时至10日1200时, 10月30日0700时至11月5日2400时, 11月1日至3日 */
    private static final Pattern ZH_RANGE = Pattern.compile(
            ZH_DATE + ZH_TIME + "\\s*(?:至|到|—|-)\\s*(?:(?:(\\d{2,4})年)?(\\d{1,2})月)?(\\d{1,2})日" + ZH_TIME);

    /** 2026年11月1日1500时至2100时: both times on the one day. */
    private static final Pattern ZH_SAME_DAY = Pattern.compile(ZH_DATE + "\\s*(\\d{4})时?\\s*(?:至|到|—|-)\\s*(\\d{4})时?");

    private static final Pattern ZH_SINGLE = Pattern.compile(ZH_DATE + ZH_TIME);

    /** 每日0800时至1800时, which some text mistypes as 09000时. */
    private static final Pattern ZH_DAILY = Pattern.compile("每日\\s*(\\d{4})\\d?时?\\s*(?:至|到|—|-)\\s*(\\d{4})\\d?时?");

    private static final String MON = "(JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUNE?|JULY?|AUG(?:UST)?|SEP(?:T(?:EMBER)?)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?)";
    private static final int FLAGS = Pattern.CASE_INSENSITIVE;

    /** 300800UTC OCT */
    private static final Pattern EN_DTG = Pattern.compile("(?<!\\d)(\\d{2})(\\d{2})(\\d{2})\\s?(?:UTC|Z)\\s+" + MON, FLAGS);
    /** FROM 22 TO 30 OCT */
    private static final Pattern EN_DAY_RANGE = Pattern.compile("(?<![\\d.\\-/])(\\d{1,2})\\s+(?:TO|-)\\s+(\\d{1,2})\\s+" + MON + "\\b", FLAGS);
    /** 22 OCT TO 3 NOV */
    private static final Pattern EN_TWO_MONTHS = Pattern.compile("(?<![\\d.\\-/])(\\d{1,2})\\s+" + MON + "\\s+(?:TO|-)\\s+(\\d{1,2})\\s+" + MON + "\\b", FLAGS);
    /** ON 19 OCT */
    private static final Pattern EN_ON_DAY = Pattern.compile("\\bON\\s+(\\d{1,2})\\s+" + MON + "\\b", FLAGS);
    /** on October 30 */
    private static final Pattern EN_ON_MONTH_DAY = Pattern.compile("\\bON\\s+" + MON + "\\s+(\\d{1,2})\\b", FLAGS);

    private ChinaValidity() {
    }

    static Result extract(String body, Instant issued) {
        int issuedYear = issued == null ? LocalDate.now(ZoneOffset.UTC).getYear() : issued.atOffset(BEIJING).getYear();
        Matcher daily = ZH_DAILY.matcher(body);
        Integer dailyStart = null;
        Integer dailyEnd = null;
        String schedule = null;
        if (daily.find()) {
            dailyStart = Integer.valueOf(daily.group(1));
            dailyEnd = Integer.valueOf(daily.group(2));
            schedule = daily.group(1) + "-" + daily.group(2) + " daily, Beijing time";
        }

        Matcher range = ZH_RANGE.matcher(body);
        if (range.find()) {
            int year = yearOf(range.group(1), issuedYear);
            int month = Integer.parseInt(range.group(2));
            int day = Integer.parseInt(range.group(3));
            int endYear = range.group(6) != null ? DateTimeParser.year(range.group(6)) : year;
            int endMonth = range.group(7) != null ? Integer.parseInt(range.group(7)) : month;
            int endDay = Integer.parseInt(range.group(8));
            if (range.group(7) == null && endDay < day) {
                endMonth = month == 12 ? 1 : month + 1;
                endYear = month == 12 ? year + 1 : year;
            } else if (range.group(6) == null && endMonth < month) {
                endYear = year + 1;
            }
            Instant from = beijing(year, month, day, clock(range.group(4), range.group(5), dailyStart, 0));
            Instant to = beijing(endYear, endMonth, endDay, clock(range.group(9), range.group(10), dailyEnd, 2359));
            return new Result(from, to, schedule);
        }

        Matcher sameDay = ZH_SAME_DAY.matcher(body);
        if (sameDay.find()) {
            int year = yearOf(sameDay.group(1), issuedYear);
            int month = Integer.parseInt(sameDay.group(2));
            int day = Integer.parseInt(sameDay.group(3));
            return new Result(beijing(year, month, day, Integer.parseInt(sameDay.group(4))),
                    beijing(year, month, day, Integer.parseInt(sameDay.group(5))), schedule);
        }

        Matcher single = ZH_SINGLE.matcher(body);
        if (single.find()) {
            int year = yearOf(single.group(1), issuedYear);
            int month = Integer.parseInt(single.group(2));
            int day = Integer.parseInt(single.group(3));
            // "即日起至12月31日" means from now until that date, so a date after 至 is the end.
            String before = body.substring(Math.max(0, single.start() - 3), single.start());
            if (before.contains("至") || before.contains("到")) {
                return new Result(null, beijing(year, month, day, clock(single.group(4), single.group(5), dailyEnd, 2359)), schedule);
            }
            Instant from = beijing(year, month, day, clock(single.group(4), single.group(5), dailyStart, 0));
            return new Result(from, null, schedule);
        }
        return english(body, issuedYear, schedule);
    }

    private static Result english(String body, int year, String schedule) {
        Matcher dtg = EN_DTG.matcher(body);
        if (dtg.find()) {
            int month = DateTimeParser.month(dtg.group(4));
            Instant from = DateTimeParser.build(year, month, Integer.parseInt(dtg.group(1)), Integer.parseInt(dtg.group(2)),
                    Integer.parseInt(dtg.group(3)), 0, ZoneOffset.UTC).orElse(null);
            return new Result(from, null, schedule);
        }
        Matcher two = EN_TWO_MONTHS.matcher(body);
        if (two.find()) {
            int startMonth = DateTimeParser.month(two.group(2));
            int endMonth = DateTimeParser.month(two.group(4));
            return new Result(beijing(year, startMonth, Integer.parseInt(two.group(1)), 0),
                    beijing(endMonth < startMonth ? year + 1 : year, endMonth, Integer.parseInt(two.group(3)), 2359), schedule);
        }
        Matcher days = EN_DAY_RANGE.matcher(body);
        if (days.find()) {
            int month = DateTimeParser.month(days.group(3));
            return new Result(beijing(year, month, Integer.parseInt(days.group(1)), 0),
                    beijing(year, month, Integer.parseInt(days.group(2)), 2359), schedule);
        }
        Matcher on = EN_ON_DAY.matcher(body);
        if (on.find()) {
            return oneDay(year, DateTimeParser.month(on.group(2)), Integer.parseInt(on.group(1)), schedule);
        }
        Matcher onMonth = EN_ON_MONTH_DAY.matcher(body);
        if (onMonth.find()) {
            return oneDay(year, DateTimeParser.month(onMonth.group(1)), Integer.parseInt(onMonth.group(2)), schedule);
        }
        return new Result(null, null, schedule);
    }

    private static Result oneDay(int year, int month, int day, String schedule) {
        return new Result(beijing(year, month, day, 0), beijing(year, month, day, 2359), schedule);
    }

    private static int clock(String hours, String minutes, Integer fallback, int otherwise) {
        if (hours != null) {
            return Integer.parseInt(hours) * 100 + (minutes == null ? 0 : Integer.parseInt(minutes));
        }
        return fallback != null ? fallback : otherwise;
    }

    private static int yearOf(String raw, int fallback) {
        return raw == null ? fallback : DateTimeParser.year(raw);
    }

    private static Instant beijing(int year, int month, int day, int hhmm) {
        Optional<Instant> built = DateTimeParser.build(year, month, day, hhmm / 100, hhmm % 100, 0, BEIJING);
        return built.orElse(null);
    }
}
