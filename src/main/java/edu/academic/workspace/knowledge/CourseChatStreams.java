package edu.academic.workspace.knowledge;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.course.Courses;
import edu.academic.workspace.knowledge.CourseChats.Chat;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
class CourseChatStreams {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(CourseChatStreams.class);
    private final ConcurrentHashMap<Long, Generation> active = new ConcurrentHashMap<>();
    private final Courses courses;
    private final CourseChats chats;

    CourseChatStreams(Courses courses, CourseChats chats) {
        this.courses = courses;
        this.chats = chats;
    }

    SseEmitter start(long userId, long courseId, UUID requestId, UUID thread, long lastTurn, String question, boolean consent) {
        courses.require(userId, courseId);
        if (!consent) throw ApiException.badRequest("请确认同意本次对话使用 AI 服务。");
        var generation = new Generation(requestId);
        if (active.putIfAbsent(courseId, generation) != null) {
            throw ApiException.conflict("这门课还有一条消息正在处理。");
        }
        generation.emitter.onCompletion(generation::cancel);
        generation.emitter.onTimeout(generation::cancel);
        generation.emitter.onError(error -> generation.cancel());
        generation.thread = Thread.ofVirtual().unstarted(() -> {
            try {
                var reply = chats.send(userId, courseId, thread, lastTurn, question, true, generation);
                generation.event("reply", reply);
            } catch (Stopped ignored) {
                // A cancelled request leaves the saved conversation as it was.
            } catch (ApiException error) {
                generation.error(error.getMessage());
            } catch (RuntimeException error) {
                if (!generation.cancelled) {
                    LOG.warn("Course chat generation failed", error);
                    generation.error("课程助手暂时无法回复，请稍后重试。");
                }
            } finally {
                active.remove(courseId, generation);
                generation.emitter.complete();
            }
        });
        generation.thread.start();
        return generation.emitter;
    }

    void stop(long userId, long courseId, UUID requestId) {
        courses.require(userId, courseId);
        var generation = active.get(courseId);
        if (generation != null && generation.id.equals(requestId)) generation.cancel();
    }

    private static final class Stopped extends RuntimeException {}

    private static final class Generation implements CourseChats.Observer {
        private final UUID id;
        private final SseEmitter emitter = new SseEmitter(180_000L);
        private volatile Thread thread;
        private volatile boolean cancelled;
        private boolean saved;

        Generation(UUID id) {
            this.id = id;
        }

        @Override
        public void status(String text) {
            event("progress", text);
        }

        @Override
        public void resetDraft() {
            event("reset", "");
        }

        @Override
        public Consumer<String> deltas() {
            return text -> event("delta", Map.of("text", text));
        }

        @Override
        public synchronized Chat persist(Supplier<Chat> operation) {
            if (cancelled) throw new Stopped();
            Chat reply = operation.get();
            saved = true;
            return reply;
        }

        synchronized void cancel() {
            if (saved || cancelled) return;
            cancelled = true;
            if (thread != null && thread != Thread.currentThread()) thread.interrupt();
        }

        void event(String name, Object data) {
            if (cancelled) throw new Stopped();
            try {
                emitter.send(SseEmitter.event().name(name).data(data, org.springframework.http.MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException error) {
                cancel();
                throw new Stopped();
            }
        }

        void error(String message) {
            try {
                event("problem", message);
            } catch (Stopped ignored) {
                // Nothing can be sent to a disconnected client.
            }
        }
    }
}
