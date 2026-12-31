package edu.academic.workspace.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:chat-test;DB_CLOSE_DELAY=-1",
    "academic.weixin.agent-enabled=false", "academic.ai.agent-api-key=test-key"})
@AutoConfigureMockMvc
class ChatTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final BlockingQueue<JsonNode> calls = new LinkedBlockingQueue<>();
    static final Semaphore release = new Semaphore(0);
    static HttpServer server;
    @Autowired MockMvc mvc;
    @Autowired ChatStore store;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;

    @Test
    void recoverAfterRestart() throws Exception {
        var owner = register("chat_restart");
        long user = db.sql("SELECT id FROM app_user WHERE username='chat_restart'").query(Long.class).single();
        var request = new ChatStore.Input(UUID.randomUUID(), null, null, "platform", "restart");
        var start = store.accept(user, request);
        store.begin(start);
        store.snapshot(start, "已保存");
        store.run(null);
        var message = read(owner, "conversations/" + start.conversationId() + "/messages").at("/messages/1");
        assertThat(message.path("status").asText()).isEqualTo("failed");
        assertThat(message.path("content").asText()).isEqualTo("已保存");
        assertThat(finish(send(owner, input("retry").put("conversationId", start.conversationId()), 200, null)))
            .contains("event:done");
    }

    @DynamicPropertySource
    static void model(DynamicPropertyRegistry properties) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var messages = JSON.readTree(exchange.getRequestBody()).path("messages");
                calls.add(messages);
                String prompt = messages.get(messages.size() - 1).path("content").asText();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var out = exchange.getResponseBody();
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"  你好\\n\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (prompt.equals("error")) return;
                if (prompt.equals("wait")) {
                    try { release.tryAcquire(10, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                out.write("""
                    data: {"choices":[{"delta":{"content":"!"},"finish_reason":"length"}],"usage":{"prompt_tokens":2,"completion_tokens":3}}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        properties.add("academic.ai.agent-base-url", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void close() { server.stop(0); }

    MockHttpSession register(String name) throws Exception {
        String password = UUID.randomUUID().toString();
        mvc.perform(post("/api/session/register").with(csrf()).contentType("application/json")
            .content(JSON.writeValueAsBytes(Map.of("username", name, "password", password))))
            .andExpect(status().isCreated());
        return (MockHttpSession) mvc.perform(post("/api/session/login").with(csrf())
            .param("username", name).param("password", password)).andExpect(status().isNoContent())
            .andReturn().getRequest().getSession(false);
    }

    JsonNode read(MockHttpSession user, String path) throws Exception {
        return JSON.readTree(mvc.perform(get("/api/" + path).session(user)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    String create(MockHttpSession user) throws Exception {
        return JSON.readTree(mvc.perform(post("/api/conversations").session(user).with(csrf())
            .contentType("application/json").content("{\"title\":\"  测试  \"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.data.title").value("测试"))
            .andReturn().getResponse().getContentAsByteArray()).at("/data/conversationId").asText();
    }

    @Test
    void ownershipValidationAndPaging() throws Exception {
        mvc.perform(get("/api/models")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        var owner = register("chat_owner");
        var other = register("chat_other");
        mvc.perform(post("/api/conversations").session(owner)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("INVALID_CSRF"));
        assertThat(read(owner, "models").at("/0/default").asBoolean()).isTrue();
        String older = create(owner);
        String newer = create(owner);
        var page = read(owner, "conversations?limit=1");
        assertThat(page.at("/items/0/conversationId").asText()).isEqualTo(newer);
        String path = "conversations?cursor=" + page.get("nextCursor").asText();
        assertThat(read(owner, path).at("/items/0/conversationId").asText()).isEqualTo(older);
        mvc.perform(get("/api/" + path).session(other)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/conversations/" + newer + "/messages").session(other)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/conversations/" + newer).session(other).with(csrf())).andExpect(status().isNotFound());
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete("/api/conversations/" + newer).session(owner).with(csrf())).andExpect(status().isNoContent());
        }
        mvc.perform(get("/api/conversations/" + newer + "/messages").session(owner)).andExpect(status().isNotFound());
        send(owner, input("😀".repeat(10001)), 400, "INVALID_ARGUMENT");
        send(owner, input("hi").put("model", "unlisted"), 400, "MODEL_UNAVAILABLE");
    }

    com.fasterxml.jackson.databind.node.ObjectNode input(String prompt) {
        return JSON.createObjectNode().put("model", "platform").put("content", prompt)
            .put("clientMessageId", UUID.randomUUID().toString());
    }

    MvcResult send(MockHttpSession user, JsonNode body, int code, String error) throws Exception {
        var response = mvc.perform(post("/api/chat/stream").session(user).with(csrf())
            .contentType("application/json").accept("text/event-stream").content(JSON.writeValueAsBytes(body)))
            .andExpect(status().is(code));
        if (error != null) response.andExpect(jsonPath("$.code").value(error));
        else response.andExpect(request().asyncStarted());
        return response.andReturn();
    }

    String finish(MvcResult response) throws Exception {
        response.getAsyncResult(5000);
        return mvc.perform(asyncDispatch(response)).andExpect(status().isOk()).andReturn()
            .getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void streamContextIdempotencyHistoryAndFailure() throws Exception {
        calls.clear();
        var owner = register("chat_live");
        var body = input("first");
        String events = finish(send(owner, body, 200, null));
        assertThat(events).containsSubsequence("event:start", "event:delta", "  你好\\n", "event:done")
            .contains("\"finishReason\":\"length\"", "\"totalTokens\":5");
        var first = JSON.readTree(events.split("data:")[1].split("\n")[0]);
        String id = first.get("conversationId").asText();
        String path = "conversations/" + id + "/messages";
        send(owner, body, 409, "DUPLICATE_REQUEST");
        send(owner, body.put("content", "different"), 409, "IDEMPOTENCY_CONFLICT");
        var next = input("second").put("conversationId", id).put("parentMessageId", first.path("assistantMessageId").asText());
        finish(send(owner, next, 200, null));
        assertThat(calls.remove().size()).isEqualTo(1);
        var context = calls.remove();
        assertThat(context.size()).isEqualTo(3);
        assertThat(context.at("/1/content").asText()).isEqualTo("  你好\n!");
        assertThat(context.at("/2/content").asText()).isEqualTo("second");
        assertThat(calls).isEmpty();
        send(owner, next.put("clientMessageId", UUID.randomUUID().toString()), 409, "STALE_PARENT_MESSAGE");
        var page = read(owner, path + "?limit=2");
        assertThat(page.at("/messages/0/content").asText()).isEqualTo("second");
        assertThat(read(owner, path + "?cursor=" + page.get("nextCursor").asText())
            .at("/messages/0/content").asText()).isEqualTo("first");
        assertThat(finish(send(owner, input("error").put("conversationId", id), 200, null)))
            .contains("event:error", "MODEL_UNAVAILABLE").doesNotContain("event:done");
        var failure = read(owner, path).at("/messages/5");
        assertThat(failure.get("content").asText()).isEqualTo("  你好\n");
        assertThat(failure.get("status").asText()).isEqualTo("failed");
    }

    @Test
    void busyStopDeleteAndPartialSnapshots() throws Exception {
        var owner = register("chat_cancel");
        var other = register("chat_foreign");
        for (boolean remove : new boolean[]{false, true}) {
            String id = create(owner);
            String path = "conversations/" + id + "/messages";
            var body = input("wait").put("conversationId", id);
            var response = send(owner, body, 200, null);
            try {
                send(owner, body, 409, "DUPLICATE_REQUEST");
                send(owner, input("busy").put("conversationId", id), 409, "CONVERSATION_BUSY");
                JsonNode message = read(owner, path).at("/messages/1");
                for (int i = 0; i < 50 && message.path("content").asText().isEmpty(); i++) {
                    Thread.sleep(50);
                    message = read(owner, path).at("/messages/1");
                }
                assertThat(message.path("content").asText()).isEqualTo("  你好\n");
                String stop = "/api/chat/runs/" + message.get("runId").asText() + "/stop";
                mvc.perform(post(stop).session(other).with(csrf())).andExpect(status().isNotFound());
                if (remove) mvc.perform(delete("/api/conversations/" + id).session(owner).with(csrf())).andExpect(status().isNoContent());
                else mvc.perform(post(stop).session(owner).with(csrf())).andExpect(status().isAccepted());
                assertThat(finish(response)).contains("event:done", "cancelled", "stopped");
                if (remove) mvc.perform(get("/api/" + path).session(owner)).andExpect(status().isNotFound());
                else {
                    mvc.perform(post(stop).session(owner).with(csrf())).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("stopped"));
                    assertThat(read(owner, path).at("/messages/1/status").asText()).isEqualTo("stopped");
                }
            } finally {
                release.release();
            }
        }
    }
}
