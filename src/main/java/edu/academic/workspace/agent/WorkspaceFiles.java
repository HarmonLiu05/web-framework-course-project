package edu.academic.workspace.agent;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.knowledge.DocumentParsing;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class WorkspaceFiles {
    public static final int MAX_BYTES = 12 * 1024 * 1024;
    private static final String METADATA = "id, file_name, size_bytes, source, created_at";

    public enum Source { WEB, WEIXIN }
    public record Entry(UUID id, String name, long size, Source source, Instant createdAt) {}
    record FileData(Entry entry, byte[] bytes) {}

    private final JdbcClient db;
    private final DocumentParsing parsing;
    private final Clock clock;

    WorkspaceFiles(JdbcClient db, DocumentParsing parsing, Clock clock) {
        this.db = db;
        this.parsing = parsing;
        this.clock = clock;
    }

    public Entry store(long userId, UUID id, String originalName, byte[] bytes, Source source) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw ApiException.badRequest("请选择非空文件，单个文件最多 12 MB。");
        }
        String name = normalizeName(originalName);
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        try {
            db.sql("""
                INSERT INTO agent_file(id, user_id, file_name, file_bytes, size_bytes, source, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(id, userId, name, bytes, bytes.length, source.name(), now).update();
            return new Entry(id, name, bytes.length, source, now.toInstant());
        } catch (DuplicateKeyException ex) {
            return db.sql("SELECT " + METADATA + " FROM agent_file WHERE user_id = ? AND id = ?")
                .params(userId, id).query((rs, row) -> metadata(rs)).optional()
                .orElseThrow(() -> ApiException.conflict("该文件请求已被使用。"));
        }
    }

    List<Entry> list(long userId, int limit) {
        return db.sql("SELECT " + METADATA + " FROM agent_file WHERE user_id = ? ORDER BY created_at DESC, id LIMIT ?")
            .params(userId, limit).query((rs, row) -> metadata(rs)).list();
    }

    FileData file(long userId, UUID id) {
        return db.sql("SELECT " + METADATA + ", file_bytes FROM agent_file WHERE user_id = ? AND id = ?")
            .params(userId, id).query((rs, row) -> new FileData(metadata(rs), rs.getBytes("file_bytes"))).optional()
            .orElseThrow(() -> ApiException.notFound("未找到工作区文件。"));
    }

    FileData file(long userId, String name) {
        return db.sql("""
            SELECT id, file_name, size_bytes, source, created_at, file_bytes FROM agent_file
            WHERE user_id = ? AND LOWER(file_name) = LOWER(?) ORDER BY created_at DESC, id LIMIT 1
            """).params(userId, name.strip()).query((rs, row) -> new FileData(metadata(rs), rs.getBytes("file_bytes")))
            .optional().orElseThrow(() -> ApiException.notFound("未找到该文件。发送「文件」可查看准确文件名。"));
    }

    FileData recentText(long userId, String format, Source source) {
        var id = db.sql("""
            SELECT id FROM agent_file WHERE user_id = ? AND (? IS NULL OR source = ?)
            AND LOWER(REGEXP_SUBSTR(file_name, '[^.]+$')) IN ('pdf','docx','txt','md','markdown','csv')
            AND (? = '' OR LOWER(file_name) LIKE '%.' || ?)
            ORDER BY created_at DESC, id LIMIT 1
            """).params(userId, source == null ? null : source.name(), source == null ? null : source.name(), format, format)
            .query(UUID.class).optional()
            .orElseThrow(() -> ApiException.notFound("工作区暂无符合条件的可读文件。"));
        return file(userId, id);
    }

    String preview(FileData file, int limit) {
        return parsing.preview(file.entry().name(), file.bytes(), limit);
    }

    FileData recentAttachment(long userId, String format, Source source) {
        var id = db.sql("""
            SELECT id FROM agent_file WHERE user_id = ? AND (? IS NULL OR source = ?)
            AND (? = '' OR LOWER(file_name) LIKE '%.' || ?)
            ORDER BY created_at DESC, id LIMIT 1
            """).params(userId, source == null ? null : source.name(), source == null ? null : source.name(), format, format)
            .query(UUID.class).optional().orElseThrow(() -> ApiException.notFound("工作区暂无符合条件的文件。"));
        return file(userId, id);
    }

    private static Entry metadata(ResultSet rs) throws SQLException {
        return new Entry(rs.getObject("id", UUID.class), rs.getString("file_name"), rs.getLong("size_bytes"),
            Source.valueOf(rs.getString("source")), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private static String normalizeName(String originalName) {
        String name = originalName == null ? "" : originalName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        if (name.isBlank() || name.equals(".") || name.equals("..") || name.length() > 240) {
            throw ApiException.badRequest("文件名应包含 1 至 240 个有效字符。");
        }
        return name;
    }
}
