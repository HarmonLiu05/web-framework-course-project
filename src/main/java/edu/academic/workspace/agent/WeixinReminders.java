package edu.academic.workspace.agent;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.schedule.WeeklySchedules;
import edu.academic.workspace.weixin.WeixinAccounts;
import edu.academic.workspace.weixin.WeixinCredentialCipher;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WeixinReminders {
    public enum State { PENDING, SENDING, ACCEPTED, WAITING_CONTEXT, UNCONFIRMED, CANCELLED }
    private static final DateTimeFormatter WEEKLY_TIME = DateTimeFormatter.ofPattern("MM月dd日 HH:mm VV");
    record Reminder(UUID id, String message, Instant dueAt, State state) {}
    public record Candidate(UUID id, String sender, String message, State state, String context, UUID revision) {}

    private final JdbcClient db;
    private final WeixinAccounts weixin;
    private final Accounts accounts;
    private final Clock clock;
    private final WeixinCredentialCipher cipher;
    private final WeeklySchedules weekly;

    WeixinReminders(JdbcClient db, WeixinAccounts weixin, Accounts accounts, Clock clock, WeixinCredentialCipher cipher,
                    WeeklySchedules weekly) {
        this.db = db;
        this.weixin = weixin;
        this.accounts = accounts;
        this.clock = clock;
        this.cipher = cipher;
        this.weekly = weekly;
    }

    @Transactional
    Reminder create(long userId, UUID id, String message, LocalDateTime localTime) {
        var connection = requireConnection(userId, null);
        var offsets = accounts.zone(userId).getRules().getValidOffsets(localTime);
        if (offsets.size() != 1 || localTime.getYear() < 1900 || localTime.getYear() > 9999) {
            throw ApiException.badRequest("请填写当前时区下有效且明确的提醒时间。");
        }
        return save(userId, connection.id(), id, message, localTime.atOffset(offsets.getFirst()));
    }

    @Transactional
    Reminder create(long userId, UUID connectionId, UUID id, String message, Instant due) {
        var connection = requireConnection(userId, connectionId);
        return save(userId, connection.id(), id, message, due.atOffset(ZoneOffset.UTC));
    }

    private WeixinAccounts.Connection requireConnection(long userId, UUID expected) {
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        var connection = weixin.find(userId)
            .orElseThrow(() -> ApiException.badRequest("请先绑定微信再创建提醒。"));
        if (expected != null && !expected.equals(connection.id())) {
            throw ApiException.conflict("微信连接已变更，请重新设置提醒。");
        }
        return connection;
    }

    private Reminder save(long userId, UUID connectionId, UUID id, String message, OffsetDateTime due) {
        var existing = find(userId, id);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!due.toInstant().isAfter(clock.instant())) {
            throw ApiException.badRequest("请选择未来的提醒时间。");
        }
        try {
            db.sql("""
                INSERT INTO agent_reminder(id, user_id, sender, message_text, due_at, status, connection_id)
                SELECT ?, user_id, sender, ?, ?, 'PENDING', connection_id FROM weixin_account
                WHERE user_id = ? AND connection_id = ?
                """).params(id, message.strip(), due, userId, connectionId).update();
            return find(userId, id).orElseThrow(() -> ApiException.conflict("微信连接已变更，请重新设置提醒。"));
        } catch (DuplicateKeyException ex) {
            return find(userId, id).orElseThrow(() -> ApiException.conflict("提醒提交标识已被使用。"));
        }
    }

    List<Reminder> list(long userId) {
        return db.sql("""
            SELECT id, message_text, due_at, status FROM agent_reminder WHERE user_id = ?
            ORDER BY CASE WHEN status IN ('PENDING','SENDING','WAITING_CONTEXT') THEN 0 ELSE 1 END, due_at DESC LIMIT 100
            """).param(userId).query(WeixinReminders::row).list();
    }

    private Optional<Reminder> find(long userId, UUID id) {
        return db.sql("SELECT id, message_text, due_at, status FROM agent_reminder WHERE user_id = ? AND id = ?")
            .params(userId, id).query(WeixinReminders::row).optional();
    }

    void cancel(long userId, UUID id) {
        if (db.sql("""
            UPDATE agent_reminder SET status = 'CANCELLED' WHERE user_id = ? AND id = ?
            AND status IN ('PENDING', 'WAITING_CONTEXT')
            """).params(userId, id).update() == 0) {
            if (find(userId, id).isEmpty()) {
                throw ApiException.notFound("未找到这条提醒。");
            }
            throw ApiException.conflict("这条提醒当前无法取消，请刷新查看状态。");
        }
    }

    @Transactional
    public List<Candidate> due(WeixinAccounts.Connection connection) {
        OffsetDateTime now = now();
        enqueueWeekly(connection, now);
        db.sql("""
            UPDATE agent_reminder SET status = 'CANCELLED'
            WHERE user_id = ? AND connection_id = ? AND expires_at <= ? AND status IN ('PENDING', 'WAITING_CONTEXT')
            """).params(connection.userId(), connection.id(), now).update();
        db.sql("""
            UPDATE agent_reminder SET status = 'UNCONFIRMED'
            WHERE user_id = ? AND connection_id = ? AND status = 'SENDING' AND attempted_at < ?
            """).params(connection.userId(), connection.id(), now.minusMinutes(2)).update();
        return db.sql("""
            SELECT r.id, r.sender, r.message_text, r.status, w.context_encrypted, w.context_revision
            FROM agent_reminder r JOIN weixin_account w ON w.user_id = r.user_id AND w.sender = r.sender
                AND w.connection_id = r.connection_id
            WHERE r.user_id = ? AND r.connection_id = ? AND r.due_at <= ?
                AND (r.expires_at IS NULL OR r.expires_at > ?)
                AND (r.status = 'PENDING' OR (r.status = 'WAITING_CONTEXT' AND w.context_revision IS NOT NULL
                AND (r.context_revision IS NULL OR r.context_revision <> w.context_revision)))
            ORDER BY r.due_at, r.id LIMIT 8
            """).params(connection.userId(), connection.id(), now, now).query((rs, row) -> {
                byte[] encrypted = rs.getBytes(5);
                String context = encrypted == null ? null : cipher.open(connection.userId(), connection.id(),
                    WeixinAccounts.CONTEXT_TOKEN, encrypted);
                return new Candidate(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                    State.valueOf(rs.getString(4)), context, rs.getObject(6, UUID.class));
            }).list();
    }

    private void enqueueWeekly(WeixinAccounts.Connection connection, OffsetDateTime now) {
        long userId = connection.userId();
        var earliest = now.toLocalDate().minusDays(1);
        var latest = now.toLocalDate().plusDays(2);
        if (weekly.forReminders(userId, connection.id(), earliest, latest).isEmpty()) return;
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        if (weixin.find(userId).filter(connection::equals).isEmpty()) return;
        Instant current = now.toInstant();
        for (var rule : weekly.forReminders(userId, connection.id(), earliest, latest)) {
            ZoneId zone = ZoneId.of(rule.zoneId());
            var lastDate = current.plus(1, ChronoUnit.DAYS).atZone(zone).toLocalDate();
            var firstDate = current.minus(5, ChronoUnit.MINUTES).atZone(zone).toLocalDate();
            for (var date = rule.firstOnOrAfter(firstDate);
                 !date.isAfter(rule.lastDate()) && !date.isAfter(lastDate); date = date.plusWeeks(1)) {
                Instant start = rule.startOn(date);
                if (start == null) continue;
                Instant due = start.minus(rule.leadMinutes(), ChronoUnit.MINUTES);
                Instant expires = rule.leadMinutes() == 0 ? start.plus(5, ChronoUnit.MINUTES) : start;
                if (due.isAfter(current) || !current.isBefore(expires)) continue;
                UUID id = UUID.nameUUIDFromBytes(("weekly:" + rule.id() + ":" + date).getBytes(StandardCharsets.UTF_8));
                String localTime = WEEKLY_TIME.format(start.atZone(zone));
                db.sql("""
                    INSERT INTO agent_reminder(id, user_id, sender, message_text, due_at, status, connection_id,
                        weekly_schedule_id, expires_at)
                    SELECT ?, ?, ?, ?, ?, 'PENDING', ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM agent_reminder WHERE id = ?)
                    """).param(id).param(userId).param(connection.sender()).param(rule.title() + " · " + localTime)
                    .param(due.atOffset(ZoneOffset.UTC)).param(connection.id()).param(rule.id())
                    .param(expires.atOffset(ZoneOffset.UTC)).param(id).update();
            }
        }
    }

    public boolean claim(WeixinAccounts.Connection connection, Candidate candidate) {
        return db.sql("""
            UPDATE agent_reminder r SET status = 'SENDING', attempted_at = ?, context_revision = ?
            WHERE id = ? AND user_id = ? AND connection_id = ? AND status = ? AND (expires_at IS NULL OR expires_at > ?)
            AND (status <> 'WAITING_CONTEXT' OR (context_revision IS DISTINCT FROM ? AND ? IS NOT NULL))
            AND EXISTS (SELECT 1 FROM weixin_account w
                WHERE w.user_id = r.user_id AND w.connection_id = r.connection_id AND w.sender = r.sender
                    AND w.context_revision IS NOT DISTINCT FROM ?)
            """).params(now(), candidate.revision(), candidate.id(), connection.userId(), connection.id(), candidate.state().name())
            .param(now()).param(candidate.revision()).param(candidate.revision()).param(candidate.revision())
            .update() == 1;
    }

    public void complete(WeixinAccounts.Connection connection, UUID id, State state) {
        db.sql("UPDATE agent_reminder SET status = ? WHERE id = ? AND user_id = ? AND connection_id = ? AND status = 'SENDING'")
            .params(state.name(), id, connection.userId(), connection.id()).update();
    }

    private static Reminder row(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Reminder(rs.getObject(1, UUID.class), rs.getString(2),
            rs.getObject(3, OffsetDateTime.class).toInstant(), State.valueOf(rs.getString(4)));
    }

    private OffsetDateTime now() {
        return clock.instant().atOffset(ZoneOffset.UTC);
    }
}
