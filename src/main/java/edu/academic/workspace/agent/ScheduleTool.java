package edu.academic.workspace.agent;

import static edu.academic.workspace.agent.AcademicTools.allow;
import static edu.academic.workspace.agent.AcademicTools.definition;
import static edu.academic.workspace.agent.AcademicTools.invalid;
import static edu.academic.workspace.agent.AcademicTools.optional;
import static edu.academic.workspace.agent.AcademicTools.required;
import static edu.academic.workspace.agent.AcademicTools.string;

import com.fasterxml.jackson.databind.JsonNode;
import edu.academic.workspace.agent.AgentWorkspaces.Workspace;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.schedule.Agenda;
import edu.academic.workspace.schedule.WeeklySchedules;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class ScheduleTool {
    static final String NAME = "manage_schedule";
    static final Map<String, ?> DEFINITION = definition(NAME, """
        读写网页「学业日程」的数据。list 查普通事项、每周规则及其实际日期；create 新增一次性事项；
        create_weekly 新增每周重复事项；update 修改普通事项；complete 更改完成状态；delete 删除普通事项；
        stop_weekly 停止某条重复规则。只在用户明确要求时写入，操作已有事项前用 list 唯一定位目标。
        """, Map.ofEntries(
        Map.entry("action", Map.of("type", "string", "enum",
            List.of("list", "create", "create_weekly", "update", "complete", "delete", "stop_weekly"))),
        Map.entry("item_id", Map.of("type", "integer", "description", "普通事项的 id")),
        Map.entry("rule_id", string("重复规则的 UUID")),
        Map.entry("title", string("事项标题；list 时可用标题关键词")),
        Map.entry("kind", Map.of("type", "string", "enum", List.of("ASSIGNMENT", "LAB", "EXAM", "OTHER"))),
        Map.entry("course", string("课程全名，可省略；修改时空字符串表示解除关联")),
        Map.entry("starts_at", string("普通事项的开始时间 YYYY-MM-DDTHH:mm，使用账号时区")),
        Map.entry("due_at", string("普通事项的截止或结束时间 YYYY-MM-DDTHH:mm，使用账号时区")),
        Map.entry("location", string("地点")),
        Map.entry("requirements", string("要求或备注")),
        Map.entry("completed", Map.of("type", "boolean", "description", "complete 时指定完成或未完成")),
        Map.entry("weekdays", Map.of("type", "array", "items", Map.of("type", "integer", "minimum", 1, "maximum", 7),
            "minItems", 1, "maxItems", 7, "uniqueItems", true, "description", "每周星期几，周一=1，周日=7")),
        Map.entry("start_time", string("每周的本地开始时间 HH:mm")),
        Map.entry("duration_minutes", Map.of("type", "integer", "minimum", 1, "maximum", 1440,
            "description", "每周每次时长，按用户提供的起止时刻换算")),
        Map.entry("minutes_before", Map.of("type", "integer", "minimum", 0, "maximum", 1440,
            "description", "仅当用户要求每周微信提醒时填写，0 表示开始时提醒")),
        Map.entry("from", string("YYYY-MM-DD；查询时为开始日期，每周新增时省略则从最近一次开始")),
        Map.entry("through", string("YYYY-MM-DD；查询时为截止日期，每周新增时省略则持续重复"))), List.of("action"));

    enum Creation { NONE, ONCE, WEEKLY }

    private static final Pattern READ_ONLY = Pattern.compile("为什么|怎么|如何|假设|举例|示例|查看|查询|截图"
        + "|(?:完成|结束|取消)(?:了|过)?(?:吗|没有|没)"
        + "|(?:不要|不用|不需要|无需|不必|先别|先不|别).{0,12}(?:修改|改|调整|移到|挪到|取消|停止|删除|删掉|去掉|标记|完成)");
    private static final Pattern EDIT = Pattern.compile("改|调整|移到|挪到|推迟|提前到|换到|更新");
    private static final Pattern COMPLETE = Pattern.compile("标记|(?:标|设)为(?:已完成|未完成|已做|未做|待办)|勾选"
        + "|把.{1,60}(?:完成|待办)|^完成.{1,80}");
    private static final Pattern DELETE = Pattern.compile("删除|删掉|去掉|移除|取消");
    private static final Pattern STOP = Pattern.compile("停止|结束|取消|删除|不再|停掉");

    private final Agenda agenda;
    private final WeeklySchedules weekly;
    private final Accounts accounts;
    private final AgentWorkspaces workspaces;
    private final Courses courses;
    private final Clock clock;

    ScheduleTool(Agenda agenda, WeeklySchedules weekly, Accounts accounts, AgentWorkspaces workspaces,
                 Courses courses, Clock clock) {
        this.agenda = agenda;
        this.weekly = weekly;
        this.accounts = accounts;
        this.workspaces = workspaces;
        this.courses = courses;
        this.clock = clock;
    }

    @Transactional
    public Object execute(Workspace workspace, UUID event, String question, JsonNode args, Creation creation) {
        String action = required(args, "action", 20);
        long userId = workspace.userId();
        ZoneId zone = accounts.zone(userId);
        if (action.equals("list")) return list(userId, zone, args);
        if (!workspaces.lockActive(workspace)) throw ApiException.badRequest("微信连接或对话已变更，请重发指令。");
        return switch (action) {
            case "create" -> {
                requireCreation(creation, Creation.ONCE);
                allow(args, "action", "title", "kind", "course", "starts_at", "due_at", "location", "requirements");
                yield agenda.create(userId, itemInput(workspace, event, zone, args, null));
            }
            case "create_weekly" -> {
                requireCreation(creation, Creation.WEEKLY);
                yield createWeekly(workspace, event, zone, args);
            }
            case "update" -> {
                requireEdit(question, EDIT);
                allow(args, "action", "item_id", "title", "kind", "course", "starts_at", "due_at", "location", "requirements");
                yield agenda.edit(userId, itemId(args), item -> itemInput(workspace, event, zone, args, item));
            }
            case "complete" -> {
                requireEdit(question, COMPLETE);
                allow(args, "action", "item_id", "completed");
                if (!args.path("completed").isBoolean()) throw invalid();
                yield agenda.complete(userId, itemId(args), args.path("completed").asBoolean());
            }
            case "delete" -> {
                requireEdit(question, DELETE);
                allow(args, "action", "item_id");
                long id = itemId(args);
                agenda.delete(userId, id);
                yield Map.of("id", id, "deleted", true);
            }
            case "stop_weekly" -> {
                requireEdit(question, STOP);
                allow(args, "action", "rule_id");
                var id = UUID.fromString(required(args, "rule_id", 36));
                weekly.stop(userId, id);
                yield Map.of("id", id, "stopped", true);
            }
            default -> throw invalid();
        };
    }

    private Object list(long userId, ZoneId zone, JsonNode args) {
        allow(args, "action", "title", "from", "through");
        String title = optional(args, "title", 200).toLowerCase(Locale.ROOT);
        LocalDate from = date(args, "from", LocalDate.now(clock.withZone(zone)));
        LocalDate through = date(args, "through", from.plusDays(6));
        var occurrences = weekly.between(userId, from, through).stream()
            .filter(item -> matches(item.title(), title)).limit(40).toList();
        Instant start = from.atStartOfDay(zone).toInstant();
        Instant end = through.plusDays(1).atStartOfDay(zone).toInstant();
        var items = agenda.list(userId).stream().filter(item -> {
            Instant last = item.dueAt() != null ? item.dueAt() : item.startsAt();
            Instant first = item.startsAt() != null ? item.startsAt() : last;
            return matches(item.title(), title) && first != null && first.isBefore(end) && !last.isBefore(start);
        }).limit(40).toList();
        var rules = weekly.list(userId).stream().filter(rule -> matches(rule.title(), title))
            .filter(rule -> title.isEmpty()
                ? occurrences.stream().anyMatch(item -> item.ruleId().equals(rule.id()))
                : rule.stoppedAt() == null && rule.includesDate(from)).limit(40).toList();
        return Map.of("items", items, "weekly_rules", rules, "weekly_occurrences", occurrences, "zone", zone.getId(),
            "from", from, "through", through);
    }

    private Agenda.Input itemInput(Workspace workspace, UUID event, ZoneId zone, JsonNode args, Agenda.Item item) {
        String title = item == null || args.has("title") ? required(args, "title", 200) : item.title();
        String kindName = optional(args, "kind", 16);
        var kind = kindName.isEmpty() ? (item == null ? Agenda.Kind.OTHER : item.kind()) : Agenda.Kind.valueOf(kindName);
        Long course = item == null || args.has("course") ? course(workspace.userId(), args) : item.courseId();
        var start = scheduleTime(args, "starts_at", item == null ? null : item.startsAt(), zone);
        var due = scheduleTime(args, "due_at", item == null ? null : item.dueAt(), zone);
        if ((kind == Agenda.Kind.EXAM && start == null) || (start == null && due == null)) {
            throw ApiException.badRequest("请给出事项的具体日期和时间，考试需要开始时间。");
        }
        if (kind != Agenda.Kind.EXAM && due == null) due = start;
        if (start != null && due != null && due.isBefore(start)) {
            throw ApiException.badRequest("结束或截止时间不能早于开始时间。");
        }
        String location = item == null || args.has("location") ? optional(args, "location", 200) : item.location();
        String requirements = item == null || args.has("requirements")
            ? optional(args, "requirements", 4000) : item.requirements();
        var calendarTime = kind == Agenda.Kind.EXAM ? start : due;
        var submission = UUID.nameUUIDFromBytes((workspace.accountKey() + ":schedule:" + event + ":" + kind
            + ":" + course + ":" + calendarTime + ":" + title.toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.UTF_8));
        return new Agenda.Input(course, title, kind, item == null ? "微信 Agent" : item.source(),
            due, start, location, requirements, submission, false);
    }

    private List<WeeklySchedules.Rule> createWeekly(Workspace workspace, UUID event, ZoneId zone, JsonNode args) {
        allow(args, "action", "title", "course", "weekdays", "start_time", "duration_minutes",
            "minutes_before", "from", "through");
        long userId = workspace.userId();
        String title = required(args, "title", 200);
        Long course = course(userId, args);
        LocalTime time;
        try {
            time = LocalTime.parse(required(args, "start_time", 5));
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("每周开始时间请使用 HH:mm。");
        }
        int duration = integer(args.path("duration_minutes"), 1, 1440);
        Integer lead = args.has("minutes_before") ? integer(args.path("minutes_before"), 0, 1440) : null;
        var days = EnumSet.noneOf(DayOfWeek.class);
        var weekdays = args.path("weekdays");
        if (!weekdays.isArray() || weekdays.isEmpty() || weekdays.size() > 7) throw invalid();
        for (var day : weekdays) {
            if (!days.add(DayOfWeek.of(integer(day, 1, 7)))) throw invalid();
        }
        var now = clock.instant().atZone(zone);
        LocalDate first = date(args, "from", now.toLocalTime().isBefore(time) ? now.toLocalDate() : now.toLocalDate().plusDays(1));
        LocalDate last = date(args, "through", null);
        var saved = new ArrayList<WeeklySchedules.Rule>();
        for (var day : days) {
            var id = stableId(workspace, event, "weekly:" + day + ":" + time + ":" + title.toLowerCase(Locale.ROOT));
            var rule = weekly.find(userId, id).orElseGet(() -> {
                weekly.create(userId, id, workspace.accountKey(), zone,
                    new WeeklySchedules.Input(course, title, day, time, duration, first, last, lead));
                return weekly.find(userId, id).orElseThrow();
            });
            saved.add(rule);
        }
        return saved;
    }

    private Long course(long userId, JsonNode args) {
        String name = optional(args, "course", 100);
        if (name.isEmpty()) return null;
        var matches = courses.list(userId).stream()
            .filter(course -> course.name().replaceAll("\\s+", "").equalsIgnoreCase(name.replaceAll("\\s+", ""))).toList();
        if (matches.size() != 1) throw ApiException.badRequest("请核对要绑定的课程全名。");
        return matches.getFirst().id();
    }

    private static LocalDateTime scheduleTime(JsonNode args, String field, Instant previous, ZoneId zone) {
        String value = optional(args, field, 25);
        try {
            if (args.has(field)) return value.isEmpty() ? null : LocalDateTime.parse(value);
            return previous == null ? null : LocalDateTime.ofInstant(previous, zone);
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("日期和时间请使用账号时区及 YYYY-MM-DDTHH:mm 格式。");
        }
    }

    private static LocalDate date(JsonNode args, String field, LocalDate fallback) {
        String value = optional(args, field, 10);
        try {
            return value.isEmpty() ? fallback : LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("日期请使用 YYYY-MM-DD。");
        }
    }

    private static int integer(JsonNode value, int min, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < min || value.asInt() > max) {
            throw invalid();
        }
        return value.asInt();
    }

    private static long itemId(JsonNode args) {
        var id = args.path("item_id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) throw invalid();
        return id.asLong();
    }

    private static UUID stableId(Workspace workspace, UUID event, String key) {
        return UUID.nameUUIDFromBytes((workspace.accountKey() + ":" + event + ":" + key).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean matches(String value, String title) {
        return value.toLowerCase(Locale.ROOT).contains(title);
    }

    private static void requireCreation(Creation actual, Creation expected) {
        if (actual != expected) throw ApiException.badRequest(actual == Creation.NONE
            ? "请先明确告诉我需要添加日程。" : "请按用户已经选择的重复方式添加日程。");
    }

    private static void requireEdit(String question, Pattern action) {
        if (READ_ONLY.matcher(question).find() || !action.matcher(question).find()
            || question.matches("^(?:取消|删除|删掉|停止|完成)[。！! ]*$")) {
            throw ApiException.badRequest("请明确告诉我要操作哪条日程，以及要做的改动。");
        }
    }
}
