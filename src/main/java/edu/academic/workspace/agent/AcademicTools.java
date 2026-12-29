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
    static final String CREATE_SCHEDULE = "create_schedule";
    static final String EXTRACT = "extract_notice_draft";
    static final String AMEND = "amend_notice_draft";
    static final String READ_IMAGE = "read_workspace_image";
    private static final Pattern REMINDER_REQUEST = Pattern.compile("提醒我|(?:帮|给|替)我.{0,10}提醒|设置.{0,10}提醒|建.{0,6}提醒|提醒一下");
    private static final Pattern NON_ACTION = Pattern.compile("不用|不要|别(?:提醒|加|录入)|取消|怎么|如何|举例|假设|什么是|已经|能否查看");
    private static final Pattern NOTICE_REQUEST = Pattern.compile("加|录入|识别|提取|生成.*草稿|添加|创建|建.*日程");
    private static final Pattern IMAGE_REFERENCE = Pattern.compile("截图|图片|这张图|图[里中上]");
    private static final Pattern IMAGE_QUERY = Pattern.compile("什么|哪里|多少|哪[个天]|几[点号时]|吗|么|[？?]|看|读|总结|识别|描述|解释|分析|提取");
    private static final Pattern DEADLINE_IMAGE_FIELD = Pattern.compile("截止时间|截止日期|考试时间|课程名|时间|日期");
    private static final Pattern NOTICE_INSERT = Pattern.compile("加.{0,5}(?:日程|ddl|待办)|帮我加一下|录入|生成.{0,5}草稿", Pattern.CASE_INSENSITIVE);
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
    private final AgentNotices notices;
    private final NoticeExtraction extraction;

    AcademicTools(DeadlineTool deadlines, WorkspaceFiles files, Courses courses, KnowledgeAnswers knowledge, Agenda agenda,
                  Accounts accounts, WeixinReminders reminders, AgentNotices notices, NoticeExtraction extraction) {
        this.deadlines = deadlines;
        this.files = files;
        this.courses = courses;
        this.knowledge = knowledge;
        this.agenda = agenda;
        this.accounts = accounts;
        this.reminders = reminders;
        this.notices = notices;
        this.extraction = extraction;
    }

    List<?> definitions(boolean recentImage, boolean pendingDraft) {
        var tools = new ArrayList<>(List.of(
            DeadlineTool.DEFINITION,
            definition(LIST_FILES, "列出学业工作区最近的文件和文件 ID。", Map.of(), List.of()),
            definition(READ_FILE, "读取工作区文件的文字。无文件 ID 或文件名时，按格式筛选并读取最新文件。",
                Map.of("id", string("文件 ID"), "name", string("准确文件名"), "format", string("扩展名，如 pdf，不带点"),
                    "source", Map.of("type", "string", "enum", List.of("WEIXIN", "WEB"))), List.of()),
            definition(SEARCH_COURSE, "在学业账号的课程知识库中回答当前问题，结果包含资料引用。",
                Map.of("course", string("课程名或可唯一匹配的简称")), List.of("course")),
            definition(REMIND, "应用户明确要求，为已查到的具体日程创建微信提醒。",
                Map.of("id", Map.of("type", "integer", "description", "list_deadlines 返回的日程 id"),
                    "minutes_before", Map.of("type", "integer", "minimum", 0, "maximum", 525600,
                        "description", "提前的分钟数，半小时=30，一小时=60")), List.of("id", "minutes_before")),
            definition(CREATE_SCHEDULE, "应用户明确要求，直接保存一条非重复日程。多条日程逐条调用。",
                Map.of("title", string("事项标题"),
                    "kind", Map.of("type", "string", "enum", List.of("ASSIGNMENT", "LAB", "EXAM", "OTHER")),
                    "course", string("用户指定的课程全名，可省略"),
                    "starts_at", string("账号时区内的开始时间 YYYY-MM-DDTHH:mm，考试必填"),
                    "due_at", string("账号时区内的截止或区间结束时间 YYYY-MM-DDTHH:mm。只有一个时刻的普通事项可只传 starts_at"),
                    "location", string("用户指定的地点，可省略"),
                    "requirements", string("用户指定的要求或备注，可省略")), List.of("title", "kind"))));
        if (recentImage) {
            tools.add(definition(EXTRACT, "从刚收到的通知截图提取日程草稿，不保存日程。", Map.of(), List.of()));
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

    Output execute(Workspace workspace, UUID event, String question, String tool, JsonNode args, Set<Long> referencedIds,
                   boolean scheduleRequested) {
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
            case REMIND -> remind(workspace, event, question, args, referencedIds);
            case CREATE_SCHEDULE -> createSchedule(workspace, event, args, scheduleRequested);
            case EXTRACT -> extract(workspace, event, question, args);
            case AMEND -> amend(workspace, question, args);
            default -> throw invalid();
        };
    }

    private Output createSchedule(Workspace workspace, UUID event, JsonNode args, boolean scheduleRequested) {
        if (!scheduleRequested) throw ApiException.badRequest("请先明确告诉我需要添加日程。");
        allow(args, "title", "kind", "course", "starts_at", "due_at", "location", "requirements");
        String title = required(args, "title", 200);
        var kind = Agenda.Kind.valueOf(required(args, "kind", 16));
        var start = scheduleTime(args, "starts_at");
        var due = scheduleTime(args, "due_at");
        if ((kind == Agenda.Kind.EXAM && start == null) || (start == null && due == null)) {
            throw ApiException.badRequest("请给出事项的具体日期和时间，考试需要开始时间。");
        }
        if (start != null && due != null && !due.isAfter(start)) {
            throw ApiException.badRequest("结束或截止时间必须晚于开始时间。");
        }
        if (kind != Agenda.Kind.EXAM && due == null) due = start;
        String courseName = optional(args, "course", 100);
        Long courseId = null;
        if (!courseName.isEmpty()) {
            var matches = courses.list(workspace.userId()).stream()
                .filter(course -> normalized(course.name()).equals(normalized(courseName))).toList();
            if (matches.size() != 1) throw ApiException.badRequest("请核对要绑定的课程全名。");
            courseId = matches.getFirst().id();
        }
        var calendarTime = kind == Agenda.Kind.EXAM ? start : due;
        // Use Agenda's duplicate identity so retries work even if the model changes call IDs or order.
        UUID submission = UUID.nameUUIDFromBytes((workspace.accountKey() + ":schedule:" + event + ":" + kind
            + ":" + courseId + ":" + calendarTime + ":" + title.toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.UTF_8));
        return new Output(agenda.create(workspace.userId(), new Agenda.Input(courseId, title, kind, "微信 Agent",
            due, start, optional(args, "location", 200), optional(args, "requirements", 4000), submission, false)));
    }

    private static LocalDateTime scheduleTime(JsonNode args, String field) {
        String value = optional(args, field, 25);
        try {
            return value.isEmpty() ? null : LocalDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("日期和时间请输入 YYYY-MM-DDTHH:mm，并使用账号时区。");
        }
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
        allow(args, "course");
        String name = normalized(required(args, "course", 100));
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
            var answer = knowledge.ask(workspace.userId(), matched.getFirst().id(), question, workspace.modelConsent());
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

    private Output remind(Workspace workspace, UUID event, String question, JsonNode args, Set<Long> referencedIds) {
        allow(args, "id", "minutes_before");
        if (!REMINDER_REQUEST.matcher(question).find() || NON_ACTION.matcher(question).find()) {
            throw ApiException.badRequest("请明确告诉我要提醒哪个事项、提前多久。");
        }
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

    private Output extract(Workspace workspace, UUID event, String question, JsonNode args) {
        allow(args);
        if (!NOTICE_REQUEST.matcher(question).find() || NON_ACTION.matcher(question).find()) {
            throw ApiException.badRequest("请明确告诉我是否要从截图提取日程草稿。");
        }
        var image = notices.recentImage(workspace)
            .orElseThrow(() -> ApiException.badRequest("请重新发一张通知截图。"));
        var existing = notices.pending(workspace);
        var pending = existing.orElseGet(() -> extractImage(workspace, image, event, false));
        return new Output(pending, List.of(), pending.preview());
    }

    AgentWorkspaces.Result imageRequest(Workspace workspace, UUID event, String text) {
        boolean refersToImage = IMAGE_REFERENCE.matcher(text).find()
            || ((text.startsWith("这是什么") || text.startsWith("帮我看看")) && notices.recentImage(workspace).isPresent());
        if (!refersToImage) return null;
        boolean reread = text.contains("重新") || text.contains("再看");
        boolean retryNotice = notices.pending(workspace).isPresent()
            && (reread || DEADLINE_IMAGE_FIELD.matcher(text).find());
        boolean insert = NOTICE_INSERT.matcher(text).find() && !NON_ACTION.matcher(text).find();
        if (!retryNotice && !insert && !IMAGE_QUERY.matcher(text).find()) return null;
        var image = notices.recentImage(workspace);
        if (image.isEmpty()) return new AgentWorkspaces.Result("请重新发送要看的截图。", null);
        if (retryNotice || insert) {
            var pending = extractImage(workspace, image.get(), event, retryNotice);
            return new AgentWorkspaces.Result(pending.preview(), EXTRACT);
        }
        String answer = extraction.answerAgentImage(workspace.userId(), files.file(workspace.userId(), image.get()).bytes(), text);
        return new AgentWorkspaces.Result(answer, READ_IMAGE);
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

    private static Map<String, ?> definition(String name, String description, Map<String, ?> properties, List<String> required) {
        return Map.of("type", "function", "function", Map.of("name", name, "description", description,
            "parameters", Map.of("type", "object", "additionalProperties", false, "required", required, "properties", properties)));
    }

    private static Map<String, String> string(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static void allow(JsonNode args, String... fields) {
        Set<String> allowed = Set.of(fields);
        if (!allowed.containsAll(args.properties().stream().map(Map.Entry::getKey).toList())) throw invalid();
    }

    private static String required(JsonNode args, String field, int limit) {
        String value = optional(args, field, limit);
        if (value.isEmpty()) throw invalid();
        return value;
    }

    private static String optional(JsonNode args, String field, int limit) {
        var value = args.path(field);
        if (value.isMissingNode()) return "";
        if (!value.isTextual() || value.asText().length() > limit) throw invalid();
        return value.asText().strip();
    }

    private static ApiException invalid() {
        return ApiException.badRequest("工具参数无效，请根据用户问题重新选择参数。");
    }
}
