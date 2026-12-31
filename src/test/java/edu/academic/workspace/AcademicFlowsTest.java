package edu.academic.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.academic.workspace.agent.AcademicAgent;
import edu.academic.workspace.agent.WeixinReminders;
import edu.academic.workspace.agent.WorkspaceFiles;
import edu.academic.workspace.identity.Accounts;
import edu.academic.workspace.infrastructure.ai.AgentModels;
import edu.academic.workspace.infrastructure.ai.AgentModelTestEndpoint;
import edu.academic.workspace.weixin.WeixinAccounts;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:academic-test;DB_CLOSE_DELAY=-1",
    "academic.weixin.agent-enabled=false", "academic.weixin.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
@AutoConfigureMockMvc
class AcademicFlowsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EMBEDDING_PATH = "/client/v4/accounts/test-account/ai/v1";
    private static final String EMBEDDING_MODEL = "@cf/baai/bge-m3";
    private static final HttpServer MODEL = startModel();
    private static final String PASSWORD = "test-only-password";
    private static final String SHARED_COURSE_QUESTION = "数据库系统课件里，UNDO 是什么？";
    private static final String COURSE_FOLLOW_UP = "那教材还有提到它的作用吗？";
    private static final String NO_COURSE_EVIDENCE = "数据库系统课件里有没有海洋地理？";
    private static final String COURSE_PROVIDER_ERROR = "数据库系统课件向量服务限流测试";
    private static final String LUNCH_REQUEST = "建立日程 周三周四中午12-1点吃午饭";
    private static final String LUNCH_CLARIFICATION = "只加本周这两天，不重复";
    private static final String NATURAL_SCHEDULE_REQUEST = "2030年1月2日14点到15点留给线性代数复习";
    private static final String TIMETABLE_REQUEST = "复刻日程添加好";
    private static final String TIMETABLE_FOLLOW_UP = "你不能自己读图去看吗";
    private static final String TIMETABLE_IMAGE = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jh1sAAAAASUVORK5CYII=";
    private static final ConcurrentLinkedQueue<String> SHARED_COURSE_EVIDENCE = new ConcurrentLinkedQueue<>();
    private static final CountDownLatch LIVE_CHAT_FINISH = new CountDownLatch(1);
    private static final CountDownLatch LIVE_CHAT_STARTED = new CountDownLatch(1);
    private static final CountDownLatch LIVE_CHAT_RESUME = new CountDownLatch(1);

    @Autowired MockMvc mvc;
    @Autowired AcademicAgent agent;
    @Autowired WorkspaceFiles workspaceFiles;
    @Autowired WeixinReminders reminders;
    @Autowired JdbcClient db;
    @Autowired Accounts accounts;
    @Autowired WeixinAccounts weixin;
    @Autowired PasswordEncoder passwordEncoder;
    @MockitoSpyBean AgentModels agentModels;

    @DynamicPropertySource
    static void models(DynamicPropertyRegistry registry) {
        registry.add("academic.ai.base-url", () -> "http://127.0.0.1:" + MODEL.getAddress().getPort() + "/v1");
        registry.add("academic.ai.api-key", () -> "test-key");
        registry.add("academic.ai.agent-api-key", () -> "test-agent-key");
        registry.add("academic.ai.embedding-base-url", () -> embeddingUrl() + "/");
        registry.add("academic.ai.embedding-api-key", () -> "test-embedding-key");
        registry.add("academic.ai.embedding-model", () -> EMBEDDING_MODEL);
        registry.add("academic.admin.username", () -> "admin_owner");
        registry.add("academic.admin.ai-rates", () -> "{\"127.0.0.1/gpt-4o-mini\":{\"currency\":\"USD\",\"input\":2,\"output\":4,\"cachedInput\":1}}");
    }

    @AfterAll
    static void stopModel() {
        MODEL.stop(0);
    }

    @Test
    void onlyCurrentVersionedFrontendAssetsArePubliclyCacheable() throws Exception {
        String html = mvc.perform(get("/"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        mvc.perform(get("/index.html")).andExpect(status().isOk()).andExpect(content().string(html))
            .andExpect(header().string("Cache-Control", "no-store"));

        var frontend = Pattern.compile("src=\"(/assets/[0-9a-f]{64})/app\\.js\"").matcher(html);
        var markdown = Pattern.compile("data-markdown-assets=\"(/assets/[0-9a-f]{64}/vendor/markdown/)\"").matcher(html);
        assertThat(frontend.find()).isTrue();
        assertThat(markdown.find()).isTrue();
        assertThat(html).contains("href=\"" + frontend.group(1) + "/styles.css\"")
            .doesNotContain(".min.js\"");
        for (String path : List.of(frontend.group(1) + "/app.js", frontend.group(1) + "/styles.css",
                markdown.group(1) + "markdown-it-15.2.2.min.js", markdown.group(1) + "katex-0.19.4.min.js",
                markdown.group(1) + "texmath-1.0.0.js")) {
            mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "max-age=31536000, public, immutable"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        }
        mvc.perform(get("/assets/" + "0".repeat(64) + "/app.js")).andExpect(status().isNotFound())
            .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(frontend.group(1) + "/index.html")).andExpect(status().isNotFound())
            .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/app.js")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mvc.perform(get("/api/session/csrf")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mvc.perform(get("/api/courses")).andExpect(status().isUnauthorized())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mvc.perform(get("/api/courses").session(register("cache_owner"))).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    void adminDashboardIsProtectedAndPricesReportedUsage() throws Exception {
        var regular = register("metered_owner");
        mvc.perform(get("/api/admin")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin").session(regular)).andExpect(status().isForbidden());
        mvc.perform(post("/api/session/register").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("username", "admin_owner", "password", PASSWORD))))
            .andExpect(status().isConflict());
        db.sql("INSERT INTO app_user(username,password_hash) VALUES (?,?)")
            .params("admin_owner", passwordEncoder.encode(PASSWORD)).update();
        var admin = login("admin_owner");
        mvc.perform(get("/api/session").session(admin)).andExpect(jsonPath("$.admin").value(true));
        var connection = bindWeixin(regular, "metered-weixin");
        mvc.perform(put("/api/agent/weixin/consent").session(regular).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":true}")).andExpect(status().isNoContent());
        assertThat(talk(connection, UUID.randomUUID(), "测试管理员用量记录")).contains("用量测试完成");
        mvc.perform(get("/api/admin").session(admin).param("userId", Long.toString(connection.userId())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.usage[0].inputTokens").value(1000))
            .andExpect(jsonPath("$.usage[0].outputTokens").value(500))
            .andExpect(jsonPath("$.usage[0].estimatedCost").value(0.00375))
            .andExpect(jsonPath("$.usage[0].source").value("PLATFORM"));
    }

    @Test
    void accountAndChapterStateArePrivateAndSurviveNewSession() throws Exception {
        mvc.perform(get("/api/courses")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/session/register").contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"outside\",\"password\":\"test-only-password\"}"))
            .andExpect(status().isForbidden());

        MockHttpSession owner = register("chapter_owner");
        MockHttpSession other = register("chapter_other");
        long course = course(owner, "数据库系统");
        String chapters = "/api/courses/" + course + "/chapters";
        long chapter = id(mvc.perform(post(chapters).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"日志恢复\",\"position\":1,\"status\":\"NOT_STARTED\"}"))
            .andExpect(status().isCreated()).andReturn());
        String statusUrl = chapters + "/" + chapter + "/status";
        mvc.perform(patch(statusUrl).session(other).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"COMPLETED\"}")).andExpect(status().isNotFound());
        mvc.perform(patch(statusUrl).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"IN_PROGRESS\"}")).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        mvc.perform(patch(statusUrl).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"COMPLETED\"}")).andExpect(jsonPath("$.status").value("COMPLETED"));
        mvc.perform(post("/api/session/logout").session(owner).with(csrf())).andExpect(status().isNoContent());

        mvc.perform(get(chapters).session(login("chapter_owner")))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("COMPLETED"))
            .andExpect(jsonPath("$[0].completionRate").doesNotExist());
        mvc.perform(get(chapters).session(other)).andExpect(status().isNotFound());
    }

    @Test
    void importedNoticesRequireConfirmationAndRepeatedSubmissionDoesNotDuplicate() throws Exception {
        MockHttpSession user = register("schedule_owner");
        long course = course(user, "计算机网络");
        String items = "/api/schedule/items";
        mvc.perform(multipart("/api/schedule/extract").param("text", "请交实验报告，时间待定")
            .session(user).with(csrf())).andExpect(status().isBadRequest());
        mvc.perform(multipart("/api/schedule/extract").param("text", "请交实验报告，时间待定")
            .param("consent", "true").session(user).with(csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.dueAt").isEmpty())
            .andExpect(jsonPath("$.missing").isArray());

        byte[] png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jh1sAAAAASUVORK5CYII=");
        mvc.perform(multipart("/api/schedule/extract").file(new MockMultipartFile("screenshot", "notice.png", "image/png", png))
            .param("consent", "true").session(user).with(csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.startsAt").value("2030-12-30T14:00:00"));
        mvc.perform(get(items).session(user)).andExpect(jsonPath("$.length()").value(0));

        UUID key = UUID.randomUUID();
        String input = """
            {"title":"实验报告","kind":"LAB","source":"雨课堂","courseId":%d,
             "dueAt":"2024-12-30T14:00:00","submissionId":"%s"}
            """.formatted(course, key);
        long item = id(mvc.perform(post(items).session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(input))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.dueAt").value("2024-12-30T06:00:00Z"))
            .andExpect(jsonPath("$.overdue").value(true)).andReturn());
        mvc.perform(post(items).session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(input))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(item));
        mvc.perform(post(items).session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(input.replace(key.toString(), UUID.randomUUID().toString())))
            .andExpect(status().isConflict());
        mvc.perform(patch(items + "/" + item + "/completion").session(user).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"completed\":true}"))
            .andExpect(jsonPath("$.overdue").value(false));
        mvc.perform(delete("/api/courses/" + course).session(user).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get(items).session(user)).andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].courseId").isEmpty());
    }

    @Test
    void courseChatKeepsContextAndCitationsWithinAccountAndCourse() throws Exception {
        var owner = register("course_chat_owner");
        var peer = register("course_chat_peer");
        String base = "/api/courses/" + course(owner, "聊天测试") + "/knowledge";
        String chat = base + "/chat";
        var greeting = chat(owner, chat, "你好", JSON.createObjectNode());
        assertThat(greeting.path("turns").path(0).path("reply").path("answer").asText()).isEqualTo("你好，可以问我课件内容。");
        var file = new MockMultipartFile("file", "事务.pdf", "application/pdf", pdf());
        long document = id(mvc.perform(multipart(base + "/documents").file(file).session(owner).with(csrf()))
            .andExpect(status().isCreated()).andReturn());
        index(owner, base + "/documents/" + document, "READY");
        var first = chat(owner, chat, "课件里的 UNDO 是什么？", greeting);
        var example = chat(owner, chat, "再举个例子", first);
        assertThat(example.path("turns").get(2).path("reply").path("citations").path(0).path("page").asInt()).isEqualTo(1);
        var pages = chat(owner, chat, "哪一页", example);
        assertThat(pages.path("turns").get(3).path("reply").path("citations").path(0).path("documentName").asText())
            .isEqualTo("事务.pdf");
        mvc.perform(get(chat).session(login("course_chat_owner"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.turns.length()").value(4));
        mvc.perform(get(chat).session(peer)).andExpect(status().isNotFound());
        mvc.perform(get("/api/courses/" + course(owner, "另一门课") + "/knowledge/chat").session(owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.turns.length()").value(0));
        mvc.perform(post(chat + "/new").session(owner).with(csrf())).andExpect(status().isOk())
            .andExpect(jsonPath("$.turns.length()").value(0));
        mvc.perform(post(chat).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", "旧对话", "threadId", pages.path("threadId").asText(),
                "lastTurn", pages.path("turns").get(3).path("id").asLong(), "consent", true)))).andExpect(status().isConflict());
        String firstThread = pages.path("threadId").asText();
        mvc.perform(get(chat + "/threads").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value(firstThread)).andExpect(jsonPath("$[0].title").value("你好"));
        mvc.perform(put(chat + "/threads/" + firstThread).session(peer).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(put(chat + "/threads/" + firstThread).session(owner).with(csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.turns.length()").value(4));
    }

    @Test
    void liveCourseChatSendsProgressAndCanCancelBeforeSaving() throws Exception {
        var owner = register("live_course_chat_owner");
        String chat = "/api/courses/" + course(owner, "实时对话") + "/knowledge/chat";
        var first = mvc.perform(post(chat + "/live").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", "你好", "requestId", UUID.randomUUID(), "consent", true))))
            .andExpect(request().asyncStarted()).andReturn();
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(first.getResponse().getContentAsString())
                .contains("event:delta", "你好，").doesNotContain("event:reply"));
        } finally {
            LIVE_CHAT_FINISH.countDown();
        }
        String events = mvc.perform(asyncDispatch(first)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(events).contains("event:progress", "event:delta", "课程助手", "event:reply")
            .doesNotContain("internal reasoning");
        var current = tree(mvc.perform(get(chat).session(owner)).andExpect(status().isOk()).andReturn());
        var requestId = UUID.randomUUID();
        var pending = mvc.perform(post(chat + "/live").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", "等待停止的请求", "requestId", requestId, "consent", true,
                "threadId", current.path("threadId").asText(), "lastTurn", current.path("turns").get(0).path("id").asLong()))))
            .andExpect(request().asyncStarted()).andReturn();
        try {
            assertThat(LIVE_CHAT_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
            mvc.perform(delete(chat + "/live/" + requestId).session(owner).with(csrf())).andExpect(status().isNoContent());
        } finally {
            LIVE_CHAT_RESUME.countDown();
        }
        mvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.not(
            org.hamcrest.Matchers.containsString("event:reply"))));
        mvc.perform(get(chat).session(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.turns.length()").value(1));
    }

    @Test
    void liveCourseChatStreamsGroundedAnswerAndKeepsValidatedCitation() throws Exception {
        var owner = register("live_grounded_owner");
        String base = "/api/courses/" + course(owner, "公式测试") + "/knowledge";
        var file = new MockMultipartFile("file", "公式.md", "text/markdown", "# 算法\nUNDO cancels a transaction.".getBytes(StandardCharsets.UTF_8));
        String document = base + "/documents/" + id(mvc.perform(multipart(base + "/documents").file(file)
            .session(owner).with(csrf())).andExpect(status().isCreated()).andReturn());
        index(owner, document, "READY");
        mvc.perform(get(document + "/markdown").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.text").value("# 算法\nUNDO cancels a transaction."));
        var reply = mvc.perform(post(base + "/chat/live").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", "流式查课件 UNDO", "requestId", UUID.randomUUID(), "consent", true))))
            .andExpect(request().asyncStarted()).andReturn();
        String stream = mvc.perform(asyncDispatch(reply)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(stream).contains("event:reset", "event:delta", "event:reply", "公式.md");
        mvc.perform(get(base + "/chat").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.turns[0].reply.citations[0].number").value(1))
            .andExpect(jsonPath("$.turns[0].reply.citations[0].documentName").value("公式.md"));
    }

    private JsonNode chat(MockHttpSession user, String path, String question, JsonNode current) throws Exception {
        var body = JSON.createObjectNode();
        body.put("question", question);
        body.put("consent", true);
        if (current.path("threadId").isTextual()) body.set("threadId", current.path("threadId"));
        JsonNode turns = current.path("turns");
        body.put("lastTurn", turns.isEmpty() ? 0 : turns.get(turns.size() - 1).path("id").asLong());
        return tree(mvc.perform(post(path).session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(body.toString())).andExpect(status().isOk()).andReturn());
    }

    @Test
    void pdfCitationsStayWithinTheirCourseAndReplacementInvalidatesOldIndex() throws Exception {
        MockHttpSession owner = register("knowledge_owner");
        MockHttpSession other = register("knowledge_other");
        long course = course(owner, "Database");
        long secondCourse = course(owner, "Other course");
        String base = "/api/courses/" + course + "/knowledge";
        byte[] source = pdf();
        MockMultipartFile file = new MockMultipartFile("file", "recovery.pdf", "application/pdf", source);
        long document = id(mvc.perform(multipart(base + "/documents").file(file).session(owner).with(csrf()))
            .andExpect(status().isCreated()).andReturn());
        String doc = base + "/documents/" + document;
        mvc.perform(get(doc + "/download").session(other)).andExpect(status().isNotFound());
        mvc.perform(get(doc + "/download").session(owner)).andExpect(status().isOk()).andExpect(content().bytes(source));
        mvc.perform(multipart(base + "/documents").file(file).session(owner).with(csrf()))
            .andExpect(jsonPath("$.id").value(document));
        mvc.perform(post(doc + "/index").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"consent\":false}")).andExpect(status().isBadRequest());
        index(owner, doc, "READY");
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.sufficient").value(true))
            .andExpect(jsonPath("$.answer").value("platform answer [1]"))
            .andExpect(jsonPath("$.citations[0].documentName").value("recovery.pdf"))
            .andExpect(jsonPath("$.citations[0].page").value(1));
        String modelPath = "/api/agent/weixin/model";
        mvc.perform(put(modelPath).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"provider\":\"PICPI\",\"model\":\"personal-chat\",\"visionModel\":\"personal-vision\",\"apiKey\":\"personal-test-key\"}"))
            .andExpect(status().isNoContent());
        AgentModelTestEndpoint.route(agentModels, accounts.loadUserByUsername("knowledge_owner").id(),
            URI.create("http://127.0.0.1:" + MODEL.getAddress().getPort() + "/personal-v1"));
        mvc.perform(get("/api/ai/knowledge").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.embedding.available").value(true))
            .andExpect(jsonPath("$.answer.provider").value("api.picpi.top"))
            .andExpect(jsonPath("$.answer.model").value("personal-chat"));
        mvc.perform(get("/api/agent/weixin").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.model.visionModel").doesNotExist());
        mvc.perform(get("/api/ai/knowledge").session(other)).andExpect(status().isOk())
            .andExpect(jsonPath("$.answer.model").value("gpt-4o-mini"));
        mvc.perform(post(base + "/ask").session(other).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"question\":\"What is UNDO?\",\"consent\":true}")).andExpect(status().isNotFound());
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.answer").value("personal answer [1]"))
            .andExpect(jsonPath("$.citations[0].page").value(1));
        mvc.perform(put(modelPath + "/platform").session(owner).with(csrf())).andExpect(status().isNoContent());
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.answer").value("platform answer [1]"));
        ask(owner, base, "海洋地理").andExpect(jsonPath("$.sufficient").value(false))
            .andExpect(jsonPath("$.answer").value("通用解答，未引用当前课件。\n\n这是根据通用知识给出的回答。"))
            .andExpect(jsonPath("$.citations.length()").value(0));
        ask(owner, base, "UNDO 无效引用").andExpect(jsonPath("$.citations.length()").value(0))
            .andExpect(jsonPath("$.answer").value("通用解答，未引用当前课件。\n\n这是根据通用知识给出的回答。"));
        ask(owner, "/api/courses/" + secondCourse + "/knowledge", "What is UNDO?")
            .andExpect(jsonPath("$.sufficient").value(false));

        MockMultipartFile replacement = new MockMultipartFile("file", "update.md", "text/markdown",
            "# Recovery\nNew document about logs".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart(HttpMethod.PUT, doc).file(replacement).session(owner).with(csrf()))
            .andExpect(jsonPath("$.state").value("UPLOADED")).andExpect(jsonPath("$.version").value(2));
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.sufficient").value(false));
        index(owner, doc, "READY");
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.citations[0].section").value("Recovery"));
        mvc.perform(delete(doc).session(owner).with(csrf())).andExpect(status().isNoContent());
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.sufficient").value(false));

        MockMultipartFile blank = new MockMultipartFile("file", "blank.txt", "text/plain", "  ".getBytes());
        long failed = id(mvc.perform(multipart(base + "/documents").file(blank).session(owner).with(csrf())).andReturn());
        index(owner, base + "/documents/" + failed, "FAILED");
    }

    @Test
    void cloudflareBatchesAndRebuildsStaleIndexes() throws Exception {
        var owner = register("cloudflare_owner");
        String base = "/api/courses/" + course(owner, "Cloudflare retrieval") + "/knowledge";
        var markdown = new StringBuilder();
        for (int i = 1; i <= 11; i++) {
            markdown.append("## 海洋地理 ").append(i).append("\n无关片段\n");
        }
        markdown.append("## Recovery\nUNDO rolls back uncommitted transactions.\n");
        var file = new MockMultipartFile("file", "cloudflare.md", "text/markdown",
            markdown.toString().getBytes(StandardCharsets.UTF_8));
        long documentId = id(mvc.perform(multipart(base + "/documents").file(file).session(owner).with(csrf()))
            .andExpect(status().isCreated()).andReturn());
        String document = base + "/documents/" + documentId;
        index(owner, document, "READY");
        String profile = embeddingUrl() + "|" + EMBEDDING_MODEL;
        assertThat(db.sql("SELECT embedding_profile FROM course_document WHERE id = ?")
            .param(documentId).query(String.class).single()).isEqualTo(profile);
        assertThat(db.sql("SELECT COUNT(*) FROM document_chunk WHERE document_id = ?")
            .param(documentId).query(Integer.class).single()).isEqualTo(12);
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.citations.length()").value(1))
            .andExpect(jsonPath("$.citations[0].section").value("Recovery"));

        for (String oldProfile : List.of(embeddingUrl() + "|text-embedding-3-small",
            "https://api.openai.com/v1|" + EMBEDDING_MODEL)) {
            db.sql("UPDATE course_document SET embedding_profile = ? WHERE id = ?")
                .params(oldProfile, documentId).update();
            mvc.perform(get(base + "/documents").session(owner)).andExpect(jsonPath("$[0].state").value("STALE"));
            mvc.perform(get(document).session(owner)).andExpect(jsonPath("$.state").value("STALE"));
            ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.sufficient").value(false));
        }
        index(owner, document, "READY");
        ask(owner, base, "What is UNDO?").andExpect(jsonPath("$.citations[0].section").value("Recovery"));
    }

    @Test
    void weixinAgentBindsAnOwnerAndUsesTheSameDeadlinesAndWorkspace() throws Exception {
        String agentPath = "/api/agent/weixin";
        MockHttpSession owner = register("agent_owner");
        MockHttpSession other = register("agent_other");
        mvc.perform(get(agentPath)).andExpect(status().isUnauthorized());
        mvc.perform(post(agentPath + "/connect").session(owner).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":false}")).andExpect(status().isForbidden());
        var connection = bindWeixin(owner, "owner-weixin");

        addDeadline(owner, "DDL owner draft");
        addDeadline(other, "DDL private other");
        assertThat(talk(connection, UUID.randomUUID(), "明天DDL"))
            .contains("DDL owner draft").doesNotContain("DDL private other");
        assertThat(agent.onText(connection.userId(), connection.id(), "other-weixin", UUID.randomUUID(), "明天DDL")).isNull();

        UUID noteId = UUID.randomUUID();
        assertThat(talk(connection, noteId, "记住 优先交作业")).contains("已保存");
        talk(connection, noteId, "记住 优先交作业");
        mvc.perform(get(agentPath).session(login("agent_owner"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.notes.length()").value(1))
            .andExpect(jsonPath("$.notes[0].text").value("优先交作业"))
            .andExpect(jsonPath("$.turns[0].tool").value("list_deadlines"));
        mvc.perform(get(agentPath).session(other)).andExpect(status().isOk())
            .andExpect(jsonPath("$.notes.length()").value(0)).andExpect(jsonPath("$.turns.length()").value(0));

        String naturalQuestion = "我明天要先做哪一项？";
        assertThat(talk(connection, UUID.randomUUID(), naturalQuestion)).doesNotContain("工具结果");
        mvc.perform(put(agentPath + "/consent").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":true}")).andExpect(status().isNoContent());
        assertThat(talk(connection, UUID.randomUUID(), naturalQuestion))
            .contains("工具结果：DDL owner draft", "上下文已加载").doesNotContain("DDL private other");

        talk(connection, UUID.randomUUID(), "新对话");
        mvc.perform(get(agentPath).session(owner)).andExpect(jsonPath("$.turns.length()").value(0))
            .andExpect(jsonPath("$.notes.length()").value(1));
        mvc.perform(delete(agentPath + "/binding").session(owner).with(csrf())).andExpect(status().isNoContent());
        assertThat(talk(connection, UUID.randomUUID(), "明天DDL")).isNull();
    }

    @Test
    void workspaceFilesAreReadableFromBothEntrancesAndRemainPrivate() throws Exception {
        String base = "/api/agent/weixin/files";
        MockHttpSession owner = register("file_workspace_owner");
        MockHttpSession other = register("file_workspace_other");
        var connection = bindWeixin(owner, "weixin-file-owner");
        long userId = connection.userId();
        UUID webFile = UUID.randomUUID();
        byte[] webText = "网页上传的实验要求".getBytes(StandardCharsets.UTF_8);
        mvc.perform(multipart(base).file(new MockMultipartFile("file", "report.txt", "text/plain", webText))
            .param("uploadId", webFile.toString()).session(owner).with(csrf())).andExpect(status().isCreated());
        assertThat(talk(connection, UUID.randomUUID(), "读文件 report.txt")).contains("网页上传的实验要求");

        UUID incoming = UUID.randomUUID();
        byte[] incomingDocument = docx();
        workspaceFiles.store(userId, incoming, "notice.docx", incomingDocument, WorkspaceFiles.Source.WEIXIN);
        workspaceFiles.store(userId, incoming, "notice.docx", incomingDocument, WorkspaceFiles.Source.WEIXIN);
        mvc.perform(get(base).session(owner)).andExpect(jsonPath("$.length()").value(2));
        mvc.perform(get(base + "/" + incoming + "/preview").session(owner))
            .andExpect(jsonPath("$.text").value("微信发送的文件正文"));
        mvc.perform(get(base + "/" + incoming + "/download").session(owner)).andExpect(content().bytes(incomingDocument));
        mvc.perform(get(base + "/" + incoming + "/preview").session(other)).andExpect(status().isNotFound());
        mvc.perform(get(base + "/" + webFile + "/download").session(other)).andExpect(status().isNotFound());
        mvc.perform(put("/api/agent/weixin/consent").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":true}")).andExpect(status().isNoContent());
        assertThat(talk(connection, UUID.randomUUID(), "检查普通对话是否包含文件正文"))
            .isEqualTo("普通对话没有加载文件正文");
        var sentNames = new ArrayList<String>();
        AcademicAgent.FileSender transport = (name, bytes) -> {
            sentNames.add(name);
            assertThat(bytes).isEqualTo(webText);
        };
        UUID sendEvent = UUID.randomUUID();
        assertThat(agent.onText(userId, connection.id(), connection.sender(), sendEvent, "请发回 report.txt", transport))
            .contains("已发回原件");
        agent.onText(userId, connection.id(), connection.sender(), sendEvent, "请发回 report.txt", transport);
        agent.onText(userId, connection.id(), connection.sender(), UUID.randomUUID(), "别发回 report.txt", transport);
        assertThat(sentNames).containsExactly("report.txt");
    }

    @Test
    void personalModelsKeepCredentialsPrivateAndPreserveKeyWhenChangingModel() throws Exception {
        var owner = register("personal_model_owner");
        var other = register("personal_model_other");
        String modelPath = "/api/agent/weixin/model";
        String apiKey = "test-only-agent-secret";
        var saved = Map.of("provider", "PICPI", "model", "gpt-6.1-terra", "apiKey", apiKey);
        mvc.perform(put(modelPath).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(saved))).andExpect(status().isNoContent());
        mvc.perform(put(modelPath + "/platform").session(owner).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get("/api/agent/weixin").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.model.enabled").value(false))
            .andExpect(jsonPath("$.model.model").value("gpt-6.1-terra"))
            .andExpect(jsonPath("$.modelAvailable").value(true));
        mvc.perform(put(modelPath).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"provider\":\"PICPI\",\"model\":\"test-alternate\",\"apiKey\":\"\"}"))
            .andExpect(status().isNoContent());
        var result = mvc.perform(get("/api/agent/weixin").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.model.enabled").value(true))
            .andExpect(jsonPath("$.model.model").value("test-alternate")).andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain(apiKey);
        mvc.perform(get("/api/agent/weixin").session(other)).andExpect(status().isOk())
            .andExpect(jsonPath("$.model").doesNotExist());
        mvc.perform(put(modelPath).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"provider\":\"OPENAI\",\"model\":\"test-alternate\",\"apiKey\":\"\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void naturalLanguageToolsUseOwnedDataAndKeepReferencesAcrossTurns() throws Exception {
        var owner = register("natural_owner");
        var other = register("natural_other");
        var connection = bindWeixin(owner, "natural-weixin-owner");
        var otherConnection = bindWeixin(other, "natural-weixin-other");
        grantAgentConsent(owner);
        grantAgentConsent(other);
        addDeadline(owner, "实验报告甲");
        addDeadline(other, "实验报告乙");

        UUID reminder = UUID.randomUUID();
        assertThat(talk(connection, reminder, "实验报告截止前半小时提醒我"))
            .contains("已设置微信提醒", "实验报告甲", "10:00").doesNotContain("实验报告乙");
        talk(connection, reminder, "实验报告截止前半小时提醒我");
        assertThat(talk(connection, UUID.randomUUID(), "明天最早交什么？"))
            .contains("实验报告甲").doesNotContain("实验报告乙");
        assertThat(talk(connection, UUID.randomUUID(), "提前一小时提醒我"))
            .contains("已设置微信提醒", "实验报告甲", "09:30");
        assertThat(talk(connection, UUID.randomUUID(), "两分钟后叫我交报告")).contains("已设置微信提醒", "交报告");
        mvc.perform(get("/api/agent/weixin/reminders").session(owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mvc.perform(get("/api/agent/weixin/reminders").session(other))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        workspaceFiles.store(connection.userId(), UUID.randomUUID(), "我发的.pdf", pdf(), WorkspaceFiles.Source.WEIXIN);
        workspaceFiles.store(connection.userId(), UUID.randomUUID(), "网页的.pdf", pdf(), WorkspaceFiles.Source.WEB);
        workspaceFiles.store(otherConnection.userId(), UUID.randomUUID(), "其他人的.pdf", pdf(), WorkspaceFiles.Source.WEIXIN);
        assertThat(talk(connection, UUID.randomUUID(), "总结一下我刚发的 PDF"))
            .contains("我发的.pdf", "UNDO rolls back").doesNotContain("其他人的.pdf", "网页的.pdf");
        assertThat(talk(otherConnection, UUID.randomUUID(), "总结一下我刚发的 PDF"))
            .contains("其他人的.pdf").doesNotContain("我发的.pdf");
    }

    @Test
    void weixinAndWebUseTheSameCourseEvidenceAndRespectAccountIsolation() throws Exception {
        var owner = register("shared_knowledge_owner");
        var other = register("shared_knowledge_other");
        var connection = bindWeixin(owner, "shared-knowledge-weixin-owner");
        var otherConnection = bindWeixin(other, "shared-knowledge-weixin-other");
        assertThat(talk(connection, UUID.randomUUID(), SHARED_COURSE_QUESTION)).contains("需要 AI 授权");
        grantAgentConsent(owner);
        grantAgentConsent(other);
        long ownedCourse = course(owner, "数据库系统");
        long otherCourse = course(other, "数据库系统");
        String base = "/api/courses/" + ownedCourse + "/knowledge";
        String otherBase = "/api/courses/" + otherCourse + "/knowledge";
        var pdf = new MockMultipartFile("file", "课程甲.pdf", "application/pdf", pdf());
        var otherNote = new MockMultipartFile("file", "课程乙.md", "text/markdown",
            "# Peer notes\nUNDO example marked for this account only.".getBytes(StandardCharsets.UTF_8));
        long ownerDocument = id(mvc.perform(multipart(base + "/documents").file(pdf).session(owner).with(csrf()))
            .andExpect(status().isCreated()).andReturn());
        long otherDocument = id(mvc.perform(multipart(otherBase + "/documents").file(otherNote).session(other).with(csrf()))
            .andExpect(status().isCreated()).andReturn());

        var noIndex = tree(ask(owner, base, SHARED_COURSE_QUESTION).andExpect(jsonPath("$.sufficient").value(false)).andReturn());
        assertThat(talk(connection, UUID.randomUUID(), SHARED_COURSE_QUESTION)).isEqualTo(noIndex.path("answer").asText());
        index(owner, base + "/documents/" + ownerDocument, "READY");
        index(other, otherBase + "/documents/" + otherDocument, "READY");

        var web = tree(ask(owner, base, SHARED_COURSE_QUESTION).andExpect(jsonPath("$.sufficient").value(true)).andReturn());
        var citation = web.path("citations").get(0);
        assertThat(citation.path("documentId").asLong()).isEqualTo(ownerDocument);
        assertThat(citation.path("text").asText()).contains("UNDO rolls back");
        assertThat(talk(connection, UUID.randomUUID(), SHARED_COURSE_QUESTION))
            .contains(web.path("answer").asText(), "[1] 课程甲.pdf · 第1页").doesNotContain("课程乙.md", "Peer notes");
        assertThat(talk(connection, UUID.randomUUID(), "你刚才调用了什么工具？"))
            .contains("search_course_materials", "成功", "课程甲.pdf · 第1页");
        assertThat(talk(connection, UUID.randomUUID(), "那你怎么知道我的教材的？")).isEqualTo("上次引用课程甲.pdf 第1页");
        assertThat(talk(otherConnection, UUID.randomUUID(), "你刚才调用了什么工具？"))
            .contains("没有工具调用记录").doesNotContain("课程甲.pdf");
        assertThat(SHARED_COURSE_EVIDENCE).hasSize(2);
        var requests = SHARED_COURSE_EVIDENCE.iterator();
        assertThat(requests.next()).isEqualTo(requests.next());
        assertThat(talk(connection, UUID.randomUUID(), COURSE_FOLLOW_UP))
            .contains("[1] 课程甲.pdf · 第1页").doesNotContain("课程乙.md");

        assertThat(talk(otherConnection, UUID.randomUUID(), SHARED_COURSE_QUESTION))
            .contains("[1] 课程乙.md · Peer notes").doesNotContain("课程甲.pdf");
        mvc.perform(post(base + "/ask").session(other).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", SHARED_COURSE_QUESTION, "consent", true))))
            .andExpect(status().isNotFound());
        assertThat(agent.onText(connection.userId(), connection.id(), otherConnection.sender(), UUID.randomUUID(),
            SHARED_COURSE_QUESTION)).isNull();

        var insufficient = tree(ask(owner, base, NO_COURSE_EVIDENCE)
            .andExpect(jsonPath("$.sufficient").value(false)).andExpect(jsonPath("$.citations.length()").value(0)).andReturn());
        assertThat(talk(connection, UUID.randomUUID(), NO_COURSE_EVIDENCE)).isEqualTo(insufficient.path("answer").asText());
        var failed = tree(mvc.perform(post(base + "/ask").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", COURSE_PROVIDER_ERROR, "consent", true))))
            .andExpect(status().isBadGateway()).andReturn());
        assertThat(talk(connection, UUID.randomUUID(), COURSE_PROVIDER_ERROR)).isEqualTo(failed.path("message").asText());
        assertThat(talk(connection, UUID.randomUUID(), "你刚才调用了什么工具？")).contains("search_course_materials", "失败");
        UUID legacyEvent = UUID.randomUUID();
        talk(connection, legacyEvent, SHARED_COURSE_QUESTION);
        db.sql("UPDATE agent_turn SET tool_trace = NULL WHERE user_id = ? AND event_id = ?")
            .params(connection.userId(), legacyEvent).update();
        assertThat(talk(connection, UUID.randomUUID(), "你刚才调用了什么工具？"))
            .contains("旧记录", "课程甲.pdf · 第1页");
        talk(connection, UUID.randomUUID(), "新对话");
        assertThat(talk(connection, UUID.randomUUID(), "你刚才调用了什么工具？")).contains("没有工具调用记录");
    }

    @Test
    void weixinCreatesSeparateSchedulesAfterClarifyingAndDeduplicatesRetries() throws Exception {
        var owner = register("weixin_schedule_owner");
        var other = register("weixin_schedule_other");
        var connection = bindWeixin(owner, "schedule-weixin");
        var otherConnection = bindWeixin(other, "schedule-weixin-other");
        grantAgentConsent(owner);
        grantAgentConsent(other);
        var zone = ZoneId.of("Asia/Tokyo");
        db.sql("UPDATE app_user SET zone_id = ? WHERE id = ?").params(zone.getId(), connection.userId()).update();
        var wednesday = LocalDate.now(zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusDays(2);

        assertThat(talk(connection, UUID.randomUUID(), LUNCH_REQUEST)).contains("本周两天", "每周重复");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(0));
        UUID event = UUID.randomUUID();
        assertThat(talk(connection, event, LUNCH_CLARIFICATION)).isEqualTo("已保存 2 条日程");
        assertThat(talk(connection, event, LUNCH_CLARIFICATION)).isEqualTo("已保存 2 条日程");
        // Simulate creation succeeding before the Agent could record its answer.
        db.sql("DELETE FROM agent_turn WHERE user_id = ? AND event_id = ?").params(connection.userId(), event).update();
        assertThat(talk(connection, event, LUNCH_CLARIFICATION)).isEqualTo("已保存 2 条日程");

        var items = tree(mvc.perform(get("/api/schedule/items").session(owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2)).andReturn());
        for (int index = 0; index < 2; index++) {
            var item = items.get(index);
            var day = wednesday.plusDays(1 - index);
            assertThat(item.path("title").asText()).isEqualTo("吃午饭");
            assertThat(item.path("kind").asText()).isEqualTo("OTHER");
            assertThat(item.path("startsAt").asText()).isEqualTo(day.atTime(12, 0).atZone(zone).toInstant().toString());
            assertThat(item.path("dueAt").asText()).isEqualTo(day.atTime(13, 0).atZone(zone).toInstant().toString());
        }
        assertThat(talk(otherConnection, UUID.randomUUID(), LUNCH_CLARIFICATION)).contains("明确告诉我需要添加");
        mvc.perform(get("/api/schedule/items").session(other)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void weixinUsesTheCalendarToolForRecurringSchedulesAndCanReadWhatTheWebShows() throws Exception {
        var owner = register("weixin_weekly_calendar_owner");
        var other = register("weixin_weekly_calendar_other");
        var connection = bindWeixin(owner, "weekly-calendar-weixin");
        var otherConnection = bindWeixin(other, "weekly-calendar-weixin-other");
        grantAgentConsent(owner);
        grantAgentConsent(other);
        assertThat(talk(connection, UUID.randomUUID(), LUNCH_REQUEST)).contains("每周重复");
        assertThat(talk(otherConnection, UUID.randomUUID(), "每周")).contains("请告诉我具体事项");
        assertThat(talk(otherConnection, UUID.randomUUID(), LUNCH_REQUEST)).contains("每周重复");
        assertThat(talk(otherConnection, UUID.randomUUID(), "取消")).isEqualTo("已取消本次请求。");
        assertThat(talk(otherConnection, UUID.randomUUID(), "每周")).contains("请告诉我具体事项");
        UUID event = UUID.randomUUID();
        assertThat(talk(connection, event, "每周")).isEqualTo("已保存 2 条每周规则");
        db.sql("DELETE FROM agent_turn WHERE user_id = ? AND event_id = ?").params(connection.userId(), event).update();
        assertThat(talk(connection, event, "每周")).isEqualTo("已保存 2 条每周规则");
        mvc.perform(get("/api/schedule/weekly").session(owner))
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[*].day", org.hamcrest.Matchers.containsInAnyOrder("WEDNESDAY", "THURSDAY")))
            .andExpect(jsonPath("$[0].lastDate").isEmpty());
        mvc.perform(get("/api/schedule/weekly").session(other)).andExpect(jsonPath("$.length()").value(0));
        var date = nextWeeklyCalendarTestDate();
        mvc.perform(get("/api/schedule/weekly/occurrences").session(owner)
            .param("from", date.toString()).param("through", date.plusDays(6).toString()))
            .andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].title").value("吃午饭"))
            .andExpect(jsonPath("$[1].title").value("吃午饭"));
        assertThat(talk(connection, UUID.randomUUID(), "查看下周午饭日程")).isEqualTo("查到 2 次午饭");
        assertThat(talk(connection, UUID.randomUUID(), "停止周三午饭重复")).isEqualTo("操作已保存");
        mvc.perform(get("/api/schedule/weekly/occurrences").session(owner)
            .param("from", date.toString()).param("through", date.plusDays(6).toString()))
            .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void weixinModelChoosesScheduleActionsAndResolvesCoursesForTheBoundAccount() throws Exception {
        var owner = register("schedule_course_owner");
        var other = register("schedule_course_other");
        var connection = bindWeixin(owner, "schedule-course-weixin");
        grantAgentConsent(owner);
        assertThat(talk(connection, UUID.randomUUID(), "明天中午做实验")).isEqualTo("知道了。");
        assertThat(talk(connection, UUID.randomUUID(), "不要添加日程 明天中午做实验")).isEqualTo("好的，暂不添加。");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(0));
        course(other, "操作系统");
        String request = "添加日程 操作系统实验2030年1月2日12点";
        assertThat(talk(connection, UUID.randomUUID(), request)).contains("核对要绑定的课程");
        long ownedCourse = course(owner, "操作系统");
        assertThat(talk(connection, UUID.randomUUID(), request)).isEqualTo("已保存 1 条日程");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].courseId").value(ownedCourse)).andExpect(jsonPath("$[0].kind").value("LAB"));
        assertThat(talk(connection, UUID.randomUUID(), "把操作系统实验改到2030年1月2日13点")).isEqualTo("操作已保存");
        assertThat(talk(connection, UUID.randomUUID(), "标记操作系统实验为已完成")).isEqualTo("操作已保存");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$[0].courseId").value(ownedCourse))
            .andExpect(jsonPath("$[0].completed").value(true))
            .andExpect(jsonPath("$[0].dueAt").value("2030-01-02T05:00:00Z"));
        assertThat(talk(connection, UUID.randomUUID(), "删除操作系统实验")).isEqualTo("操作已保存");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(0));
        assertThat(talk(connection, UUID.randomUUID(), NATURAL_SCHEDULE_REQUEST)).isEqualTo("已保存 1 条日程");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].title").value("线性代数复习"))
            .andExpect(jsonPath("$[0].startsAt").value("2030-01-02T06:00:00Z"));
        mvc.perform(get("/api/schedule/items").session(other)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void weixinKeepsMultipleToolOutcomesWithoutReplayingFileText() throws Exception {
        var user = register("tool_trace_owner");
        var connection = bindWeixin(user, "tool-trace-weixin");
        grantAgentConsent(user);
        workspaceFiles.store(connection.userId(), UUID.randomUUID(), "trace.txt",
            "private-body-for-tool-test".getBytes(StandardCharsets.UTF_8), WorkspaceFiles.Source.WEB);
        talk(connection, UUID.randomUUID(), "连续调用两个文件工具");
        assertThat(talk(connection, UUID.randomUUID(), "你刚才调用了什么工具？"))
            .contains("read_workspace_file：成功", "trace.txt", "read_workspace_file：失败")
            .doesNotContain("private-body-for-tool-test");
        assertThat(talk(connection, UUID.randomUUID(), "检查工具摘要是否泄漏文件正文")).isEqualTo("只收到工具摘要");
    }

    @Test
    void screenshotDraftRequiresMissingTimeAndExplicitConfirmation() throws Exception {
        var owner = register("notice_owner");
        var other = register("notice_other");
        var connection = bindWeixin(owner, "draft-owner");
        var otherConnection = bindWeixin(other, "draft-other");
        grantAgentConsent(owner);
        grantAgentConsent(other);
        byte[] screenshot = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=");
        UUID image = UUID.randomUUID();
        assertThat(agent.receiveImage(connection.userId(), connection.id(), otherConnection.sender(), image, screenshot)).isFalse();
        assertThat(agent.receiveImage(connection.userId(), connection.id(), connection.sender(), image, screenshot)).isTrue();
        assertThat(talk(connection, UUID.randomUUID(), "截图里写了什么？")).contains("原图已读取");
        assertThat(talk(otherConnection, UUID.randomUUID(), "截图里写了什么？")).contains("重新发送");
        assertThat(talk(connection, UUID.randomUUID(), "帮我加一下")).contains("学业日程草稿", "报告截图", "补充具体日期和时间");
        assertThat(talk(connection, UUID.randomUUID(), "确认添加")).contains("请先补充");
        assertThat(talk(otherConnection, UUID.randomUUID(), "确认添加")).contains("没有可确认的草稿");
        int accountYear = LocalDate.now(ZoneId.of("Asia/Shanghai")).getYear();
        assertThat(talk(connection, UUID.randomUUID(), "截止时间就在图里，你看不到吗？"))
            .contains("报告截图", accountYear + "-12-30 20:00", "截图原文 12月30日 20:00", "确认添加");
        assertThat(talk(connection, UUID.randomUUID(), "截止时间是2030年1月2日20:00"))
            .contains("2030-01-02 20:00", "确认添加");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        assertThat(talk(connection, UUID.randomUUID(), "确认添加")).contains("已添加到学业日程", "报告截图");
        assertThat(talk(connection, UUID.randomUUID(), "确认添加")).contains("已经确认过");
        mvc.perform(get("/api/schedule/items").session(owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].title").value("报告截图"));
        mvc.perform(get("/api/schedule/items").session(other)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/agent/weixin/files/" + image + "/download").session(other)).andExpect(status().isNotFound());
    }

    @Test
    void mainModelImportsTimetableFromImageAndContinuesOnFollowUp() throws Exception {
        var owner = register("timetable_owner");
        var other = register("timetable_other");
        var connection = bindWeixin(owner, "timetable-weixin-owner");
        var peer = bindWeixin(other, "timetable-weixin-other");
        grantAgentConsent(owner);
        grantAgentConsent(other);

        assertThat(talk(connection, UUID.randomUUID(), TIMETABLE_REQUEST)).isEqualTo("请发课表原图。");
        UUID screenshot = UUID.randomUUID();
        byte[] bytes = Base64.getDecoder().decode(TIMETABLE_IMAGE);
        assertThat(agent.receiveImage(connection.userId(), connection.id(), connection.sender(), screenshot, bytes)).isTrue();
        assertThat(agent.onImageMessage(connection.userId(), connection.id(), connection.sender(), UUID.randomUUID()))
            .contains("已保存 2 条", "灰色卡片", "+1");
        assertThat(talk(connection, UUID.randomUUID(), TIMETABLE_FOLLOW_UP))
            .contains("同一张原图", "此前的导入要求");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].title").value("元旦安排"))
            .andExpect(jsonPath("$[0].startsAt").value("2027-01-01T06:00:00Z"))
            .andExpect(jsonPath("$[0].dueAt").value("2027-01-01T07:00:00Z"))
            .andExpect(jsonPath("$[1].startsAt").value("2026-12-29T02:00:00Z"));
        assertThat(talk(peer, UUID.randomUUID(), TIMETABLE_FOLLOW_UP)).contains("重新发送");
        mvc.perform(get("/api/schedule/items").session(other)).andExpect(jsonPath("$.length()").value(0));
        talk(connection, UUID.randomUUID(), "新对话");
        assertThat(talk(connection, UUID.randomUUID(), TIMETABLE_FOLLOW_UP)).contains("重新发送");
        mvc.perform(get("/api/schedule/items").session(owner)).andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void reminderResumesOnNewWeixinContextAndIsNotDispatchedTwice() throws Exception {
        String base = "/api/agent/weixin/reminders";
        MockHttpSession owner = register("reminder_owner");
        MockHttpSession other = register("reminder_other");
        String sender = "weixin-reminder-owner";
        var account = bindWeixin(owner, sender);
        UUID id = UUID.randomUUID();
        String localTime = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusMinutes(10).toString();
        var input = Map.of("id", id, "message", "交实验报告", "dueAt", localTime);
        mvc.perform(post(base).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(input))).andExpect(status().isCreated())
            .andExpect(jsonPath("$.state").value("PENDING"));
        mvc.perform(delete(base + "/" + id).session(other).with(csrf())).andExpect(status().isNotFound());
        assertThat(reminders.due(account)).isEmpty();

        db.sql("UPDATE agent_reminder SET due_at = ? WHERE id = ?").params(OffsetDateTime.now().minusMinutes(1), id).update();
        var withoutContext = reminders.due(account).getFirst();
        assertThat(withoutContext.context()).isNull();
        assertThat(reminders.claim(account, withoutContext)).isTrue();
        assertThat(reminders.claim(account, withoutContext)).isFalse();
        reminders.complete(account, id, WeixinReminders.State.WAITING_CONTEXT);
        assertThat(reminders.due(account)).isEmpty();

        weixin.capture(account, sender, "test-old-context");
        var firstAttempt = reminders.due(account).getFirst();
        assertThat(firstAttempt.context()).isEqualTo("test-old-context");
        assertThat(reminders.claim(account, firstAttempt)).isTrue();
        reminders.complete(account, id, WeixinReminders.State.WAITING_CONTEXT);
        assertThat(reminders.due(account)).isEmpty();
        weixin.capture(account, sender, "test-new-context");
        var retry = reminders.due(account).getFirst();
        assertThat(retry.context()).isEqualTo("test-new-context");
        assertThat(retry.sender()).isEqualTo(sender);
        assertThat(reminders.claim(account, retry)).isTrue();
        reminders.complete(account, id, WeixinReminders.State.ACCEPTED);
        assertThat(reminders.due(account)).isEmpty();
        mvc.perform(get(base).session(owner)).andExpect(jsonPath("$[0].state").value("ACCEPTED"))
            .andExpect(jsonPath("$[0].context").doesNotExist());
    }

    private WeixinAccounts.Connection bindWeixin(MockHttpSession session, String sender) throws Exception {
        String username = tree(mvc.perform(get("/api/session").session(session)).andExpect(status().isOk())
            .andReturn()).path("username").asText();
        long userId = accounts.loadUserByUsername(username).id();
        return weixin.bind(userId, "bot-" + sender, sender, URI.create("https://ilinkai.weixin.qq.com"), "test-token", false);
    }

    private void grantAgentConsent(MockHttpSession session) throws Exception {
        mvc.perform(put("/api/agent/weixin/consent").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":true}")).andExpect(status().isNoContent());
    }

    private String talk(WeixinAccounts.Connection connection, UUID id, String text) {
        return agent.onText(connection.userId(), connection.id(), connection.sender(), id, text);
    }

    private void addDeadline(MockHttpSession user, String title) throws Exception {
        String dueAt = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1).atTime(10, 30).toString();
        mvc.perform(post("/api/schedule/items").session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("title", title, "kind", "ASSIGNMENT", "source", "课堂",
                "dueAt", dueAt, "submissionId", UUID.randomUUID())))).andExpect(status().isCreated());
    }

    private void index(MockHttpSession owner, String doc, String expected) throws Exception {
        mvc.perform(post(doc + "/index").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"consent\":true}")).andExpect(status().isAccepted());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            MvcResult result = mvc.perform(get(doc).session(owner)).andExpect(status().isOk()).andReturn();
            assertThat(tree(result).path("state").asText()).withFailMessage(result.getResponse().getContentAsString())
                .isEqualTo(expected);
        });
    }

    private org.springframework.test.web.servlet.ResultActions ask(MockHttpSession user, String base, String question)
        throws Exception {
        return mvc.perform(post(base + "/ask").session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("question", question, "consent", true))))
            .andExpect(status().isOk());
    }

    private MockHttpSession register(String username) throws Exception {
        mvc.perform(post("/api/session/register").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("username", username, "password", PASSWORD))))
            .andExpect(status().isCreated());
        return login(username);
    }

    private MockHttpSession login(String username) throws Exception {
        var challenge = mvc.perform(get("/api/session/csrf")).andExpect(status().isOk()).andReturn();
        JsonNode token = tree(challenge);
        var session = (MockHttpSession) challenge.getRequest().getSession(false);
        var signedIn = mvc.perform(post("/api/session/login").session(session)
            .header(token.path("headerName").asText(), token.path("token").asText())
            .param("username", username).param("password", PASSWORD))
            .andExpect(status().isNoContent()).andReturn();
        return (MockHttpSession) signedIn.getRequest().getSession(false);
    }

    private long course(MockHttpSession user, String name) throws Exception {
        return id(mvc.perform(post("/api/courses").session(user).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(Map.of("name", name))))
            .andExpect(status().isCreated()).andReturn());
    }

    private static long id(MvcResult result) throws Exception {
        return tree(result).path("id").asLong();
    }

    private static JsonNode tree(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private static byte[] pdf() throws IOException {
        try (var pdf = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
                content.newLineAtOffset(50, 680);
                content.showText("UNDO rolls back the effects of uncommitted transactions.");
                content.endText();
            }
            pdf.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] docx() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>微信发送的文件正文</w:t></w:r></w:p></w:body>
                </w:document>
                """.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static HttpServer startModel() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(EMBEDDING_PATH + "/embeddings", AcademicFlowsTest::embed);
            server.createContext("/v1/chat/completions", AcademicFlowsTest::chat);
            server.createContext("/personal-v1/chat/completions", AcademicFlowsTest::chat);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String embeddingUrl() {
        return "http://127.0.0.1:" + MODEL.getAddress().getPort() + EMBEDDING_PATH;
    }

    private static void embed(HttpExchange exchange) throws IOException {
        if (!"Bearer test-embedding-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            try (exchange) {
                exchange.sendResponseHeaders(401, -1);
            }
            return;
        }
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        JsonNode input = request.path("input");
        if (COURSE_PROVIDER_ERROR.equals(input.path(0).asText())) {
            try (exchange) {
                exchange.sendResponseHeaders(429, -1);
            }
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod()) || !EMBEDDING_MODEL.equals(request.path("model").asText())
            || !input.isArray() || input.isEmpty() || input.size() > 10) {
            try (exchange) {
                exchange.sendResponseHeaders(400, -1);
            }
            return;
        }
        var data = new ArrayList<>();
        for (int i = input.size() - 1; i >= 0; i--) {
            data.add(Map.of("index", i, "embedding", input.get(i).asText().contains("海洋地理")
                ? List.of(0, 1) : List.of(1, 0)));
        }
        send(exchange, Map.of("data", data));
    }

    private static void chat(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        if (request.path("tools").isArray()) {
            if (!"Bearer test-agent-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                try (exchange) {
                    exchange.sendResponseHeaders(401, -1);
                }
                return;
            }
            JsonNode messages = request.path("messages");
            String latest = messageText(messages.get(messages.size() - 1));
            if (request.path("tools").toString().contains("search_course_knowledge")) {
                switch (latest) {
                    case "你好" -> {
                        if (request.path("stream").asBoolean()) {
                            streamChat(exchange, List.of(Map.of("reasoning_content", "internal reasoning", "content", "你好，"),
                                Map.of("content", "我是课程助手。")), LIVE_CHAT_FINISH);
                        } else {
                            answer(exchange, "你好，可以问我课件内容。");
                        }
                    }
                    case "流式查课件 UNDO" -> streamChat(exchange, List.of(
                        toolDelta("live-grounded", "search_course_knowledge", "{\"query\":"),
                        toolDelta(null, null, "\"流式课件依据 UNDO\"}")));
                    case "等待停止的请求" -> {
                        LIVE_CHAT_STARTED.countDown();
                        try {
                            LIVE_CHAT_RESUME.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                        }
                        answer(exchange, "已被停止的回复");
                    }
                    case "哪一页" -> callTool(exchange, "show_previous_sources", Map.of());
                    case "再举个例子" -> {
                        if (messages.toString().contains("课件里的 UNDO 是什么？")) {
                            callTool(exchange, "search_course_knowledge", Map.of("query", "请举一个 UNDO 的例子"));
                        } else {
                            answer(exchange, "缺少上一轮上下文");
                        }
                    }
                    default -> callTool(exchange, "search_course_knowledge", Map.of("query", latest));
                }
                return;
            }
            if (latest.equals("测试管理员用量记录")) {
                send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("content", "用量测试完成"))),
                    "usage", Map.of("prompt_tokens", 1000, "completion_tokens", 500,
                        "prompt_tokens_details", Map.of("cached_tokens", 250))));
                return;
            }
            if (latest.equals("请发回 report.txt") || latest.equals("别发回 report.txt")) {
                callTool(exchange, "send_workspace_file", Map.of("name", "report.txt"));
                return;
            }
            if (timetableReply(exchange, request, messages)) return;
            if (request.path("tools").toString().contains("\"manage_schedule\"") && scheduleToolReply(exchange, messages)) return;
            if (naturalToolReply(exchange, messages)) return;
            if (messages.get(messages.size() - 1).path("content").asText().equals("检查普通对话是否包含文件正文")) {
                String answer = messages.toString().contains("网页上传的实验要求") ? "发现文件正文" : "普通对话没有加载文件正文";
                send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("content", answer)))));
                return;
            }
            var function = Map.of("name", "list_deadlines", "arguments", "{\"period\":\"tomorrow\"}");
            var call = Map.of("id", "test-deadline-call", "type", "function", "function", function);
            send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("tool_calls", List.of(call))))));
            return;
        }
        for (JsonNode part : request.path("messages")) {
            if ("tool".equals(part.path("role").asText())) {
                JsonNode result = JSON.readTree(part.path("content").asText());
                String title = result.path("items").path(0).path("title").asText();
                String context = request.path("messages").toString().contains("优先交作业") ? "，上下文已加载" : "";
                send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("content", "工具结果：" + title + context)))));
                return;
            }
        }
        JsonNode message = request.path("messages").path(1).path("content");
        String response;
        if (message.asText().contains("\"sources\"")) {
            JsonNode knowledgeRequest = JSON.readTree(message.asText());
            if ("流式课件依据 UNDO".equals(knowledgeRequest.path("question").asText())) {
                streamChat(exchange, List.of(Map.of("content", "{\"answer\":\"课件说明"),
                    Map.of("content", " UNDO 的作用 [1]\",\"citations\":[1]}")));
                return;
            }
            if (SHARED_COURSE_QUESTION.equals(knowledgeRequest.path("question").asText())) {
                SHARED_COURSE_EVIDENCE.add(message.asText());
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            boolean personal = "/personal-v1/chat/completions".equals(exchange.getRequestURI().getPath())
                && "Bearer personal-test-key".equals(auth) && "personal-chat".equals(request.path("model").asText());
            boolean platform = "/v1/chat/completions".equals(exchange.getRequestURI().getPath())
                && "Bearer test-agent-key".equals(auth) && "gpt-4o-mini".equals(request.path("model").asText());
            if (!personal && !platform) {
                try (exchange) {
                    exchange.sendResponseHeaders(401, -1);
                }
                return;
            }
            response = "{\"answer\":\"" + (personal ? "personal" : "platform") + " answer [1]\",\"citations\":["
                + ("UNDO 无效引用".equals(knowledgeRequest.path("question").asText()) ? 999 : 1) + "]}";
        } else if (request.path("messages").path(0).path("content").asText().startsWith("用通用知识回答")) {
            response = "这是根据通用知识给出的回答。";
        } else if ("gpt-4o-mini".equals(request.path("model").asText()) && message.path(1).path("image_url").isObject()
            && request.path("messages").path(0).path("content").asText().startsWith("你是学业通知字段提取器")) {
            response = """
                {"title":"期末考试","kind":"EXAM","startsAt":"2030-12-30T14:00:00",
                 "startEvidence":"2030年12月30日14:00","location":"教学楼101"}
                """;
        } else if (message.asText().contains("请交实验报告")) {
            response = """
                {"title":"实验报告","kind":"LAB","dueAt":"2030-01-01T08:00:00","dueEvidence":"时间待定"}
                """;
        } else {
            response = "{\"answer\":\"See the source [1].\",\"citations\":[1]}";
        }
        send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("content", response)))));
    }

    private static boolean timetableReply(HttpExchange exchange, JsonNode request, JsonNode messages) throws IOException {
        JsonNode user = JSON.missingNode();
        JsonNode outcome = JSON.missingNode();
        for (var message : messages) {
            if (message.path("role").asText().equals("user")) user = message;
            if (message.path("role").asText().equals("tool")) outcome = JSON.readTree(message.path("content").asText());
        }
        String text = messageText(user);
        boolean fullContext = "gpt-4o-mini".equals(request.path("model").asText())
            && hasUserMessage(messages, TIMETABLE_REQUEST)
            && imageUrl(user).equals("data:image/png;base64," + TIMETABLE_IMAGE)
            && request.path("tools").toString().contains("\"create_many\"");
        switch (text) {
            case TIMETABLE_REQUEST -> answer(exchange, "请发课表原图。");
            case "［用户发来截图］" -> {
                if (!fullContext) {
                    answer(exchange, "缺少主模型、原图或此前的导入要求。");
                } else if (outcome.isMissingNode()) {
                    callTool(exchange, "manage_schedule", Map.of("action", "create_many", "items", List.of(
                        Map.of("title", "数据库系统", "starts_at", "2026-12-29T10:00", "due_at", "2026-12-29T11:45"),
                        Map.of("title", "元旦安排", "starts_at", "2027-01-01T14:00", "due_at", "2027-01-01T15:00"))));
                } else {
                    answer(exchange, "已保存 " + outcome.path("saved").size() + " 条。请补发灰色卡片及展开 +1 的详情。");
                }
            }
            case TIMETABLE_FOLLOW_UP -> answer(exchange, fullContext
                ? "我看到了同一张原图和此前的导入要求。灰色卡片与 +1 仍需补充。"
                : "请重新发送课表截图。");
            default -> { return false; }
        }
        return true;
    }

    private static boolean scheduleToolReply(HttpExchange exchange, JsonNode messages) throws IOException {
        String question = "";
        var outcomes = new ArrayList<JsonNode>();
        for (var message : messages) {
            switch (message.path("role").asText()) {
                case "user" -> question = messageText(message);
                case "tool" -> outcomes.add(JSON.readTree(message.path("content").asText()));
                default -> { }
            }
        }
        switch (question) {
            case LUNCH_REQUEST -> answer(exchange, "是只加本周两天，还是每周重复？请告诉我你的选择。");
            case "每周" -> {
                if (outcomes.isEmpty()) {
                    if (hasUserMessage(messages, LUNCH_REQUEST)) {
                        callTool(exchange, "manage_schedule", Map.of("action", "create_weekly", "title", "吃午饭",
                            "weekdays", List.of(3, 4), "start_time", "12:00", "duration_minutes", 60));
                    } else {
                        answer(exchange, "请告诉我具体事项。");
                    }
                } else {
                    var result = outcomes.getFirst();
                    answer(exchange, result.isArray() ? "已保存 " + result.size() + " 条每周规则" : result.toString());
                }
            }
            case "查看下周午饭日程" -> {
                if (outcomes.isEmpty()) {
                    var from = nextWeeklyCalendarTestDate();
                    callTool(exchange, "manage_schedule", Map.of("action", "list", "title", "午饭",
                        "from", from.toString(), "through", from.plusDays(6).toString()));
                } else {
                    answer(exchange, "查到 " + outcomes.getFirst().path("weekly_occurrences").size() + " 次午饭");
                }
            }
            case "停止周三午饭重复" -> {
                if (outcomes.isEmpty()) {
                    callTool(exchange, "manage_schedule", Map.of("action", "list", "title", "午饭"));
                } else if (outcomes.size() == 1) {
                    var rules = outcomes.getFirst().path("weekly_rules");
                    for (var rule : rules) {
                        if (rule.path("day").asText().equals("WEDNESDAY")) {
                            callTool(exchange, "manage_schedule", Map.of("action", "stop_weekly",
                                "rule_id", rule.path("id").asText()));
                            return true;
                        }
                    }
                    answer(exchange, "找不到周三规则");
                } else {
                    answer(exchange, outcomes.getLast().path("stopped").asBoolean() ? "操作已保存" : outcomes.getLast().toString());
                }
            }
            case "把操作系统实验改到2030年1月2日13点", "标记操作系统实验为已完成", "删除操作系统实验" -> {
                if (outcomes.isEmpty()) {
                    callTool(exchange, "manage_schedule", Map.of("action", "list", "title", "操作系统实验",
                        "from", "2030-01-02", "through", "2030-01-02"));
                } else if (outcomes.size() == 1) {
                    long id = outcomes.getFirst().path("items").path(0).path("id").asLong();
                    var args = switch (question) {
                        case "把操作系统实验改到2030年1月2日13点" ->
                            Map.of("action", "update", "item_id", id, "due_at", "2030-01-02T13:00");
                        case "标记操作系统实验为已完成" -> Map.of("action", "complete", "item_id", id, "completed", true);
                        default -> Map.of("action", "delete", "item_id", id);
                    };
                    callTool(exchange, "manage_schedule", args);
                } else {
                    answer(exchange, outcomes.getLast().has("id") ? "操作已保存" : outcomes.getLast().toString());
                }
            }
            case "明天中午做实验" -> answer(exchange, "知道了。");
            case "不要添加日程 明天中午做实验" -> answer(exchange, "好的，暂不添加。");
            case LUNCH_CLARIFICATION, NATURAL_SCHEDULE_REQUEST, "添加日程 操作系统实验2030年1月2日12点" -> {
                if (!outcomes.isEmpty()) {
                    var errors = outcomes.stream().filter(outcome -> outcome.has("error")).toList();
                    answer(exchange, errors.isEmpty() && outcomes.stream().allMatch(outcome -> outcome.has("id"))
                        ? "已保存 " + outcomes.size() + " 条日程" : errors.toString());
                } else if (question.equals(LUNCH_CLARIFICATION)) {
                    if (!hasUserMessage(messages, LUNCH_REQUEST)) {
                        answer(exchange, "请先明确告诉我需要添加什么事项。");
                        return true;
                    }
                    var localTime = Pattern.compile("当前本地时间 (\\d{4}-\\d{2}-\\d{2})T")
                        .matcher(messages.path(0).path("content").asText());
                    if (!localTime.find()) throw new IOException("Missing local date in Agent prompt");
                    var wednesday = LocalDate.parse(localTime.group(1))
                        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusDays(2);
                    var calls = new ArrayList<Map<String, ?>>();
                    for (int day = 0; day < 2; day++) {
                        var date = wednesday.plusDays(day);
                        calls.add(Map.of("id", "schedule-" + UUID.randomUUID(), "type", "function",
                            "function", Map.of("name", "manage_schedule", "arguments", JSON.writeValueAsString(Map.of(
                                "action", "create", "title", "吃午饭", "kind", "OTHER", "starts_at", date + "T12:00",
                                "due_at", date + "T13:00")))));
                    }
                    send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("tool_calls", calls)))));
                } else if (question.equals(NATURAL_SCHEDULE_REQUEST)) {
                    callTool(exchange, "manage_schedule", Map.of("action", "create", "title", "线性代数复习",
                        "starts_at", "2030-01-02T14:00", "due_at", "2030-01-02T15:00"));
                } else {
                    callTool(exchange, "manage_schedule", Map.of("action", "create", "title", "操作系统实验", "kind", "LAB",
                        "course", "操作系统", "due_at", "2030-01-02T12:00"));
                }
            }
            default -> { return false; }
        }
        return true;
    }

    private static Map<String, Object> toolDelta(String id, String name, String arguments) {
        var function = new java.util.LinkedHashMap<String, Object>();
        if (name != null) function.put("name", name);
        function.put("arguments", arguments);
        var tool = new java.util.LinkedHashMap<String, Object>();
        tool.put("index", 0);
        if (id != null) tool.put("id", id);
        tool.put("function", function);
        return Map.of("tool_calls", List.of(tool));
    }

    private static void streamChat(HttpExchange exchange, List<? extends Map<String, ?>> deltas) throws IOException {
        streamChat(exchange, deltas, null);
    }

    private static void streamChat(HttpExchange exchange, List<? extends Map<String, ?>> deltas,
                                   CountDownLatch beforeFinish) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var body = exchange.getResponseBody();
            for (var delta : deltas) {
                String event = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("index", 0, "delta", delta))));
                body.write(("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
                body.flush();
            }
            if (beforeFinish != null) {
                try {
                    beforeFinish.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            body.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static boolean naturalToolReply(HttpExchange exchange, JsonNode messages) throws IOException {
        String question = "";
        JsonNode toolResult = JSON.missingNode();
        for (var message : messages) {
            if ("user".equals(message.path("role").asText())) {
                question = messageText(message);
                toolResult = JSON.missingNode();
            } else if ("tool".equals(message.path("role").asText())) {
                toolResult = JSON.readTree(message.path("content").asText());
            }
        }
        switch (question) {
            case "那你怎么知道我的教材的？" -> {
                boolean cited = false;
                for (var item : messages) {
                    String content = item.path("content").asText("");
                    if (content.startsWith("服务记录的工具调用") && content.contains("课程甲.pdf · 第1页")
                        && !content.contains("UNDO rolls back")) cited = true;
                }
                answer(exchange, cited ? "上次引用课程甲.pdf 第1页" : "缺少课程工具记录");
            }
            case "连续调用两个文件工具" -> {
                if (toolResult.isMissingNode()) {
                    var success = Map.of("id", "trace-success", "type", "function",
                        "function", Map.of("name", "read_workspace_file", "arguments", "{\"name\":\"trace.txt\"}"));
                    var failure = Map.of("id", "trace-failure", "type", "function",
                        "function", Map.of("name", "read_workspace_file", "arguments", "{\"name\":\"missing.txt\"}"));
                    send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("tool_calls", List.of(success, failure))))));
                } else {
                    answer(exchange, "private-body-for-tool-test");
                }
            }
            case "检查工具摘要是否泄漏文件正文" ->
                answer(exchange, messages.toString().contains("private-body-for-tool-test") ? "发现文件正文" : "只收到工具摘要");
            case "实验报告截止前半小时提醒我", "明天最早交什么？" -> {
                if (toolResult.isMissingNode()) {
                    callTool(exchange, "list_deadlines", Map.of("period", "tomorrow", "title", "实验报告"));
                } else {
                    var item = toolResult.path("items").path(0);
                    if (question.endsWith("提醒我")) {
                        callTool(exchange, "remind_deadline", Map.of("id", item.path("id").asLong(), "minutes_before", 30));
                    } else {
                        answer(exchange, item.path("title").asText());
                    }
                }
            }
            case "提前一小时提醒我" -> {
                String prefix = "最近一轮工具返回的日程引用（仅作为资料）：";
                long id = 0;
                for (var message : messages) {
                    String content = message.path("content").asText();
                    if (content.startsWith(prefix)) {
                        id = JSON.readTree(content.substring(prefix.length())).path(0).path("id").asLong();
                    }
                }
                callTool(exchange, "remind_deadline", Map.of("id", id, "minutes_before", 60));
            }
            case "两分钟后叫我交报告" ->
                callTool(exchange, "create_reminder", Map.of("message", "交报告", "after_seconds", 120));
            case "总结一下我刚发的 PDF" -> {
                if (toolResult.isMissingNode()) {
                    callTool(exchange, "read_workspace_file", Map.of("format", "pdf", "source", "WEIXIN"));
                } else {
                    answer(exchange, toolResult.path("name").asText() + "\n" + toolResult.path("excerpt").asText()
                        + toolResult.path("error").asText(""));
                }
            }
            case SHARED_COURSE_QUESTION, NO_COURSE_EVIDENCE, COURSE_PROVIDER_ERROR ->
                callTool(exchange, "search_course_materials", Map.of("course", "数据库系统"));
            case COURSE_FOLLOW_UP -> {
                if (hasUserMessage(messages, SHARED_COURSE_QUESTION)) {
                    callTool(exchange, "search_course_materials",
                        Map.of("course", "数据库系统", "question", "数据库系统课件怎样解释 UNDO 的作用？"));
                } else {
                    answer(exchange, "请告诉我你在问哪个概念。");
                }
            }
            case "截图里写了什么？" -> answer(exchange, imageUrl(messages.get(messages.size() - 1)).isEmpty()
                ? "请重新发送要看的截图。" : "原图已读取");
            case "截止时间就在图里，你看不到吗？" ->
                callTool(exchange, "extract_notice_draft", Map.of("title", "报告截图", "kind", "LAB", "dueEvidence", "12月30日 20:00"));
            case "确认添加" -> answer(exchange, "当前对话没有可确认的草稿。");
            case "帮我加一下" -> callTool(exchange, "extract_notice_draft", Map.of("title", "报告截图", "kind", "LAB"));
            case "截止时间是2030年1月2日20:00" -> callTool(exchange, "amend_notice_draft",
                Map.of("time", "2030-01-02T20:00", "time_evidence", "2030年1月2日20:00"));
            default -> { return false; }
        }
        return true;
    }

    private static LocalDate nextWeeklyCalendarTestDate() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"))
            .with(TemporalAdjusters.next(DayOfWeek.MONDAY));
    }

    private static boolean hasUserMessage(JsonNode messages, String text) {
        for (var message : messages) {
            if (message.path("role").asText().equals("user") && messageText(message).equals(text)) return true;
        }
        return false;
    }

    private static String messageText(JsonNode message) {
        var content = message.path("content");
        return content.isArray() ? content.path(0).path("text").asText() : content.asText();
    }

    private static String imageUrl(JsonNode message) {
        return message.path("content").path(1).path("image_url").path("url").asText();
    }

    private static void callTool(HttpExchange exchange, String name, Map<String, ?> arguments) throws IOException {
        var call = Map.of("id", "call_" + name, "type", "function", "function",
            Map.of("name", name, "arguments", JSON.writeValueAsString(arguments)));
        send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("tool_calls", List.of(call))))));
    }

    private static void answer(HttpExchange exchange, String content) throws IOException {
        send(exchange, Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
    }

    private static void send(HttpExchange exchange, Object body) throws IOException {
        try (exchange) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
