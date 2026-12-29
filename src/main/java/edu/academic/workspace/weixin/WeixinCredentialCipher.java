package edu.academic.workspace.weixin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WeixinCredentialCipher {
    private static final int NONCE_SIZE = 12;
    private static final int TAG_BITS = 128;
    private final SecureRandom random = new SecureRandom();
    private final String configuredKey;
    private final Path keyFile;
    private SecretKeySpec key;

    WeixinCredentialCipher(@Value("${academic.weixin.encryption-key}") String configuredKey,
                          @Value("${academic.weixin.state-dir}") String stateDir) {
        this.configuredKey = configuredKey;
        this.keyFile = Path.of(stateDir).resolve("credential.key");
    }

    public byte[] seal(long userId, UUID connection, String purpose, String value) {
        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, userId, connection, purpose, nonce)
                .doFinal(value.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(NONCE_SIZE + encrypted.length).put(nonce).put(encrypted).array();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法保存微信授权。", ex);
        }
    }

    public String open(long userId, UUID connection, String purpose, byte[] sealed) {
        if (sealed.length < NONCE_SIZE + TAG_BITS / 8) {
            throw new IllegalStateException("微信授权记录不完整。");
        }
        byte[] nonce = new byte[NONCE_SIZE];
        ByteBuffer.wrap(sealed).get(nonce);
        try {
            byte[] value = cipher(Cipher.DECRYPT_MODE, userId, connection, purpose, nonce)
                .doFinal(sealed, NONCE_SIZE, sealed.length - NONCE_SIZE);
            return new String(value, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法读取微信授权。", ex);
        }
    }

    private Cipher cipher(int mode, long userId, UUID connection, String purpose, byte[] nonce)
        throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key(), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(ByteBuffer.allocate(24).putLong(userId).putLong(connection.getMostSignificantBits())
            .putLong(connection.getLeastSignificantBits()).array());
        cipher.updateAAD(purpose.getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }

    private synchronized SecretKeySpec key() {
        if (key != null) {
            return key;
        }
        try {
            byte[] material = configuredKey.isBlank() ? loadOrCreate() : Base64.getDecoder().decode(configuredKey.strip());
            if (material.length != 32) {
                throw new IllegalStateException("微信凭据加密密钥须为 32 字节。");
            }
            key = new SecretKeySpec(material, "AES");
            return key;
        } catch (IOException | IllegalArgumentException ex) {
            throw new IllegalStateException("无法加载微信凭据加密密钥。", ex);
        }
    }

    private byte[] loadOrCreate() throws IOException {
        if (Files.exists(keyFile)) {
            return Files.readAllBytes(keyFile);
        }
        Files.createDirectories(keyFile.toAbsolutePath().getParent());
        byte[] material = new byte[32];
        random.nextBytes(material);
        Path temporary = Files.createTempFile(keyFile.toAbsolutePath().getParent(), "credential-", ".tmp");
        try {
            Files.write(temporary, material);
            Files.move(temporary, keyFile, StandardCopyOption.ATOMIC_MOVE);
            return material;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
