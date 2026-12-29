package edu.academic.workspace.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.weixin.WeixinAccounts;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:weekly-reminder-test;DB_CLOSE_DELAY=-1",
    "academic.weixin.agent-enabled=false", "academic.weixin.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
@AutoConfigureMockMvc
class RecurringAndPersonalRemindersTest {
    private static final String WEEKLY = "/api/schedule/weekly";
    private static final URI WEIXIN = URI.create("https://ilinkai.weixin.qq.com");

    @Autowired JdbcClient db;
    @Autowired Accounts accounts;
    @Autowired WeixinAccounts weixin;
    @Autowired AcademicAgent agent;
    @Autowired WeixinReminders reminders;
    @Autowired MockMvc mvc;
    @Autowired TestClock clock;
    @Autowired AutowireCapableBeanFactory beans;

    @TestConfiguration
    static class ClockConfiguration {
        @Bean @Primary
        TestClock testClock() {
            return new TestClock();
        }
    }

    static class TestClock extends Clock {
        private Instant current;

        void set(String time) { current = Instant.parse(time); }
        @Override public Instant instant() { return current; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(current, zone); }
    }

    @Test
    void weeklyDraftUsesProvidedDetailsAndSendsOncePerOccurrenceAcrossWorkerRestarts() throws Exception {
        clock.set("2026-12-28T10:00:00Z");
        var owner = bind("weekly_owner");
        var other = bind("weekly_other");
        db.sql("INSERT INTO course(user_id, name, description) VALUES (?, '数据库系统', '')").param(owner.userId()).update();
        assertThat(talk(owner, "我每周二早上九点上数据库上俩小时帮我记录一下，到时候记得提醒我"))
            .contains("数据库", "每周二", "09:00", "120 分钟", "请补充起始日期、结束日期、提前多久提醒")
            .doesNotContain("补充课程");
        assertThat(talk(other, "确认添加每周日程")).contains("没有可确认");
        assertThat(talk(owner, "确认添加每周日程")).contains("请先补充");
        assertThat(talk(owner, "从 2026-12-29 到 2027-01-26，提前半小时提醒我"))
            .contains("120 分钟", "提前 30 分钟", "请回复");
        mvc.perform(get(WEEKLY).with(user(accounts.loadUserByUsername("weekly_owner")))).andExpect(jsonPath("$.length()").value(0));
        UUID confirmation = UUID.randomUUID();
        assertThat(talk(owner, confirmation, "确认添加每周日程")).contains("已添加每周日程");
        assertThat(talk(owner, confirmation, "确认添加每周日程")).contains("已添加每周日程");
        assertThat(talk(owner, "确认添加每周日程")).contains("已经保存");
        var signedIn = user(accounts.loadUserByUsername("weekly_owner"));
        var peer = user(accounts.loadUserByUsername("weekly_other"));
        String range = WEEKLY + "/occurrences?from=2026-12-28&through=2027-01-12";
        mvc.perform(get(range).with(signedIn)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3))
            .andExpect(jsonPath("$[0].startsAt").value("2026-12-29T01:00:00Z"))
            .andExpect(jsonPath("$[0].endsAt").value("2026-12-29T03:00:00Z"))
            .andExpect(jsonPath("$[1].startsAt").value("2027-01-05T01:00:00Z"))
            .andExpect(jsonPath("$[1].courseId").isNumber());
        mvc.perform(get(range).with(peer)).andExpect(jsonPath("$.length()").value(0));
        UUID rule = db.sql("SELECT id FROM weekly_schedule WHERE user_id = ?").param(owner.userId()).query(UUID.class).single();
        mvc.perform(post(WEEKLY + "/" + rule + "/stop").with(peer).with(csrf())).andExpect(status().isNotFound());

        weixin.capture(owner, owner.sender(), "owner-context");
        weixin.capture(other, other.sender(), "peer-context");
        clock.set("2026-12-29T00:29:59Z");
        assertThat(reminders.due(owner)).isEmpty();
        clock.set("2026-12-29T00:30:00Z");
        var concurrentPoll = CompletableFuture.supplyAsync(() -> reminders.due(owner));
        var first = reminders.due(owner).getFirst();
        assertThat(concurrentPoll.join()).containsExactly(first);
        assertThat(reminders.list(owner.userId())).hasSize(1);
        assertThat(first.context()).isEqualTo("owner-context");
        assertThat(reminders.due(other)).isEmpty();
        assertThat(reminders.claim(owner, first)).isTrue();
        assertThat(reminders.claim(owner, first)).isFalse();

        // Recreate the delivery service against the same persisted state after an interrupted send.
        var restarted = beans.createBean(WeixinReminders.class);
        clock.set("2026-12-29T00:33:00Z");
        assertThat(restarted.due(owner)).isEmpty();
        assertThat(restarted.list(owner.userId()).getFirst().state()).isEqualTo(WeixinReminders.State.UNCONFIRMED);
        clock.set("2027-01-05T00:31:00Z");
        var second = restarted.due(owner).getFirst();
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(restarted.due(owner).getFirst().id()).isEqualTo(second.id());
        assertThat(restarted.claim(owner, second)).isTrue();
        restarted.complete(owner, second.id(), WeixinReminders.State.WAITING_CONTEXT);
        weixin.capture(owner, owner.sender(), "refreshed-context");
        var refreshed = restarted.due(owner).getFirst();
        assertThat(refreshed.id()).isEqualTo(second.id());

        mvc.perform(post(WEEKLY + "/" + rule + "/stop").with(signedIn).with(csrf())).andExpect(status().isNoContent());
        assertThat(restarted.claim(owner, refreshed)).isFalse();
        assertThat(restarted.list(owner.userId())).anyMatch(r -> r.id().equals(second.id()) && r.state() == WeixinReminders.State.CANCELLED);
        mvc.perform(get(range).with(signedIn)).andExpect(jsonPath("$.length()").value(1));
        clock.set("2027-01-12T00:35:00Z");
        assertThat(restarted.due(owner)).isEmpty();
        assertThat(restarted.list(owner.userId())).hasSize(2);
    }

    @Test
    void personalRemindersUseTheIncomingClockAndAccountZone() throws Exception {
        clock.set("2026-12-28T17:10:11Z");
        var owner = bind("personal_owner");
        var other = bind("personal_other");
        UUID event = UUID.randomUUID();
        var answer = talk(owner, event, "一分钟后提醒我吃饭");
        assertThat(answer).contains("已设置微信提醒", "吃饭", "2026-12-29 01:11:11 Asia/Shanghai");
        assertThat(talk(owner, event, "一分钟后提醒我吃饭")).isEqualTo(answer);
        assertThat(talk(owner, "明早九点提醒我开会")).contains("2026-12-30 09:00:00 Asia/Shanghai");
        assertThat(talk(owner, "明天九点提醒我吃饭")).contains("请确认是上午还是下午");
        assertThat(talk(owner, "一分钟后提醒我吃饭，或者五分钟后")).contains("提醒时间和事项一起发");
        assertThat(talk(owner, "不要一分钟后提醒我吃饭")).doesNotContain("已设置");
        assertThat(talk(owner, "如果我说一分钟后提醒我吃饭，你会怎么做")).doesNotContain("已设置");
        assertThat(reminders.list(owner.userId())).hasSize(2);
        assertThat(reminders.list(other.userId())).isEmpty();
        var personal = reminders.list(owner.userId()).stream().filter(r -> r.message().equals("吃饭")).findFirst().orElseThrow();
        assertThat(personal.dueAt()).isEqualTo(Instant.parse("2026-12-28T17:11:11Z"));
        weixin.capture(owner, owner.sender(), "owner-personal");
        clock.set("2026-12-28T17:11:11Z");
        assertThat(reminders.due(other)).isEmpty();
        var candidate = reminders.due(owner).getFirst();
        assertThat(candidate.id()).isEqualTo(personal.id());
        assertThat(reminders.claim(other, candidate)).isFalse();
        assertThat(reminders.claim(owner, candidate)).isTrue();
        reminders.complete(owner, candidate.id(), WeixinReminders.State.ACCEPTED);
        assertThat(reminders.due(owner)).isEmpty();
    }

    private WeixinAccounts.Connection bind(String username) {
        db.sql("INSERT INTO app_user(username, password_hash) VALUES (?, 'unused')").param(username).update();
        return weixin.bind(accounts.loadUserByUsername(username).id(), "bot-" + username, username, WEIXIN, "test-token", false);
    }

    private String talk(WeixinAccounts.Connection connection, String message) {
        return talk(connection, UUID.randomUUID(), message);
    }

    private String talk(WeixinAccounts.Connection connection, UUID event, String message) {
        return agent.onText(connection.userId(), connection.id(), connection.sender(), event, message);
    }
}
