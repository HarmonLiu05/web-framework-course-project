package edu.academic.workspace.schedule;

import edu.academic.workspace.identity.AcademicUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/schedule")
class AgendaController {
    record Completion(@NotNull(message = "请选择事项状态。") Boolean completed) {}

    private final Agenda agenda;
    private final NoticeExtraction extraction;
    private final WeeklySchedules weekly;

    AgendaController(Agenda agenda, NoticeExtraction extraction, WeeklySchedules weekly) {
        this.agenda = agenda;
        this.extraction = extraction;
        this.weekly = weekly;
    }

    @GetMapping("/weekly")
    List<WeeklySchedules.Rule> weekly(@AuthenticationPrincipal AcademicUser user) {
        return weekly.list(user.id());
    }

    @GetMapping("/weekly/occurrences")
    List<WeeklySchedules.Occurrence> occurrences(@AuthenticationPrincipal AcademicUser user,
                                                 @RequestParam LocalDate from, @RequestParam LocalDate through) {
        return weekly.between(user.id(), from, through);
    }

    @PostMapping("/weekly/{id}/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stopWeekly(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        weekly.stop(user.id(), id);
    }

    @GetMapping("/items")
    List<Agenda.Item> list(@AuthenticationPrincipal AcademicUser user) {
        return agenda.list(user.id());
    }

    @GetMapping("/items/{id}")
    Agenda.Item get(@AuthenticationPrincipal AcademicUser user, @PathVariable long id) {
        return agenda.require(user.id(), id);
    }

    @PostMapping(value = "/extract", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    NoticeExtraction.Draft extract(@AuthenticationPrincipal AcademicUser user, @RequestParam(required = false) String text,
                                   @RequestParam(required = false) MultipartFile screenshot,
                                   @RequestParam(defaultValue = "false") boolean consent) {
        return extraction.extract(user.id(), text, screenshot, consent);
    }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    Agenda.Item create(@AuthenticationPrincipal AcademicUser user, @Valid @RequestBody Agenda.Input input) {
        return agenda.create(user.id(), input);
    }

    @PutMapping("/items/{id}")
    Agenda.Item update(@AuthenticationPrincipal AcademicUser user, @PathVariable long id,
                       @Valid @RequestBody Agenda.Input input) {
        return agenda.update(user.id(), id, input);
    }

    @PatchMapping("/items/{id}/completion")
    Agenda.Item complete(@AuthenticationPrincipal AcademicUser user, @PathVariable long id,
                         @Valid @RequestBody Completion completion) {
        return agenda.complete(user.id(), id, completion.completed());
    }

    @DeleteMapping("/items/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AcademicUser user, @PathVariable long id) {
        agenda.delete(user.id(), id);
    }
}
