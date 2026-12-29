package edu.academic.workspace.course;

import edu.academic.workspace.identity.AcademicUser;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/courses")
class CourseController {
    private final Courses courses;

    CourseController(Courses courses) {
        this.courses = courses;
    }

    @GetMapping
    List<Courses.Course> list(@AuthenticationPrincipal AcademicUser user) {
        return courses.list(user.id());
    }

    @GetMapping("/{courseId}")
    Courses.Course get(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return courses.require(user.id(), courseId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Courses.Course create(@AuthenticationPrincipal AcademicUser user, @Valid @RequestBody Courses.Input input) {
        return courses.create(user.id(), input);
    }

    @PutMapping("/{courseId}")
    Courses.Course update(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                          @Valid @RequestBody Courses.Input input) {
        return courses.update(user.id(), courseId, input);
    }

    @DeleteMapping("/{courseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        courses.delete(user.id(), courseId);
    }
}
