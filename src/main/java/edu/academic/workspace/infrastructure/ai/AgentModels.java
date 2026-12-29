package edu.academic.workspace.infrastructure.ai;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.weixin.WeixinCredentialCipher;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentModels {
    public enum Provider {
        PICPI("https://api.picpi.top/v1"), DEEPSEEK("https://api.deepseek.com"),
        OPENAI("https://api.openai.com/v1"), DASHSCOPE("https://dashscope.aliyuncs.com/compatible-mode/v1");

        final URI url;

        Provider(String url) {
            this.url = URI.create(url);
        }
    }

    public record Input(@NotNull Provider provider,
                        @NotBlank @Size(max = 160) @Pattern(regexp = "[a-zA-Z0-9_.:/-]+") String model,
                        @Size(max = 160) @Pattern(regexp = "[a-zA-Z0-9_.:/-]*") String visionModel,
                        @Size(max = 1024) @Pattern(regexp = "[!-~]*") String apiKey) {}
    public record View(Provider provider, String model, String visionModel, boolean enabled) {}
    record Credentials(URI url, String model, String visionModel, String key) {}
    private record Saved(Provider provider, String model, String visionModel, UUID id, byte[] encrypted, boolean enabled) {}
    private static final String PURPOSE = "agent-model-api-key";

    private final JdbcClient db;
    private final WeixinCredentialCipher cipher;

    AgentModels(JdbcClient db, WeixinCredentialCipher cipher) {
        this.db = db;
        this.cipher = cipher;
    }

    public Optional<View> view(long userId) {
        return db.sql("SELECT provider, model, vision_model, enabled FROM agent_model WHERE user_id = ?").param(userId)
            .query((rs, row) -> new View(Provider.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getBoolean(4)))
            .optional();
    }

    @Transactional
    public void save(long userId, Input input) {
        db.sql("SELECT id FROM app_user WHERE id = ? FOR UPDATE").param(userId).query(Long.class).single();
        var prior = find(userId);
        UUID id = prior.map(Saved::id).orElseGet(UUID::randomUUID);
        byte[] key;
        if (input.apiKey() == null || input.apiKey().isBlank()) {
            key = prior.filter(value -> value.provider() == input.provider()).map(Saved::encrypted)
                .orElseThrow(() -> ApiException.badRequest("请填入此服务商的 API Key。"));
        } else {
            key = cipher.seal(userId, id, PURPOSE, input.apiKey());
        }
        db.sql("""
            MERGE INTO agent_model(user_id, provider, model, vision_model, key_id, key_encrypted, enabled)
            KEY(user_id) VALUES (?, ?, ?, ?, ?, ?, TRUE)
            """).params(userId, input.provider().name(), input.model(), input.visionModel(), id, key).update();
    }

    public void usePlatform(long userId) {
        db.sql("UPDATE agent_model SET enabled = FALSE WHERE user_id = ?").param(userId).update();
    }

    public void clear(long userId) {
        db.sql("DELETE FROM agent_model WHERE user_id = ?").param(userId).update();
    }

    Optional<Credentials> credentials(long userId) {
        return find(userId).filter(Saved::enabled).map(value -> new Credentials(value.provider().url, value.model(),
            value.visionModel() == null || value.visionModel().isBlank() ? value.model() : value.visionModel(),
            cipher.open(userId, value.id(), PURPOSE, value.encrypted())));
    }

    private Optional<Saved> find(long userId) {
        return db.sql("SELECT provider, model, vision_model, key_id, key_encrypted, enabled FROM agent_model WHERE user_id = ?")
            .param(userId).query((rs, row) -> new Saved(Provider.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getBytes(5), rs.getBoolean(6))).optional();
    }
}
