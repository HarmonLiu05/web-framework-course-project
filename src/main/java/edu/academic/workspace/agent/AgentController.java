package edu.academic.workspace.agent;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.identity.AcademicUser;
import edu.academic.workspace.infrastructure.ai.AiGateway;
import edu.academic.workspace.infrastructure.ai.AgentModels;
import edu.academic.workspace.weixin.WeixinAgentWorker;
import edu.academic.workspace.weixin.WeixinAccounts;
import edu.academic.workspace.weixin.WeixinConnection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent/weixin")
class AgentController {
    record Consent(boolean enabled) {}
    record Pin(@NotBlank @Pattern(regexp = "[0-9]{1,12}") String code) {}
    record Status(boolean gatewayRunning, boolean bound, boolean modelAvailable, boolean modelConsent,
                  List<AgentWorkspaces.Note> notes, List<AgentWorkspaces.Turn> turns, WeixinConnection.View scan,
                  AgentModels.View model) {}

    private final AgentWorkspaces workspaces;
    private final AiGateway ai;
    private final AgentModels models;
    private final ObjectProvider<WeixinAgentWorker> worker;
    private final ObjectProvider<WeixinConnection> connection;
    private final WeixinAccounts accounts;

    AgentController(AgentWorkspaces workspaces, AiGateway ai, AgentModels models, ObjectProvider<WeixinAgentWorker> worker,
                    ObjectProvider<WeixinConnection> connection, WeixinAccounts accounts) {
        this.workspaces = workspaces;
        this.ai = ai;
        this.models = models;
        this.worker = worker;
        this.connection = connection;
        this.accounts = accounts;
    }

    @GetMapping
    ResponseEntity<Status> status(@AuthenticationPrincipal AcademicUser user) {
        var workspace = workspaces.find(user.id());
        WeixinAgentWorker channel = worker.getIfAvailable();
        WeixinConnection connector = connection.getIfAvailable();
        var status = new Status(channel != null && channel.running(user.id()), workspace.filter(w -> w.accountKey() != null).isPresent(),
            ai.agentAvailable(user.id()), workspace.map(AgentWorkspaces.Workspace::modelConsent).orElse(false),
            workspace.isEmpty() ? List.of() : workspaces.notes(user.id(), 20),
            workspace.map(w -> workspaces.history(w, 20).reversed()).orElseGet(List::of),
            connector == null ? null : connector.current(user.id()), models.view(user.id()).orElse(null));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
    }

    @PutMapping("/model")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveModel(@AuthenticationPrincipal AcademicUser user, @Valid @RequestBody AgentModels.Input input) {
        models.save(user.id(), input);
    }

    @PutMapping("/model/platform")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void usePlatformModel(@AuthenticationPrincipal AcademicUser user) {
        models.usePlatform(user.id());
    }

    @DeleteMapping("/model")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clearModel(@AuthenticationPrincipal AcademicUser user) {
        models.clear(user.id());
    }

    @PostMapping("/connect")
    ResponseEntity<WeixinConnection.View> connect(@AuthenticationPrincipal AcademicUser user, @RequestBody Consent consent) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(connector().begin(user.id(), consent.enabled()));
    }

    @GetMapping("/connect/{id}")
    ResponseEntity<WeixinConnection.View> scan(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(connector().status(user.id(), id));
    }

    @GetMapping("/connect/{id}/qr")
    ResponseEntity<byte[]> qr(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
            .body(connector().qr(user.id(), id));
    }

    @PostMapping("/connect/{id}/pin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pin(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id, @Valid @RequestBody Pin pin) {
        connector().verify(user.id(), id, pin.code());
    }

    @DeleteMapping("/connect/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        connector().cancel(user.id(), id);
    }

    @PutMapping("/consent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void consent(@AuthenticationPrincipal AcademicUser user, @RequestBody Consent consent) {
        workspaces.setConsent(user.id(), consent.enabled());
    }

    @DeleteMapping("/binding")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(@AuthenticationPrincipal AcademicUser user) {
        var connector = connection.getIfAvailable();
        if (connector == null) {
            accounts.disconnect(user.id());
            return;
        }
        connector.disconnect(user.id());
    }

    private WeixinConnection connector() {
        var connector = connection.getIfAvailable();
        if (connector == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "本机微信功能未启用。");
        }
        return connector;
    }
}
