package edu.academic.workspace.agent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import edu.academic.workspace.common.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class AgentWorkspaces {
    record Workspace(long userId, String sender, UUID threadId, boolean modelConsent, UUID accountKey) {}
    record Note(String text, Instant createdAt) {}
    enum ToolStatus { SUCCESS, NO_RESULT, FAILED, SKIPPED, LEGACY }
    record ToolRun(String name, ToolStatus status, String detail) {}
    record Turn(String question, String answer, String tool, Instant createdAt,
                @JsonIgnore String toolContext, @JsonIgnore String toolTrace) {}
    record Result(String answer, String tool, String note, boolean openThread, String toolContext, List<ToolRun> runs) {
        Result(String answer, String tool) {
            this(answer, tool, null, false);
        }

        Result(String answer, String tool, String note, boolean openThread) {
            this(answer, tool, note, openThread, null);
        }

        Result(String answer, String tool, String note, boolean openThread, String toolContext) {
            this(answer, tool, note, openThread, toolContext, List.of());
        }

        Result withRuns(List<ToolRun> trace) {
            return new Result(answer, tool, note, openThread, toolContext, List.copyOf(trace));
        }
    }

    private final JdbcClient db;
    private final Clock clock;

    AgentWorkspaces(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    Optional<Workspace> find(long userId) {
        return db.sql("""
            SELECT w.user_id, a.sender, w.active_thread AS thread_id, w.model_consent, a.connection_id AS account_key
            FROM agent_workspace w LEFT JOIN weixin_account a ON a.user_id = w.user_id WHERE w.user_id = ?
            """)
            .param(userId).query(Workspace.class).optional();
    }

    Optional<Workspace> boundTo(long userId, UUID connection, String sender) {
        return find(userId).filter(workspace -> connection.equals(workspace.accountKey()) && sender.equals(workspace.sender()));
    }

    void setConsent(long userId, boolean enabled) {
        if (db.sql("""
            UPDATE agent_workspace SET model_consent = ? WHERE user_id = ?
            AND EXISTS (SELECT 1 FROM weixin_account WHERE user_id = ?)
            """).params(enabled, userId, userId).update() == 0) {
            throw ApiException.badRequest("请先绑定微信。");
        }
    }

    List<Note> notes(long userId, int limit) {
        return db.sql("SELECT note_text, created_at FROM agent_note WHERE user_id = ? ORDER BY id DESC LIMIT ?")
            .params(userId, limit).query((rs, row) -> new Note(rs.getString(1),
                rs.getObject(2, OffsetDateTime.class).toInstant())).list();
    }

    List<Turn> history(Workspace workspace, int limit) {
        return db.sql("""
            SELECT user_text, assistant_text, tool_name, created_at, tool_context, tool_trace FROM agent_turn
            WHERE user_id = ? AND thread_id = ? ORDER BY id DESC LIMIT ?
            """).params(workspace.userId(), workspace.threadId(), limit).query((rs, row) -> new Turn(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class).toInstant(),
                rs.getString(5), rs.getString(6))).list();
    }

    Optional<String> previousAnswer(long userId, UUID eventId) {
        return db.sql("SELECT assistant_text FROM agent_turn WHERE user_id = ? AND event_id = ?")
            .params(userId, eventId).query(String.class).optional();
    }

    boolean lockActive(Workspace workspace) {
        long userId = workspace.userId();
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        db.sql("SELECT user_id FROM agent_workspace WHERE user_id = ? FOR UPDATE").param(userId).query(Long.class).single();
        return boundTo(userId, workspace.accountKey(), workspace.sender())
            .filter(current -> current.threadId().equals(workspace.threadId())).isPresent();
    }

    @Transactional
    String record(Workspace workspace, UUID eventId, String question, Result result, String toolTrace) {
        db.sql("SELECT user_id FROM agent_workspace WHERE user_id = ? FOR UPDATE")
            .param(workspace.userId()).query(Long.class).single();
        var current = find(workspace.userId()).orElseThrow();
        if (!Objects.equals(workspace.sender(), current.sender()) || !Objects.equals(workspace.accountKey(), current.accountKey())) {
            return null;
        }
        var previous = previousAnswer(workspace.userId(), eventId);
        if (previous.isPresent()) {
            return previous.get();
        }
        db.sql("""
            INSERT INTO agent_turn(user_id, thread_id, event_id, user_text, assistant_text, tool_name, created_at, tool_context, tool_trace)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """).params(workspace.userId(), workspace.threadId(), eventId, question, result.answer(), result.tool(), now(),
                result.toolContext(), toolTrace).update();
        if (result.note() != null) {
            db.sql("INSERT INTO agent_note(user_id, note_text, created_at) VALUES (?, ?, ?)")
                .params(workspace.userId(), result.note(), now()).update();
        }
        if (result.openThread()) {
            db.sql("UPDATE agent_workspace SET active_thread = ? WHERE user_id = ?")
                .params(UUID.randomUUID(), workspace.userId()).update();
        }
        return result.answer();
    }

    private OffsetDateTime now() {
        return clock.instant().atOffset(ZoneOffset.UTC);
    }

}
