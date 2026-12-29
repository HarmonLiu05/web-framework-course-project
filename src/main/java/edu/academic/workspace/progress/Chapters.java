package edu.academic.workspace.progress;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Chapters {
    public enum Status { NOT_STARTED, IN_PROGRESS, COMPLETED }
    public record Chapter(long id, String name, int position, Status status) {}
    public record Input(
        @NotBlank(message = "请输入章节名称。") @Size(max = 160, message = "章节名称最多 160 字。") String name,
        @NotNull(message = "请输入章节顺序。") @Min(value = 1, message = "章节顺序应大于零。") Integer position,
        @NotNull(message = "请选择章节状态。") Status status
    ) {}

    private final JdbcClient db;
    private final Courses courses;

    Chapters(JdbcClient db, Courses courses) {
        this.db = db;
        this.courses = courses;
    }

    public List<Chapter> list(long userId, long courseId) {
        courses.require(userId, courseId);
        return db.sql("SELECT * FROM chapter WHERE course_id = ? ORDER BY sort_order, id")
            .param(courseId).query(Chapters::row).list();
    }

    @Transactional
    Chapter create(long userId, long courseId, Input input) {
        courses.require(userId, courseId);
        var key = new GeneratedKeyHolder();
        db.sql("INSERT INTO chapter(course_id, name, sort_order, status) VALUES (?, ?, ?, ?)")
            .params(courseId, input.name().strip(), input.position(), input.status().name()).update(key, "id");
        return require(courseId, Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional
    Chapter update(long userId, long courseId, long chapterId, Input input) {
        courses.require(userId, courseId);
        requireChange(db.sql("UPDATE chapter SET name = ?, sort_order = ?, status = ? WHERE id = ? AND course_id = ?")
            .params(input.name().strip(), input.position(), input.status().name(), chapterId, courseId).update());
        return require(courseId, chapterId);
    }

    @Transactional
    Chapter setStatus(long userId, long courseId, long chapterId, Status status) {
        courses.require(userId, courseId);
        requireChange(db.sql("UPDATE chapter SET status = ? WHERE id = ? AND course_id = ?")
            .params(status.name(), chapterId, courseId).update());
        return require(courseId, chapterId);
    }

    void delete(long userId, long courseId, long chapterId) {
        courses.require(userId, courseId);
        requireChange(db.sql("DELETE FROM chapter WHERE id = ? AND course_id = ?")
            .params(chapterId, courseId).update());
    }

    private Chapter require(long courseId, long chapterId) {
        return db.sql("SELECT * FROM chapter WHERE id = ? AND course_id = ?")
            .params(chapterId, courseId).query(Chapters::row).optional()
            .orElseThrow(() -> ApiException.notFound("未找到此章节。"));
    }

    private static void requireChange(int changed) {
        if (changed == 0) {
            throw ApiException.notFound("未找到此章节。");
        }
    }

    private static Chapter row(ResultSet rs, int row) throws SQLException {
        return new Chapter(rs.getLong("id"), rs.getString("name"), rs.getInt("sort_order"),
            Status.valueOf(rs.getString("status")));
    }
}
