package edu.academic.workspace.knowledge;

import edu.academic.workspace.identity.AcademicUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/courses/{courseId}/knowledge")
class KnowledgeController {
    record Consent(boolean consent) {}
    record Question(@NotBlank(message = "请输入课程问题。")
                    @Size(max = 2000, message = "问题最多 2000 字。") String question, boolean consent) {}
    record ChatMessage(@NotBlank(message = "请输入课程问题。")
                       @Size(max = 2000, message = "问题最多 2000 字。") String question,
                       UUID threadId, long lastTurn, boolean consent) {}
    record LiveMessage(@NotBlank @Size(max = 2000) String question, @NotNull UUID requestId,
                       UUID threadId, long lastTurn, boolean consent) {}

    private final Documents documents;
    private final DocumentIndexing indexing;
    private final KnowledgeAnswers answers;
    private final CourseChats chats;
    private final CourseChatStreams streams;

    KnowledgeController(Documents documents, DocumentIndexing indexing, KnowledgeAnswers answers, CourseChats chats,
                        CourseChatStreams streams) {
        this.documents = documents;
        this.indexing = indexing;
        this.answers = answers;
        this.chats = chats;
        this.streams = streams;
    }

    @GetMapping("/documents")
    List<Documents.Document> documents(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return documents.list(user.id(), courseId);
    }

    @GetMapping("/documents/{id}")
    Documents.Document get(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                           @PathVariable long id) {
        return documents.require(user.id(), courseId, id);
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Documents.Document upload(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                              @RequestParam MultipartFile file) {
        return documents.upload(user.id(), courseId, file);
    }

    @PutMapping(value = "/documents/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Documents.Document replace(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                               @PathVariable long id, @RequestParam MultipartFile file) {
        return documents.replace(user.id(), courseId, id, file);
    }

    @DeleteMapping("/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId, @PathVariable long id) {
        documents.delete(user.id(), courseId, id);
    }

    @GetMapping("/documents/{id}/download")
    void download(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                  @PathVariable long id, HttpServletResponse response) throws IOException {
        documents.download(user.id(), courseId, id, (filename, size, stream) -> {
            String disposition = ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString();
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setContentLengthLong(size);
            stream.transferTo(response.getOutputStream());
        });
    }

    @GetMapping("/documents/{id}/markdown")
    Documents.MarkdownPreview markdown(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                                       @PathVariable long id) throws IOException {
        return documents.markdownPreview(user.id(), courseId, id);
    }

    @PostMapping("/documents/{id}/index")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Documents.Document index(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                             @PathVariable long id, @RequestBody Consent consent) {
        return indexing.start(user.id(), courseId, id, consent.consent());
    }

    @PostMapping("/ask")
    KnowledgeAnswers.Answer ask(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                                @Valid @RequestBody Question question) {
        return answers.ask(user.id(), courseId, question.question(), question.consent());
    }

    @GetMapping("/chat")
    CourseChats.Chat history(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return chats.history(user.id(), courseId);
    }

    @PostMapping("/chat")
    CourseChats.Chat chat(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                         @Valid @RequestBody ChatMessage message) {
        return chats.send(user.id(), courseId, message.threadId(), message.lastTurn(), message.question(), message.consent());
    }

    @PostMapping("/chat/new")
    CourseChats.Chat startChat(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return chats.start(user.id(), courseId);
    }

    @GetMapping("/chat/threads")
    List<CourseChats.ThreadSummary> threads(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId) {
        return chats.threads(user.id(), courseId);
    }

    @PutMapping("/chat/threads/{threadId}")
    CourseChats.Chat openChat(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                              @PathVariable UUID threadId) {
        return chats.open(user.id(), courseId, threadId);
    }

    @PostMapping(value = "/chat/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter live(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId,
                    @Valid @RequestBody LiveMessage message, HttpServletResponse response) {
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return streams.start(user.id(), courseId, message.requestId(), message.threadId(), message.lastTurn(),
            message.question(), message.consent());
    }

    @DeleteMapping("/chat/live/{requestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stopChat(@AuthenticationPrincipal AcademicUser user, @PathVariable long courseId, @PathVariable UUID requestId) {
        streams.stop(user.id(), courseId, requestId);
    }
}
