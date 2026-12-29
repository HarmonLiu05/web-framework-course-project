package edu.academic.workspace.knowledge;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class CourseMaterials {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final long RAW_SEARCH_BUDGET = 128L * 1024 * 1024;
    public record Excerpt(String document, Integer page, String section, String text) {}
    public record Search(String course, List<String> candidateCourses, List<Excerpt> excerpts, boolean partial) {}
    private record Match(Excerpt excerpt, int score) {}

    private final Courses courses;
    private final Documents documents;
    private final DocumentParsing parsing;

    CourseMaterials(Courses courses, Documents documents, DocumentParsing parsing) {
        this.courses = courses;
        this.documents = documents;
        this.parsing = parsing;
    }

    public Search search(long userId, String courseName, List<String> keywords) {
        var owned = courses.list(userId);
        var matched = owned.stream().filter(course -> course.name().equalsIgnoreCase(courseName)).toList();
        if (matched.isEmpty()) {
            matched = owned.stream().filter(course -> normalized(course.name()).contains(normalized(courseName))).toList();
        }
        if (matched.size() != 1) {
            var candidates = matched.isEmpty() ? owned : matched;
            return new Search(null, candidates.stream().limit(12).map(Courses.Course::name).toList(), List.of(), false);
        }
        var course = matched.getFirst();
        var terms = keywords.stream().map(CourseMaterials::normalized).distinct().toList();
        var available = documents.list(userId, course.id());
        var matches = new ArrayList<Match>();
        long remainingRawBytes = RAW_SEARCH_BUDGET;
        boolean partial = false;
        for (var document : available) {
            var fragments = documents.indexedFragments(userId, course.id(), document);
            if (fragments.isEmpty()) {
                if (document.size() > remainingRawBytes) {
                    partial = true;
                    continue;
                }
                remainingRawBytes -= document.size();
                try {
                    var local = documents.searchFile(userId, course.id(), document);
                    if (local.isEmpty()) {
                        partial = true;
                        continue;
                    }
                    try (var file = local.get()) {
                        fragments = parsing.parse(file.format(), file.path());
                    }
                } catch (ApiException | IOException | UncheckedIOException ex) {
                    partial = true;
                    continue;
                }
            }
            for (var fragment : fragments) {
                String text = normalized(fragment.text());
                int score = terms.stream().filter(text::contains).mapToInt(String::length).sum();
                if (score > 0) {
                    matches.add(new Match(new Excerpt(document.name(), fragment.page(), fragment.section(), fragment.text()), score));
                }
            }
        }
        var excerpts = matches.stream().sorted(Comparator.comparingInt(Match::score).reversed())
            .map(Match::excerpt).distinct().limit(6).toList();
        return new Search(course.name(), List.of(), excerpts, partial);
    }

    private static String normalized(String text) {
        return WHITESPACE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    }
}
