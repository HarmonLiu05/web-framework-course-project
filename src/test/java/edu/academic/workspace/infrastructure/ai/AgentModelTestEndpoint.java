package edu.academic.workspace.infrastructure.ai;

import static org.mockito.Mockito.doAnswer;

import java.net.URI;
import java.util.Optional;

public final class AgentModelTestEndpoint {
    private AgentModelTestEndpoint() {}

    public static void route(AgentModels models, long userId, URI endpoint) {
        doAnswer(invocation -> {
            Optional<?> actual = (Optional<?>) invocation.callRealMethod();
            return actual.map(AgentModels.Credentials.class::cast)
                .map(value -> new AgentModels.Credentials(endpoint, value.model(), value.visionModel(), value.key()));
        }).when(models).credentials(userId);
    }
}
