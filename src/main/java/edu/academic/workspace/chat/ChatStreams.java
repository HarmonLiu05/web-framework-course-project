package edu.academic.workspace.chat;

import edu.academic.workspace.chat.ChatStore.End;
import edu.academic.workspace.chat.ChatStore.Start;
import edu.academic.workspace.infrastructure.ai.ChatModels;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
class ChatStreams {
    private final ChatStore store;
    private final ChatModels models;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    ChatStreams(ChatStore store, ChatModels models) {
        this.store = store;
        this.models = models;
    }

    SseEmitter start(long user, ChatStore.Input input) {
        Start start;
        try {
            start = store.accept(user, input);
        } catch (DuplicateKeyException ex) {
            store.checkDuplicate(user, input);
            throw ex;
        }
        var job = new Job(user, start);
        jobs.put(start.runId(), job);
        Thread.startVirtualThread(job::run);
        return job.emitter;
    }

    String stop(long user, String id) {
        String status = store.stop(user, id);
        if (status.equals("stopping")) cancel(id);
        return status;
    }

    void delete(long user, String id) {
        String run = store.delete(user, id);
        if (run != null) cancel(run);
    }

    private void cancel(String id) {
        var job = jobs.get(id);
        if (job != null) job.cancel();
    }

    private final class Job {
        final long user;
        final Start start;
        final SseEmitter emitter = new SseEmitter(180_000L);
        final StringBuffer buffer = new StringBuffer();
        volatile boolean cancelled;
        volatile Runnable abort;

        Job(long user, Start start) {
            this.user = user;
            this.start = start;
            emitter.onTimeout(this::cancel);
            emitter.onError(e -> cancel());
            emitter.onCompletion(this::cancel);
        }

        void cancel() {
            cancelled = true;
            Runnable handle = abort;
            if (handle != null) handle.run();
        }

        void send(String name, Object data) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException e) {
                cancel();
            }
        }

        void watch() {
            int saved = 0;
            try {
                for (int tick = 1; !cancelled; tick++) {
                    Thread.sleep(500);
                    if (saved != buffer.length()) {
                        String text = buffer.toString();
                        store.snapshot(start, text);
                        saved = text.length();
                    }
                    if (tick % 20 == 0) emitter.send(SseEmitter.event().comment("keepalive"));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                cancel();
            }
        }

        End generate() {
            try {
                send("start", start);
                if (!cancelled && store.begin(start)) {
                    var result = models.stream(user, start.model(), store.context(start), handle -> {
                        abort = handle;
                        if (cancelled) handle.run();
                    }, text -> {
                        if (cancelled) return;
                        buffer.append(text);
                        send("delta", Map.of("content", text));
                    });
                    return new End("completed", result.reason(), result.usage());
                }
                return new End("stopped", "cancelled", null);
            } catch (ChatModels.Failure ex) {
                return new End("failed", ex.getMessage(), null);
            } catch (RuntimeException ex) {
                LoggerFactory.getLogger(ChatStreams.class).warn("Chat generation failed ({})", ex.getClass().getSimpleName());
                return new End("failed", "INTERNAL_ERROR", null);
            }
        }

        void run() {
            var watcher = Thread.startVirtualThread(this::watch);
            try {
                End end = generate();
                watcher.interrupt();
                if (cancelled) end = new End("stopped", "cancelled", null);
                end = store.finish(start, buffer.toString(), end);
                if (end.status().equals("failed")) {
                    boolean retry = end.reason().equals("MODEL_TIMEOUT") || end.reason().equals("MODEL_UNAVAILABLE");
                    String message = switch (end.reason()) {
                        case "MODEL_TIMEOUT" -> "模型响应超时，请稍后再试。";
                        case "MODEL_UNAVAILABLE" -> "模型暂不可用，请稍后再试。";
                        case "CONTEXT_TOO_LONG" -> "内容超出模型上下文，请缩短提问。";
                        default -> "生成回答时发生错误。";
                    };
                    send("error", Map.of("runId", start.runId(), "code", end.reason(), "message", message, "retryable", retry));
                } else {
                    var data = new HashMap<String, Object>();
                    data.put("runId", start.runId());
                    data.put("messageId", start.assistantMessageId());
                    data.put("status", end.status());
                    data.put("finishReason", end.reason());
                    if (end.usage() != null) data.put("usage", end.usage());
                    send("done", data);
                }
            } catch (RuntimeException ex) {
                LoggerFactory.getLogger(ChatStreams.class).error("Chat finalization failed ({})", ex.getClass().getSimpleName());
            } finally {
                watcher.interrupt();
                jobs.remove(start.runId());
                emitter.complete();
            }
        }
    }
}
