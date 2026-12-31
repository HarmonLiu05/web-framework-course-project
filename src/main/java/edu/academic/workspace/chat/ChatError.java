package edu.academic.workspace.chat;

import java.util.Map;

final class ChatError extends RuntimeException {
    final int status;
    final String code;
    final Map<String, String> details;

    ChatError(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    ChatError(int status, String code, String message, Map<String, String> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    static ChatError invalid() {
        return new ChatError(400, "INVALID_ARGUMENT", "请检查请求字段、类型和长度。");
    }

    static ChatError missing() {
        return new ChatError(404, "NOT_FOUND", "未找到该资源。");
    }

    static ChatError unavailable() {
        return new ChatError(400, "MODEL_UNAVAILABLE", "当前模型不可用，请重新选择。");
    }

    static ChatError cursor() {
        return new ChatError(400, "INVALID_CURSOR", "分页游标无效，请重新加载。");
    }
}
