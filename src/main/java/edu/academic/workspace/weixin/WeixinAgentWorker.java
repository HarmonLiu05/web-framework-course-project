package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.academic.workspace.agent.AcademicAgent;
import edu.academic.workspace.agent.WeixinReminders;
import edu.academic.workspace.agent.WorkspaceFiles;
import edu.academic.workspace.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "academic.weixin.agent-enabled", havingValue = "true", matchIfMissing = true)
public class WeixinAgentWorker {
    private record Receiver(WeixinAccounts.Connection connection, WeixinGateway gateway, Thread receive, Thread send) {
        void interrupt() {
            receive.interrupt();
            send.interrupt();
        }
    }

    private final ObjectMapper mapper;
    private final WeixinClient client;
    private final AcademicAgent agent;
    private final WorkspaceFiles files;
    private final WeixinReminders reminders;
    private final WeixinAccounts accounts;
    private final WeixinMedia media = new WeixinMedia();
    private final ConcurrentHashMap<Long, Receiver> runners = new ConcurrentHashMap<>();

    WeixinAgentWorker(ObjectMapper mapper, WeixinClient client, AcademicAgent agent, WorkspaceFiles files,
                      WeixinReminders reminders, WeixinAccounts accounts) {
        this.mapper = mapper;
        this.client = client;
        this.agent = agent;
        this.files = files;
        this.reminders = reminders;
        this.accounts = accounts;
    }

    @EventListener(ApplicationReadyEvent.class)
    void restore() {
        for (var connection : accounts.all()) {
            activate(connection);
        }
    }

    synchronized void activate(WeixinAccounts.Connection connection) {
        Receiver previous = runners.get(connection.userId());
        if (previous != null) {
            previous.interrupt();
        }
        var gateway = new WeixinGateway(mapper, client, null, null, System.out,
            message -> onMessage(connection, message));
        Thread receive = Thread.ofVirtual().name("academic-weixin-in").unstarted(() -> {
            try {
                if (previous != null) {
                    previous.receive().join();
                }
                var session = accounts.session(connection);
                if (session.isPresent()) {
                    gateway.listen(session.get(), updated -> accounts.saveCursor(connection, updated.cursor()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException ex) {
                System.err.println("微信账号收发已暂停（" + ex.getClass().getSimpleName() + "）。");
            }
        });
        Thread send = Thread.ofVirtual().name("academic-weixin-reminders").unstarted(() -> runReminders(connection, gateway));
        runners.put(connection.userId(), new Receiver(connection, gateway, receive, send));
        receive.start();
        send.start();
    }

    synchronized void deactivate(long userId) {
        Receiver old = runners.remove(userId);
        if (old != null) {
            old.interrupt();
        }
    }

    public boolean running(long userId) {
        Receiver runner = runners.get(userId);
        return runner != null && runner.gateway().activeSession() != null;
    }

    private boolean current(WeixinAccounts.Connection connection) {
        return accounts.find(connection.userId()).filter(value -> value.id().equals(connection.id())).isPresent();
    }

    private String onMessage(WeixinAccounts.Connection connection, WeixinGateway.Incoming message) throws InterruptedException {
        if (!connection.sender().equals(message.sender()) || !current(connection)) {
            return null;
        }
        accounts.capture(connection, message.sender(), message.context());
        var responses = new ArrayList<String>();
        if (!message.files().isEmpty()) {
            for (int index = 0; index < message.files().size(); index++) {
                var attachment = message.files().get(index);
                UUID fileId = UUID.nameUUIDFromBytes((connection.id() + ":" + message.eventId() + ":file:" + index)
                    .getBytes(StandardCharsets.UTF_8));
                try {
                    byte[] contents = media.download(attachment);
                    if (!current(connection)) {
                        return null;
                    }
                    var stored = files.store(connection.userId(), fileId, attachment.path("file_name").asText(""),
                        contents, WorkspaceFiles.Source.WEIXIN);
                    responses.add("已保存「" + stored.name() + "」。");
                } catch (ApiException | IOException e) {
                    responses.add("文件保存失败。" + (e instanceof ApiException ? e.getMessage() : "请重新发一次文件。"));
                }
            }
            responses.add("发送「文件」查看工作区，或在网页刷新查看。");
        }
        boolean imageReceived = false;
        for (int index = 0; index < Math.min(4, message.images().size()); index++) {
            try {
                UUID imageId = UUID.nameUUIDFromBytes((connection.id() + ":" + message.eventId() + ":image:" + index)
                    .getBytes(StandardCharsets.UTF_8));
                byte[] contents = media.downloadImage(message.images().get(index));
                if (!current(connection)) {
                    return null;
                }
                if (agent.receiveImage(connection.userId(), connection.id(), message.sender(), imageId, contents)) {
                    imageReceived = true;
                }
            } catch (ApiException | IOException e) {
                responses.add("截图保存失败。" + (e instanceof ApiException ? e.getMessage() : "请重新发送一张清晰的截图。"));
            }
        }
        UUID eventId = UUID.nameUUIDFromBytes((connection.botId() + ":" + message.eventId()).getBytes(StandardCharsets.UTF_8));
        if (!message.text().isBlank()) {
            AcademicAgent.FileSender fileSender = message.context().isBlank() ? null : (name, bytes) -> {
                Receiver receiver = runners.get(connection.userId());
                if (receiver == null || !receiver.connection().id().equals(connection.id()) || !current(connection)
                    || Thread.currentThread().isInterrupted()) {
                    throw ApiException.badRequest("当前微信连接已切换，请重新发送请求。");
                }
                var session = receiver.gateway().activeSession();
                if (session == null) throw ApiException.badRequest("微信连接已断开，请重新发送请求。");
                try {
                    client.sendFile(session, message.sender(), message.context(), "academic-file-" + eventId, name, bytes);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw ApiException.badRequest("微信文件发送已中断。");
                } catch (IOException ex) {
                    throw ApiException.badRequest("微信未确认收到附件，请查看聊天窗口后再决定是否重试。");
                }
            };
            String answer = agent.onText(connection.userId(), connection.id(), message.sender(), eventId, message.text(), fileSender);
            if (answer != null) {
                responses.add(answer);
            }
        } else if (imageReceived) {
            String answer = agent.onImageMessage(connection.userId(), connection.id(), connection.sender(), eventId);
            if (answer != null) responses.add(answer);
        }
        if (!current(connection)) {
            return null;
        }
        String reply = String.join("\n", responses);
        if (reply.length() > 1750) {
            int end = Character.isHighSurrogate(reply.charAt(1748)) ? 1748 : 1749;
            return reply.substring(0, end) + "…";
        }
        return reply;
    }

    private void runReminders(WeixinAccounts.Connection connection, WeixinGateway gateway) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Receiver receiver = runners.get(connection.userId());
                if (receiver == null || !receiver.connection().id().equals(connection.id()) || !receiver.receive().isAlive()) {
                    return;
                }
                var session = gateway.activeSession();
                if (session != null) {
                    try {
                        for (var candidate : reminders.due(connection)) {
                            sendReminder(connection, gateway, session, candidate);
                        }
                    } catch (RuntimeException e) {
                        System.err.println("微信提醒处理失败（" + e.getClass().getSimpleName() + "）。");
                    }
                }
                Thread.sleep(2000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sendReminder(WeixinAccounts.Connection connection, WeixinGateway gateway, WeixinGateway.Session session,
                              WeixinReminders.Candidate candidate) throws InterruptedException {
        if (!reminders.claim(connection, candidate)) {
            return;
        }
        var result = WeixinReminders.State.WAITING_CONTEXT;
        if (candidate.context() != null && current(connection)) {
            try {
                gateway.sendReminder(session, connection.sender(), candidate.context(), candidate.id(),
                    "学业提醒\n" + candidate.message());
                result = WeixinReminders.State.ACCEPTED;
            } catch (WeixinClient.ContextUnavailable | WeixinClient.LoginExpired e) {
                // A new inbound message supplies a usable context for this connection.
            } catch (IOException e) {
                result = WeixinReminders.State.UNCONFIRMED;
            }
        }
        reminders.complete(connection, candidate.id(), result);
    }

    @PreDestroy
    synchronized void stop() {
        runners.values().forEach(Receiver::interrupt);
        runners.clear();
    }
}
