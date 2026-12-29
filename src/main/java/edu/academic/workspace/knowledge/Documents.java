package edu.academic.workspace.knowledge;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.infrastructure.ai.AiGateway;
import edu.academic.workspace.knowledge.DocumentParsing.Format;
import edu.academic.workspace.knowledge.DocumentParsing.Fragment;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.core.support.SqlBinaryValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Repository
class Documents {
    private static final int MARKDOWN_PREVIEW_BYTES = 64 * 1024;
    static final long MAX_BYTES = 90_000_000L;
    enum State { UPLOADED, INDEXING, READY, STALE, FAILED }
    record Document(long id, String name, Format format, long size, int version, State state, String indexError) {}
    record FileContent(String name, Format format, byte[] bytes) {}
    record MarkdownPreview(String text, boolean truncated) {}
    record IndexFile(Format format, Path path) implements AutoCloseable {
        @Override public void close() throws IOException { Files.deleteIfExists(path); }
    }
    record Upload(String name, Format format, long size, String digest) {}
    @FunctionalInterface
    interface DownloadSink {
        void write(String filename, long size, InputStream contents) throws IOException;
    }
    record Work(long id, int version) {}
    record Embedded(Fragment fragment, float[] vector) {}
    record Hit(long documentId, int version, String documentName, Integer page,
               String section, String text, double similarity) {}

    private final JdbcClient db;
    private final JdbcTemplate batches;
    private final Courses courses;
    private final AiGateway ai;

    Documents(JdbcClient db, JdbcTemplate batches, Courses courses, AiGateway ai) {
        this.db = db;
        this.batches = batches;
        this.courses = courses;
        this.ai = ai;
    }

    List<Document> list(long userId, long courseId) {
        courses.require(userId, courseId);
        return db.sql("SELECT id, name, file_format, size_bytes, version, index_state, index_error, embedding_profile " +
            "FROM course_document WHERE course_id = ? ORDER BY id DESC")
            .param(courseId).query(this::row).list();
    }

    Document upload(long userId, long courseId, MultipartFile file) {
        courses.require(userId, courseId);
        Upload upload = read(file);
        var key = new GeneratedKeyHolder();
        try (var stream = file.getInputStream()) {
            db.sql("""
                INSERT INTO course_document(course_id, name, file_format, file_bytes, digest, size_bytes)
                VALUES (?, ?, ?, ?, ?, ?)
                """)
                .params(courseId, upload.name(), upload.format().name(), new SqlBinaryValue(stream, upload.size()),
                    upload.digest(), upload.size()).update(key, "id");
        } catch (DuplicateKeyException ex) {
            return db.sql("SELECT * FROM course_document WHERE course_id = ? AND name = ? AND digest = ?")
                .params(courseId, upload.name(), upload.digest()).query(this::row).optional()
                .orElseThrow(() -> ex);
        } catch (IOException ex) {
            throw ApiException.badRequest("无法读取文档，请重新上传。");
        }
        return require(userId, courseId, Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional
    Document replace(long userId, long courseId, long id, MultipartFile file) {
        courses.require(userId, courseId);
        Upload upload = read(file);
        try (var stream = file.getInputStream()) {
            int changed = db.sql("""
                UPDATE course_document SET name = ?, file_format = ?, file_bytes = ?, digest = ?, size_bytes = ?,
                    version = version + 1, index_state = 'UPLOADED', index_error = NULL, embedding_profile = NULL
                WHERE id = ? AND course_id = ? AND (digest <> ? OR name <> ?)
                """)
                .params(upload.name(), upload.format().name(), new SqlBinaryValue(stream, upload.size()), upload.digest(),
                    upload.size(), id, courseId, upload.digest(), upload.name()).update();
            if (changed > 0) {
                db.sql("DELETE FROM document_chunk WHERE document_id = ?").param(id).update();
            }
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("该课程已上传同名且内容相同的资料。");
        } catch (IOException ex) {
            throw ApiException.badRequest("无法读取文档，请重新上传。");
        }
        return require(userId, courseId, id);
    }

    void delete(long userId, long courseId, long id) {
        courses.require(userId, courseId);
        requireChange(db.sql("DELETE FROM course_document WHERE id = ? AND course_id = ?")
            .params(id, courseId).update());
    }

    Document require(long userId, long courseId, long id) {
        courses.require(userId, courseId);
        return db.sql("SELECT * FROM course_document WHERE id = ? AND course_id = ?")
            .params(id, courseId).query(this::row).optional()
            .orElseThrow(() -> ApiException.notFound("未找到此文档。"));
    }

    void download(long userId, long courseId, long id, DownloadSink sink) throws IOException {
        courses.require(userId, courseId);
        try {
            batches.query("SELECT name, size_bytes, file_bytes FROM course_document WHERE id = ? AND course_id = ?", rs -> {
                if (!rs.next()) throw ApiException.notFound("未找到此文档。");
                try (var contents = rs.getBinaryStream(3)) {
                    sink.write(rs.getString(1), rs.getLong(2), contents);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
                return null;
            }, id, courseId);
        } catch (UncheckedIOException ex) {
            throw ex.getCause();
        }
    }

    FileContent download(long userId, long courseId, long id) {
        courses.require(userId, courseId);
        return db.sql("SELECT name, file_format, size_bytes, file_bytes FROM course_document WHERE id = ? AND course_id = ?")
            .params(id, courseId).query((rs, row) -> {
                if (rs.getLong(3) > 24L * 1024 * 1024) {
                    throw ApiException.badRequest("请先为这份较大的资料建立索引。");
                }
                return new FileContent(rs.getString(1), Format.valueOf(rs.getString(2)), rs.getBytes(4));
            }).optional().orElseThrow(() -> ApiException.notFound("未找到此文档。"));
    }

    MarkdownPreview markdownPreview(long userId, long courseId, long id) throws IOException {
        courses.require(userId, courseId);
        try {
            return db.sql("SELECT file_format, file_bytes FROM course_document WHERE id = ? AND course_id = ?")
                .params(id, courseId).query((rs, row) -> {
                    if (!Format.MARKDOWN.name().equals(rs.getString(1))) {
                        throw ApiException.badRequest("这个入口仅预览 Markdown 资料。");
                    }
                    try (var input = rs.getBinaryStream(2)) {
                        byte[] bytes = input.readNBytes(MARKDOWN_PREVIEW_BYTES + 1);
                        boolean truncated = bytes.length > MARKDOWN_PREVIEW_BYTES;
                        int length = Math.min(bytes.length, MARKDOWN_PREVIEW_BYTES);
                        if (truncated) {
                            while (length > 0 && (bytes[length] & 0xc0) == 0x80) length--;
                        }
                        String text = new String(bytes, 0, length, java.nio.charset.StandardCharsets.UTF_8);
                        return new MarkdownPreview(text.startsWith("\uFEFF") ? text.substring(1) : text, truncated);
                    } catch (IOException cause) {
                        throw new UncheckedIOException(cause);
                    }
                }).optional().orElseThrow(() -> ApiException.notFound("未找到此文档。"));
        } catch (UncheckedIOException cause) {
            throw cause.getCause();
        }
    }

    Optional<Work> claim(long userId, long courseId, long id) {
        Document current = require(userId, courseId, id);
        int changed = db.sql("""
            UPDATE course_document SET index_state = 'INDEXING', index_error = NULL
            WHERE id = ? AND version = ? AND index_state <> 'INDEXING'
            """).params(id, current.version()).update();
        return changed == 0 ? Optional.empty() : Optional.of(new Work(id, current.version()));
    }

    Optional<IndexFile> indexingFile(Work work) {
        return db.sql("""
            SELECT file_format, file_bytes FROM course_document
            WHERE id = ? AND version = ? AND index_state = 'INDEXING'
            """).params(work.id(), work.version()).query(Documents::file).optional();
    }

    boolean isIndexing(Work work) {
        return db.sql("SELECT COUNT(*) FROM course_document WHERE id = ? AND version = ? AND index_state = 'INDEXING'")
            .params(work.id(), work.version()).query(Long.class).single() > 0;
    }

    @Transactional
    void complete(Work work, String profile, List<Embedded> chunks) {
        int changed = db.sql("""
            UPDATE course_document SET index_state = 'READY', embedding_profile = ?, index_error = NULL
            WHERE id = ? AND version = ? AND index_state = 'INDEXING'
            """).params(profile, work.id(), work.version()).update();
        if (changed == 0) {
            return;
        }
        db.sql("DELETE FROM document_chunk WHERE document_id = ?").param(work.id()).update();
        batches.batchUpdate("""
            INSERT INTO document_chunk(document_id, page_number, section_name, chunk_text, embedding)
            VALUES (?, ?, ?, ?, ?)
            """, chunks, 100, (statement, chunk) -> {
                statement.setLong(1, work.id());
                statement.setObject(2, chunk.fragment().page());
                statement.setString(3, chunk.fragment().section());
                statement.setString(4, chunk.fragment().text());
                statement.setBytes(5, pack(chunk.vector()));
            });
    }

    void fail(Work work, String reason) {
        db.sql("""
            UPDATE course_document SET index_state = 'FAILED', index_error = ?
            WHERE id = ? AND version = ? AND index_state = 'INDEXING'
            """).params(reason, work.id(), work.version()).update();
    }

    void markInterrupted() {
        db.sql("UPDATE course_document SET index_state = 'FAILED', index_error = ? WHERE index_state = 'INDEXING'")
            .param("上次索引中断，请重试。").update();
    }

    boolean ready(long userId, long courseId, String profile) {
        return db.sql("""
            SELECT COUNT(*) FROM course_document d JOIN course c ON c.id = d.course_id
            WHERE c.user_id = ? AND c.id = ? AND d.index_state = 'READY' AND d.embedding_profile = ?
            """).params(userId, courseId, profile).query(Long.class).single() > 0;
    }

    List<Hit> search(long userId, long courseId, String profile, float[] question,
                     double minimum, int limit) {
        var best = new PriorityQueue<Hit>(Comparator.comparingDouble(Hit::similarity));
        batches.query("""
            SELECT d.id, d.version, d.name, ch.page_number, ch.section_name, ch.chunk_text, ch.embedding
            FROM document_chunk ch JOIN course_document d ON d.id = ch.document_id JOIN course c ON c.id = d.course_id
            WHERE c.user_id = ? AND c.id = ? AND d.index_state = 'READY' AND d.embedding_profile = ? ORDER BY ch.id
            """, rs -> {
                double score = similarity(rs.getBytes("embedding"), question);
                if (score >= minimum && (best.size() < limit || score > best.element().similarity())) {
                    best.add(new Hit(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getObject(4, Integer.class),
                        rs.getString(5), rs.getString(6), score));
                    if (best.size() > limit) {
                        best.remove();
                    }
                }
            }, userId, courseId, profile);
        var sorted = new ArrayList<>(best);
        sorted.sort(Comparator.comparingDouble(Hit::similarity).reversed()
            .thenComparingLong(Hit::documentId).thenComparing(Hit::text));
        return sorted;
    }

    boolean stillCurrent(Hit hit, String profile) {
        return db.sql("""
            SELECT COUNT(*) FROM course_document WHERE id = ? AND version = ?
                AND index_state = 'READY' AND embedding_profile = ?
            """).params(hit.documentId(), hit.version(), profile).query(Long.class).single() > 0;
    }

    private static Upload read(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择非空文档。");
        }
        if (file.getSize() > MAX_BYTES) {
            throw ApiException.badRequest("课程资料单个文件最大 90 MB。");
        }
        String filename = Objects.requireNonNullElse(file.getOriginalFilename(), "");
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        if (name.isEmpty() || name.length() > 240 || name.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.badRequest("文档文件名无效。");
        }
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        Format format = switch (extension) {
            case "pdf" -> Format.PDF;
            case "txt" -> Format.TXT;
            case "md", "markdown" -> Format.MARKDOWN;
            default -> throw ApiException.badRequest("请选择 PDF、TXT 或 Markdown 文档。");
        };
        try (var input = new DigestInputStream(file.getInputStream(), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(OutputStream.nullOutputStream());
            return new Upload(name, format, file.getSize(), HexFormat.of().formatHex(input.getMessageDigest().digest()));
        } catch (IOException ex) {
            throw ApiException.badRequest("无法读取文档，请重新上传。");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static IndexFile file(ResultSet rs, int row) throws SQLException {
        Format format = Format.valueOf(rs.getString(1));
        try (var contents = rs.getBinaryStream(2)) {
            Path path = Files.createTempFile("academic-index-", ".upload");
            try {
                Files.copy(contents, path, StandardCopyOption.REPLACE_EXISTING);
                return new IndexFile(format, path);
            } catch (IOException ex) {
                Files.deleteIfExists(path);
                throw ex;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private Document row(ResultSet rs, int row) throws SQLException {
        State state = State.valueOf(rs.getString("index_state"));
        if (state == State.READY && !ai.embeddingProfile().equals(rs.getString("embedding_profile"))) {
            state = State.STALE;
        }
        return new Document(rs.getLong("id"), rs.getString("name"), Format.valueOf(rs.getString("file_format")),
            rs.getLong("size_bytes"), rs.getInt("version"), state, rs.getString("index_error"));
    }

    private static byte[] pack(float[] vector) {
        var bytes = ByteBuffer.allocate(vector.length * Float.BYTES);
        for (float coordinate : vector) {
            bytes.putFloat(coordinate);
        }
        return bytes.array();
    }

    private static double similarity(byte[] bytes, float[] question) {
        if (bytes.length != question.length * Float.BYTES) {
            return -1;
        }
        var vector = ByteBuffer.wrap(bytes);
        double score = 0;
        for (float coordinate : question) {
            score += (double) coordinate * vector.getFloat();
        }
        return score;
    }

    private static void requireChange(int changed) {
        if (changed == 0) {
            throw ApiException.notFound("未找到此文档。");
        }
    }
}
