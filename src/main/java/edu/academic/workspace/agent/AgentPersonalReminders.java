package edu.academic.workspace.agent;

import edu.academic.workspace.agent.AgentWorkspaces.Result;
import edu.academic.workspace.agent.AgentWorkspaces.Workspace;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.identity.Accounts;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
class AgentPersonalReminders {
    private static final String POLITE = "(?:(?:请|能不能|可以|能|帮我|麻烦(?:你)?)\\s*)*";
    private static final String WHEN = "(?:" + WeeklyLanguage.SPAN + "(?:之)?后|"
        + "(?:今(?:天|早|晚)|明(?:天|早|晚)|后天|\\d{4}[-年]\\d{1,2}[-月]\\d{1,2}[日号]?)\\s*[^，。！？?]{1,24}?)";
    private static final Pattern TIME_FIRST = Pattern.compile("^" + POLITE + "(" + WHEN
        + ")[，, ]*" + POLITE + "提醒我(?:一下)?\\s*(.*)$");
    private static final Pattern REMINDER_FIRST = Pattern.compile("^" + POLITE + "提醒我(?:在|于)?\\s*(" + WHEN
        + ")[，,\\s]+(.+)$");
    private static final Pattern VAGUE = Pattern.compile("^" + POLITE + "(?:一会儿?|等会儿?|稍后|到时候|晚点|有空时|"
        + WeeklyLanguage.CLOCK.pattern() + ")?\\s*提醒我(.+)$");
    private static final Pattern RELATIVE = Pattern.compile("^(" + WeeklyLanguage.SPAN + ")(?:之)?后$");
    private static final Pattern ABSOLUTE = Pattern.compile(
        "^(今天|今早|今晚|明天|明早|明晚|后天|\\d{4}[-年]\\d{1,2}[-月]\\d{1,2}[日号]?)\\s*(.+)$");
    private static final Pattern EXCLUDED = Pattern.compile("每(?:天|隔|周|星期|礼拜|月|年)|(?:不|别|不要|无需|不用)(?:再|来)?提醒"
        + "|如果|假如|建议|能否设置|教我");
    private static final Pattern ITEM_REFERENCE = Pattern.compile("截止|ddl|到期|考试前|提前", Pattern.CASE_INSENSITIVE);
    private static final Pattern ALTERNATIVE_TIME = Pattern.compile("(?:或者|还是|或是?)\\s*(?:" + WHEN + "|"
        + WeeklyLanguage.CLOCK.pattern() + ")");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss VV");
    private static final String ASK_TIME = "请把提醒时间和事项一起发给我，例如「一分钟后提醒我吃饭」或「明早九点提醒我吃饭」。";

    private final Accounts accounts;
    private final WeixinReminders reminders;

    AgentPersonalReminders(Accounts accounts, WeixinReminders reminders) {
        this.accounts = accounts;
        this.reminders = reminders;
    }

    Result handle(Workspace workspace, UUID event, String text, Instant receivedAt) {
        var match = TIME_FIRST.matcher(text);
        if (!match.matches()) {
            match = REMINDER_FIRST.matcher(text);
            if (!match.matches()) {
                return !EXCLUDED.matcher(text).find() && !ITEM_REFERENCE.matcher(text).find() && VAGUE.matcher(text).matches()
                    ? new Result(ASK_TIME, null) : null;
            }
        }
        if (EXCLUDED.matcher(match.group(1)).find()) return null;
        String message = match.group(2).replaceFirst("[。！？!?]+$", "").strip();
        if (message.isBlank() || message.length() > 600) {
            return new Result("请输入 1 至 600 字的提醒事项。", null);
        }
        if (ALTERNATIVE_TIME.matcher(message).find()) return new Result(ASK_TIME, null);
        ZoneId zone = accounts.zone(workspace.userId());
        try {
            Instant due = dueAt(match.group(1).strip(), receivedAt, zone);
            if (due == null) return new Result(ASK_TIME, null);
            return create(workspace, event, message, due);
        } catch (DateTimeException | IllegalArgumentException | ArithmeticException ex) {
            return new Result(ASK_TIME, null);
        } catch (ApiException ex) {
            return new Result(ex.getMessage(), null);
        }
    }

    Result create(Workspace workspace, UUID event, String message, Instant due) {
        UUID id = UUID.nameUUIDFromBytes((workspace.accountKey() + ":personal-reminder:" + event)
            .getBytes(StandardCharsets.UTF_8));
        var saved = reminders.create(workspace.userId(), workspace.accountKey(), id, message, due);
        var zone = accounts.zone(workspace.userId());
        return new Result("已设置微信提醒。\n" + saved.message() + "\n提醒时间 " + DISPLAY.format(saved.dueAt().atZone(zone)),
            AcademicTools.PERSONAL_REMINDER);
    }

    private static Instant dueAt(String value, Instant receivedAt, ZoneId zone) {
        var relative = RELATIVE.matcher(value);
        if (relative.matches()) {
            int minutes = WeeklyLanguage.minutes(relative.group(1));
            if (minutes <= 0) throw ApiException.badRequest("请填写大于零的提醒时长。");
            Instant due = receivedAt.plus(minutes, ChronoUnit.MINUTES);
            if (due.atZone(zone).getYear() > 9999) return null;
            return due;
        }
        var absolute = ABSOLUTE.matcher(value);
        if (!absolute.matches()) return null;
        String dateText = absolute.group(1);
        LocalDate today = receivedAt.atZone(zone).toLocalDate();
        LocalDate date = switch (dateText) {
            case "今天", "今早", "今晚" -> today;
            case "明天", "明早", "明晚" -> today.plusDays(1);
            case "后天" -> today.plusDays(2);
            default -> {
                String[] parts = dateText.replaceFirst("[日号]$", "").split("[-年月]");
                yield LocalDate.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            }
        };
        var clockText = absolute.group(2);
        var time = WeeklyLanguage.CLOCK.matcher(clockText);
        if (!time.matches() || date.getYear() < 1900 || date.getYear() > 9999) return null;
        if (time.group(1) == null && (dateText.endsWith("早") || dateText.endsWith("晚"))) {
            time = WeeklyLanguage.CLOCK.matcher((dateText.endsWith("早") ? "早上" : "晚上") + clockText);
            if (!time.matches()) return null;
        } else if (time.group(1) == null && time.group(4) == null && WeeklyLanguage.clockTime(time).getHour() <= 12) {
            throw ApiException.badRequest("请确认是上午还是下午，并把提醒事项一起发给我。");
        }
        var local = date.atTime(WeeklyLanguage.clockTime(time));
        var offsets = zone.getRules().getValidOffsets(local);
        if (offsets.size() != 1) throw ApiException.badRequest("请填写当前时区下有效且明确的提醒时间。");
        return local.toInstant(offsets.getFirst());
    }
}
