package edu.academic.workspace.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.agent.AgentWorkspaces.Result;
import edu.academic.workspace.agent.AgentWorkspaces.Workspace;
import edu.academic.workspace.agent.WeeklyLanguage.Draft;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.schedule.WeeklySchedules;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class AgentWeeklySchedules {
    private record Pending(UUID id, Draft draft, ZoneId zone, boolean confirmed) {}
    private record Payload(Draft draft, String zone) {}
    private static final String EDIT = "draft_weekly_schedule";
    private static final Draft EMPTY = new Draft(null, null, null, null, null, null, false, null);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final JdbcClient db;
    private final ObjectMapper json;
    private final AgentWorkspaces workspaces;
    private final WeeklySchedules weekly;
    private final Courses courses;
    private final Accounts accounts;
    private final Clock clock;

    AgentWeeklySchedules(JdbcClient db, ObjectMapper json, AgentWorkspaces workspaces, WeeklySchedules weekly,
                         Courses courses, Accounts accounts, Clock clock) {
        this.db = db;
        this.json = json;
        this.workspaces = workspaces;
        this.weekly = weekly;
        this.courses = courses;
        this.accounts = accounts;
        this.clock = clock;
    }

    @Transactional
    public Result handle(Workspace workspace, String text, boolean genericConfirm) {
        boolean confirm = text.matches("^确认(?:添加|保存)每周日程[。！! ]*$");
        boolean discard = text.matches("^取消(?:每周日程)?草稿[。！! ]*$");
        boolean request = WeeklyLanguage.request(text);
        if (!confirm && !genericConfirm && !discard && !request && !WeeklyLanguage.followUp(text)) return null;
        if (!confirm && !request && pending(workspace).filter(value -> !value.confirmed()).isEmpty()) return null;

        long userId = workspace.userId();
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        db.sql("SELECT user_id FROM agent_workspace WHERE user_id = ? FOR UPDATE").param(userId).query(Long.class).single();
        if (workspaces.boundTo(userId, workspace.accountKey(), workspace.sender())
            .filter(current -> current.threadId().equals(workspace.threadId())).isEmpty()) {
            return new Result("微信连接或对话已变更，请重新发送日程。", null);
        }
        var old = pending(workspace).orElse(null);
        if (confirm || genericConfirm) {
            if (old == null) return confirm ? new Result("当前没有可确认的每周日程草稿。", null) : null;
            if (old.confirmed()) return new Result("这份每周日程已经保存。", null);
            return confirm(userId, workspace, old);
        }
        if (discard && old != null && !old.confirmed()) {
            db.sql("DELETE FROM agent_weekly_draft WHERE user_id = ?").param(userId).update();
            return new Result("已取消每周日程草稿。", EDIT);
        }
        if (!request && (old == null || old.confirmed())) return null;

        boolean startNew = old == null || old.confirmed() || (request && old.draft().complete());
        ZoneId zone = startNew ? accounts.zone(userId) : old.zone();
        Draft draft;
        try {
            draft = WeeklyLanguage.merge(text, startNew ? EMPTY : old.draft(), clock.instant().atZone(zone).toLocalDate());
        } catch (DateTimeException | IllegalArgumentException | ArithmeticException ex) {
            return new Result("请核对日期、开始时间和分钟数后重发。", null);
        } catch (ApiException ex) {
            return new Result(ex.getMessage(), null);
        }
        if (!startNew && draft.equals(old.draft())) return null;
        UUID id = startNew ? UUID.randomUUID() : old.id();
        db.sql("""
            MERGE INTO agent_weekly_draft(user_id, thread_id, connection_id, draft_id, draft_json, confirmed)
            KEY(user_id) VALUES (?, ?, ?, ?, ?, FALSE)
            """).params(userId, workspace.threadId(), workspace.accountKey(), id, encode(new Payload(draft, zone.getId()))).update();
        return new Result("每周日程草稿\n" + describe(draft, zone) + "\n" + nextStep(draft), EDIT);
    }

    private Result confirm(long userId, Workspace workspace, Pending pending) {
        var draft = pending.draft();
        if (!draft.complete()) return new Result("请先补充草稿。\n" + nextStep(draft), null);
        var input = input(userId, draft);
        try {
            WeeklySchedules.validate(input);
        } catch (ApiException ex) {
            return new Result(ex.getMessage(), null);
        }
        weekly.create(userId, pending.id(), workspace.accountKey(), pending.zone(), input);
        db.sql("UPDATE agent_weekly_draft SET confirmed = TRUE WHERE user_id = ?").param(userId).update();
        return new Result("已添加每周日程。\n" + describe(draft, pending.zone()) + "\n可在网页学业日程管理。",
            "confirm_weekly_schedule");
    }

    private WeeklySchedules.Input input(long userId, Draft draft) {
        var available = courses.list(userId);
        var matches = available.stream().filter(course -> course.name().equalsIgnoreCase(draft.title())).toList();
        if (matches.isEmpty()) {
            matches = available.stream().filter(course -> course.name().startsWith(draft.title())).toList();
        }
        Long course = matches.size() == 1 ? matches.getFirst().id() : null;
        return new WeeklySchedules.Input(course, draft.title(), draft.day(), draft.time(), draft.duration(),
            draft.from(), draft.through(), draft.lead());
    }

    private Optional<Pending> pending(Workspace workspace) {
        return db.sql("""
            SELECT draft_id, draft_json, confirmed FROM agent_weekly_draft WHERE user_id = ? AND thread_id = ?
                AND connection_id = ?
            """).params(workspace.userId(), workspace.threadId(), workspace.accountKey()).query((rs, row) -> {
                var payload = decode(rs.getString(2));
                return new Pending(rs.getObject(1, UUID.class), payload.draft(), ZoneId.of(payload.zone()), rs.getBoolean(3));
            }).optional();
    }

    private static String describe(Draft draft, ZoneId zone) {
        var values = new ArrayList<String>();
        if (draft.title() != null) values.add(draft.title());
        if (draft.day() != null) values.add("每周" + "一二三四五六日".charAt(draft.day().getValue() - 1));
        if (draft.time() != null) values.add(TIME.format(draft.time()) + " " + zone);
        if (draft.duration() != null) values.add("每次 " + draft.duration() + " 分钟");
        if (draft.from() != null) values.add("从 " + draft.from() + " 起");
        if (draft.through() != null) values.add("到 " + draft.through() + "（含当天）");
        if (draft.lead() != null) values.add(draft.lead() == 0 ? "开始时微信提醒" : "提前 " + draft.lead() + " 分钟微信提醒");
        else if (!draft.wantsReminder()) values.add("不设微信提醒");
        return String.join(" · ", values);
    }

    private static String nextStep(Draft draft) {
        var missing = new ArrayList<String>();
        if (draft.title() == null) missing.add("课程或事项名称");
        if (draft.day() == null) missing.add("每周星期几");
        if (draft.time() == null) missing.add("开始时刻");
        if (draft.duration() == null) missing.add("每次时长");
        if (draft.from() == null) missing.add("起始日期");
        if (draft.through() == null) missing.add("结束日期");
        if (draft.wantsReminder() && draft.lead() == null) missing.add("提前多久提醒（也可选开始时提醒）");
        if (missing.isEmpty()) return "请回复「确认添加每周日程」保存。";
        return "请补充" + String.join("、", missing) + "。"
            + (draft.from() == null || draft.through() == null ? "日期可回复「从 YYYY-MM-DD 到 YYYY-MM-DD」。" : "");
    }

    private String encode(Payload payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not save weekly draft", ex);
        }
    }

    private Payload decode(String value) {
        try {
            return json.readValue(value, Payload.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not load weekly draft", ex);
        }
    }
}
