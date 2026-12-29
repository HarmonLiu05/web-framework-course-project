package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class WeixinGatewayTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void refreshesQrThenReceivesAndRepliesToPrivateText(@TempDir Path directory) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            AtomicInteger qrNumber = new AtomicInteger();
            List<String> qrQueries = new CopyOnWriteArrayList<>();
            List<String> authHeaders = new CopyOnWriteArrayList<>();
            List<JsonNode> updateRequests = new CopyOnWriteArrayList<>();
            List<JsonNode> replies = new CopyOnWriteArrayList<>();
            server.createContext("/ilink/bot/", exchange -> {
                try (exchange) {
                    switch (exchange.getRequestURI().getPath()) {
                        case "/ilink/bot/get_bot_qrcode" -> {
                            int number = qrNumber.incrementAndGet();
                            respond(exchange, Map.of("qrcode", "qr-" + number,
                                "qrcode_img_content", "https://example.test/scan/" + number));
                        }
                        case "/ilink/bot/get_qrcode_status" -> {
                            qrQueries.add(exchange.getRequestURI().getRawQuery());
                            if (qrQueries.size() == 1) {
                                respond(exchange, Map.of("status", "expired"));
                            } else {
                                respond(exchange, Map.of("status", "confirmed", "bot_token", "test-token",
                                    "baseurl", origin.toString()));
                            }
                        }
                        case "/ilink/bot/getupdates" -> {
                            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
                            updateRequests.add(mapper.readTree(exchange.getRequestBody()));
                            respond(exchange, Map.of("ret", 0, "get_updates_buf", "cursor-1", "msgs", messages()));
                        }
                        case "/ilink/bot/sendmessage" -> {
                            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
                            replies.add(mapper.readTree(exchange.getRequestBody()));
                            respond(exchange, Map.of("ret", 0));
                        }
                        default -> exchange.sendResponseHeaders(404, -1);
                    }
                }
            });
            server.start();

            WeixinGateway gateway = gateway(origin, directory);
            WeixinGateway.Session session = gateway.login();
            assertThat(qrQueries).containsExactly("qrcode=qr-1", "qrcode=qr-2");
            assertThat(session).isEqualTo(gateway(origin, directory).loadSession());
            assertThat(Files.exists(directory.resolve("login-qr.png"))).isFalse();

            session = gateway.pollOnce(session);
            gateway.pollOnce(session);
            assertThat(authHeaders).containsExactly("Bearer test-token", "Bearer test-token", "Bearer test-token");
            assertThat(updateRequests).extracting(body -> body.path("get_updates_buf").asText())
                .containsExactly("", "cursor-1");
            assertThat(gateway(origin, directory).loadSession().cursor()).isEqualTo("cursor-1");
            assertThat(replies).hasSize(1);
            JsonNode reply = replies.getFirst().path("msg");
            assertThat(reply.path("to_user_id").asText()).isEqualTo("sender");
            assertThat(reply.path("context_token").asText()).isEqualTo("test-context");
            assertThat(reply.path("item_list").get(0).path("text_item").path("text").asText())
                .isEqualTo(WeixinGateway.TEST_REPLY);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsWhenWechatRevokesTheSession(@TempDir Path directory) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            server.createContext("/ilink/bot/getupdates", exchange -> {
                try (exchange) {
                    respond(exchange, Map.of("ret", 0, "errcode", -14));
                }
            });
            server.start();
            assertThatThrownBy(() -> gateway(origin, directory)
                .pollOnce(new WeixinGateway.Session(origin, "expired-test-token", "")))
                .isInstanceOf(WeixinClient.LoginExpired.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readsWechatFileReferenceAndDecodesTheProvidedKeyFormats() throws Exception {
        byte[] key = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
        byte[] plain = "test attachment".getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] encrypted = cipher.doFinal(plain);
        String rawKey = Base64.getEncoder().encodeToString(key);
        String hexKey = Base64.getEncoder().encodeToString(HexFormat.of().formatHex(key).getBytes(StandardCharsets.US_ASCII));
        assertThat(WeixinMedia.decrypt(encrypted, rawKey)).isEqualTo(plain);
        assertThat(WeixinMedia.decrypt(encrypted, hexKey)).isEqualTo(plain);
        assertThat(WeixinMedia.decrypt(encrypted, HexFormat.of().formatHex(key))).isEqualTo(plain);
        assertThat(WeixinMedia.downloadUrl(mapper.valueToTree(Map.of("full_url", "https://attacker.example/test",
            "encrypt_query_param", "a+b"))).toString()).isEqualTo("https://novac2c.cdn.weixin.qq.com/c2c/download?encrypted_query_param=a%2Bb");
        assertThatThrownBy(() -> WeixinMedia.downloadUrl(mapper.valueToTree(Map.of("full_url", "https://attacker.example/test"))))
            .isInstanceOf(IOException.class);
    }

    @Test
    void canSendATimedMessageWhileNoInboundMessageIsBeingHandled(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var delivered = new CountDownLatch(1);
        List<JsonNode> messages = new CopyOnWriteArrayList<>();
        server.createContext("/ilink/bot/", exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getPath().endsWith("sendmessage")) {
                    messages.add(mapper.readTree(exchange.getRequestBody()).path("msg"));
                    delivered.countDown();
                }
                respond(exchange, Map.of("ret", 0));
            }
        });
        server.start();
        var session = new WeixinGateway.Session(origin, "test-token", "");
        mapper.writeValue(directory.resolve("session.json").toFile(), session);
        WeixinGateway gateway = gateway(origin, directory);
        Thread polling = Thread.ofVirtual().start(() -> {
            try {
                gateway.start(false, false, true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            await().until(() -> gateway.activeSession() != null);
            UUID id = UUID.randomUUID();
            gateway.sendReminder(gateway.activeSession(), "bound-user", "previous-context", id, "交实验报告");
            assertThat(delivered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(messages).hasSize(1);
            assertThat(messages.getFirst().path("context_token").asText()).isEqualTo("previous-context");
            assertThat(messages.getFirst().path("to_user_id").asText()).isEqualTo("bound-user");
            assertThat(messages.getFirst().path("client_id").asText()).isEqualTo("academic-reminder-" + id);
        } finally {
            polling.interrupt();
            polling.join(2000);
            server.stop(0);
        }
    }

    @Test
    void sendsOriginalBytesAsAWeixinFileAttachment() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var plan = new AtomicReference<JsonNode>();
        var ciphertext = new AtomicReference<byte[]>();
        var cdnAuthorization = new AtomicReference<String>();
        var sent = new AtomicReference<JsonNode>();
        server.createContext("/ilink/bot/getuploadurl", exchange -> {
            try (exchange) {
                plan.set(mapper.readTree(exchange.getRequestBody()));
                respond(exchange, Map.of("ret", 0, "upload_full_url", origin.resolve("/cdn").toString()));
            }
        });
        server.createContext("/cdn", exchange -> {
            try (exchange) {
                cdnAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                ciphertext.set(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("x-encrypted-param", "test-download");
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext("/ilink/bot/sendmessage", exchange -> {
            try (exchange) {
                sent.set(mapper.readTree(exchange.getRequestBody()).path("msg"));
                respond(exchange, Map.of("ret", 0));
            }
        });
        server.start();
        try {
            byte[] original = "the original file".getBytes(StandardCharsets.UTF_8);
            new WeixinClient(mapper, origin).sendFile(new WeixinGateway.Session(origin, "bot-token", ""),
                "bound-owner", "current-context", "attachment-id", "原件.txt", original);
            assertThat(cdnAuthorization.get()).isNull();
            assertThat(plan.get().path("media_type").asInt()).isEqualTo(3);
            assertThat(plan.get().path("filesize").asInt()).isEqualTo(ciphertext.get().length);
            var message = sent.get();
            assertThat(message.path("to_user_id").asText()).isEqualTo("bound-owner");
            assertThat(message.path("context_token").asText()).isEqualTo("current-context");
            var item = message.path("item_list").path(0);
            var file = item.path("file_item");
            assertThat(item.path("type").asInt()).isEqualTo(4);
            assertThat(file.path("file_name").asText()).isEqualTo("原件.txt");
            assertThat(file.path("media").path("encrypt_query_param").asText()).isEqualTo("test-download");
            assertThat(WeixinMedia.decrypt(ciphertext.get(), file.path("media").path("aes_key").asText())).isEqualTo(original);
        } finally {
            server.stop(0);
        }
    }

    private WeixinGateway gateway(URI origin, Path directory) {
        return new WeixinGateway(mapper, new WeixinClient(mapper, origin), directory,
            new BufferedReader(new StringReader("")), new PrintStream(OutputStream.nullOutputStream()));
    }

    private List<Map<String, Object>> messages() {
        List<Map<String, Object>> validItems = List.of(Map.of("type", 1,
            "text_item", Map.of("text", WeixinGateway.TEST_COMMAND)));
        Map<String, Object> valid = Map.of("from_user_id", "sender", "message_type", 1, "message_id", 8,
            "context_token", "test-context", "item_list", validItems);
        List<Map<String, Object>> messages = new ArrayList<>(List.of(valid, valid));
        messages.add(Map.of("from_user_id", "another-sender", "group_id", "test-group", "message_id", 9,
            "context_token", "test-context", "item_list", validItems));
        messages.add(Map.of("from_user_id", "another-sender", "message_type", 2, "message_id", 10,
            "context_token", "test-context", "item_list", validItems));
        return messages;
    }

    private void respond(HttpExchange exchange, Map<String, ?> content) throws IOException {
        byte[] response = mapper.writeValueAsBytes(content);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
    }
}
