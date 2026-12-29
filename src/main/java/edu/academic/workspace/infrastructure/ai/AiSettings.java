package edu.academic.workspace.infrastructure.ai;

import java.net.URI;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("academic.ai")
public record AiSettings(URI baseUrl, String apiKey, String chatModel, String visionModel,
                         URI embeddingBaseUrl, String embeddingApiKey, String embeddingModel, double minimumSimilarity,
                         URI agentBaseUrl, String agentApiKey, String agentChatModel) {
    public AiSettings {
        validateUrl(baseUrl, "base-url");
        validateUrl(agentBaseUrl, "agent-base-url");
        embeddingApiKey = Objects.requireNonNullElse(embeddingApiKey, "");
        if (embeddingBaseUrl == null || embeddingBaseUrl.toString().isBlank()) {
            embeddingBaseUrl = baseUrl;
            if (embeddingApiKey.isBlank()) embeddingApiKey = apiKey;
        }
        validateUrl(embeddingBaseUrl, "embedding-base-url");
        if (!Double.isFinite(minimumSimilarity) || minimumSimilarity < 0 || minimumSimilarity > 1) {
            throw new IllegalArgumentException("academic.ai.minimum-similarity must be between 0 and 1");
        }
    }

    private static void validateUrl(URI url, String setting) {
        if (url.getHost() == null || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
            || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null) {
            throw new IllegalArgumentException("Invalid academic.ai." + setting);
        }
    }
}
