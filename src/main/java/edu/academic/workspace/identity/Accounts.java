package edu.academic.workspace.identity;

import edu.academic.workspace.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class Accounts implements UserDetailsService {
    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final String adminUsername;

    Accounts(JdbcClient db, PasswordEncoder passwords,
             @Value("${academic.admin.username:${ACADEMIC_ADMIN_USERNAME:}}") String adminUsername) {
        this.db = db;
        this.passwords = passwords;
        this.adminUsername = normalize(adminUsername);
    }

    @Override
    public AcademicUser loadUserByUsername(String username) {
        return db.sql("SELECT id, username, password_hash FROM app_user WHERE username = ?")
            .param(normalize(username))
            .query((rs, row) -> new AcademicUser(rs.getLong(1), rs.getString(2), rs.getString(3), adminUsername.equals(rs.getString(2))))
            .optional()
            .orElseThrow(() -> new UsernameNotFoundException("Account not found"));
    }

    void register(String username, String password) {
        String normalized = normalize(username);
        if (!normalized.matches("[\\p{L}\\p{N}_]{3,32}") || normalized.length() > 32) {
            throw ApiException.badRequest("用户名须为 3 至 32 个字母、数字或下划线。");
        }
        if (password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest("密码至少需要 8 个字符，且不能超过 72 字节。");
        }
        if (adminUsername.equals(normalized)) {
            throw ApiException.conflict("该用户名不可注册。");
        }
        try {
            db.sql("INSERT INTO app_user(username, password_hash) VALUES (?, ?)")
                .params(normalized, passwords.encode(password)).update();
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("该用户名已被使用。");
        }
    }

    public ZoneId zone(long userId) {
        return ZoneId.of(db.sql("SELECT zone_id FROM app_user WHERE id = ?")
            .param(userId).query(String.class).single());
    }

    void markLogin(long userId) {
        db.sql("UPDATE app_user SET last_login_at = CURRENT_TIMESTAMP WHERE id = ?").param(userId).update();
    }

    void updateZone(long userId, String value) {
        try {
            String zone = ZoneId.of(value.strip()).getId();
            db.sql("UPDATE app_user SET zone_id = ? WHERE id = ?").params(zone, userId).update();
        } catch (DateTimeException ex) {
            throw ApiException.badRequest("请输入有效的 IANA 时区，例如 Asia/Shanghai。");
        }
    }

    private static String normalize(String username) {
        return username.strip().toLowerCase(Locale.ROOT);
    }
}
