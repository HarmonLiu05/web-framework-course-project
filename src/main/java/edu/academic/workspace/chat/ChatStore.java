package edu.academic.workspace.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.infrastructure.ai.ChatModels;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ChatStore implements ApplicationRunner {
    record Input(UUID clientMessageId, String conversationId, String parentMessageId, String model, String content) {}
    record Start(String conversationId, String runId, String userMessageId, String assistantMessageId, String model) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Conversation(String conversationId, String title, String model, Instant createdAt, Instant updatedAt, Boolean pinned) {}
    record Page(List<Conversation> items, String nextCursor, boolean hasMore) {}
    record Message(String messageId, String parentMessageId, String role, String content, String status,
                   Instant createdAt, @JsonInclude(JsonInclude.Include.NON_NULL) String model,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String runId) {}
    record History(String conversationId, String activeMessageId, List<Message> messages, String nextCursor, boolean hasMore) {}
    record End(String status, String reason, ChatModels.Usage usage) {}
    private record Existing(Start start, String fingerprint, boolean deleted) {}

    private final JdbcClient db;
    private final ChatModels models;
    private final Clock clock;
    private final ObjectMapper json;

    ChatStore(JdbcClient db, ChatModels models, Clock clock, ObjectMapper json) {
        this.db = db;
        this.models = models;
        this.clock = clock;
        this.json = json;
    }

    private OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static String id(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private String model(long user, String selected) {
        return models.list(user).stream().filter(m -> selected == null ? m.preferred() : m.id().equals(selected))
            .findFirst().orElseThrow(ChatError::unavailable).id();
    }

    @Transactional
    public Conversation create(long user, String title, String selected) {
        String model = model(user, selected);
        String id = id("conv");
        var time = now();
        db.sql("INSERT INTO ai_conversation(id,user_id,title,model,created_at,updated_at) VALUES (?,?,?,?,?,?)")
            .params(id, user, title, model, time, time).update();
        return new Conversation(id, title, model, time.toInstant(), time.toInstant(), null);
    }

    private static Instant instant(ResultSet row, String field) throws SQLException {
        return row.getObject(field, OffsetDateTime.class).toInstant();
    }

    Page list(long user, String cursor, int limit) {
        var args = new ArrayList<Object>();
        args.add(user);
        String boundary = "";
        if (cursor != null) {
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                String[] fields = decoded.split("/", -1);
                if (fields.length != 3 || !fields[0].equals(String.valueOf(user))
                    || !fields[2].matches("conv_[0-9a-f]{32}")) throw ChatError.cursor();
                var time = Instant.parse(fields[1]).atOffset(ZoneOffset.UTC);
                boundary = " AND (updated_at < ? OR (updated_at = ? AND id < ?))";
                args.addAll(List.of(time, time, fields[2]));
            } catch (IllegalArgumentException | java.time.DateTimeException ex) {
                throw ChatError.cursor();
            }
        }
        args.add(limit + 1);
        var rows = db.sql("SELECT * FROM ai_conversation WHERE user_id=? AND deleted_at IS NULL" + boundary
                + " ORDER BY updated_at DESC,id DESC LIMIT ?").params(args)
            .query((r, i) -> new Conversation(r.getString("id"), r.getString("title"), r.getString("model"),
                instant(r, "created_at"), instant(r, "updated_at"), false)).list();
        if (rows.size() <= limit) return new Page(rows, null, false);
        var last = rows.get(limit - 1);
        String key = user + "/" + last.updatedAt() + "/" + last.conversationId();
        return new Page(rows.subList(0, limit), Base64.getUrlEncoder().withoutPadding()
            .encodeToString(key.getBytes(StandardCharsets.UTF_8)), true);
    }

    private String lockConversation(long user, String id) {
        return db.sql("SELECT COALESCE(active_message_id,'') FROM ai_conversation WHERE id=? AND user_id=? AND deleted_at IS NULL FOR UPDATE")
            .params(id, user).query(String.class).optional().orElseThrow(ChatError::missing);
    }

    @Transactional
    public History history(long user, String id, String cursor, int limit) {
        String last = lockConversation(user, id);
        long before = cursor == null ? Long.MAX_VALUE : db.sql("SELECT seq FROM ai_message WHERE id=? AND conversation_id=?")
            .params(cursor, id).query(Long.class).optional().orElseThrow(ChatError::cursor);
        var rows = db.sql("""
            SELECT m.*, r.id AS run_id FROM ai_message m LEFT JOIN ai_chat_run r ON r.assistant_message_id=m.id
            WHERE m.conversation_id=? AND m.seq<? ORDER BY m.seq DESC LIMIT ?
            """).params(id, before, limit + 1)
            .query((r, i) -> new Message(r.getString("id"), r.getString("parent_message_id"), r.getString("role"),
                r.getString("content"), r.getString("status"), instant(r, "created_at"), r.getString("model"),
                r.getString("run_id"))).list();
        boolean more = rows.size() > limit;
        var messages = rows.subList(0, Math.min(limit, rows.size())).reversed();
        return new History(id, last.isEmpty() ? null : last, messages, more ? messages.getFirst().messageId() : null, more);
    }

    private String fingerprint(Input input) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(input)));
        } catch (java.security.NoSuchAlgorithmException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    void checkDuplicate(long user, Input input) {
        var existing = db.sql("""
            SELECT r.*,c.deleted_at FROM ai_chat_run r JOIN ai_conversation c ON c.id=r.conversation_id
            WHERE r.user_id=? AND r.client_message_id=?
            """).params(user, input.clientMessageId()).query((r, i) ->
            new Existing(new Start(r.getString("conversation_id"), r.getString("id"), r.getString("user_message_id"),
                r.getString("assistant_message_id"), r.getString("model")), r.getString("fingerprint"),
                r.getObject("deleted_at") != null)).optional();
        if (existing.isEmpty()) return;
        var prior = existing.get();
        if (prior.deleted()) throw ChatError.missing();
        if (!prior.fingerprint().equals(fingerprint(input))) {
            throw new ChatError(409, "IDEMPOTENCY_CONFLICT", "此消息标识已用于其他请求。");
        }
        var start = prior.start();
        throw new ChatError(409, "DUPLICATE_REQUEST", "该发送请求已受理", Map.of("conversationId", start.conversationId(),
            "runId", start.runId(), "userMessageId", start.userMessageId(), "assistantMessageId", start.assistantMessageId()));
    }

    private String active(String conversation) {
        return db.sql("SELECT id FROM ai_chat_run WHERE conversation_id=? AND active_slot=1")
            .param(conversation).query(String.class).optional().orElse(null);
    }

    @Transactional
    public Start accept(long user, Input input) {
        // Serialize idempotency checks even when both requests would create a new conversation.
        db.sql("SELECT id FROM app_user WHERE id=? FOR UPDATE").param(user).query(Long.class).single();
        checkDuplicate(user, input);
        String id = input.conversationId();
        if (id == null) {
            if (input.parentMessageId() != null) throw ChatError.invalid();
            id = create(user, "新对话", input.model()).conversationId();
        } else {
            model(user, input.model());
        }
        String last = lockConversation(user, id);
        String running = active(id);
        if (running != null) throw new ChatError(409, "CONVERSATION_BUSY", "当前会话正在生成回答，请稍后再试", Map.of("runId", running));
        if (input.parentMessageId() != null && !last.equals(input.parentMessageId())) {
            if (!db.sql("SELECT id FROM ai_message WHERE conversation_id=? AND id=?")
                .params(id, input.parentMessageId()).query(String.class).optional().isPresent()) throw ChatError.missing();
            throw new ChatError(409, "STALE_PARENT_MESSAGE", "会话已有新消息，请刷新。");
        }
        if (db.sql("SELECT COUNT(*) FROM ai_chat_run WHERE user_id=? AND active_slot=1").param(user).query(Long.class).single() >= 4) {
            throw new ChatError(429, "RATE_LIMITED", "同时生成的回答过多，请稍后再试。");
        }
        long seq = db.sql("SELECT COALESCE(MAX(seq),0)+1 FROM ai_message WHERE conversation_id=?")
            .param(id).query(Long.class).single();
        var start = new Start(id, id("run"), id("msg"), id("msg"), input.model());
        var time = now();
        db.sql("""
            INSERT INTO ai_message(id,conversation_id,seq,parent_message_id,role,content,status,created_at)
            VALUES (?,?,?,NULLIF(?,''),'user',?,'completed',?)
            """).params(start.userMessageId(), id, seq, last, input.content(), time).update();
        db.sql("""
            INSERT INTO ai_message(id,conversation_id,seq,parent_message_id,role,content,status,model,created_at)
            VALUES (?,?,?,?,'assistant','','pending',?,?)
            """).params(start.assistantMessageId(), id, seq + 1, start.userMessageId(), start.model(), time).update();
        db.sql("""
            INSERT INTO ai_chat_run(id,user_id,conversation_id,client_message_id,fingerprint,user_message_id,
                assistant_message_id,model,status,created_at) VALUES (?,?,?,?,?,?,?,?,'pending',?)
            """).params(start.runId(), user, id, input.clientMessageId(), fingerprint(input), start.userMessageId(),
                start.assistantMessageId(), start.model(), time).update();
        db.sql("UPDATE ai_conversation SET active_message_id=?,model=?,updated_at=? WHERE id=?")
            .params(start.assistantMessageId(), start.model(), time, id).update();
        return start;
    }

    List<Map<String, String>> context(Start start) {
        // Bound history by complete turns. The current user message is already persisted.
        var rows = db.sql("""
            SELECT q.content AS question,a.content AS answer FROM ai_chat_run r
            JOIN ai_message q ON q.id=r.user_message_id JOIN ai_message a ON a.id=r.assistant_message_id
            WHERE r.conversation_id=? AND (r.status='completed' OR r.id=?) ORDER BY q.seq DESC LIMIT 13
            """).params(start.conversationId(), start.runId()).query((r, i) ->
                List.of(r.getString("question"), r.getString("answer"))).list();
        var context = new ArrayList<Map<String, String>>();
        int remaining = 32768 - 2048;
        for (int i = 0; i < rows.size(); i++) {
            var turn = rows.get(i);
            remaining -= 16 + turn.getFirst().getBytes(StandardCharsets.UTF_8).length
                + turn.getLast().getBytes(StandardCharsets.UTF_8).length;
            if (remaining < 0) {
                if (i == 0) throw new ChatModels.Failure("CONTEXT_TOO_LONG");
                break;
            }
            if (i > 0) context.add(Map.of("role", "assistant", "content", turn.getLast()));
            context.add(Map.of("role", "user", "content", turn.getFirst()));
        }
        return context.reversed();
    }

    @Transactional
    public boolean begin(Start start) {
        if (db.sql("UPDATE ai_chat_run SET status='generating' WHERE id=? AND status='pending'")
                .param(start.runId()).update() == 0) return false;
        db.sql("UPDATE ai_message SET status='generating' WHERE id=?").param(start.assistantMessageId()).update();
        return true;
    }

    void snapshot(Start start, String content) {
        db.sql("UPDATE ai_message SET content=? WHERE id=? AND status='generating'")
            .params(content, start.assistantMessageId()).update();
    }

    @Transactional
    public String stop(long user, String run) {
        String conversation = db.sql("SELECT conversation_id FROM ai_chat_run WHERE id=? AND user_id=?")
            .params(run, user).query(String.class).optional().orElseThrow(ChatError::missing);
        lockConversation(user, conversation);
        requestStop(run);
        return db.sql("SELECT status FROM ai_chat_run WHERE id=?").param(run).query(String.class).single();
    }

    private void requestStop(String run) {
        db.sql("UPDATE ai_chat_run SET status='stopping' WHERE id=? AND active_slot=1").param(run).update();
    }

    @Transactional
    public String delete(long user, String id) {
        boolean deleted = db.sql("SELECT deleted_at IS NOT NULL FROM ai_conversation WHERE id=? AND user_id=? FOR UPDATE")
            .params(id, user).query(Boolean.class).optional().orElseThrow(ChatError::missing);
        if (!deleted) db.sql("UPDATE ai_conversation SET deleted_at=? WHERE id=?").params(now(), id).update();
        String run = active(id);
        if (run != null) requestStop(run);
        return run;
    }

    @Transactional
    public End finish(Start start, String content, End result) {
        boolean deleted = db.sql("SELECT deleted_at IS NOT NULL FROM ai_conversation WHERE id=? FOR UPDATE")
            .param(start.conversationId()).query(Boolean.class).single();
        String status = db.sql("SELECT status FROM ai_chat_run WHERE id=? FOR UPDATE")
            .param(start.runId()).query(String.class).single();
        if (deleted || status.equals("stopping")) result = new End("stopped", "cancelled", null);
        var usage = result.usage();
        var time = now();
        int changed = db.sql("""
            UPDATE ai_chat_run SET status=?,finish_reason=?,input_tokens=?,output_tokens=?,total_tokens=?,finished_at=?
            WHERE id=? AND active_slot=1
            """).params(result.status(), result.reason(), usage == null ? null : usage.inputTokens(),
                usage == null ? null : usage.outputTokens(), usage == null ? null : usage.totalTokens(),
                time, start.runId()).update();
        if (changed != 1) throw new IllegalStateException("Inactive chat run");
        db.sql("UPDATE ai_message SET status=?,content=? WHERE id=?")
            .params(result.status(), content, start.assistantMessageId()).update();
        String title = db.sql("SELECT content FROM ai_message WHERE id=? AND seq=1")
            .param(start.userMessageId()).query(String.class).optional().map(text -> {
                String line = text.strip().lines().findFirst().orElse("新对话");
                return line.codePointCount(0, line.length()) <= 30 ? line : line.substring(0, line.offsetByCodePoints(0, 30)) + "…";
            }).orElse(null);
        db.sql("""
            UPDATE ai_conversation SET updated_at=?,title=CASE WHEN title='新对话' THEN COALESCE(?,title) ELSE title END
            WHERE id=?
            """).params(time, title, start.conversationId()).update();
        return result;
    }

    // A single H2 instance owns all active runs. Keep the last committed snapshot on restart.
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        var lost = db.sql("SELECT * FROM ai_chat_run WHERE active_slot=1")
            .query((r, i) -> new Start(r.getString("conversation_id"), r.getString("id"),
                r.getString("user_message_id"), r.getString("assistant_message_id"), r.getString("model"))).list();
        for (var start : lost) {
            String content = db.sql("SELECT content FROM ai_message WHERE id=?")
                .param(start.assistantMessageId()).query(String.class).single();
            finish(start, content, new End("failed", "INTERNAL_ERROR", null));
        }
    }
}
