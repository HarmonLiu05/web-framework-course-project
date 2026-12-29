package edu.academic.workspace.agent;

import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.schedule.Agenda;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class DeadlineTool {
    static final String NAME = "list_deadlines";
    private static final int DISPLAY_LIMIT = 6;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    enum Period {
        TODAY("今天"), TOMORROW("明天"), THIS_WEEK("本周"), NEXT_WEEK("下周"),
        NEXT_SEVEN_DAYS("未来七天"), OVERDUE("已逾期"), UPCOMING("未来事项");

        final String label;

        Period(String label) {
            this.label = label;
        }

        String argument() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    record Entry(long id, String title, String kind, String time, String calendarTime, boolean overdue) {}
    record Deadlines(String period, int total, List<Entry> items) {
        String asText() {
            if (items.isEmpty()) {
                return period + "没有需要查看的 DDL 或考试。";
            }
            StringBuilder text = new StringBuilder(period).append(" DDL（").append(total).append(" 项）");
            for (Entry item : items) {
                text.append('\n').append(item.time()).append(" · ").append(item.kind()).append(" · ")
                    .append(item.title());
                if (item.overdue()) {
                    text.append("（已逾期）");
                }
            }
            if (total > items.size()) {
                text.append("\n更多事项可在网页的学业日程查看。");
            }
            return text.toString();
        }
    }

    static final Map<String, ?> DEFINITION = Map.of("type", "function", "function", Map.of(
        "name", NAME,
        "description", "读取待完成的 DDL 和考试。找用户指定的未来事项时用 upcoming 和标题关键词；返回后用 id 引用事项。",
        "parameters", Map.of("type", "object", "additionalProperties", false, "required", List.of("period"),
            "properties", Map.of(
                "period", Map.of("type", "string", "enum", Arrays.stream(Period.values()).map(Period::argument).toList()),
                "title", Map.of("type", "string", "description", "可选，事项标题中的关键词", "maxLength", 100)))));

    private final Agenda agenda;
    private final Accounts accounts;
    private final Clock clock;

    DeadlineTool(Agenda agenda, Accounts accounts, Clock clock) {
        this.agenda = agenda;
        this.accounts = accounts;
        this.clock = clock;
    }

    Deadlines list(long userId, Period period) {
        return list(userId, period, "");
    }

    Deadlines list(long userId, Period period, String title) {
        ZoneId zone = accounts.zone(userId);
        Instant now = clock.instant();
        LocalDate today = now.atZone(zone).toLocalDate();
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Instant from = switch (period) {
            case TODAY -> start(today, zone);
            case TOMORROW -> start(today.plusDays(1), zone);
            case THIS_WEEK -> start(monday, zone);
            case NEXT_WEEK -> start(monday.plusWeeks(1), zone);
            case NEXT_SEVEN_DAYS, UPCOMING -> now;
            case OVERDUE -> Instant.MIN;
        };
        Instant until = switch (period) {
            case TODAY -> start(today.plusDays(1), zone);
            case TOMORROW -> start(today.plusDays(2), zone);
            case THIS_WEEK -> start(monday.plusWeeks(1), zone);
            case NEXT_WEEK -> start(monday.plusWeeks(2), zone);
            case NEXT_SEVEN_DAYS -> start(today.plusDays(7), zone);
            case OVERDUE -> now;
            case UPCOMING -> Instant.MAX;
        };
        String keyword = title.toLowerCase(Locale.ROOT);
        List<Agenda.Item> items = agenda.list(userId).stream()
            .filter(item -> !item.completed() && item.calendarTime() != null)
            .filter(item -> item.title().toLowerCase(Locale.ROOT).contains(keyword))
            .filter(item -> period != Period.OVERDUE || item.overdue())
            .filter(item -> !item.calendarTime().isBefore(from) && item.calendarTime().isBefore(until))
            .sorted(Comparator.comparing(Agenda.Item::calendarTime).thenComparingLong(Agenda.Item::id)).toList();
        List<Entry> first = items.stream().limit(DISPLAY_LIMIT).map(item -> new Entry(item.id(), item.title(), switch (item.kind()) {
            case ASSIGNMENT -> "作业";
            case EXAM -> "考试";
            case LAB -> "实验";
            case OTHER -> "事项";
        }, TIME.format(item.calendarTime().atZone(zone)), item.calendarTime().atZone(zone).toOffsetDateTime().toString(),
            item.overdue())).toList();
        return new Deadlines(period.label, items.size(), first);
    }

    private static Instant start(LocalDate date, ZoneId zone) {
        return date.atStartOfDay(zone).toInstant();
    }
}
