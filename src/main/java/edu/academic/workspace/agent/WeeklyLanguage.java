package edu.academic.workspace.agent;

import edu.academic.workspace.common.ApiException;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WeeklyLanguage {
    private static final String NUMBER = "[0-9一二两俩三四五六七八九十零〇]+";
    static final String SPAN = "(?:半(?:个)?小时|" + NUMBER + "(?:个)?小时(?:半|又?" + NUMBER
        + "分钟)?|" + NUMBER + "分钟)";
    private static final String DATE = "(?:\\d{4}\\s*[-年]\\s*\\d{1,2}\\s*[-月]\\s*\\d{1,2}(?:\\s*[日号])?"
        + "|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*[日号]|今天|明天|(?:本周|这周|下周)[一二三四五六日天]?)";
    private static final Pattern WEEKLY = Pattern.compile("每(?:周|星期|礼拜)\\s*([一二三四五六日天1-7])?");
    private static final Pattern REQUEST = Pattern.compile("记录|提醒|添加|安排|录入|记一下|上课|上[^，。！？\\s]+");
    static final Pattern CLOCK = Pattern.compile(
        "(凌晨|早上|上午|中午|下午|傍晚|晚上)?\\s*(" + NUMBER + ")(?:[点时](半|刻|" + NUMBER
            + "分?)?|[:：]([0-5][0-9]))(?!钟|间|[0-9])");
    private static final Pattern LEAD = Pattern.compile("提前\\s*(" + SPAN + ")|开始前\\s*(" + SPAN + ")");
    private static final Pattern NO_REMINDER = Pattern.compile("(?:不需要|不用|不要|取消|无需)(?:微信)?提醒|^不提醒[。！ ]*$");
    private static final Pattern AT_START = Pattern.compile("(?:开始|上课|开课|届时)(?:的?时候|时)?(?:就)?提醒|准时提醒");
    private static final Pattern RANGE = Pattern.compile(
        "(?:从\\s*)?(" + DATE + ")\\s*(?:开始|起)?\\s*[,，]?\\s*(?:直到|到|至|~|～|—|–)\\s*(" + DATE + ")");
    private static final Pattern FROM = Pattern.compile("从\\s*(" + DATE + ")|(" + DATE + ")\\s*(?:起|开始)");
    private static final Pattern THROUGH = Pattern.compile("(?:截至|截止(?:到|至)?|到|至)\\s*(" + DATE + ")|(" + DATE + ")\\s*(?:结束|为止)");
    private static final Pattern ONLY_DATE = Pattern.compile("^\\s*(" + DATE + ")\\s*[。！]?$");
    private static final Pattern DURATION = Pattern.compile(SPAN);
    private static final Pattern TITLE = Pattern.compile("(?:课程(?:是|叫|[:：])|标题(?:是|叫|[:：])|(?:要)?上)\\s*[「《“]?([^，。！？；「」《》“”]+)");
    private static final Pattern QUOTED = Pattern.compile("[「《“]([^」》”]{1,200})[」》”]");

    record Draft(String title, DayOfWeek day, LocalTime time, Integer duration, LocalDate from, LocalDate through,
                 boolean wantsReminder, Integer lead) {
        boolean complete() {
            return title != null && day != null && time != null && duration != null && from != null && through != null
                && (!wantsReminder || lead != null);
        }
    }

    static boolean request(String text) {
        return WEEKLY.matcher(text).find() && REQUEST.matcher(text).find()
            && !text.matches(".*(?:有哪些|有哪几|是什么|怎么|如何|查询|查看|取消每|停止每).*");
    }

    static boolean followUp(String text) {
        return text.matches("^(?:就)?(?:提前|开始前|开始时|开课时|上课时|准时提醒|不需要提醒|不用提醒|不要提醒|无需提醒"
            + "|课程(?:是|叫|[:：])|标题(?:是|叫|[:：])|从|到|截至|截止到|每(?:周|星期|礼拜)).*")
            || RANGE.matcher(text).lookingAt() || ONLY_DATE.matcher(text).matches()
            || DURATION.matcher(text.replaceFirst("^(?:每次|时长)", "")).matches() || CLOCK.matcher(text).matches();
    }

    static Draft merge(String text, Draft old, LocalDate today) {
        var week = WEEKLY.matcher(text);
        DayOfWeek day = old.day();
        String activity = text;
        boolean hasWeek = week.find();
        if (hasWeek && week.group(1) != null) {
            String weekday = week.group(1);
            day = DayOfWeek.of("日天".contains(weekday) ? 7 : number(weekday));
            activity = text.substring(week.end());
        }
        var leadMatch = LEAD.matcher(activity);
        boolean hasLead = leadMatch.find();
        boolean noReminder = NO_REMINDER.matcher(activity).find();
        boolean atStart = AT_START.matcher(activity).find();
        boolean wants = !noReminder && (old.wantsReminder() || activity.contains("提醒") || hasLead);
        Integer lead = old.lead();
        if (!wants) lead = null;
        else if (hasLead) lead = minutes(group(leadMatch.group(1), leadMatch.group(2)));
        else if (atStart) lead = 0;

        String details = LEAD.matcher(activity).replaceAll("");
        var timeMatch = CLOCK.matcher(details);
        LocalTime time = old.time();
        String afterTime = details;
        if (timeMatch.find()) {
            time = clockTime(timeMatch);
            afterTime = details.substring(timeMatch.end());
        }
        var durationMatch = DURATION.matcher(details);
        Integer duration = durationMatch.find() ? Integer.valueOf(minutes(durationMatch.group())) : old.duration();

        String title = old.title();
        var named = TITLE.matcher(afterTime);
        var quoted = QUOTED.matcher(details);
        if (quoted.find()) title = quoted.group(1);
        else if ((hasWeek || details.matches(".*(?:课程|标题)(?:是|叫|[:：]).*")) && named.find()) {
            String value = activityName(named.group(1)).replaceFirst("上$", "").strip();
            if (!value.isBlank()) title = value;
        } else if (hasWeek && time != null && !afterTime.equals(details)) {
            String value = activityName(afterTime);
            if (!value.isBlank()) title = value;
        }

        LocalDate from = old.from();
        LocalDate through = old.through();
        var range = RANGE.matcher(text);
        if (range.find()) {
            from = date(range.group(1), today, false);
            through = date(range.group(2), today, true);
        } else {
            var start = FROM.matcher(text);
            var end = THROUGH.matcher(text);
            var single = ONLY_DATE.matcher(text);
            if (start.find()) from = date(group(start.group(1), start.group(2)), today, false);
            if (end.find()) through = date(group(end.group(1), end.group(2)), today, true);
            if (single.matches()) {
                if (from == null) from = date(single.group(1), today, false);
                else if (through == null) through = date(single.group(1), today, true);
            }
        }
        if (lead != null && (lead < 0 || lead > 1440)) {
            throw ApiException.badRequest("提醒时间须在开始时至提前 24 小时之间。");
        }
        if (duration != null && (duration < 1 || duration > 1440)) {
            throw ApiException.badRequest("每次时长须在 1 至 1440 分钟之间。");
        }
        return new Draft(title, day, time, duration, from, through, wants, lead);
    }

    private static String activityName(String value) {
        return DURATION.matcher(value).replaceFirst("").replaceFirst("^(?:\\s*[，,:：]|\\s)*", "")
            .replaceFirst("(?:从|到|至)(?=\\s*" + DATE + ").*$", "")
            .replaceFirst("(?:[，。！？；]|上课|持续|帮我|请|记得|提醒|记录|安排|添加|开始|结束).*$", "").strip();
    }

    private static LocalDate date(String value, LocalDate today, boolean end) {
        value = value.replaceAll("\\s+", "");
        if (value.equals("今天")) return today;
        if (value.equals("明天")) return today.plusDays(1);
        if (value.startsWith("本周") || value.startsWith("这周") || value.startsWith("下周")) {
            var monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            if (value.startsWith("下周")) monday = monday.plusWeeks(1);
            if (value.length() == 2) return monday.plusDays(end ? 6 : 0);
            String weekday = value.substring(2);
            return monday.plusDays("日天".contains(weekday) ? 6 : number(weekday) - 1);
        }
        var parts = value.replaceFirst("[日号]$", "").split("[-年月]");
        int year = parts.length == 3 ? Integer.parseInt(parts[0]) : today.getYear();
        return LocalDate.of(year, Integer.parseInt(parts[parts.length - 2]), Integer.parseInt(parts[parts.length - 1]));
    }

    static LocalTime clockTime(Matcher match) {
        int hour = number(match.group(2));
        String meridiem = match.group(1);
        if (meridiem != null && hour > 12) throw new DateTimeException("Invalid hour with period of day");
        if (meridiem != null && "下午傍晚晚上".contains(meridiem) && hour < 12) hour += 12;
        if ("中午".equals(meridiem) && hour < 11) hour += 12;
        if ("凌晨".equals(meridiem) && hour == 12) hour = 0;
        var minute = group(match.group(3), match.group(4));
        return LocalTime.of(hour, minute == null ? 0 : switch (minute) {
            case "半" -> 30;
            case "刻" -> 15;
            default -> number(minute.replace("分", ""));
        });
    }

    static int minutes(String value) {
        var normalized = value.replace("个", "").replace("又", "");
        if (normalized.equals("半小时")) return 30;
        if (!normalized.contains("小时")) return number(normalized.replace("分钟", ""));
        var parts = normalized.split("小时", -1);
        int rest = parts[1].equals("半") ? 30 : (parts[1].isEmpty() ? 0 : number(parts[1].replace("分钟", "")));
        return Math.addExact(Math.multiplyExact(number(parts[0]), 60), rest);
    }

    private static int number(String value) {
        if (value.matches("[0-9]+")) return Integer.parseInt(value);
        int tens = value.indexOf('十');
        if (tens >= 0) {
            return (tens == 0 ? 1 : number(value.substring(0, tens))) * 10
                + (tens == value.length() - 1 ? 0 : number(value.substring(tens + 1)));
        }
        return switch (value) {
            case "零", "〇" -> 0;
            case "一" -> 1;
            case "二", "两", "俩" -> 2;
            case "三" -> 3;
            case "四" -> 4;
            case "五" -> 5;
            case "六" -> 6;
            case "七" -> 7;
            case "八" -> 8;
            case "九" -> 9;
            default -> throw new DateTimeException("Invalid number");
        };
    }

    private static String group(String first, String second) {
        return first == null ? second : first;
    }
}
