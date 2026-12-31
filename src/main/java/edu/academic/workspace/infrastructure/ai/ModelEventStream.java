package edu.academic.workspace.infrastructure.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.academic.workspace.common.ApiException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;

final class ModelEventStream {
    private static final int MAX_CHARS = 196_608;

    private record Tool(StringBuilder id, StringBuilder name, StringBuilder arguments) {
        Tool() { this(new StringBuilder(), new StringBuilder(), new StringBuilder()); }
    }

    private final StringBuilder text = new StringBuilder();
    private final Map<Integer, Tool> tools = new TreeMap<>();
    private JsonNode usage;
    private boolean finished;
    private String finishReason = "stop";

    JsonNode read(InputStream input, ObjectMapper json, Consumer<String> delta) throws IOException {
        var event = new StringBuilder();
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (Thread.currentThread().isInterrupted()) throw failure();
                if (line.startsWith("data:")) {
                    if (!event.isEmpty()) event.append('\n');
                    append(event, line.substring(5).stripLeading());
                } else if (line.isEmpty() && !event.isEmpty()) {
                    if (accept(event.toString(), json, delta)) {
                        event.setLength(0);
                        break;
                    }
                    event.setLength(0);
                }
            }
            if (!event.isEmpty()) accept(event.toString(), json, delta);
        }
        if (!finished || (text.isEmpty() && tools.isEmpty())) throw failure();
        ObjectNode message = json.createObjectNode().put("content", text.toString());
        if (!tools.isEmpty()) {
            var calls = message.putArray("tool_calls");
            for (Tool tool : tools.values()) {
                if (tool.name().isEmpty()) throw failure();
                calls.addObject().put("id", tool.id().toString()).put("type", "function").putObject("function")
                    .put("name", tool.name().toString()).put("arguments", tool.arguments().toString());
            }
        }
        ObjectNode response = json.createObjectNode();
        response.putArray("choices").addObject().put("finish_reason", finishReason).set("message", message);
        if (usage != null) response.set("usage", usage);
        return response;
    }

    private boolean accept(String data, ObjectMapper json, Consumer<String> delta) throws IOException {
        if ("[DONE]".equals(data)) {
            finished = true;
            return true;
        }
        JsonNode chunk = json.readTree(data);
        if (chunk == null || chunk.hasNonNull("error")) throw failure();
        if (chunk.path("usage").isObject()) usage = chunk.path("usage");
        for (JsonNode choice : chunk.path("choices")) {
            if (choice.path("index").asInt(0) != 0) continue;
            if (choice.hasNonNull("finish_reason")) {
                finished = true;
                finishReason = choice.path("finish_reason").asText();
            }
            JsonNode part = choice.path("delta");
            String content = part.path("content").asText("");
            if (!content.isEmpty()) {
                append(text, content);
                delta.accept(content);
            }
            for (JsonNode call : part.path("tool_calls")) {
                int index = call.path("index").asInt(-1);
                if (index < 0 || index > 7) throw failure();
                Tool tool = tools.computeIfAbsent(index, ignored -> new Tool());
                append(tool.id(), call.path("id").asText(""));
                append(tool.name(), call.path("function").path("name").asText(""));
                append(tool.arguments(), call.path("function").path("arguments").asText(""));
            }
        }
        return false;
    }

    private static void append(StringBuilder buffer, String value) {
        if (value.length() > MAX_CHARS - buffer.length()) throw failure();
        buffer.append(value);
    }

    private static ApiException failure() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "AI 服务返回的流式答复不完整或无效，请重试。");
    }
}
