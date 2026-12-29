package edu.academic.workspace.infrastructure.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class AiUsage {
    private final JdbcClient db;
    private final JsonNode rates;

    AiUsage(JdbcClient db, ObjectMapper json, @Value("${academic.admin.ai-rates:${ACADEMIC_AI_RATES_JSON:}}") String ratesJson) {
        this.db = db;
        try {
            rates = ratesJson.isBlank() ? json.createObjectNode() : json.readTree(ratesJson);
            if (rates == null || !rates.isObject()) throw new IllegalArgumentException("AI rates must be a JSON object");
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid AI rates configuration", e);
        }
    }

    void record(long userId, String host, String model, boolean ownKey, String path, JsonNode response) {
        String operation = path.endsWith("embeddings") ? "embedding" : "chat";
        Long input = null;
        Long output = null;
        BigDecimal cost = null;
        String currency = null;
        if (response != null && !response.hasNonNull("error")) {
            JsonNode usage = response.path("usage");
            input = tokens(usage.path("prompt_tokens"));
            output = "embedding".equals(operation) ? Long.valueOf(0) : tokens(usage.path("completion_tokens"));
            Long cached = tokens(usage.path("prompt_tokens_details").path("cached_tokens"));
            if (cached == null) cached = tokens(usage.path("prompt_cache_hit_tokens"));
            JsonNode rate = rates.path(host.toLowerCase(Locale.ROOT) + "/" + model);
            BigDecimal inRate = amount(rate.path("input"));
            BigDecimal outRate = "embedding".equals(operation) ? BigDecimal.ZERO : amount(rate.path("output"));
            BigDecimal cachedRate = amount(rate.path("cachedInput"));
            String unit = rate.path("currency").asText().toUpperCase(Locale.ROOT);
            if (input != null && output != null && inRate != null && outRate != null && unit.matches("[A-Z]{3}")) {
                long hits = cached == null ? 0 : Math.min(input, cached);
                cost = inRate.multiply(BigDecimal.valueOf(input - hits))
                    .add((cachedRate == null ? inRate : cachedRate).multiply(BigDecimal.valueOf(hits)))
                    .add(outRate.multiply(BigDecimal.valueOf(output))).movePointLeft(6).setScale(12, RoundingMode.HALF_UP);
                currency = unit;
            }
        }
        try {
            db.sql("""
                INSERT INTO ai_usage_event(user_id, provider, model, operation, billing_source, successful,
                    input_tokens, output_tokens, cost, currency) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(userId, host, model, operation, ownKey ? "USER_KEY" : "PLATFORM",
                    response != null && !response.hasNonNull("error"), input, output, cost, currency).update();
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger(AiUsage.class).warn("Could not record model usage ({})", ex.getClass().getSimpleName());
        }
    }

    private static Long tokens(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue() : null;
    }

    private static BigDecimal amount(JsonNode value) {
        if (!value.isNumber() && !value.isTextual()) return null;
        try {
            BigDecimal amount = new BigDecimal(value.asText());
            return amount.signum() >= 0 && amount.precision() <= 18 && Math.abs((long) amount.scale()) <= 12
                ? amount : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
