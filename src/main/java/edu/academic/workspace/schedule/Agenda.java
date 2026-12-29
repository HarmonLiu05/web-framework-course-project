package edu.academic.workspace.schedule;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.identity.Accounts;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Agenda {
    public enum Kind { ASSIGNMENT, LAB, EXAM, OTHER }
    public record Item(long id, Long courseId, String title, Kind kind, String source, Instant dueAt,
                       Instant startsAt, String location, String requirements, boolean completed, boolean overdue) {
        public Instant calendarTime() {
            return kind == Kind.EXAM ? startsAt : dueAt;
        }
    }
    public record Input(
        Long courseId,
        @NotBlank(message = "请输入事项标题。") @Size(max = 200, message = "标题最多 200 字。") String title,
        @NotNull(message = "请选择事项类型。") Kind kind,
        @NotBlank(message = "请输入来源。") @Size(max = 80, message = "来源最多 80 字。") String source,
        LocalDateTime dueAt,
        LocalDateTime startsAt,
        @Size(max = 200, message = "地点最多 200 字。") String location,
        @Size(max = 4000, message = "事项要求最多 4000 字。") String requirements,
        UUID submissionId,
        boolean allowDuplicate
    ) {}

    private final JdbcClient db;
    private final Courses courses;
    private final Accounts accounts;
    private final Clock clock;

    Agenda(JdbcClient db, Courses courses, Accounts accounts, Clock clock) {
        this.db = db;
        this.courses = courses;
        this.accounts = accounts;
        this.clock = clock;
    }

    public List<Item> list(long userId) {
        return db.sql("SELECT * FROM agenda_item WHERE user_id = ? ORDER BY id DESC")
            .param(userId).query(this::row).list();
    }

    public Item require(long userId, long id) {
        return db.sql("SELECT * FROM agenda_item WHERE id = ? AND user_id = ?")
            .params(id, userId).query(this::row).optional()
            .orElseThrow(() -> ApiException.notFound("未找到此事项。"));
    }

    public Item create(long userId, Input input) {
        if (input.submissionId() == null) {
            throw ApiException.badRequest("缺少提交标识，请重新打开表单。");
        }
        Optional<Item> existing = findSubmission(userId, input.submissionId());
        if (existing.isPresent()) {
            return existing.get();
        }
        validateCourse(userId, input.courseId());
        ZoneId zone = accounts.zone(userId);
        OffsetDateTime due = toOffset(input.dueAt(), zone);
        OffsetDateTime starts = toOffset(input.startsAt(), zone);
        if (!input.allowDuplicate() && duplicate(userId, input, due, starts)) {
            // A parallel retry may already have committed this same submission.
            return findSubmission(userId, input.submissionId()).orElseThrow(() ->
                ApiException.conflict("已有标题、课程和时间相同的事项，确认后可继续保存。"));
        }
        var key = new GeneratedKeyHolder();
        try {
            db.sql("""
                INSERT INTO agenda_item(user_id, course_id, submission_id, title, kind, source_name,
                    due_at, starts_at, location, requirements) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)
                .param(userId).param(input.courseId()).param(input.submissionId()).param(input.title().strip())
                .param(input.kind().name()).param(input.source().strip()).param(due).param(starts)
                .param(clean(input.location())).param(clean(input.requirements())).update(key, "id");
        } catch (DuplicateKeyException ex) {
            return findSubmission(userId, input.submissionId()).orElseThrow(() -> ex);
        }
        return require(userId, Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional
    Item update(long userId, long id, Input input) {
        validateCourse(userId, input.courseId());
        ZoneId zone = accounts.zone(userId);
        requireChange(db.sql("""
            UPDATE agenda_item SET course_id = ?, title = ?, kind = ?, source_name = ?, due_at = ?,
                starts_at = ?, location = ?, requirements = ?,
                completed = CASE WHEN ? = 'EXAM' THEN FALSE ELSE completed END
            WHERE id = ? AND user_id = ?
            """)
            .param(input.courseId()).param(input.title().strip()).param(input.kind().name()).param(input.source().strip())
            .param(toOffset(input.dueAt(), zone)).param(toOffset(input.startsAt(), zone))
            .param(clean(input.location())).param(clean(input.requirements())).param(input.kind().name())
            .param(id).param(userId).update());
        return require(userId, id);
    }

    @Transactional
    public Item edit(long userId, long id, Function<Item, Input> changes) {
        var item = db.sql("SELECT * FROM agenda_item WHERE id = ? AND user_id = ? FOR UPDATE")
            .params(id, userId).query(this::row).optional()
            .orElseThrow(() -> ApiException.notFound("未找到此事项。"));
        return update(userId, id, changes.apply(item));
    }

    @Transactional
    public Item complete(long userId, long id, boolean completed) {
        if (require(userId, id).kind() == Kind.EXAM) {
            throw ApiException.badRequest("考试事项不使用任务完成状态。");
        }
        requireChange(db.sql("UPDATE agenda_item SET completed = ? WHERE id = ? AND user_id = ? AND kind <> 'EXAM'")
            .params(completed, id, userId).update());
        return require(userId, id);
    }

    public void delete(long userId, long id) {
        requireChange(db.sql("DELETE FROM agenda_item WHERE id = ? AND user_id = ?")
            .params(id, userId).update());
    }

    private Optional<Item> findSubmission(long userId, UUID submissionId) {
        return db.sql("SELECT * FROM agenda_item WHERE user_id = ? AND submission_id = ?")
            .params(userId, submissionId).query(this::row).optional();
    }

    private boolean duplicate(long userId, Input input, OffsetDateTime due, OffsetDateTime starts) {
        String timeColumn = input.kind() == Kind.EXAM ? "starts_at" : "due_at";
        OffsetDateTime time = input.kind() == Kind.EXAM ? starts : due;
        return db.sql("""
            SELECT COUNT(*) FROM agenda_item WHERE user_id = ? AND LOWER(title) = LOWER(?) AND kind = ?
                AND course_id IS NOT DISTINCT FROM ? AND %s IS NOT DISTINCT FROM ?
            """.formatted(timeColumn))
            .param(userId).param(input.title().strip()).param(input.kind().name()).param(input.courseId())
            .param(time).query(Long.class).single() > 0;
    }

    private void validateCourse(long userId, Long courseId) {
        if (courseId != null) {
            courses.require(userId, courseId);
        }
    }

    private Item row(ResultSet rs, int row) throws SQLException {
        Instant due = instant(rs.getObject("due_at", OffsetDateTime.class));
        Kind kind = Kind.valueOf(rs.getString("kind"));
        boolean completed = rs.getBoolean("completed");
        boolean overdue = kind != Kind.EXAM && !completed && due != null && due.isBefore(clock.instant());
        return new Item(rs.getLong("id"), rs.getObject("course_id", Long.class), rs.getString("title"),
            kind, rs.getString("source_name"), due, instant(rs.getObject("starts_at", OffsetDateTime.class)),
            rs.getString("location"), rs.getString("requirements"), completed, overdue);
    }

    private static OffsetDateTime toOffset(LocalDateTime value, ZoneId zone) {
        if (value == null) {
            return null;
        }
        if (value.getYear() < 1900 || value.getYear() > 9999) {
            throw ApiException.badRequest("请输入 1900 至 9999 年之间的有效时间。");
        }
        var offsets = zone.getRules().getValidOffsets(value);
        if (offsets.size() != 1) {
            throw ApiException.badRequest("该时刻在当前时区不存在或重复，请核对日期和时间。");
        }
        return value.atOffset(offsets.getFirst());
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static String clean(String value) {
        return Objects.requireNonNullElse(value, "").strip();
    }

    private static void requireChange(int changed) {
        if (changed == 0) {
            throw ApiException.notFound("未找到此事项。");
        }
    }
}
