package edu.academic.workspace.agent;

import com.fasterxml.jackson.databind.JsonNode;
import edu.academic.workspace.agent.AgentWorkspaces.Workspace;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.knowledge.KnowledgeAnswers;
import edu.academic.workspace.schedule.Agenda;
import edu.academic.workspace.schedule.NoticeExtraction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
class AcademicTools {
    static final String LIST_FILES = "list_workspace_files";
    static final String READ_FILE = "read_workspace_file";
    static final String SEND_FILE = "send_workspace_file";
    private static final Pattern SEND_REQUEST = Pattern.compile("发给我|发送给我|发我|发回|发一下|回传|传给我|给我发|给我.{0,6}原件");
    private static final Pattern NEGATED_SEND = Pattern.compile("(?:不要|不用|先别|别).{0,8}(?:发|传)|怎么|如何|举例|假设");
    private static final Pattern RECENT_FILE = Pattern.compile("刚发|刚传|刚上传|最新|最近|最后一|上一份|刚才");
    static final String SEARCH_COURSE = "search_course_materials";
    static final String REMIND = "remind_deadline";
    static final String PERSONAL_REMINDER = "create_reminder";
    static final String EXTRACT = "extract_notice_draft";
    static final String AMEND = "amend_notice_draft";
    static final String READ_IMAGE = "read_workspace_image";
    private static final Pattern TIME_EVIDENCE = Pattern.compile(
        "(?:[0-9零〇一二三四五六七八九十两]{1,2}\\s*[点时時]|[0-9]{1,2}[:：][0-9]{2})");
    private static final Pattern DATE_EVIDENCE = Pattern.compile(
        "(?:今天|明天|后天|本周|这周|下周|周[一二三四五六日天]|星期[一二三四五六日天]|[0-9]+[月日号/-])");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Set<String> FORMATS = Set.of("", "pdf", "docx", "txt", "md", "markdown", "csv");
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    record Output(Object data, List<DeadlineTool.Entry> deadlines, String reply) {
        Output(Object data) {
            this(data, List.of(), null);
        }
    }

    private final DeadlineTool deadlines;
    private final WorkspaceFiles files;
    private final Courses courses;
    private final KnowledgeAnswers knowledge;
    private final Agenda agenda;
    private final Accounts accounts;
    private final WeixinReminders reminders;
    private final AgentPersonalReminders personalReminders;
    private final AgentNotices notices;
    private final NoticeExtraction extraction;
    private final ScheduleTool schedule;

    AcademicTools(DeadlineTool deadlines, WorkspaceFiles files, Courses courses, KnowledgeAnswers knowledge, Agenda agenda,
                  Accounts accounts, WeixinReminders reminders, AgentPersonalReminders personalReminders,
                  AgentNotices notices, NoticeExtraction extraction,
                  ScheduleTool schedule) {
        this.deadlines = deadlines;
        this.files = files;
        this.courses = courses;
        this.knowledge = knowledge;
        this.agenda = agenda;
        this.accounts = accounts;
        this.reminders = reminders;
        this.personalReminders = personalReminders;
        this.notices = notices;
        this.extraction = extraction;
        this.schedule = schedule;
    }

    List<?> definitions(boolean recentImage, boolean pendingDraft) {
        var tools = new ArrayList<>(List.of(
            DeadlineTool.DEFINITION,
            definition(LIST_FILES, "列出学业工作区最近的文件和文件 ID。", Map.of(), List.of()),
            definition(READ_FILE, "读取工作区文件的文字。无文件 ID 或文件名时，按格式筛选并读取最新文件。",
                Map.of("id", string("文件 ID"), "name", string("准确文件名"), "format", string("扩展名，如 pdf，不带点"),
                    "source", Map.of("type", "string", "enum", List.of("WEIXIN", "WEB"))), List.of()),
            definition(SEARCH_COURSE, "在学业账号的课程知识库中回答当前问题，结果包含资料引用。",
                Map.of("course", string("课程名或简称；未提及课程时可省略"),
                    "question", string("追问时根据对话补全指代，传可独立检索的问题；否则可省略")), List.of()),
            definition(REMIND, "应用户明确要求，为已查到的具体日程创建微信提醒。",
                Map.of("id", Map.of("type", "integer", "description", "list_deadlines 返回的日程 id"),
                    "minutes_before", Map.of("type", "integer", "minimum", 0, "maximum", 525600,
                        "description", "提前的分钟数，半小时=30，一小时=60")), List.of("id", "minutes_before")),
            definition(PERSONAL_REMINDER, "应用户明确要求，为文字事项创建一次微信提醒。绝对时间和相对时长二选一。",
                Map.of("message", string("要提醒的事项"),
                    "at", string("账号时区的 YYYY-MM-DDTHH:mm；时间仍有歧义时先询问"),
                    "after_seconds", Map.of("type", "integer", "minimum", 1, "description", "从收到微信消息开始的秒数")),
                List.of("message")),
            ScheduleTool.DEFINITION));
        if (recentImage) {
            tools.add(definition(READ_IMAGE, "回答用户对刚收到的截图内容的提问。", Map.of(), List.of()));
            tools.add(definition(EXTRACT, "从刚收到的通知截图提取日程草稿，不保存日程。",
                Map.of("retry", Map.of("type", "boolean", "description", "用户要求重新核对截图或补看草稿遗漏字段时为 true")),
                List.of()));
        }
        if (pendingDraft) {
            tools.add(definition(AMEND, "根据用户这条消息补充通知草稿，仍需用户确认。",
                Map.of("title", string("用户提供的标题，逐字摘录"),
                    "kind", Map.of("type", "string", "enum", List.of("ASSIGNMENT", "LAB", "EXAM", "OTHER")),
                    "time", string("按账号时区转换为 YYYY-MM-DDTHH:mm，仅在用户明确给出日期和时刻时提供"),
                    "time_evidence", string("当前用户消息中同时包含日期和时刻的一段原文")), List.of()));
        }
        return tools;
    }

    Map<String, ?> sendDefinition() {
        return definition(SEND_FILE, "仅应当前用户明确要求，把该账号的工作区原件以附件发送到当前微信私聊。"
                + "用准确文件名或列表返回的文件 ID；用户要刚发的文件时可按来源、后缀选最新。",
            Map.of("id", string("工作区文件 ID"), "name", string("准确文件名"), "format", string("扩展名，如 pdf"),
                "source", Map.of("type", "string", "enum", List.of("WEIXIN", "WEB"))), List.of());
    }

    static boolean wantsAttachment(String question) {
        return SEND_REQUEST.matcher(question).find() && !NEGATED_SEND.matcher(question).find();
    }

    Output sendAttachment(Workspace workspace, String question, JsonNode args, AcademicAgent.FileSender sender) {
        if (sender == null || !wantsAttachment(question) || args == null || !args.isObject()) throw invalid();
        allow(args, "id", "name", "format", "source");
        String id = optional(args, "id", 36);
        String name = optional(args, "name", 240);
        String format = optional(args, "format", 12).toLowerCase(Locale.ROOT);
        String source = optional(args, "source", 10);
        if (!format.matches("[a-z0-9]{0,12}")) throw invalid();
        if (id.isEmpty() && name.isEmpty() && !RECENT_FILE.matcher(question).find()) {
            throw ApiException.badRequest("请问你想让我发哪份文件？");
        }
        var file = !id.isEmpty() ? files.file(workspace.userId(), UUID.fromString(id))
            : !name.isEmpty() ? files.file(workspace.userId(), name) : files.recentAttachment(workspace.userId(), format,
                source.isBlank() ? null : WorkspaceFiles.Source.valueOf(source));
        try {
            sender.send(file.entry().name(), file.bytes());
        } catch (ApiException ex) {
            return new Output(Map.of("error", ex.getMessage()), List.of(), ex.getMessage());
        }
        return new Output(Map.of("name", file.entry().name()), List.of(), "已发回原件「" + file.entry().name() + "」。");
    }

    Output execute(Workspace workspace, UUID event, Instant receivedAt, String question, String tool, JsonNode args,
                   Set<Long> referencedIds) {
        long userId = workspace.userId();
        if (args == null || !args.isObject()) throw invalid();
        return switch (tool) {
            case DeadlineTool.NAME -> {
                allow(args, "period", "title");
                var period = DeadlineTool.Period.valueOf(required(args, "period", 30).toUpperCase(Locale.ROOT));
                var result = deadlines.list(userId, period, optional(args, "title", 100));
                yield new Output(result, result.items(), null);
            }
            case LIST_FILES -> {
                allow(args);
                yield new Output(files.list(userId, 10));
            }
            case READ_FILE -> read(userId, args);
            case SEARCH_COURSE -> search(workspace, question, args);
            case REMIND -> remind(workspace, event, args, referencedIds);
            case PERSONAL_REMINDER -> remindPersonal(workspace, event, receivedAt, args);
            case ScheduleTool.NAME -> new Output(schedule.execute(workspace, event, args));
            case EXTRACT -> extract(workspace, event, args);
            case READ_IMAGE -> readImage(workspace, question, args);
            case AMEND -> amend(workspace, question, args);
            default -> throw invalid();
        };
    }

    private Output read(long userId, JsonNode args) {
        allow(args, "id", "name", "format", "source");
        String id = optional(args, "id", 36);
        String name = optional(args, "name", 240);
        String format = optional(args, "format", 12).toLowerCase(Locale.ROOT);
        String source = optional(args, "source", 10);
        if (!FORMATS.contains(format)) {
            throw ApiException.badRequest("工作区文字读取支持 PDF、DOCX、TXT、Markdown 和 CSV。");
        }
        var file = !id.isEmpty() ? files.file(userId, UUID.fromString(id))
            : !name.isEmpty() ? files.file(userId, name) : files.recentText(userId, format,
                source.isBlank() ? null : WorkspaceFiles.Source.valueOf(source));
        String excerpt = files.preview(file, 12000);
        return new Output(Map.of("name", file.entry().name(), "excerpt", excerpt, "truncated", excerpt.endsWith("\n…")));
    }

    private Output search(Workspace workspace, String question, JsonNode args) {
        allow(args, "course", "question");
        String name = normalized(optional(args, "course", 100));
        String query = optional(args, "question", 1200);
        var owned = courses.list(workspace.userId());
        var matched = owned.stream().filter(course -> normalized(course.name()).equals(name)).toList();
        if (matched.isEmpty()) {
            matched = owned.stream().filter(course -> normalized(course.name()).contains(name)).toList();
        }
        if (matched.size() != 1) {
            var choices = (matched.isEmpty() ? owned : matched).stream().limit(6).map(Courses.Course::name).toList();
            String reply = choices.isEmpty() ? "你的工作台还没有课程。请先在网页创建课程并建立资料索引。"
                : "请告诉我你指的是哪门课。可选课程：" + String.join("、", choices);
            return new Output(choices, List.of(), reply);
        }
        try {
            var answer = knowledge.ask(workspace.userId(), matched.getFirst().id(), query.isBlank() ? question : query,
                workspace.modelConsent());
            return new Output(answer, List.of(), displayKnowledgeAnswer(answer));
        } catch (ApiException ex) {
            return new Output(Map.of("error", ex.getMessage()), List.of(), ex.getMessage());
        }
    }

    private static String normalized(String name) {
        return WHITESPACE.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static String displayKnowledgeAnswer(KnowledgeAnswers.Answer answer) {
        if (answer.citations().isEmpty()) return answer.answer();
        var sources = new StringBuilder("\n\n来源");
        for (var reference : answer.citations()) {
            String document = AcademicAgent.limit(reference.documentName(), 100);
            sources.append("\n[").append(reference.number()).append("] ").append(document);
            if (reference.page() != null) {
                sources.append(" · 第").append(reference.page()).append("页");
            } else if (reference.section() != null) {
                sources.append(" · ").append(AcademicAgent.limit(reference.section(), 45));
            }
        }
        return AcademicAgent.limit(answer.answer(), AcademicAgent.MAX_REPLY_LENGTH - sources.length()) + sources;
    }

    private Output remind(Workspace workspace, UUID event, JsonNode args, Set<Long> referencedIds) {
        allow(args, "id", "minutes_before");
        var id = args.path("id");
        var minutes = args.path("minutes_before");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || !referencedIds.contains(id.asLong())
            || !minutes.isIntegralNumber() || !minutes.canConvertToInt() || minutes.asInt() < 0 || minutes.asInt() > 525600) {
            throw ApiException.badRequest("先查询对应日程，再用返回的事项 ID 和提前分钟数创建提醒。");
        }
        var item = agenda.require(workspace.userId(), id.asLong());
        if (item.completed() || item.calendarTime() == null) {
            throw ApiException.badRequest("该事项已完成或没有可用于提醒的时间。");
        }
        UUID submission = UUID.nameUUIDFromBytes((workspace.accountKey() + ":deadline-reminder:" + event)
            .getBytes(StandardCharsets.UTF_8));
        var reminder = reminders.create(workspace.userId(), workspace.accountKey(), submission,
            "「" + item.title() + "」" + (item.kind() == Agenda.Kind.EXAM ? "考试时间" : "截止时间") + " "
                + LOCAL_TIME.format(item.calendarTime().atZone(accounts.zone(workspace.userId()))),
            item.calendarTime().minus(minutes.asInt(), ChronoUnit.MINUTES));
        return new Output(reminder, List.of(), "已设置微信提醒。\n" + reminder.message() + "\n提醒时间 "
            + LOCAL_TIME.format(reminder.dueAt().atZone(accounts.zone(workspace.userId()))));
    }

    private Output extract(Workspace workspace, UUID event, JsonNode args) {
        allow(args, "retry");
        if (args.has("retry") && !args.path("retry").isBoolean()) throw invalid();
        boolean retry = args.path("retry").asBoolean(false);
        var image = notices.recentImage(workspace)
            .orElseThrow(() -> ApiException.badRequest("请重新发一张通知截图。"));
        var pending = retry ? extractImage(workspace, image, event, true)
            : notices.pending(workspace).orElseGet(() -> extractImage(workspace, image, event, false));
        return new Output(pending, List.of(), pending.preview());
    }

    private Output remindPersonal(Workspace workspace, UUID event, Instant receivedAt, JsonNode args) {
        allow(args, "message", "at", "after_seconds");
        String message = required(args, "message", 600);
        if (args.has("at") == args.has("after_seconds")) throw invalid();
        var zone = accounts.zone(workspace.userId());
        Instant due;
        if (args.has("at")) {
            LocalDateTime local;
            try {
                local = LocalDateTime.parse(required(args, "at", 25));
            } catch (DateTimeParseException e) {
                throw invalid();
            }
            var offsets = zone.getRules().getValidOffsets(local);
            if (offsets.size() != 1 || local.getYear() < 1900 || local.getYear() > 9999) {
                throw ApiException.badRequest("请填写当前时区下有效且明确的提醒时间。");
            }
            due = local.toInstant(offsets.getFirst());
        } else {
            var seconds = args.path("after_seconds");
            if (!seconds.isIntegralNumber() || !seconds.canConvertToLong() || seconds.asLong() < 1
                || seconds.asLong() > (long) Integer.MAX_VALUE * 60) throw invalid();
            due = receivedAt.plusSeconds(seconds.asLong());
            if (due.atZone(zone).getYear() > 9999) throw invalid();
        }
        var result = personalReminders.create(workspace, event, message, due);
        return new Output(Map.of("dueAt", due), List.of(), result.answer());
    }

    private Output readImage(Workspace workspace, String question, JsonNode args) {
        allow(args);
        var image = notices.recentImage(workspace)
            .orElseThrow(() -> ApiException.badRequest("请重新发送要看的截图。"));
        String answer = extraction.answerAgentImage(workspace.userId(), files.file(workspace.userId(), image).bytes(), question);
        return new Output(Map.of("imageId", image), List.of(), answer);
    }

    private AgentNotices.Pending extractImage(Workspace workspace, UUID image, UUID event, boolean retry) {
        var file = files.file(workspace.userId(), image);
        return notices.extract(workspace, image, event, extraction.extractAgentImage(workspace.userId(), file.bytes(), retry), retry);
    }

    private Output amend(Workspace workspace, String question, JsonNode args) {
        allow(args, "title", "kind", "time", "time_evidence");
        var pending = notices.pending(workspace)
            .orElseThrow(() -> ApiException.badRequest("当前对话没有可补充的草稿。"));
        String title = optional(args, "title", 200);
        String kind = optional(args, "kind", 16);
        String time = optional(args, "time", 25);
        String evidence = optional(args, "time_evidence", 200);
        LocalDateTime dateTime = null;
        if (!time.isBlank()) {
            if (evidence.isBlank() || !question.contains(evidence) || !TIME_EVIDENCE.matcher(evidence).find()
                || !DATE_EVIDENCE.matcher(evidence).find()) {
                throw ApiException.badRequest("请明确给出日期和时刻，例如「明天晚上 8 点」。");
            }
            try {
                dateTime = LocalDateTime.parse(time);
            } catch (DateTimeParseException e) {
                throw invalid();
            }
            if (dateTime.getYear() < 1900 || dateTime.getYear() > 9999) throw invalid();
        }
        if ((!title.isBlank() && !question.contains(title)) || (title.isBlank() && kind.isBlank() && dateTime == null)) {
            throw invalid();
        }
        var updated = notices.amend(workspace, pending.id(), title.isBlank() ? null : title,
            kind.isBlank() ? null : Agenda.Kind.valueOf(kind), dateTime);
        return new Output(updated, List.of(), updated.preview());
    }

    static Map<String, ?> definition(String name, String description, Map<String, ?> properties, List<String> required) {
        return Map.of("type", "function", "function", Map.of("name", name, "description", description,
            "parameters", Map.of("type", "object", "additionalProperties", false, "required", required, "properties", properties)));
    }

    static Map<String, String> string(String description) {
        return Map.of("type", "string", "description", description);
    }

    static void allow(JsonNode args, String... fields) {
        Set<String> allowed = Set.of(fields);
        if (!allowed.containsAll(args.properties().stream().map(Map.Entry::getKey).toList())) throw invalid();
    }

    static String required(JsonNode args, String field, int limit) {
        String value = optional(args, field, limit);
        if (value.isEmpty()) throw invalid();
        return value;
    }

    static String optional(JsonNode args, String field, int limit) {
        var value = args.path(field);
        if (value.isMissingNode()) return "";
        if (!value.isTextual() || value.asText().length() > limit) throw invalid();
        return value.asText().strip();
    }

    static ApiException invalid() {
        return ApiException.badRequest("工具参数无效，请根据用户问题重新选择参数。");
    }
}
