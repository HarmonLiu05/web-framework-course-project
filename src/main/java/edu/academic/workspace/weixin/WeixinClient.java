package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

final class WeixinClient {
    static final URI DEFAULT_ORIGIN = URI.create("https://ilinkai.weixin.qq.com");
    private static final Map<String, String> BASE_INFO = Map.of(
        "channel_version", "2.4.8", "bot_agent", "AcademicWorkspace/0.1.0 (Java)");
    private static final String CLIENT_VERSION = Integer.toString(2 << 16 | 4 << 8 | 8);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final ObjectMapper mapper;
    private final URI loginOrigin;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();

    WeixinClient(ObjectMapper mapper, URI loginOrigin) {
        this.mapper = mapper;
        this.loginOrigin = loginOrigin;
    }

    URI loginOrigin() {
        return loginOrigin;
    }

    URI apiOrigin(String hostOrUrl, URI fallback) throws IOException {
        if (hostOrUrl.isBlank()) {
            return fallback;
        }
        try {
            URI origin = URI.create(hostOrUrl.contains("://") ? hostOrUrl : "https://" + hostOrUrl);
            if (origin.equals(loginOrigin)) {
                return origin;
            }
            if (origin.getHost() != null && "https".equals(origin.getScheme())
                && origin.getHost().toLowerCase(Locale.ROOT).endsWith(".weixin.qq.com")
                && (origin.getPort() == -1 || origin.getPort() == 443)
                && origin.getRawUserInfo() == null && origin.getRawQuery() == null
                && origin.getRawFragment() == null && List.of("", "/").contains(origin.getRawPath())) {
                return origin;
            }
        } catch (IllegalArgumentException ignored) {
            // Do not include an upstream URL in the error message.
        }
        throw new IOException("微信返回了无法确认的接口地址。");
    }

    JsonNode requestQr() throws IOException, InterruptedException {
        return post(loginOrigin, "get_bot_qrcode?bot_type=3", "", Map.of("local_token_list", List.of()),
            REQUEST_TIMEOUT);
    }

    JsonNode qrStatus(URI origin, String id, String pin) throws IOException, InterruptedException {
        String endpoint = "get_qrcode_status?qrcode=" + encode(id);
        if (!pin.isBlank()) {
            endpoint += "&verify_code=" + encode(pin);
        }
        return send(request(origin, endpoint, Duration.ofSeconds(40)).GET().build(), "扫码状态");
    }

    JsonNode updates(WeixinGateway.Session session, Duration timeout) throws IOException, InterruptedException {
        return post(session.origin(), "getupdates", session.token(),
            Map.of("get_updates_buf", session.cursor(), "base_info", BASE_INFO), timeout);
    }

    void sendText(WeixinGateway.Session session, String to, String context, String id, String text)
        throws IOException, InterruptedException {
        sendItem(session, to, context, id, Map.of("type", 1, "text_item", Map.of("text", text)));
    }

    void sendFile(WeixinGateway.Session session, String to, String context, String id, String name, byte[] content)
        throws IOException, InterruptedException {
        byte[] key = new byte[16];
        var random = new SecureRandom();
        random.nextBytes(key);
        byte[] uploadKey = new byte[16];
        random.nextBytes(uploadKey);
        var hex = HexFormat.of();
        String fileKey = hex.formatHex(uploadKey);
        byte[] encrypted;
        String digest;
        try {
            var cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            encrypted = cipher.doFinal(content);
            digest = hex.formatHex(MessageDigest.getInstance("MD5").digest(content));
        } catch (GeneralSecurityException ex) {
            throw new IOException("无法准备微信附件。", ex);
        }
        JsonNode plan = post(session.origin(), "getuploadurl", session.token(), Map.of(
            "filekey", fileKey, "media_type", 3, "to_user_id", to, "rawsize", content.length,
            "rawfilemd5", digest, "filesize", encrypted.length, "no_need_thumb", true,
            "aeskey", hex.formatHex(key), "base_info", BASE_INFO), REQUEST_TIMEOUT);
        var upload = HttpRequest.newBuilder(uploadUri(plan, fileKey)).timeout(Duration.ofSeconds(35))
            .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(encrypted)).build();
        var response = http.send(upload, HttpResponse.BodyHandlers.discarding());
        String download = response.headers().firstValue("x-encrypted-param").orElse("");
        if (response.statusCode() != 200 || download.isBlank()) {
            throw new IOException("微信附件上传未获确认。");
        }
        var media = Map.of("encrypt_query_param", download, "encrypt_type", 1,
            "aes_key", Base64.getEncoder().encodeToString(hex.formatHex(key).getBytes(StandardCharsets.US_ASCII)));
        sendItem(session, to, context, id, Map.of("type", 4, "file_item",
            Map.of("media", media, "file_name", name, "len", Integer.toString(content.length))));
    }

    private URI uploadUri(JsonNode plan, String key) throws IOException {
        String full = plan.path("upload_full_url").asText("").strip();
        if (!full.isEmpty()) {
            try {
                URI uri = URI.create(full);
                boolean official = "https".equals(uri.getScheme()) && uri.getHost() != null
                    && uri.getHost().toLowerCase(Locale.ROOT).endsWith(".weixin.qq.com")
                    && (uri.getPort() == -1 || uri.getPort() == 443);
                boolean local = "http".equals(loginOrigin.getScheme()) && "127.0.0.1".equals(loginOrigin.getHost())
                    && "http".equals(uri.getScheme()) && loginOrigin.getAuthority().equals(uri.getAuthority());
                if ((official || local) && uri.getUserInfo() == null && uri.getFragment() == null) return uri;
            } catch (IllegalArgumentException ignored) {
                // A valid upload parameter can still be used at the standard CDN.
            }
        }
        String parameter = plan.path("upload_param").asText("");
        if (parameter.isBlank()) throw new IOException("微信未返回可用的附件上传地址。");
        return URI.create("https://novac2c.cdn.weixin.qq.com/c2c/upload?encrypted_query_param="
            + encode(parameter) + "&filekey=" + encode(key));
    }

    private void sendItem(WeixinGateway.Session session, String to, String context, String id, Map<String, ?> item)
        throws IOException, InterruptedException {
        Map<String, Object> message = Map.of(
            "from_user_id", "", "to_user_id", to, "client_id", id, "message_type", 2, "message_state", 2,
            "context_token", context, "item_list", List.of(item));
        post(session.origin(), "sendmessage", session.token(), Map.of("msg", message, "base_info", BASE_INFO),
            REQUEST_TIMEOUT);
    }

    void notifyStarted(WeixinGateway.Session session) throws IOException, InterruptedException {
        post(session.origin(), "msg/notifystart", session.token(), Map.of("base_info", BASE_INFO), REQUEST_TIMEOUT);
    }

    private JsonNode post(URI origin, String endpoint, String token, Map<String, ?> body, Duration timeout)
        throws IOException, InterruptedException {
        String uin = Long.toString(Integer.toUnsignedLong(ThreadLocalRandom.current().nextInt()));
        HttpRequest.Builder request = request(origin, endpoint, timeout)
            .header("Content-Type", "application/json")
            .header("AuthorizationType", "ilink_bot_token")
            .header("X-WECHAT-UIN", Base64.getEncoder().encodeToString(uin.getBytes(StandardCharsets.US_ASCII)))
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)));
        if (!token.isBlank()) {
            request.header("Authorization", "Bearer " + token);
        }
        return send(request.build(), endpoint.split("\\?", 2)[0]);
    }

    private HttpRequest.Builder request(URI origin, String endpoint, Duration timeout) {
        return HttpRequest.newBuilder(origin.resolve("/ilink/bot/" + endpoint)).timeout(timeout)
            .header("Accept", "application/json")
            .header("iLink-App-Id", "bot").header("iLink-App-ClientVersion", CLIENT_VERSION);
    }

    private JsonNode send(HttpRequest request, String operation) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() == 401 && request.headers().firstValue("Authorization").isPresent()) {
            throw new LoginExpired();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException(operation + " 返回 HTTP " + response.statusCode());
        }
        JsonNode data;
        try {
            data = mapper.readTree(response.body());
        } catch (IOException e) {
            throw new IOException(operation + " 返回了无效的 JSON。");
        }
        if (data == null || !data.isObject()) {
            throw new IOException(operation + " 返回了非 JSON 对象。");
        }
        int ret = data.path("ret").asInt();
        int errcode = data.path("errcode").asInt();
        if (ret == -14 || errcode == -14) {
            throw new LoginExpired();
        }
        if (ret == -2 || errcode == -2) {
            throw new ContextUnavailable();
        }
        if (ret != 0 || errcode != 0) {
            throw new IOException(operation + " 被微信拒绝（ret=" + ret + "，errcode=" + errcode + "）。");
        }
        return data;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static final class LoginExpired extends IOException {
        LoginExpired() {
            super("微信登录已过期，请使用 weixin --login 重新扫码。");
        }
    }

    static final class ContextUnavailable extends IOException {
        ContextUnavailable() {
            super("微信拒绝了当前会话的推送，请等收件人发来新消息。");
        }
    }
}
