package edu.academic.workspace.infrastructure.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.stereotype.Component;

@Component
public class ChatModels {
    private static final Map<String, Boolean> TEXT = Map.of(
        "vision", false, "file", false, "thinking", false, "webSearch", false);
    public record Model(String id, String name, String description, @JsonProperty("default") boolean preferred,
                        Map<String, Boolean> capabilities) {}
    public record Usage(long inputTokens, long outputTokens, long totalTokens) {}
    public record Result(String reason, Usage usage) {}
    public static final class Failure extends RuntimeException {
        public Failure(String code) { super(code); }
    }

    private final AiSettings settings;
    private final AgentModels personal;
    private final AiUsage usage;
    private final ObjectMapper json;
    private final OkHttpClient http = new OkHttpClient.Builder().followRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(Duration.ofSeconds(8))
        .readTimeout(Duration.ofSeconds(35)).callTimeout(Duration.ofSeconds(150)).build();

    ChatModels(AiSettings settings, AgentModels personal, AiUsage usage, ObjectMapper json) {
        this.settings = settings;
        this.personal = personal;
        this.usage = usage;
        this.json = json;
    }

    @PreDestroy
    void close() {
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdown();
    }

    public List<Model> list(long user) {
        var models = new ArrayList<Model>();
        personal.view(user).filter(AgentModels.View::enabled).ifPresent(view ->
            models.add(new Model("personal", view.model(), "使用个人配置的模型和密钥", true, TEXT)));
        if (!settings.agentApiKey().isBlank() && !settings.agentChatModel().isBlank()) {
            models.add(new Model("platform", settings.agentChatModel(), "使用平台提供的模型", models.isEmpty(), TEXT));
        }
        return models;
    }

    public Result stream(long user, String id, List<Map<String, String>> messages,
                         Consumer<Runnable> registerCancel, Consumer<String> delta) {
        boolean own = id.equals("personal");
        var route = own ? personal.credentials(user).orElseThrow(() -> new Failure("MODEL_UNAVAILABLE"))
            : new AgentModels.Credentials(settings.agentBaseUrl(), settings.agentChatModel(), settings.agentApiKey());
        if ((!own && !id.equals("platform")) || route.key().isBlank()) throw new Failure("MODEL_UNAVAILABLE");
        var body = json.createObjectNode().put("model", route.model()).put("stream", true).put("max_tokens", 2048);
        body.set("messages", json.valueToTree(messages));
        body.putObject("stream_options").put("include_usage", true);
        if ("api.deepseek.com".equalsIgnoreCase(route.url().getHost())) body.putObject("thinking").put("type", "disabled");
        var request = new Request.Builder().url(route.url().toString().replaceFirst("/+$", "") + "/chat/completions")
            .header("Authorization", "Bearer " + route.key())
            .post(RequestBody.create(body.toString(), okhttp3.MediaType.get("application/json"))).build();
        var call = http.newCall(request);
        registerCancel.accept(call::cancel);
        JsonNode result = null;
        try (var response = call.execute()) {
            if (response.code() == 408 || response.code() == 504) throw new Failure("MODEL_TIMEOUT");
            if (response.code() == 400 && response.peekBody(4096).string().contains("context_length_exceeded")) {
                throw new Failure("CONTEXT_TOO_LONG");
            }
            if (!response.isSuccessful() || response.body() == null) throw new Failure("MODEL_UNAVAILABLE");
            boolean streamed = response.header("Content-Type", "").startsWith("text/event-stream");
            var input = response.body().byteStream();
            var reply = streamed ? new ModelEventStream().read(input, json, delta) : json.readTree(input);
            if (reply == null) throw new Failure("MODEL_UNAVAILABLE");
            var choice = reply.path("choices").path(0);
            var content = choice.path("message").path("content");
            if (!content.isTextual() || content.asText().isEmpty()) throw new Failure("MODEL_UNAVAILABLE");
            if (!streamed) delta.accept(content.asText());
            result = reply;
            return new Result("length".equals(choice.path("finish_reason").asText()) ? "length" : "stop",
                tokens(reply.path("usage")));
        } catch (InterruptedIOException ex) {
            throw new Failure("MODEL_TIMEOUT");
        } catch (IOException | ApiException ex) {
            throw new Failure("MODEL_UNAVAILABLE");
        } finally {
            usage.record(user, route.url().getHost(), route.model(), own, "/chat/completions", result);
        }
    }

    private static Usage tokens(JsonNode counts) {
        long input = counts.path("prompt_tokens").asLong(-1);
        long output = counts.path("completion_tokens").asLong(-1);
        long total = counts.path("total_tokens").asLong(input + output);
        return input < 0 || output < 0 || total < 0 ? null : new Usage(input, output, total);
    }
}
