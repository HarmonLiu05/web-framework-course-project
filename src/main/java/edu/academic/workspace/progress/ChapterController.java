package edu.academic.workspace.progress;

import edu.academic.workspace.identity.AcademicUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/courses/{courseId}/chapters")
class ChapterController {
    record StatusInput(@NotNull(message = "请选择章节状态。") Chapters.Status status) {}

    private final Chapters chapters;

    ChapterController(Chapters chapters) {
        this.chapters = chapters;
    }

    @GetMapping
    List<Chapters.Chapter> list(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return chapters.list(user.id(), courseId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Chapters.Chapter create(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                            @Valid @RequestBody Chapters.Input input) {
        return chapters.create(user.id(), courseId, input);
    }

    @PutMapping("/{chapterId}")
    Chapters.Chapter update(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                            @PathVariable long chapterId, @Valid @RequestBody Chapters.Input input) {
        return chapters.update(user.id(), courseId, chapterId, input);
    }

    @PatchMapping("/{chapterId}/status")
    Chapters.Chapter status(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                            @PathVariable long chapterId, @Valid @RequestBody StatusInput input) {
        return chapters.setStatus(user.id(), courseId, chapterId, input.status());
    }

    @DeleteMapping("/{chapterId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                @PathVariable long chapterId) {
        chapters.delete(user.id(), courseId, chapterId);
    }
}
