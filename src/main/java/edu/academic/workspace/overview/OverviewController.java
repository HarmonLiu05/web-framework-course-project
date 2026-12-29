package edu.academic.workspace.overview;

import edu.academic.workspace.identity.AcademicUser;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.schedule.Agenda;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OverviewController {
    record Overview(LocalDate today, List<Agenda.Item> deadlines, List<Agenda.Item> exams) {}
    private final Agenda agenda;
    private final Accounts accounts;
    private final Clock clock;

    OverviewController(Agenda agenda, Accounts accounts, Clock clock) {
        this.agenda = agenda;
        this.accounts = accounts;
        this.clock = clock;
    }

    @GetMapping("/api/overview")
    Overview overview(@AuthenticationPrincipal AcademicUser user) {
        ZoneId zone = accounts.zone(user.id());
        LocalDate today = LocalDate.now(clock.withZone(zone));
        var end = today.plusDays(15).atStartOfDay(zone).toInstant();
        var items = agenda.list(user.id()).stream()
            .filter(item -> item.calendarTime() != null && item.calendarTime().isBefore(end))
            .sorted(Comparator.comparing(Agenda.Item::calendarTime)).toList();
        return new Overview(today,
            items.stream().filter(item -> item.kind() != Agenda.Kind.EXAM && !item.completed()).toList(),
            items.stream().filter(item -> item.kind() == Agenda.Kind.EXAM
                && !item.startsAt().isBefore(today.atStartOfDay(zone).toInstant())).toList());
    }
}
