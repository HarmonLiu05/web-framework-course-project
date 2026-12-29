package edu.academic.workspace.administration;

import edu.academic.workspace.weixin.WeixinAgentWorker;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
class AdminController {
    record User(long id, String username, OffsetDateTime lastLogin, boolean bound, boolean online, boolean customModel,
                long calls, long failedCalls, OffsetDateTime lastCall) {}
    record Usage(String provider, String model, String source, String currency, long calls, long inputTokens,
                 long outputTokens, long unpricedCalls, BigDecimal estimatedCost) {}
    record Dashboard(long totalUsers, int page, List<User> users, List<Usage> usage) {}

    private final JdbcClient db;
    private final ObjectProvider<WeixinAgentWorker> worker;

    AdminController(JdbcClient db, ObjectProvider<WeixinAgentWorker> worker) {
        this.db = db;
        this.worker = worker;
    }

    @GetMapping
    ResponseEntity<Dashboard> dashboard(@RequestParam(defaultValue = "0") int page,
                                        @RequestParam(required = false) Long userId) {
        int currentPage = Math.max(0, page);
        var channel = worker.getIfAvailable();
        var users = db.sql("""
            SELECT u.id, u.username, u.last_login_at,
                EXISTS(SELECT 1 FROM weixin_account w WHERE w.user_id = u.id) AS bound,
                EXISTS(SELECT 1 FROM agent_model m WHERE m.user_id = u.id) AS custom_model,
                COALESCE(a.calls, 0) AS calls, COALESCE(a.failures, 0) AS failures, a.last_call
            FROM app_user u LEFT JOIN (
                SELECT user_id, COUNT(*) AS calls, SUM(CASE WHEN successful THEN 0 ELSE 1 END) AS failures,
                    MAX(created_at) AS last_call FROM ai_usage_event GROUP BY user_id
            ) a ON a.user_id = u.id
            ORDER BY u.id LIMIT 50 OFFSET ?
            """).param(50L * currentPage).query((rs, row) -> {
                long id = rs.getLong("id");
                return new User(id, rs.getString("username"), rs.getObject("last_login_at", OffsetDateTime.class),
                    rs.getBoolean("bound"), channel != null && channel.running(id), rs.getBoolean("custom_model"),
                    rs.getLong("calls"), rs.getLong("failures"), rs.getObject("last_call", OffsetDateTime.class));
            }).list();
        var summary = db.sql("""
            SELECT provider, model, billing_source, currency, COUNT(*) AS calls,
                COALESCE(SUM(input_tokens), 0) AS input_total, COALESCE(SUM(output_tokens), 0) AS output_total,
                SUM(CASE WHEN cost IS NULL THEN 1 ELSE 0 END) AS unpriced, SUM(cost) AS estimated
            FROM ai_usage_event WHERE (CAST(? AS BIGINT) IS NULL OR user_id = ?)
            GROUP BY provider, model, billing_source, currency ORDER BY provider, model, billing_source, currency
            """).params(userId, userId).query(AdminController::usage).list();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Dashboard(
            db.sql("SELECT COUNT(*) FROM app_user").query(Long.class).single(), currentPage, users, summary));
    }

    private static Usage usage(ResultSet rs, int row) throws SQLException {
        return new Usage(rs.getString("provider"), rs.getString("model"), rs.getString("billing_source"),
            rs.getString("currency"), rs.getLong("calls"), rs.getLong("input_total"), rs.getLong("output_total"),
            rs.getLong("unpriced"), rs.getBigDecimal("estimated"));
    }
}
