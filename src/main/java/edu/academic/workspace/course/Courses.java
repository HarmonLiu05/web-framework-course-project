package edu.academic.workspace.course;

import edu.academic.workspace.common.ApiException;
import jakarta.validation.constraints.NotBlank;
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
public class Courses {
    public record Course(long id, String name, String description) {}
    public record Input(
        @NotBlank(message = "请输入课程名称。") @Size(max = 100, message = "课程名称最多 100 字。") String name,
        @Size(max = 400, message = "课程说明最多 400 字。") String description
    ) {}

    private final JdbcClient db;

    Courses(JdbcClient db) {
        this.db = db;
    }

    public List<Course> list(long userId) {
        return db.sql("SELECT id, name, description FROM course WHERE user_id = ? ORDER BY id")
            .param(userId).query(Courses::row).list();
    }

    public Course require(long userId, long courseId) {
        return db.sql("SELECT id, name, description FROM course WHERE id = ? AND user_id = ?")
            .params(courseId, userId).query(Courses::row).optional()
            .orElseThrow(() -> ApiException.notFound("未找到此课程。"));
    }

    Course create(long userId, Input input) {
        var key = new GeneratedKeyHolder();
        db.sql("INSERT INTO course(user_id, name, description) VALUES (?, ?, ?)")
            .params(userId, input.name().strip(), description(input)).update(key, "id");
        return require(userId, Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional
    Course update(long userId, long courseId, Input input) {
        int changed = db.sql("UPDATE course SET name = ?, description = ? WHERE id = ? AND user_id = ?")
            .params(input.name().strip(), description(input), courseId, userId).update();
        requireChange(changed);
        return require(userId, courseId);
    }

    void delete(long userId, long courseId) {
        requireChange(db.sql("DELETE FROM course WHERE id = ? AND user_id = ?")
            .params(courseId, userId).update());
    }

    private static String description(Input input) {
        return Objects.requireNonNullElse(input.description(), "").strip();
    }

    private static void requireChange(int changed) {
        if (changed == 0) {
            throw ApiException.notFound("未找到此课程。");
        }
    }

    private static Course row(ResultSet rs, int row) throws SQLException {
        return new Course(rs.getLong("id"), rs.getString("name"), rs.getString("description"));
    }
}
