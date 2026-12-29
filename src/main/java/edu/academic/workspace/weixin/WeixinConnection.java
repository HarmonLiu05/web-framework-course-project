package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import edu.academic.workspace.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "academic.weixin.agent-enabled", havingValue = "true", matchIfMissing = true)
public class WeixinConnection {
    public enum Phase { STARTING, WAITING, SCANNED, VERIFY, CONNECTED, EXPIRED, FAILED }
    public record View(UUID id, Phase phase, String message) {}

    private static final class Scan {
        final UUID id = UUID.randomUUID();
        final long ownerId;
        final boolean consent;
        final ArrayBlockingQueue<String> pins = new ArrayBlockingQueue<>(1);
        volatile View view = new View(id, Phase.STARTING, "正在获取二维码。");
        volatile byte[] qr;
        Thread thread;

        Scan(long ownerId, boolean consent) {
            this.ownerId = ownerId;
            this.consent = consent;
        }

        void status(Phase phase, String message) {
            view = new View(id, phase, message);
        }
    }

    private final WeixinAccounts accounts;
    private final WeixinAgentWorker worker;
    private final WeixinClient client;
    private final Map<Long, Scan> scans = new HashMap<>();

    WeixinConnection(WeixinClient client, WeixinAccounts accounts, WeixinAgentWorker worker) {
        this.accounts = accounts;
        this.worker = worker;
        this.client = client;
    }

    public synchronized View current(long userId) {
        Scan scan = scans.get(userId);
        return scan == null ? null : scan.view;
    }

    public synchronized View begin(long userId, boolean consent) {
        Scan previous = scans.get(userId);
        if (previous != null && previous.thread.isAlive()) {
            return previous.view;
        }
        var scan = new Scan(userId, consent);
        scans.put(userId, scan);
        scan.thread = Thread.ofVirtual().name("weixin-web-scan").start(() -> poll(scan));
        return scan.view;
    }

    public synchronized View status(long userId, UUID id) {
        return requireScan(userId, id).view;
    }

    public synchronized byte[] qr(long userId, UUID id) {
        Scan scan = requireScan(userId, id);
        if (scan.qr == null || scan.view.phase() != Phase.WAITING && scan.view.phase() != Phase.SCANNED) {
            throw ApiException.notFound("二维码当前不可用。");
        }
        return scan.qr;
    }

    public synchronized void verify(long userId, UUID id, String pin) {
        Scan scan = requireScan(userId, id);
        if (scan.view.phase() != Phase.VERIFY || !scan.pins.offer(pin)) {
            throw ApiException.conflict("当前扫码无需输入验证码，或验证码已提交。");
        }
        scan.status(Phase.SCANNED, "正在验证手机上的授权。");
    }

    public synchronized void cancel(long userId, UUID id) {
        requireScan(userId, id);
        stopScan(userId);
    }

    public synchronized void disconnect(long userId) {
        stopScan(userId);
        accounts.disconnect(userId);
        worker.deactivate(userId);
    }

    private void poll(Scan scan) {
        try {
            JsonNode qr = client.requestQr();
            String id = qr.path("qrcode").asText();
            String content = qr.path("qrcode_img_content").asText();
            if (id.isBlank() || content.isBlank()) {
                throw new IOException("二维码响应不完整。");
            }
            scan.qr = WeixinGateway.qrPng(content);
            scan.status(Phase.WAITING, "请用要绑定的微信扫一扫，然后在手机上确认。");
            URI origin = client.loginOrigin();
            String pin = "";
            long expires = System.nanoTime() + Duration.ofMinutes(4).toNanos();
            while (System.nanoTime() < expires) {
                JsonNode response;
                try {
                    response = client.qrStatus(origin, id, pin);
                } catch (IOException e) {
                    Thread.sleep(900);
                    continue;
                }
                String phase = response.path("status").asText();
                if (phase.contains("need_verifycode")) {
                    scan.status(Phase.VERIFY, "请输入手机上显示的数字验证码。");
                    pin = scan.pins.poll(Math.max(0, expires - System.nanoTime()), TimeUnit.NANOSECONDS);
                    if (pin == null) {
                        break;
                    }
                    continue;
                }
                switch (phase) {
                    case "confirmed" -> {
                        complete(scan, response, origin);
                        return;
                    }
                    case "scaned" -> {
                        pin = "";
                        scan.status(Phase.SCANNED, "已扫码，等待手机确认。");
                    }
                    case "scaned_but_redirect" -> {
                        origin = client.apiOrigin(response.path("redirect_host").asText(), origin);
                        scan.status(Phase.SCANNED, "已扫码，等待手机确认。");
                    }
                    case "expired", "verify_code_blocked" -> {
                        scan.status(Phase.EXPIRED, "二维码已失效，请重新扫码。");
                        return;
                    }
                    case "binded_redirect" -> {
                        scan.status(Phase.FAILED, "微信没有签发新授权，请重新连接。");
                        return;
                    }
                    default -> { }
                }
                Thread.sleep(800);
            }
            scan.status(Phase.EXPIRED, "二维码已过期，请重新扫码。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ApiException e) {
            scan.status(Phase.FAILED, e.getMessage());
        } catch (IOException | RuntimeException e) {
            scan.status(Phase.FAILED, "微信未能完成连接，请重新扫码。");
        } finally {
            scan.pins.clear();
            scan.qr = null;
        }
    }

    private synchronized void complete(Scan scan, JsonNode response, URI origin) throws IOException {
        if (scan != scans.get(scan.ownerId)) {
            return;
        }
        String token = response.path("bot_token").asText();
        String botId = response.path("ilink_bot_id").asText();
        String sender = response.path("ilink_user_id").asText();
        if (token.isBlank() || botId.isBlank() || sender.isBlank()) {
            throw new IOException("缺少微信授权凭据或扫码账号。");
        }
        var connection = accounts.bind(scan.ownerId, botId, sender,
            client.apiOrigin(response.path("baseurl").asText(), origin), token, scan.consent);
        worker.activate(connection);
        scan.status(Phase.CONNECTED, "微信机器人已连接到你的账号。");
    }

    private Scan requireScan(long userId, UUID id) {
        Scan scan = scans.get(userId);
        if (scan == null || !scan.id.equals(id)) {
            throw ApiException.notFound("该扫码操作已失效。");
        }
        return scan;
    }

    private void stopScan(long userId) {
        Scan scan = scans.remove(userId);
        if (scan != null) {
            scan.thread.interrupt();
        }
    }

    @PreDestroy
    synchronized void stopScans() {
        scans.values().forEach(scan -> scan.thread.interrupt());
        scans.clear();
    }
}
