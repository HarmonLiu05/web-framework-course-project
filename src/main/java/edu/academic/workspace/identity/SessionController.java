package edu.academic.workspace.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/session")
class SessionController {
    record Registration(
        @NotBlank(message = "请输入用户名。") @Size(max = 64, message = "用户名过长。") String username,
        @NotBlank(message = "请输入密码。") @Size(max = 72, message = "密码过长。") String password
    ) {}
    record TimeZone(@NotBlank(message = "请输入时区。") @Size(max = 80, message = "时区过长。") String zoneId) {}
    record Profile(String username, String zoneId, boolean admin) {}

    private final Accounts accounts;

    SessionController(Accounts accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/csrf")
    CsrfToken csrf(CsrfToken token) {
        return token;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    void register(@Valid @RequestBody Registration registration) {
        accounts.register(registration.username(), registration.password());
    }

    @GetMapping
    Profile profile(@AuthenticationPrincipal AcademicUser user) {
        return new Profile(user.username(), accounts.zone(user.id()).getId(), user.admin());
    }

    @PutMapping("/zone")
    Profile zone(@AuthenticationPrincipal AcademicUser user, @Valid @RequestBody TimeZone zone) {
        accounts.updateZone(user.id(), zone.zoneId());
        return profile(user);
    }
}
