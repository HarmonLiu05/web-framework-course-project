package edu.academic.workspace.infrastructure.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.Timeout;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.ResponseFormatJsonObject;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionTool;
import edu.academic.workspace.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import okhttp3.OkHttpClient;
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
    private static final String CHAT_PATH = "/chat/completions";
    private static final TypeReference<List<ChatCompletionMessageParam>> CHAT_MESSAGES = new TypeReference<>() {};
    private static final TypeReference<List<ChatCompletionTool>> CHAT_TOOLS = new TypeReference<>() {};

    public record Availability(boolean available, String provider) {}
    public record AnswerAvailability(boolean available, String provider, String model) {}

    private final AiSettings settings;
    private final ObjectMapper json;
    private final OkHttpClient chatTransport = new OkHttpClient.Builder().followRedirects(false).build();
    private final Optional<OpenAIClient> chatClient;
    private final Optional<OpenAIClient> agentClient;
    private final RestClient embeddingClient;
    private final AgentModels agentModels;
    private final AiUsage usage;

    AiGateway(AiSettings settings, ObjectMapper json, AgentModels agentModels, AiUsage usage) {
        this.settings = settings;
        this.json = json;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        this.agentModels = agentModels;
        this.usage = usage;
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(35));
        this.embeddingClient = client(factory, embeddingBaseUrl(), settings.embeddingApiKey());
        this.chatClient = configuredClient(settings.baseUrl(), settings.apiKey());
        this.agentClient = configuredClient(settings.agentBaseUrl(), settings.agentApiKey());
    }

    @PreDestroy
    void close() {
        chatClient.ifPresent(OpenAIClient::close);
        agentClient.ifPresent(OpenAIClient::close);
        chatTransport.dispatcher().executorService().shutdown();
        chatTransport.connectionPool().evictAll();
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
        requireAvailable();
        String host = settings.baseUrl().getHost();
        var params = chatParams(vision ? settings.visionModel() : settings.chatModel(), messages(instructions, content))
            .responseFormat(ResponseFormatJsonObject.builder().build());
        return jsonAnswer(chatCompletion(userId, chatClient.orElseThrow(), host, false, params, null));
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
        var params = agentParams(model, vision ? model.vision() : model.chat(), messages(instructions, content))
            .responseFormat(ResponseFormatJsonObject.builder().build());
        return jsonAnswer(chatCompletion(userId, model.client(), model.host(), model.ownKey(), params, deltas));
    }

    public String agentImageAnswer(long userId, String instructions, Object content) {
        var model = agentModel(userId);
        var params = agentParams(model, model.vision(), messages(instructions, content));
        String answer = chatCompletion(userId, model.client(), model.host(), model.ownKey(), params, null)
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
        var params = agentParams(model, model.chat(), messages);
        if (!tools.isEmpty()) {
            params.tools(json.convertValue(tools, CHAT_TOOLS));
        }
        JsonNode message = chatCompletion(userId, model.client(), model.host(), model.ownKey(), params, deltas)
            .path("choices").path(0).path("message");
        if (!message.isObject()) {
            throw invalidResponse();
        }
        return message;
    }

    private JsonNode chatCompletion(long userId, OpenAIClient provider, String host, boolean ownKey,
                                    ChatCompletionCreateParams.Builder params, Consumer<String> deltas) {
        if (deltas != null) {
            params.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }
        var request = params.build();
        var completions = provider.chat().completions().withRawResponse();
        JsonNode result = null;
        // Compatible providers may return plain JSON for a streaming request or omit OpenAI metadata.
        try (var response = deltas == null ? completions.create(request) : completions.createStreaming(request)) {
            boolean streaming = deltas != null && response.headers().values("content-type").stream().anyMatch(value ->
                MediaType.TEXT_EVENT_STREAM.isCompatibleWith(MediaType.parseMediaType(value)));
            result = streaming ? new ModelEventStream().read(response.body(), json, deltas) : json.readTree(response.body());
            if (result == null) throw invalidResponse();
            return result;
        } catch (OpenAIServiceException ex) {
            throw providerFailure(ex.statusCode());
        } catch (OpenAIIoException ex) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "无法连接 AI 服务或请求超时，请重试。");
        } catch (OpenAIException | IOException | IllegalArgumentException ex) {
            throw invalidResponse();
        } finally {
            usage.record(userId, host, request.model().orElseThrow().asString(), ownKey, CHAT_PATH, result);
        }
    }

    private record AgentModel(OpenAIClient client, String host, String chat, String vision, boolean ownKey) {}

    private Optional<OpenAIClient> configuredClient(URI url, String key) {
        return key.isBlank() ? Optional.empty() : Optional.of(providerClient(url, key));
    }

    private OpenAIClient providerClient(URI url, String key) {
        return OpenAIOkHttpClient.builder()
            .okHttpClient(chatTransport)
            .baseUrl(baseUrl(url))
            .apiKey(key)
            .timeout(Timeout.builder().connect(Duration.ofSeconds(8)).read(Duration.ofSeconds(35))
                .request(Optional.empty()).build())
            .maxRetries(0)
            .disableTelemetry(true)
            .build();
    }

    private AgentModel agentModel(long userId) {
        var custom = agentModels.credentials(userId);
        if (custom.isPresent()) {
            var model = custom.get();
            return new AgentModel(providerClient(model.url(), model.key()), model.url().getHost(),
                model.model(), model.visionModel(), true);
        }
        if (settings.agentApiKey().isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "微信 Agent 的 AI 服务尚未配置。");
        }
        return new AgentModel(agentClient.orElseThrow(), settings.agentBaseUrl().getHost(),
            settings.agentChatModel(), settings.agentChatModel(), false);
    }

    private ChatCompletionCreateParams.Builder agentParams(AgentModel model, String modelName, List<?> messages) {
        var params = chatParams(modelName, messages);
        if ("api.deepseek.com".equalsIgnoreCase(model.host())) {
            params.putAdditionalBodyProperty("thinking", JsonValue.from(Map.of("type", "disabled")));
        }
        return params;
    }

    private ChatCompletionCreateParams.Builder chatParams(String model, List<?> messages) {
        return ChatCompletionCreateParams.builder().model(model).messages(json.convertValue(messages, CHAT_MESSAGES));
    }

    private static List<?> messages(String instructions, Object content) {
        return List.of(Map.of("role", "system", "content", instructions), Map.of("role", "user", "content", content));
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

    private static String baseUrl(URI url) {
        return url.toString().replaceFirst("/+$", "");
    }

    private String embeddingBaseUrl() {
        return baseUrl(settings.embeddingBaseUrl());
    }

    private static ApiException invalidResponse() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "AI 服务返回的数据格式无效，请重试。");
    }
}
