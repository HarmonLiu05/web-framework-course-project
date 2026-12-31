package edu.academic.workspace.schedule;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.identity.Accounts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WeeklySchedules {
    public record Input(Long courseId, String title, DayOfWeek day, LocalTime startTime, int durationMinutes,
                        LocalDate firstDate, LocalDate lastDate, Integer leadMinutes) {}

    public record Rule(UUID id, Long courseId, String title, DayOfWeek day, LocalTime startTime, int durationMinutes,
                       LocalDate firstDate, LocalDate lastDate, String zoneId, Integer leadMinutes,
                       boolean reminderConnected, Instant stoppedAt) {
        public Instant startOn(LocalDate date) {
            var local = date.atTime(startTime);
            var offsets = ZoneId.of(zoneId).getRules().getValidOffsets(local);
            if (offsets.isEmpty()) return null;
            Instant start = local.toInstant(offsets.getFirst());
            return stoppedAt == null || start.isBefore(stoppedAt) ? start : null;
        }

        public LocalDate firstOnOrAfter(LocalDate date) {
            return (date.isBefore(firstDate) ? firstDate : date).with(TemporalAdjusters.nextOrSame(day));
        }

        public boolean includesDate(LocalDate date) {
            return lastDate == null || !date.isAfter(lastDate);
        }
    }

    public record Occurrence(UUID ruleId, Long courseId, String title, Instant startsAt, Instant endsAt) {}

    private final JdbcClient db;
    private final Accounts accounts;
    private final Courses courses;
    private final Clock clock;

    WeeklySchedules(JdbcClient db, Accounts accounts, Courses courses, Clock clock) {
        this.db = db;
        this.accounts = accounts;
        this.courses = courses;
        this.clock = clock;
    }

    public static void validate(Input input) {
        if (input.title() == null || input.title().isBlank() || input.title().length() > 200
            || input.day() == null || input.startTime() == null || input.durationMinutes() < 1
            || input.durationMinutes() > 1440) {
            throw ApiException.badRequest("请填写标题、星期、开始时间和 1 至 1440 分钟的时长。");
        }
        var first = input.firstDate();
        var last = input.lastDate();
        if (first == null || first.getYear() < 1900 || first.getYear() > 9999
            || (last != null && (last.getYear() > 9999 || first.with(TemporalAdjusters.nextOrSame(input.day())).isAfter(last)))) {
            throw ApiException.badRequest("请核对起止日期，范围内至少要有一次对应星期的日程。");
        }
        if (input.leadMinutes() != null && (input.leadMinutes() < 0 || input.leadMinutes() > 1440)) {
            throw ApiException.badRequest("提醒时间须在开始时至提前 24 小时之间。");
        }
    }

    // The draft service holds the account lock while it verifies the active connection and saves.
    public void create(long userId, UUID id, UUID connection, ZoneId zone, Input input) {
        validate(input);
        if (input.courseId() != null) courses.require(userId, input.courseId());
        db.sql("""
            INSERT INTO weekly_schedule(id, user_id, course_id, title, day_of_week, start_time, duration_minutes,
                first_date, last_date, zone_id, lead_minutes, connection_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """).params(id, userId, input.courseId()).param(input.title().strip()).param(input.day().getValue())
            .param(input.startTime()).param(input.durationMinutes()).param(input.firstDate()).param(input.lastDate())
            .param(zone.getId()).param(input.leadMinutes()).param(input.leadMinutes() == null ? null : connection).update();
    }

    public List<Rule> list(long userId) {
        return db.sql("SELECT * FROM weekly_schedule WHERE user_id = ? ORDER BY first_date DESC, id")
            .param(userId).query(WeeklySchedules::row).list();
    }

    public Optional<Rule> find(long userId, UUID id) {
        return db.sql("SELECT * FROM weekly_schedule WHERE user_id = ? AND id = ?")
            .params(userId, id).query(WeeklySchedules::row).optional();
    }

    public List<Rule> forReminders(long userId, UUID connection, LocalDate earliestDate, LocalDate latestDate) {
        return db.sql("""
            SELECT * FROM weekly_schedule WHERE user_id = ? AND connection_id = ? AND stopped_at IS NULL
                AND (last_date IS NULL OR last_date >= ?) AND first_date <= ?
            """).params(userId, connection, earliestDate, latestDate).query(WeeklySchedules::row).list();
    }

    public List<Occurrence> between(long userId, LocalDate from, LocalDate through) {
        if (from.getYear() < 1900 || through.getYear() > 9999 || through.isBefore(from)
            || ChronoUnit.DAYS.between(from, through) >= 62) {
            throw ApiException.badRequest("每次可查看最多 62 天的重复日程。");
        }
        ZoneId displayZone = accounts.zone(userId);
        Instant windowStart = from.atStartOfDay(displayZone).toInstant();
        Instant windowEnd = through.plusDays(1).atStartOfDay(displayZone).toInstant();
        var results = new ArrayList<Occurrence>();
        for (var rule : list(userId)) {
            ZoneId zone = ZoneId.of(rule.zoneId());
            LocalDate limit = windowEnd.atZone(zone).toLocalDate();
            for (LocalDate date = rule.firstOnOrAfter(windowStart.atZone(zone).toLocalDate());
                 !date.isAfter(limit) && rule.includesDate(date); date = date.plusWeeks(1)) {
                Instant start = rule.startOn(date);
                if (start != null && !start.isBefore(windowStart) && start.isBefore(windowEnd)) {
                    results.add(new Occurrence(rule.id(), rule.courseId(), rule.title(), start,
                        start.plus(rule.durationMinutes(), ChronoUnit.MINUTES)));
                }
            }
        }
        results.sort(Comparator.comparing(Occurrence::startsAt).thenComparing(Occurrence::ruleId));
        return results;
    }

    @Transactional
    public void stop(long userId, UUID id) {
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        int changed = db.sql("""
            UPDATE weekly_schedule SET stopped_at = COALESCE(stopped_at, ?) WHERE user_id = ? AND id = ?
            """).params(clock.instant().atOffset(ZoneOffset.UTC), userId, id).update();
        if (changed == 0) throw ApiException.notFound("未找到这条重复日程。");
        db.sql("""
            UPDATE agent_reminder SET status = 'CANCELLED' WHERE user_id = ? AND weekly_schedule_id = ?
                AND status IN ('PENDING', 'WAITING_CONTEXT')
            """).params(userId, id).update();
    }

    private static Rule row(ResultSet rs, int row) throws SQLException {
        OffsetDateTime stopped = rs.getObject("stopped_at", OffsetDateTime.class);
        return new Rule(rs.getObject("id", UUID.class), rs.getObject("course_id", Long.class), rs.getString("title"),
            DayOfWeek.of(rs.getInt("day_of_week")), rs.getObject("start_time", LocalTime.class),
            rs.getInt("duration_minutes"), rs.getObject("first_date", LocalDate.class),
            rs.getObject("last_date", LocalDate.class), rs.getString("zone_id"),
            rs.getObject("lead_minutes", Integer.class), rs.getObject("connection_id", UUID.class) != null,
            stopped == null ? null : stopped.toInstant());
    }
}
