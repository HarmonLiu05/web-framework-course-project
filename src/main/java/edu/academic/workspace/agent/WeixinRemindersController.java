package edu.academic.workspace.agent;

import edu.academic.workspace.identity.AcademicUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent/weixin/reminders")
class WeixinRemindersController {
    record Input(@NotNull UUID id, @NotBlank @Size(max = 600) String message, @NotNull LocalDateTime dueAt) {}

    private final WeixinReminders reminders;

    WeixinRemindersController(WeixinReminders reminders) {
        this.reminders = reminders;
    }

    @GetMapping
    List<WeixinReminders.Reminder> list(@AuthenticationPrincipal AcademicUser user) {
        return reminders.list(user.id());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WeixinReminders.Reminder create(@AuthenticationPrincipal AcademicUser user, @Valid @RequestBody Input input) {
        return reminders.create(user.id(), input.id(), input.message(), input.dueAt());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        reminders.cancel(user.id(), id);
    }
}
