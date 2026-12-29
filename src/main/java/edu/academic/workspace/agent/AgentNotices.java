package edu.academic.workspace.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.agent.AgentWorkspaces.Workspace;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.schedule.Agenda;
import edu.academic.workspace.schedule.NoticeExtraction;
import edu.academic.workspace.schedule.NoticeExtraction.Draft;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class AgentNotices {
    private static final Duration IMAGE_WINDOW = Duration.ofMinutes(30);
    record Pending(UUID id, Draft draft) {
        String preview() {
            var text = new StringBuilder("学业日程草稿\n")
                .append("标题 ").append(draft.title() == null ? "待补充" : draft.title());
            if (draft.courseName() != null) text.append("\n课程 ").append(draft.courseName());
            LocalDateTime time = draft.kind() == Agenda.Kind.EXAM ? draft.startsAt() : draft.dueAt();
            text.append(draft.kind() == Agenda.Kind.EXAM ? "\n考试时间 " : "\n截止时间 ")
                .append(time == null ? "待补充" : time.toString().replace('T', ' '));
            String evidence = draft.kind() == Agenda.Kind.EXAM ? draft.startEvidence() : draft.dueEvidence();
            if (evidence != null) text.append("\n截图原文 ").append(evidence);
            if (draft.location() != null) text.append("\n地点 ").append(draft.location());
            if (draft.requirements() != null) text.append("\n要求 ").append(draft.requirements(), 0,
                Math.min(450, draft.requirements().length()));
            if (time == null || draft.title() == null) {
                return text.append("\n请补充").append(time == null ? "具体日期和时间" : "标题")
                    .append("，我会更新草稿。").toString();
            }
            return text.append("\n回复「确认添加」保存到学业日程。").toString();
        }
    }

    private record State(UUID image, OffsetDateTime receivedAt, UUID draft, String payload, boolean confirmed) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;
    private final AgentWorkspaces workspaces;
    private final WorkspaceFiles files;
    private final Agenda agenda;
    private final Courses courses;

    AgentNotices(JdbcClient db, ObjectMapper json, Clock clock, AgentWorkspaces workspaces, WorkspaceFiles files,
                 Agenda agenda, Courses courses) {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.workspaces = workspaces;
        this.files = files;
        this.agenda = agenda;
        this.courses = courses;
    }

    @Transactional
    public void received(Workspace workspace, UUID image, byte[] bytes) {
        lock(workspace, false);
        if (state(workspace).filter(value -> image.equals(value.image())).isPresent()) {
            return;
        }
        String extension = NoticeExtraction.imageExtension(bytes);
        files.store(workspace.userId(), image, "微信截图-" + image + "." + extension, bytes, WorkspaceFiles.Source.WEIXIN);
        db.sql("""
            MERGE INTO agent_notice_state(user_id, thread_id, connection_id, image_id, image_at, draft_id, draft_json, confirmed)
            KEY(user_id) VALUES (?, ?, ?, ?, ?, NULL, NULL, FALSE)
            """).params(workspace.userId(), workspace.threadId(), workspace.accountKey(), image,
                clock.instant().atOffset(ZoneOffset.UTC)).update();
    }

    Optional<UUID> recentImage(Workspace workspace) {
        return state(workspace).filter(value -> value.receivedAt() != null
            && value.receivedAt().toInstant().isAfter(clock.instant().minus(IMAGE_WINDOW))).map(State::image);
    }

    Optional<Pending> pending(Workspace workspace) {
        return state(workspace).filter(value -> !value.confirmed() && value.draft() != null).map(this::decode);
    }

    boolean hasDraft(Workspace workspace) {
        return state(workspace).filter(value -> value.draft() != null).isPresent();
    }

    @Transactional
    public void discard(Workspace workspace) {
        lock(workspace, false);
        db.sql("""
            UPDATE agent_notice_state SET draft_id = NULL, draft_json = NULL
            WHERE user_id = ? AND thread_id = ? AND connection_id = ? AND confirmed = FALSE
            """).params(workspace.userId(), workspace.threadId(), workspace.accountKey()).update();
    }

    @Transactional
    public Pending extract(Workspace workspace, UUID image, UUID event, Draft draft, boolean retry) {
        lock(workspace, true);
        if (recentImage(workspace).filter(image::equals).isEmpty()) {
            throw ApiException.conflict("截图已更换或过期，请重新发送截图。");
        }
        if (state(workspace).filter(State::confirmed).isPresent()) {
            throw ApiException.badRequest("这张截图的草稿已经确认过了。");
        }
        var existing = pending(workspace);
        if (existing.isPresent()) {
            Pending current = existing.get();
            if (!retry) return current;
            Draft old = current.draft();
            Draft updated = NoticeExtraction.withMissing(prefer(old.courseName(), draft.courseName()),
                prefer(old.title(), draft.title()), prefer(old.kind(), draft.kind()), prefer(old.dueAt(), draft.dueAt()),
                prefer(old.startsAt(), draft.startsAt()), prefer(old.location(), draft.location()),
                prefer(old.requirements(), draft.requirements()),
                old.dueAt() == null ? prefer(draft.dueEvidence(), old.dueEvidence()) : old.dueEvidence(),
                old.startsAt() == null ? prefer(draft.startEvidence(), old.startEvidence()) : old.startEvidence());
            update(workspace, current.id(), updated);
            return new Pending(current.id(), updated);
        }
        update(workspace, event, draft);
        return new Pending(event, draft);
    }

    private static <T> T prefer(T current, T recovered) {
        return current == null ? recovered : current;
    }

    @Transactional
    public Pending amend(Workspace workspace, UUID draftId, String title, Agenda.Kind kind, LocalDateTime time) {
        lock(workspace, true);
        Pending current = pending(workspace).filter(value -> value.id().equals(draftId))
            .orElseThrow(() -> ApiException.badRequest("当前对话没有可补充的草稿。"));
        Draft draft = current.draft();
        Agenda.Kind updatedKind = kind == null ? draft.kind() : kind;
        LocalDateTime due = draft.dueAt();
        LocalDateTime starts = draft.startsAt();
        if (time != null) {
            if (updatedKind == Agenda.Kind.EXAM) starts = time;
            else due = time;
        }
        Draft updated = NoticeExtraction.withMissing(draft.courseName(), title == null ? draft.title() : title,
            updatedKind, due, starts, draft.location(), draft.requirements(),
            time != null && updatedKind != Agenda.Kind.EXAM ? null : draft.dueEvidence(),
            time != null && updatedKind == Agenda.Kind.EXAM ? null : draft.startEvidence());
        update(workspace, current.id(), updated);
        return new Pending(current.id(), updated);
    }

    @Transactional
    public Agenda.Item confirm(Workspace workspace) {
        lock(workspace, false);
        var state = state(workspace).filter(value -> value.draft() != null)
            .orElseThrow(() -> ApiException.badRequest("当前对话没有可确认的草稿，请先发一张通知截图。"));
        if (state.confirmed()) {
            throw ApiException.badRequest("这份草稿已经确认过了。");
        }
        Pending pending = decode(state);
        Draft draft = pending.draft();
        Agenda.Kind kind = draft.kind() == null ? Agenda.Kind.OTHER : draft.kind();
        if (draft.title() == null || (kind == Agenda.Kind.EXAM ? draft.startsAt() : draft.dueAt()) == null) {
            throw ApiException.badRequest("请先补充草稿的标题和具体时间。");
        }
        var matched = courses.list(workspace.userId()).stream()
            .filter(course -> course.name().equalsIgnoreCase(draft.courseName())).toList();
        Long courseId = matched.size() == 1 ? matched.getFirst().id() : null;
        var item = agenda.create(workspace.userId(), new Agenda.Input(courseId, draft.title(), kind, "微信通知",
            draft.dueAt(), draft.startsAt(), draft.location(), draft.requirements(), pending.id(), false));
        db.sql("UPDATE agent_notice_state SET confirmed = TRUE WHERE user_id = ?").param(workspace.userId()).update();
        return item;
    }

    private void update(Workspace workspace, UUID draftId, Draft draft) {
        try {
            db.sql("UPDATE agent_notice_state SET draft_id = ?, draft_json = ? WHERE user_id = ?")
                .params(draftId, json.writeValueAsString(draft), workspace.userId()).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not store notice draft", e);
        }
    }

    private Optional<State> state(Workspace workspace) {
        return db.sql("""
            SELECT image_id, image_at, draft_id, draft_json, confirmed FROM agent_notice_state
            WHERE user_id = ? AND thread_id = ? AND connection_id = ?
            """).params(workspace.userId(), workspace.threadId(), workspace.accountKey()).query(AgentNotices::row).optional();
    }

    private static State row(ResultSet rs, int row) throws SQLException {
        return new State(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class), rs.getObject(3, UUID.class),
            rs.getString(4), rs.getBoolean(5));
    }

    private Pending decode(State state) {
        try {
            return new Pending(state.draft(), json.readValue(state.payload(), Draft.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read notice draft", e);
        }
    }

    private void lock(Workspace workspace, boolean requireConsent) {
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(workspace.userId()).query(Long.class).single();
        db.sql("SELECT user_id FROM agent_workspace WHERE user_id = ? FOR UPDATE")
            .param(workspace.userId()).query(Long.class).single();
        var current = workspaces.boundTo(workspace.userId(), workspace.accountKey(), workspace.sender());
        if (current.isEmpty() || !current.get().threadId().equals(workspace.threadId())) {
            throw ApiException.conflict("微信连接或对话已变更，请重试。");
        }
        if (requireConsent && !current.get().modelConsent()) {
            throw ApiException.badRequest("请先在网页开启 AI 授权。");
        }
    }
}
