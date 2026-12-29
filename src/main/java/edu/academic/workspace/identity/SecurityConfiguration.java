package edu.academic.workspace.identity;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, Accounts accounts) throws Exception {
        return http
            .headers(headers -> headers.contentSecurityPolicy(policy -> policy.policyDirectives(
                "default-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'")))
            .authorizeHttpRequests(requests -> requests
                .requestMatchers("/", "/index.html", "/app.js", "/styles.css", "/error",
                    "/assets/**", "/vendor/markdown/**", "/api/session/csrf", "/api/session/register", "/api/session/login").permitAll()
                .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated())
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, ex) ->
                    reject(response, 401, "请先登录。"))
                .accessDeniedHandler((request, response, ex) ->
                    reject(response, 403, "请求校验失败，请刷新页面后重试。")))
            .requestCache(cache -> cache.disable())
            .formLogin(login -> login.loginPage("/").loginProcessingUrl("/api/session/login")
                .successHandler((request, response, authentication) -> {
                    if (authentication.getPrincipal() instanceof AcademicUser user) accounts.markLogin(user.id());
                    response.setStatus(204);
                })
                .failureHandler((request, response, ex) -> reject(response, 401, "用户名或密码错误。")))
            .logout(logout -> logout.logoutUrl("/api/session/logout").deleteCookies("JSESSIONID")
                .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
            .build();
    }

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }
}
