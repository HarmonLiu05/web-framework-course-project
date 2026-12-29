package edu.academic.workspace.weixin;

import edu.academic.workspace.common.ApiException;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class WeixinAccounts {
    public record Connection(long userId, UUID id, String botId, String sender) {}
    private static final String BOT_TOKEN = "bot-token";
    public static final String CONTEXT_TOKEN = "context-token";

    private final JdbcClient db;
    private final WeixinCredentialCipher cipher;

    WeixinAccounts(JdbcClient db, WeixinCredentialCipher cipher) {
        this.db = db;
        this.cipher = cipher;
    }

    @Transactional
    public Connection bind(long userId, String botId, String sender, URI origin, String token, boolean consent) {
        if (botId.isBlank() || botId.length() > 250 || sender.isBlank() || sender.length() > 250
            || token.isBlank() || token.length() > 1900 || origin.toString().length() > 250) {
            throw ApiException.badRequest("微信扫码授权返回了无效的机器人凭据。");
        }
        lockUser(userId);
        db.sql("""
            INSERT INTO agent_workspace(user_id, active_thread)
            SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM agent_workspace WHERE user_id = ?)
            """).params(userId, UUID.randomUUID(), userId).update();
        Connection previous = find(userId).orElse(null);
        UUID id = UUID.randomUUID();
        byte[] savedToken = cipher.seal(userId, id, BOT_TOKEN, token);
        try {
            if (previous == null) {
                db.sql("""
                    INSERT INTO weixin_account(user_id, connection_id, bot_id, sender, api_origin, token_encrypted, poll_cursor)
                    VALUES (?, ?, ?, ?, ?, ?, '')
                    """).params(userId, id, botId, sender, origin.toString(), savedToken).update();
            } else {
                db.sql("""
                    UPDATE weixin_account SET connection_id = ?, bot_id = ?, sender = ?, api_origin = ?, token_encrypted = ?,
                        poll_cursor = '', context_encrypted = NULL, context_revision = NULL WHERE user_id = ?
                    """).params(id, botId, sender, origin.toString(), savedToken, userId).update();
            }
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("这台微信机器人已经连接到另一个学业账号。");
        }
        db.sql("UPDATE agent_workspace SET model_consent = ? WHERE user_id = ?").params(consent, userId).update();
        markInterrupted(userId);
        if (previous != null && previous.botId().equals(botId) && previous.sender().equals(sender)) {
            db.sql("""
                UPDATE agent_reminder SET connection_id = ?, context_revision = NULL
                WHERE user_id = ? AND connection_id = ? AND status IN ('PENDING', 'WAITING_CONTEXT')
                """).params(id, userId, previous.id()).update();
            db.sql("UPDATE weekly_schedule SET connection_id = ? WHERE user_id = ? AND connection_id = ?")
                .params(id, userId, previous.id()).update();
        } else {
            cancelPending(userId);
        }
        return new Connection(userId, id, botId, sender);
    }

    @Transactional
    public void disconnect(long userId) {
        lockUser(userId);
        db.sql("DELETE FROM weixin_account WHERE user_id = ?").param(userId).update();
        db.sql("UPDATE agent_workspace SET model_consent = FALSE WHERE user_id = ?").param(userId).update();
        markInterrupted(userId);
        cancelPending(userId);
    }

    public Optional<Connection> find(long userId) {
        return db.sql("SELECT user_id, connection_id, bot_id, sender FROM weixin_account WHERE user_id = ?")
            .param(userId).query(WeixinAccounts::row).optional();
    }

    List<Connection> all() {
        return db.sql("SELECT user_id, connection_id, bot_id, sender FROM weixin_account").query(WeixinAccounts::row).list();
    }

    Optional<WeixinGateway.Session> session(Connection connection) {
        return db.sql("SELECT api_origin, token_encrypted, poll_cursor FROM weixin_account WHERE user_id = ? AND connection_id = ?")
            .params(connection.userId(), connection.id()).query((rs, row) -> new WeixinGateway.Session(
                URI.create(rs.getString("api_origin")),
                cipher.open(connection.userId(), connection.id(), BOT_TOKEN, rs.getBytes("token_encrypted")),
                rs.getString("poll_cursor"))).optional();
    }

    void saveCursor(Connection connection, String cursor) {
        db.sql("UPDATE weixin_account SET poll_cursor = ? WHERE user_id = ? AND connection_id = ?")
            .params(cursor, connection.userId(), connection.id()).update();
    }

    public void capture(Connection connection, String sender, String context) {
        if (!connection.sender().equals(sender) || context.isBlank() || context.length() > 1900) {
            return;
        }
        db.sql("""
            UPDATE weixin_account SET context_encrypted = ?, context_revision = ?
            WHERE user_id = ? AND connection_id = ? AND sender = ?
            """).params(cipher.seal(connection.userId(), connection.id(), CONTEXT_TOKEN, context), UUID.randomUUID(),
                connection.userId(), connection.id(), sender).update();
    }

    private void lockUser(long userId) {
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
    }

    private void cancelPending(long userId) {
        db.sql("UPDATE weekly_schedule SET connection_id = NULL WHERE user_id = ? AND connection_id IS NOT NULL")
            .param(userId).update();
        db.sql("""
            UPDATE agent_reminder SET status = 'CANCELLED'
            WHERE user_id = ? AND status IN ('PENDING', 'WAITING_CONTEXT')
            """).param(userId).update();
    }

    private void markInterrupted(long userId) {
        db.sql("UPDATE agent_reminder SET status = 'UNCONFIRMED' WHERE user_id = ? AND status = 'SENDING'")
            .param(userId).update();
    }

    private static Connection row(ResultSet rs, int row) throws SQLException {
        return new Connection(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4));
    }
}
