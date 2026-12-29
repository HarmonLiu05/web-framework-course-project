package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import edu.academic.workspace.agent.WorkspaceFiles;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

final class WeixinMedia {
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final String DOWNLOAD = "https://novac2c.cdn.weixin.qq.com/c2c/download?encrypted_query_param=";
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    byte[] download(JsonNode file) throws IOException, InterruptedException {
        long declared = file.path("len").asLong(0);
        if (declared > WorkspaceFiles.MAX_BYTES) {
            throw new IOException("文件超过 12 MB。");
        }
        JsonNode media = file.path("media");
        String key = media.path("aes_key").asText("");
        if (key.isBlank()) {
            throw new IOException("微信没有提供文件下载凭据。");
        }
        return download(media, key, WorkspaceFiles.MAX_BYTES, declared);
    }

    byte[] downloadImage(JsonNode image) throws IOException, InterruptedException {
        JsonNode media = image.path("media");
        if (!media.isObject()) {
            media = image.path("thumb_media");
            return download(media, media.path("aes_key").asText(""), MAX_IMAGE_BYTES, 0);
        }
        String hex = image.path("aeskey").asText("");
        String key = hex.isBlank() ? media.path("aes_key").asText("") : hex;
        return download(media, key, MAX_IMAGE_BYTES, 0);
    }

    private byte[] download(JsonNode media, String key, int maximum, long declared) throws IOException, InterruptedException {
        URI url = downloadUrl(media);
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(25)).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        byte[] encrypted;
        try (var body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("微信文件下载失败（HTTP " + response.statusCode() + "）。");
            }
            encrypted = body.readNBytes(maximum + 17);
        }
        if (encrypted.length > maximum + 16) {
            throw new IOException("微信附件超过大小限制。");
        }
        byte[] data = key.isBlank() ? encrypted : decrypt(encrypted, key);
        if (data.length > maximum || (declared > 0 && data.length != declared)) {
            throw new IOException("内容大小与微信文件记录不符。");
        }
        return data;
    }

    static URI downloadUrl(JsonNode media) throws IOException {
        String fullUrl = media.path("full_url").asText("");
        if (!fullUrl.isBlank()) {
            try {
                URI url = URI.create(fullUrl);
                if (url.getHost() != null && "https".equals(url.getScheme())
                    && url.getHost().toLowerCase(Locale.ROOT).endsWith(".weixin.qq.com")
                    && (url.getPort() == -1 || url.getPort() == 443)
                    && url.getRawUserInfo() == null && url.getRawFragment() == null) {
                    return url;
                }
            } catch (IllegalArgumentException ignored) {
                // Use Tencent's known download endpoint when a download parameter is present.
            }
        }
        String parameter = media.path("encrypt_query_param").asText("");
        if (parameter.isBlank()) {
            throw new IOException("微信没有提供可用的文件下载地址。");
        }
        return URI.create(DOWNLOAD + URLEncoder.encode(parameter, StandardCharsets.UTF_8));
    }

    static byte[] decrypt(byte[] data, String reportedKey) throws IOException {
        try {
            byte[] key = reportedKey.matches("[0-9a-fA-F]{32}") ? HexFormat.of().parseHex(reportedKey)
                : Base64.getDecoder().decode(reportedKey);
            if (key.length == 32) {
                key = HexFormat.of().parseHex(new String(key, StandardCharsets.US_ASCII));
            }
            if (key.length != 16) {
                throw new IOException("微信文件下载凭据格式不正确。");
            }
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("微信文件解码失败。");
        }
    }
}
