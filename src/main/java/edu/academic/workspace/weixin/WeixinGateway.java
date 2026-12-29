package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;

public final class WeixinGateway {
    static final String TEST_COMMAND = "学业测试";
    static final String TEST_REPLY = "学业工作台已收到消息，微信收发正常。";
    private static final int MAX_QR_ATTEMPTS = 3;
    private static final int QR_WAIT_SECONDS = 240;

    @FunctionalInterface
    interface MessageHandler {
        String reply(Incoming message) throws InterruptedException;
    }

    @FunctionalInterface
    interface CursorStore {
        void save(Session session) throws IOException;
    }

    record Incoming(String sender, UUID eventId, String context, String text, List<JsonNode> files, List<JsonNode> images) {}

    record Session(URI origin, String token, String cursor) {
        Session withCursor(String cursor) {
            return new Session(origin, token, cursor);
        }

    }

    private final ObjectMapper mapper;
    private final WeixinClient client;
    private final Path directory;
    private final BufferedReader input;
    private final PrintStream out;
    private final MessageHandler handler;
    private volatile Session activeSession;
    private final LinkedHashSet<String> processed = new LinkedHashSet<>();
    private Duration pollTimeout = Duration.ofSeconds(45);

    WeixinGateway(ObjectMapper mapper, WeixinClient client, Path directory, BufferedReader input, PrintStream out) {
        this(mapper, client, directory, input, out, message -> TEST_COMMAND.equals(message.text()) ? TEST_REPLY : null);
    }

    WeixinGateway(ObjectMapper mapper, WeixinClient client, Path directory, BufferedReader input, PrintStream out,
                  MessageHandler handler) {
        this.mapper = mapper;
        this.client = client;
        this.directory = directory;
        this.input = input;
        this.out = out;
        this.handler = handler;
    }

    public static int run(String[] args) {
        boolean forceLogin = args.length == 2 && "--login".equals(args[1]);
        boolean loginOnly = args.length == 2 && "--login-only".equals(args[1]);
        if (args.length != 1 && !forceLogin && !loginOnly) {
            System.err.println("用法：java -jar target/academic-workspace-0.1.0-SNAPSHOT.jar weixin [--login | --login-only]");
            return 2;
        }
        ObjectMapper mapper = new ObjectMapper();
        String stateDir = System.getenv("ACADEMIC_WEIXIN_STATE_DIR");
        Path directory = Path.of(stateDir == null ? "data/weixin" : stateDir).toAbsolutePath().normalize();
        WeixinGateway gateway = new WeixinGateway(mapper, new WeixinClient(mapper, WeixinClient.DEFAULT_ORIGIN),
            directory, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out);
        try {
            gateway.start(forceLogin || loginOnly, loginOnly, false);
            return 0;
        } catch (WeixinClient.LoginExpired e) {
            System.err.println(e.getMessage());
            return 1;
        } catch (IOException e) {
            System.err.println("微信通道退出：" + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    void start(boolean forceLogin, boolean loginOnly, boolean requireSavedSession) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        try (FileChannel lockFile = FileChannel.open(directory.resolve("gateway.lock"), StandardOpenOption.CREATE,
                 StandardOpenOption.WRITE);
             FileLock lock = lockFile.tryLock()) {
            if (lock == null) {
                throw new IOException("此项目已有微信通道正在运行。");
            }
            Session session = forceLogin ? null : loadSession();
            if (session == null) {
                if (requireSavedSession) {
                    throw new IOException("缺少微信登录状态，请先运行 weixin --login-only 完成扫码。");
                }
                session = login();
                out.println("微信扫码登录成功。");
            } else {
                out.println("已读取本地微信登录状态。");
            }
            if (loginOnly) {
                return;
            }
            listen(session, this::saveSession);
        }
    }

    void listen(Session session, CursorStore store) throws IOException, InterruptedException {
        try {
            try {
                client.notifyStarted(session);
            } catch (WeixinClient.LoginExpired e) {
                throw e;
            } catch (IOException e) {
                out.println("微信启动通知未确认，继续尝试收消息。");
            }
            out.println("开始等待微信私聊。按 Ctrl+C 停止。");
            processed.clear();
            activeSession = session;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    session = pollOnce(session, store);
                } catch (HttpTimeoutException e) {
                    // An idle long poll can time out even when the session is healthy.
                } catch (WeixinClient.LoginExpired e) {
                    throw e;
                } catch (IOException e) {
                    out.println("微信轮询暂时失败（" + e.getMessage() + "）。3 秒后重试。");
                    Thread.sleep(3000);
                }
            }
        } finally {
            activeSession = null;
        }
    }

    Session activeSession() {
        return activeSession;
    }

    void sendReminder(Session session, String sender, String context, UUID id, String text)
        throws IOException, InterruptedException {
        if (session != activeSession) {
            throw new WeixinClient.LoginExpired();
        }
        client.sendText(session, sender, context, "academic-reminder-" + id, text);
    }

    Session login() throws IOException, InterruptedException {
        Path qrPath = directory.resolve("login-qr.png");
        try {
            for (int attempt = 0; attempt < MAX_QR_ATTEMPTS; attempt++) {
                JsonNode qr = client.requestQr();
                String id = qr.path("qrcode").asText("");
                String content = qr.path("qrcode_img_content").asText("");
                if (id.isBlank() || content.isBlank()) {
                    throw new IOException("微信未返回完整的登录二维码。");
                }
                writeQr(content, qrPath);
                out.println("用微信扫描此二维码并确认登录：" + qrPath);
                Session session = waitForScan(id);
                if (session != null) {
                    saveSession(session);
                    return session;
                }
            }
            throw new IOException("二维码已过期，请重新启动微信通道。");
        } finally {
            Files.deleteIfExists(qrPath);
        }
    }

    private Session waitForScan(String id) throws IOException, InterruptedException {
        URI origin = client.loginOrigin();
        String pin = "";
        long start = System.nanoTime();
        long waitNanos = Duration.ofSeconds(QR_WAIT_SECONDS).toNanos();
        while (System.nanoTime() - start < waitNanos) {
            JsonNode response;
            try {
                response = client.qrStatus(origin, id, pin);
            } catch (IOException e) {
                Thread.sleep(1000);
                continue;
            }
            String status = response.path("status").asText("");
            if (status.contains("need_verifycode")) {
                pin = readPin();
                continue;
            }
            switch (status) {
                case "confirmed":
                    String token = response.path("bot_token").asText("");
                    if (token.isBlank()) {
                        throw new IOException("微信已确认扫码，但未返回机器人登录凭据。");
                    }
                    return new Session(client.apiOrigin(response.path("baseurl").asText(""), origin), token, "");
                case "scaned_but_redirect":
                    origin = client.apiOrigin(response.path("redirect_host").asText(""), origin);
                    break;
                case "scaned":
                    pin = "";
                    break;
                case "verify_code_blocked", "expired":
                    return null;
                case "binded_redirect":
                    throw new IOException("微信未签发新凭据。请使用演示账号重新扫码绑定。");
                default:
                    break;
            }
            Thread.sleep(1000);
        }
        return null;
    }

    private String readPin() throws IOException {
        String pin;
        if (System.console() != null) {
            char[] chars = System.console().readPassword("请输入微信手机端显示的验证码：");
            pin = chars == null ? "" : new String(chars).strip();
            if (chars != null) {
                java.util.Arrays.fill(chars, '\0');
            }
        } else {
            out.println("请输入微信手机端显示的验证码：");
            String line = input.readLine();
            pin = line == null ? "" : line.strip();
        }
        if (!pin.matches("[0-9]+")) {
            throw new IOException("未输入有效的微信数字验证码，请重新扫码。");
        }
        return pin;
    }

    Session pollOnce(Session session) throws IOException, InterruptedException {
        return pollOnce(session, this::saveSession);
    }

    private Session pollOnce(Session session, CursorStore store) throws IOException, InterruptedException {
        JsonNode response = client.updates(session, pollTimeout);
        long serverTimeout = response.path("longpolling_timeout_ms").asLong();
        if (serverTimeout > 0) {
            pollTimeout = Duration.ofMillis(Math.clamp(serverTimeout, 5000L, 60000L) + 5000);
        }
        for (JsonNode message : response.path("msgs")) {
            replyToMessage(session, message);
        }
        String cursor = response.path("get_updates_buf").asText("");
        if (!cursor.isBlank() && !cursor.equals(session.cursor())) {
            session = session.withCursor(cursor);
            store.save(session);
        }
        return session;
    }

    private void replyToMessage(Session session, JsonNode message) throws InterruptedException, WeixinClient.LoginExpired {
        String sender = message.path("from_user_id").asText("");
        if (sender.isBlank() || sender.endsWith("@chatroom") || message.path("message_type").asInt() == 2
            || !message.path("group_id").asText("").isBlank()) {
            return;
        }
        StringBuilder text = new StringBuilder();
        var files = new ArrayList<JsonNode>();
        var images = new ArrayList<JsonNode>();
        for (JsonNode item : message.path("item_list")) {
            if (item.path("type").asInt() == 1) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(item.path("text_item").path("text").asText(""));
            } else if (item.path("type").asInt() == 2 && item.path("image_item").isObject()) {
                images.add(item.path("image_item"));
            } else if (item.path("type").asInt() == 4 && item.path("file_item").isObject()) {
                files.add(item.path("file_item"));
            }
        }
        String context = message.path("context_token").asText("");
        if (text.toString().isBlank() && files.isEmpty() && images.isEmpty()) {
            return;
        }
        String id = message.path("message_id").asText("");
        if (id.isBlank() || "0".equals(id)) {
            id = message.path("seq").asText("") + ":" + message.path("create_time_ms").asText("");
        }
        String key = sender + ":" + (":".equals(id) ? context + ":" + text + ":" + files.hashCode() + ":" + images.hashCode() : id);
        if (!processed.add(key)) {
            return;
        }
        if (processed.size() > 512) {
            processed.removeFirst();
        }
        UUID eventId = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        String reply;
        try {
            reply = handler.reply(new Incoming(sender, eventId, context,
                text.toString().strip(), List.copyOf(files), List.copyOf(images)));
        } catch (RuntimeException ex) {
            out.println("微信消息处理失败（" + ex.getClass().getSimpleName() + "）。");
            reply = "学业工作台暂时无法处理这条消息，请稍后重发。";
        }
        if (reply == null || reply.isBlank() || context.isBlank()) {
            return;
        }
        try {
            client.sendText(session, sender, context, "academic-" + eventId, reply);
            out.println("微信接口已确认发送私聊回复。");
        } catch (WeixinClient.LoginExpired e) {
            throw e;
        } catch (IOException e) {
            out.println("微信发送未确认（" + e.getMessage() + "）。");
        }
    }

    Session loadSession() throws IOException {
        Path saved = directory.resolve("session.json");
        if (Files.notExists(saved)) {
            return null;
        }
        Session session;
        try {
            session = mapper.readValue(saved.toFile(), Session.class);
        } catch (IOException e) {
            throw new IOException("无法读取本地微信登录状态，请用 weixin --login 重新扫码。");
        }
        if (session == null || session.origin() == null || session.token() == null || session.token().isBlank()
            || session.cursor() == null) {
            throw new IOException("本地微信状态不完整，请用 weixin --login 重新扫码。");
        }
        client.apiOrigin(session.origin().toString(), client.loginOrigin());
        return session;
    }

    private void saveSession(Session session) throws IOException {
        Path state = directory.resolve("session.json");
        Path temporary = Files.createTempFile(directory, "session-", ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), session);
            Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeQr(String content, Path path) throws IOException {
        Files.write(path, qrPng(content));
    }

    static byte[] qrPng(String content) throws IOException {
        try {
            var code = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 360, 360);
            BufferedImage image = new BufferedImage(code.getWidth(), code.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
            for (int y = 0; y < code.getHeight(); y++) {
                for (int x = 0; x < code.getWidth(); x++) {
                    image.setRGB(x, y, code.get(x, y) ? 0xff000000 : 0xffffffff);
                }
            }
            var png = new ByteArrayOutputStream();
            ImageIO.write(image, "png", png);
            return png.toByteArray();
        } catch (WriterException e) {
            throw new IOException("无法生成微信二维码图像。");
        }
    }
}
