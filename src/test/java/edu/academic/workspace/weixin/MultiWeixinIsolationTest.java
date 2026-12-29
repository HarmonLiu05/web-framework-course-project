package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.identity.Accounts;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:multi-weixin;DB_CLOSE_DELAY=-1",
    "academic.weixin.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MultiWeixinIsolationTest {
    private static final String BASE = "/api/agent/weixin";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger QRS = new AtomicInteger();
    private static final Set<Integer> CONFIRMED = ConcurrentHashMap.newKeySet();
    private static final Map<String, ConcurrentLinkedQueue<Map<String, Object>>> INBOUND = Map.of(
        "1", new ConcurrentLinkedQueue<>(), "2", new ConcurrentLinkedQueue<>());
    private static final List<Delivery> OUTBOUND = new CopyOnWriteArrayList<>();
    private static final ExecutorService REQUESTS = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpServer PLATFORM = platform();

    private record Delivery(String account, String sender, String context, String text) {}

    @Autowired MockMvc mvc;
    @Autowired Accounts users;
    @Autowired JdbcClient db;
    @Autowired WeixinAccounts connections;
    @Autowired WeixinCredentialCipher cipher;

    @TestConfiguration
    static class TestPlatform {
        @Bean @Primary
        WeixinClient simulatedWeixin(ObjectMapper mapper) {
            return new WeixinClient(mapper, origin());
        }
    }

    @AfterAll
    static void stopPlatform() {
        PLATFORM.stop(0);
        REQUESTS.shutdownNow();
    }

    @Test
    void twoSimulatedBotsUseOnlyTheirSignedInOwnersDataAndCredentials() throws Exception {
        MockHttpSession alpha = register("website_alpha");
        MockHttpSession bravo = register("website_bravo");
        long alphaId = users.loadUserByUsername("website_alpha").id();
        long bravoId = users.loadUserByUsername("website_bravo").id();
        UUID alphaScan = scan(alpha);
        UUID bravoScan = scan(bravo);
        mvc.perform(get(BASE + "/connect/" + alphaScan + "/qr").session(bravo)).andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/connect/" + bravoScan).session(alpha)).andExpect(status().isNotFound());
        CONFIRMED.addAll(Set.of(1, 2));
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            mvc.perform(get(BASE).session(alpha)).andExpect(jsonPath("$.bound").value(true))
                .andExpect(jsonPath("$.gatewayRunning").value(true));
            mvc.perform(get(BASE).session(bravo)).andExpect(jsonPath("$.bound").value(true))
                .andExpect(jsonPath("$.gatewayRunning").value(true));
        });

        var connectionA = connections.find(alphaId).orElseThrow();
        var connectionB = connections.find(bravoId).orElseThrow();
        assertThat(connectionA.botId()).isEqualTo("bot-1@im.bot");
        assertThat(connectionB.botId()).isEqualTo("bot-2@im.bot");
        assertThatThrownBy(() -> connections.bind(bravoId, connectionA.botId(), connectionA.sender(), origin(), "duplicate", false))
            .isInstanceOf(ApiException.class);
        assertThat(connections.find(bravoId)).contains(connectionB);
        byte[] storedToken = db.sql("SELECT token_encrypted FROM weixin_account WHERE user_id = ?")
            .param(alphaId).query((rs, row) -> rs.getBytes(1)).single();
        assertThat(storedToken).isNotEqualTo("token-1".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> cipher.open(bravoId, connectionA.id(), "bot-token", storedToken))
            .isInstanceOf(IllegalStateException.class);

        deadline(alpha, "ALPHA-only deadline");
        deadline(bravo, "BRAVO-only deadline");
        UUID alphaFile = file(alpha, "ALPHA-only file");
        UUID bravoFile = file(bravo, "BRAVO-only file");
        mvc.perform(get(BASE + "/files/" + alphaFile + "/download").session(bravo)).andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/files/" + bravoFile + "/preview").session(alpha)).andExpect(status().isNotFound());

        incoming("1", "owner-1@im.wechat", "a-context", "event-1", "明天DDL");
        incoming("2", "owner-2@im.wechat", "b-context", "event-1", "明天DDL");
        incoming("1", "owner-2@im.wechat", "foreign-context", "foreign", "明天DDL");
        incoming("1", "owner-1@im.wechat", "a-context", "event-2", "读文件 shared.txt");
        incoming("2", "owner-2@im.wechat", "b-context", "event-2", "读文件 shared.txt");
        incoming("1", "owner-1@im.wechat", "a-context", "personal-1", "一分钟后提醒我ALPHA-only reminder");
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
            assertThat(db.sql("SELECT id FROM agent_reminder WHERE user_id = ? AND message_text = ?")
                .params(alphaId, "ALPHA-only reminder").query(UUID.class).list()).hasSize(1));
        UUID reminderA = db.sql("SELECT id FROM agent_reminder WHERE user_id = ?").param(alphaId).query(UUID.class).single();
        UUID reminderB = reminder(bravo, "BRAVO-only reminder");
        mvc.perform(delete(BASE + "/reminders/" + reminderA).session(bravo).with(csrf())).andExpect(status().isNotFound());
        db.sql("UPDATE agent_reminder SET due_at = ? WHERE id IN (?, ?)")
            .params(OffsetDateTime.now().minusSeconds(1), reminderA, reminderB).update();

        await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> assertThat(OUTBOUND).hasSize(7));
        assertThat(OUTBOUND).allSatisfy(delivery -> {
            String owner = delivery.account().equals("1") ? "ALPHA" : "BRAVO";
            String unrelated = owner.equals("ALPHA") ? "BRAVO" : "ALPHA";
            assertThat(delivery.sender()).isEqualTo("owner-" + delivery.account() + "@im.wechat");
            assertThat(delivery.context()).isEqualTo(owner.equals("ALPHA") ? "a-context" : "b-context");
            assertThat(delivery.text()).contains(owner + "-only").doesNotContain(unrelated + "-only");
        });
        for (String number : List.of("1", "2")) {
            assertThat(OUTBOUND.stream().filter(message -> message.account().equals(number))).hasSize(number.equals("1") ? 4 : 3);
        }
        assertThat(OUTBOUND.stream().filter(delivery -> delivery.text().startsWith("学业提醒")
            && delivery.text().contains("reminder"))).hasSize(2);
        assertThat(tree(mvc.perform(get(BASE).session(alpha)).andReturn()).path("turns").toString())
            .contains("ALPHA-only").doesNotContain("BRAVO-only");
        assertThat(tree(mvc.perform(get(BASE).session(bravo)).andReturn()).path("turns").toString())
            .contains("BRAVO-only").doesNotContain("ALPHA-only");
        byte[] storedContext = db.sql("SELECT context_encrypted FROM weixin_account WHERE user_id = ?")
            .param(bravoId).query((rs, row) -> rs.getBytes(1)).single();
        assertThat(storedContext).isNotEqualTo("b-context".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> cipher.open(alphaId, connectionB.id(), WeixinAccounts.CONTEXT_TOKEN, storedContext))
            .isInstanceOf(IllegalStateException.class);

        mvc.perform(delete(BASE + "/binding").session(alpha).with(csrf())).andExpect(status().isNoContent());
        assertThat(connections.find(alphaId)).isEmpty();
        mvc.perform(get(BASE).session(bravo)).andExpect(jsonPath("$.bound").value(true))
            .andExpect(jsonPath("$.gatewayRunning").value(true));
        mvc.perform(get(BASE + "/files/" + alphaFile + "/preview").session(alpha)).andExpect(status().isOk());
        mvc.perform(delete(BASE + "/binding").session(bravo).with(csrf())).andExpect(status().isNoContent());
    }

    private MockHttpSession register(String name) throws Exception {
        String password = "test-account-password";
        mvc.perform(post("/api/session/register").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("username", name, "password", password))))
            .andExpect(status().isCreated());
        return (MockHttpSession) mvc.perform(post("/api/session/login").with(csrf())
            .param("username", name).param("password", password)).andExpect(status().isNoContent())
            .andReturn().getRequest().getSession(false);
    }

    private UUID scan(MockHttpSession user) throws Exception {
        UUID id = UUID.fromString(tree(mvc.perform(post(BASE + "/connect").with(csrf()).session(user)
            .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
            .andExpect(status().isCreated()).andReturn()).path("id").asText());
        await().untilAsserted(() -> mvc.perform(get(BASE + "/connect/" + id + "/qr").session(user))
            .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_PNG)));
        return id;
    }

    private void deadline(MockHttpSession user, String title) throws Exception {
        String time = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1).atTime(12, 0).toString();
        mvc.perform(post("/api/schedule/items").with(csrf()).session(user).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("title", title, "kind", "ASSIGNMENT", "source", "课堂",
                "dueAt", time, "submissionId", UUID.randomUUID())))).andExpect(status().isCreated());
    }

    private UUID file(MockHttpSession user, String contents) throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(multipart(BASE + "/files").file(new MockMultipartFile("file", "shared.txt", "text/plain",
            contents.getBytes(StandardCharsets.UTF_8))).param("uploadId", id.toString()).with(csrf()).session(user))
            .andExpect(status().isCreated());
        return id;
    }

    private UUID reminder(MockHttpSession user, String text) throws Exception {
        UUID id = UUID.randomUUID();
        String time = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1).atTime(12, 0).toString();
        mvc.perform(post(BASE + "/reminders").with(csrf()).session(user).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("id", id, "message", text, "dueAt", time))))
            .andExpect(status().isCreated());
        return id;
    }

    private static JsonNode tree(MvcResult result) throws IOException {
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private static void incoming(String bot, String sender, String context, String id, String text) {
        INBOUND.get(bot).add(Map.of("from_user_id", sender, "message_id", id, "message_type", 1,
            "context_token", context, "item_list", List.of(Map.of("type", 1, "text_item", Map.of("text", text)))));
    }

    private static HttpServer platform() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(REQUESTS);
            server.createContext("/ilink/bot/", MultiWeixinIsolationTest::handle);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static URI origin() {
        return URI.create("http://127.0.0.1:" + PLATFORM.getAddress().getPort());
    }

    private static void handle(HttpExchange request) throws IOException {
        try (request) {
            String path = request.getRequestURI().getPath();
            if (path.endsWith("get_bot_qrcode")) {
                int id = QRS.incrementAndGet();
                respond(request, Map.of("qrcode", Integer.toString(id), "qrcode_img_content", "https://example.test/qr/" + id));
            } else if (path.endsWith("get_qrcode_status")) {
                int number = Integer.parseInt(request.getRequestURI().getRawQuery().substring("qrcode=".length()));
                if (CONFIRMED.contains(number)) {
                    respond(request, Map.of("status", "confirmed", "baseurl", origin().toString(), "bot_token", "token-" + number,
                        "ilink_bot_id", "bot-" + number + "@im.bot", "ilink_user_id", "owner-" + number + "@im.wechat"));
                } else {
                    respond(request, Map.of("status", "wait"));
                }
            } else {
                String auth = request.getRequestHeaders().getFirst("Authorization");
                if (!Set.of("Bearer token-1", "Bearer token-2").contains(String.valueOf(auth))) {
                    request.sendResponseHeaders(401, -1);
                    return;
                }
                String bot = auth.substring("Bearer token-".length());
                if (path.endsWith("getupdates")) {
                    Map<String, Object> message = INBOUND.get(bot).poll();
                    respond(request, Map.of("ret", 0, "msgs", message == null ? List.of() : List.of(message)));
                } else if (path.endsWith("sendmessage")) {
                    JsonNode message = JSON.readTree(request.getRequestBody()).path("msg");
                    OUTBOUND.add(new Delivery(bot, message.path("to_user_id").asText(), message.path("context_token").asText(),
                        message.path("item_list").path(0).path("text_item").path("text").asText()));
                    respond(request, Map.of("ret", 0));
                } else {
                    respond(request, Map.of("ret", 0));
                }
            }
        }
    }

    private static void respond(HttpExchange request, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(200, bytes.length);
        request.getResponseBody().write(bytes);
    }
}
