package edu.academic.workspace.infrastructure.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.common.ApiException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class AiGateway {
    private static final String CLOUDFLARE_BGE_M3 = "@cf/baai/bge-m3";

    public record Availability(boolean available, String provider) {}
    public record AnswerAvailability(boolean available, String provider, String model) {}

    private final AiSettings settings;
    private final ObjectMapper json;
    private final RestClient client;
    private final RestClient embeddingClient;
    private final RestClient agentClient;
    private final AgentModels agentModels;
    private final AiUsage usage;
    private final JdkClientHttpRequestFactory factory;

    AiGateway(AiSettings settings, ObjectMapper json, AgentModels agentModels, AiUsage usage) {
        this.settings = settings;
        this.json = json;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        this.agentModels = agentModels;
        this.usage = usage;
        factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(35));
        this.client = client(factory, baseUrl(), settings.apiKey());
        this.embeddingClient = client(factory, embeddingBaseUrl(), settings.embeddingApiKey());
        this.agentClient = client(factory, settings.agentBaseUrl().toString().replaceFirst("/+$", ""), settings.agentApiKey());
    }

    private static RestClient client(JdkClientHttpRequestFactory factory, String url, String key) {
        return RestClient.builder()
            .baseUrl(url)
            .requestFactory(factory)
            .defaultHeaders(headers -> {
                if (!key.isBlank()) {
                    headers.setBearerAuth(key);
                }
            })
            .build();
    }

    public Availability availability() {
        return new Availability(!settings.apiKey().isBlank(), settings.baseUrl().getAuthority());
    }

    public boolean agentAvailable(long userId) {
        return answerAvailability(userId).available();
    }

    public AnswerAvailability answerAvailability(long userId) {
        return agentModels.view(userId).filter(AgentModels.View::enabled)
            .map(model -> new AnswerAvailability(true, model.provider().url.getAuthority(), model.model()))
            .orElseGet(() -> new AnswerAvailability(!settings.agentApiKey().isBlank(),
                settings.agentBaseUrl().getAuthority(), settings.agentChatModel()));
    }

    public Availability embeddingAvailability() {
        return new Availability(!settings.embeddingApiKey().isBlank(), settings.embeddingBaseUrl().getAuthority());
    }

    public void requireEmbeddingAvailable() {
        if (settings.embeddingApiKey().isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "课程知识库的向量服务尚未配置。");
        }
    }

    public void requireAvailable() {
        if (settings.apiKey().isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI 服务尚未配置。");
        }
    }

    public String embeddingProfile() {
        return embeddingBaseUrl() + "|" + settings.embeddingModel();
    }

    public int embeddingBatchSize() {
        return CLOUDFLARE_BGE_M3.equals(settings.embeddingModel()) ? 10 : 24;
    }

    public double minimumSimilarity() {
        return settings.minimumSimilarity();
    }

    public JsonNode chatJson(long userId, String instructions, Object content, boolean vision) {
        var body = Map.of(
            "model", vision ? settings.visionModel() : settings.chatModel(),
            "response_format", Map.of("type", "json_object"),
            "messages", List.of(Map.of("role", "system", "content", instructions),
                Map.of("role", "user", "content", content))
        );
        return jsonAnswer(post(userId, "/chat/completions", body));
    }

    public JsonNode agentAnswerJson(long userId, String instructions, Object content) {
        return agentAnswerJson(userId, instructions, content, null);
    }

    public JsonNode agentAnswerJson(long userId, String instructions, Object content, Consumer<String> deltas) {
        return agentJson(userId, instructions, content, false, deltas);
    }

    public JsonNode agentVisionJson(long userId, String instructions, Object content) {
        return agentJson(userId, instructions, content, true, null);
    }

    private JsonNode agentJson(long userId, String instructions, Object content, boolean vision, Consumer<String> deltas) {
        var model = agentModel(userId);
        var body = agentBody(model, vision ? model.vision() : model.chat(), List.of(Map.of("role", "system", "content", instructions),
            Map.of("role", "user", "content", content)));
        body.put("response_format", Map.of("type", "json_object"));
        return jsonAnswer(agentCompletion(userId, model, body, deltas));
    }

    public String agentImageAnswer(long userId, String instructions, Object content) {
        var model = agentModel(userId);
        var body = agentBody(model, model.vision(), List.of(Map.of("role", "system", "content", instructions),
            Map.of("role", "user", "content", content)));
        String answer = post(userId, model.client(), model.host(), model.ownKey(), "/chat/completions", body)
            .path("choices").path(0).path("message").path("content").asText("").strip();
        if (answer.isBlank()) throw invalidResponse();
        return answer;
    }

    private JsonNode jsonAnswer(JsonNode response) {
        String text = response.path("choices").path(0).path("message").path("content").asText();
        try {
            JsonNode result = json.readTree(text);
            if (result != null && result.isObject()) {
                return result;
            }
        } catch (JsonProcessingException ex) {
            throw invalidResponse();
        }
        throw invalidResponse();
    }

    public JsonNode chatWithTools(long userId, List<?> messages, List<?> tools) {
        return chatWithTools(userId, messages, tools, null);
    }

    public JsonNode chatWithTools(long userId, List<?> messages, List<?> tools, Consumer<String> deltas) {
        var model = agentModel(userId);
        var body = agentBody(model, model.chat(), messages);
        if (!tools.isEmpty()) {
            body.put("tools", tools);
        }
        JsonNode message = agentCompletion(userId, model, body, deltas)
            .path("choices").path(0).path("message");
        if (!message.isObject()) {
            throw invalidResponse();
        }
        return message;
    }

    private JsonNode agentCompletion(long userId, AgentModel model, Map<String, Object> body, Consumer<String> deltas) {
        String path = "/chat/completions";
        if (deltas == null) return post(userId, model.client(), model.host(), model.ownKey(), path, body);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        JsonNode result = null;
        try {
            result = model.client().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON).body(body).exchange((request, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) throw providerFailure(response.getStatusCode().value());
                    var type = response.getHeaders().getContentType();
                    if (type != null && MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type)) {
                        return new ModelEventStream().read(response.getBody(), json, deltas);
                    }
                    return json.readTree(response.getBody());
                });
            if (result == null) throw invalidResponse();
            return result;
        } catch (ResourceAccessException ex) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "无法连接 AI 服务或请求超时，请重试。");
        } catch (RestClientException ex) {
            throw invalidResponse();
        } finally {
            usage.record(userId, model.host(), model.chat(), model.ownKey(), path, result);
        }
    }

    private record AgentModel(RestClient client, String host, String chat, String vision, boolean ownKey) {}

    private AgentModel agentModel(long userId) {
        var custom = agentModels.credentials(userId);
        if (custom.isPresent()) {
            var model = custom.get();
            return new AgentModel(client(factory, model.url().toString(), model.key()), model.url().getHost(),
                model.model(), model.visionModel(), true);
        }
        if (settings.agentApiKey().isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "微信 Agent 的 AI 服务尚未配置。");
        }
        return new AgentModel(agentClient, settings.agentBaseUrl().getHost(), settings.agentChatModel(), settings.agentChatModel(), false);
    }

    private Map<String, Object> agentBody(AgentModel model, String modelName, List<?> messages) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", modelName);
        body.put("messages", messages);
        if ("api.deepseek.com".equalsIgnoreCase(model.host())) {
            body.put("thinking", Map.of("type", "disabled"));
        }
        return body;
    }

    public List<float[]> embed(long userId, List<String> input) {
        requireEmbeddingAvailable();
        JsonNode data = post(userId, embeddingClient, settings.embeddingBaseUrl().getHost(), false,
            "/embeddings", Map.of("model", settings.embeddingModel(), "input", input)).path("data");
        if (!data.isArray() || data.size() != input.size()) {
            throw invalidResponse();
        }
        float[][] vectors = new float[input.size()][];
        int dimension = -1;
        for (JsonNode record : data) {
            int index = record.path("index").asInt(-1);
            JsonNode embedding = record.path("embedding");
            if (index < 0 || index >= vectors.length || vectors[index] != null || !embedding.isArray()
                || embedding.isEmpty() || embedding.size() > 8192
                || (dimension != -1 && dimension != embedding.size())) {
                throw invalidResponse();
            }
            dimension = embedding.size();
            float[] vector = new float[dimension];
            double squareSum = 0;
            for (int i = 0; i < dimension; i++) {
                JsonNode coordinate = embedding.get(i);
                if (!coordinate.isNumber() || !Float.isFinite(coordinate.floatValue())) {
                    throw invalidResponse();
                }
                vector[i] = coordinate.floatValue();
                squareSum += (double) vector[i] * vector[i];
            }
            if (squareSum == 0) {
                throw invalidResponse();
            }
            for (int i = 0; i < dimension; i++) {
                vector[i] = (float) (vector[i] / Math.sqrt(squareSum));
            }
            vectors[index] = vector;
        }
        return Arrays.asList(vectors);
    }

    public String asJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize model input", ex);
        }
    }

    private JsonNode post(long userId, String path, Map<String, ?> body) {
        requireAvailable();
        return post(userId, client, settings.baseUrl().getHost(), false, path, body);
    }

    private JsonNode post(long userId, RestClient provider, String host, boolean ownKey, String path, Map<String, ?> body) {
        JsonNode response = null;
        try {
            response = provider.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().body(JsonNode.class);
            if (response != null) {
                return response;
            }
        } catch (ResourceAccessException ex) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "无法连接 AI 服务或请求超时，请重试。");
        } catch (RestClientResponseException ex) {
            throw providerFailure(ex.getStatusCode().value());
        } catch (RestClientException ex) {
            throw invalidResponse();
        } finally {
            usage.record(userId, host, body.get("model").toString(), ownKey, path, response);
        }
        throw invalidResponse();
    }

    private static ApiException providerFailure(int status) {
        String message = switch (status) {
            case 401, 403 -> "AI 服务拒绝了请求，请检查服务密钥和模型权限。";
            case 429 -> "AI 服务请求受限，请稍后重试。";
            default -> "AI 服务调用失败，请检查模型配置或稍后重试。";
        };
        return new ApiException(HttpStatus.BAD_GATEWAY, message);
    }

    private String baseUrl() {
        return settings.baseUrl().toString().replaceFirst("/+$", "");
    }

    private String embeddingBaseUrl() {
        return settings.embeddingBaseUrl().toString().replaceFirst("/+$", "");
    }

    private static ApiException invalidResponse() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "AI 服务返回的数据格式无效，请重试。");
    }
}
