package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.academic.workspace.common.ApiException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WeixinConnectionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void webQrBindsTheAuthenticatedOwnerToTheScannerWithoutAChatMessage() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        CountDownLatch scanned = new CountDownLatch(1);
        server.createContext("/ilink/bot/get_bot_qrcode", exchange -> respond(exchange,
            Map.of("qrcode", "test-qr", "qrcode_img_content", "https://example.test/connect")));
        server.createContext("/ilink/bot/get_qrcode_status", exchange -> {
            try {
                if (!scanned.await(3, TimeUnit.SECONDS)) {
                    respond(exchange, Map.of("status", "wait"));
                } else if (exchange.getRequestURI().getRawQuery().contains("verify_code=1234")) {
                    respond(exchange, Map.of("status", "confirmed", "baseurl", origin.toString(),
                        "bot_token", "test-credential", "ilink_user_id", "scanner-weixin", "ilink_bot_id", "scanner-bot"));
                } else {
                    respond(exchange, Map.of("status", "need_verifycode"));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        server.start();
        var accounts = mock(WeixinAccounts.class);
        var worker = mock(WeixinAgentWorker.class);
        var authorized = new WeixinAccounts.Connection(10, UUID.randomUUID(), "scanner-bot", "scanner-weixin");
        when(accounts.bind(10, "scanner-bot", "scanner-weixin", origin, "test-credential", false)).thenReturn(authorized);
        var connection = new WeixinConnection(new WeixinClient(json, origin), accounts, worker);
        try {
            var scan = connection.begin(10, false);
            await().atMost(Duration.ofSeconds(3)).until(() ->
                connection.status(10, scan.id()).phase() == WeixinConnection.Phase.WAITING);
            assertThat(connection.qr(10, scan.id())).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4e, (byte) 0x47);
            assertThatThrownBy(() -> connection.qr(11, scan.id())).isInstanceOf(ApiException.class);
            scanned.countDown();
            await().until(() -> connection.status(10, scan.id()).phase() == WeixinConnection.Phase.VERIFY);
            connection.verify(10, scan.id(), "1234");
            await().until(() -> connection.status(10, scan.id()).phase() == WeixinConnection.Phase.CONNECTED);
            verify(accounts).bind(10, "scanner-bot", "scanner-weixin", origin, "test-credential", false);
            verify(worker).activate(authorized);
            connection.disconnect(10);
            verify(accounts).disconnect(10);
        } finally {
            connection.stopScans();
            scanned.countDown();
            server.stop(0);
        }
    }

    private void respond(HttpExchange exchange, Map<String, ?> body) throws IOException {
        try (exchange) {
            byte[] bytes = json.writeValueAsBytes(body);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
