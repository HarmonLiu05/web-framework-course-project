package edu.academic.workspace.chat;

import com.fasterxml.jackson.databind.JsonNode;
import edu.academic.workspace.identity.AcademicUser;
import edu.academic.workspace.infrastructure.ai.ChatModels;
import java.util.Map;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class ChatController {
    private final ChatStore store;
    private final ChatStreams streams;
    private final ChatModels models;

    ChatController(ChatStore store, ChatStreams streams, ChatModels models) {
        this.store = store;
        this.streams = streams;
        this.models = models;
    }

    private static ResponseEntity<?> success(int code, Object data) {
        return ResponseEntity.status(code).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("code", code, "message", "success", "data", data));
    }

    @GetMapping("/models")
    ResponseEntity<?> models(@AuthenticationPrincipal AcademicUser user) {
        return success(200, models.list(user.id()));
    }

    @PostMapping("/conversations")
    ResponseEntity<?> create(@AuthenticationPrincipal AcademicUser user, @RequestBody JsonNode body) {
        if (!body.isObject()) throw ChatError.invalid();
        String title = body.has("title") ? text(body, "title").strip() : "新对话";
        if (title.codePointCount(0, title.length()) > 100) throw ChatError.invalid();
        String model = body.has("model") ? text(body, "model") : null;
        return success(201, store.create(user.id(), title, model));
    }

    @GetMapping("/conversations")
    ResponseEntity<?> list(@AuthenticationPrincipal AcademicUser user, @RequestParam(required = false) String cursor,
                           @RequestParam(required = false) String limit) {
        return success(200, store.list(user.id(), cursor, limit(limit, 20)));
    }

    @GetMapping("/conversations/{id}/messages")
    ResponseEntity<?> messages(@AuthenticationPrincipal AcademicUser user, @PathVariable String id,
                               @RequestParam(required = false) String cursor, @RequestParam(required = false) String limit) {
        return success(200, store.history(user.id(), id, cursor, limit(limit, 50)));
    }

    @PostMapping("/chat/stream")
    ResponseEntity<SseEmitter> send(@AuthenticationPrincipal AcademicUser user, @RequestBody JsonNode body) {
        String client = text(body, "clientMessageId");
        UUID uuid;
        try {
            uuid = UUID.fromString(client);
        } catch (IllegalArgumentException e) {
            throw ChatError.invalid();
        }
        String content = text(body, "content");
        if (!uuid.toString().equalsIgnoreCase(client) || content.codePointCount(0, content.length()) > 10_000) {
            throw ChatError.invalid();
        }
        var input = new ChatStore.Input(uuid, body.hasNonNull("conversationId") ? text(body, "conversationId") : null,
            body.has("parentMessageId") ? text(body, "parentMessageId") : null, text(body, "model"), content);
        var emitter = streams.start(user.id(), input);
        return ResponseEntity.ok().header("X-Accel-Buffering", "no").header("Cache-Control", "no-cache")
            .contentType(MediaType.parseMediaType("text/event-stream;charset=UTF-8")).body(emitter);
    }

    @PostMapping("/chat/runs/{runId}/stop")
    ResponseEntity<?> stop(@AuthenticationPrincipal AcademicUser user, @PathVariable String runId) {
        String status = streams.stop(user.id(), runId);
        return success(status.equals("stopping") ? 202 : 200, Map.of("runId", runId, "status", status));
    }

    @DeleteMapping("/conversations/{id}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal AcademicUser user, @PathVariable String id) {
        streams.delete(user.id(), id);
        return ResponseEntity.noContent().build();
    }

    private static int limit(String value, int fallback) {
        if (value == null) return fallback;
        if (!value.matches("[1-9][0-9]?|100")) throw ChatError.invalid();
        return Integer.parseInt(value);
    }

    private static String text(JsonNode body, String field) {
        if (!body.isObject() || !body.path(field).isTextual() || body.get(field).asText().isBlank()) {
            throw ChatError.invalid();
        }
        return body.get(field).asText();
    }

    @ExceptionHandler(ChatError.class)
    ResponseEntity<?> error(ChatError ex) {
        return ResponseEntity.status(ex.status).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("code", ex.code, "message", ex.getMessage(), "details", ex.details));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalid() {
        return error(ChatError.invalid());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> internal(Exception ex) {
        LoggerFactory.getLogger(getClass()).error("Chat request failed ({})", ex.getClass().getSimpleName());
        return error(new ChatError(500, "INTERNAL_ERROR", "对话处理失败，请稍后再试。"));
    }
}
