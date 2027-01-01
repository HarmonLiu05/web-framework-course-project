# 学业工作台

学业工作台把课程与章节进度、学业日程、课程资料问答和通用 AI 对话集中到一个网页中。绑定微信机器人后，也能在微信里查询截止事项、创建日程和设置提醒。

## 项目架构

项目采用 **Vue 3 + Spring Boot 前后端分离**。Vue 与 API 独立构建，同源访问由开发时的 Vite 代理或生产环境的反向代理提供。后端是一个 Spring Boot 应用，按业务分包，使用 Spring Security 处理会话和 CSRF，并通过 `JdbcClient` 访问内嵌 H2。

```mermaid
flowchart LR
    Browser["浏览器 · Vue 3"] --> Proxy["Vite 或生产反向代理"]
    Proxy -->|"/api/*"| Backend["Spring Boot · Spring Security + MVC"]
    Backend -->|"JdbcClient"| Database[("H2")]
    Backend -->|"聊天与向量请求"| AI["AI 服务"]
    Backend <-->|"轮询消息与发送回复"| Weixin["微信机器人"]
```

### 代码结构

| 路径 | 职责 |
| --- | --- |
| [`frontend/src/`](frontend/src/) | `main.js` 挂载 Vue，`App.vue` 负责主布局、登录状态和哈希路由，`workspace.js` 封装 API 请求和页面共享逻辑，`chatStream.js` 解析通用对话的 SSE 事件 |
| [`frontend/src/pages/`](frontend/src/pages/) | 登录、概览、日程、课程、知识库、AI 对话、微信 Agent 和管理员页面 |
| [`src/main/java/edu/academic/workspace/`](src/main/java/edu/academic/workspace/) | `AcademicApplication` 是后端入口。业务包及分工见下表 |
| [`src/main/resources/`](src/main/resources/) | `application.yml` 配置数据源和外部服务，`schema.sql` 管理 H2 表和索引，`agent/` 存放微信 Agent 的系统提示词 |
| [`src/test/java/`](src/test/java/) 与 [`frontend/tests/`](frontend/tests/) | Java 单元与集成测试，以及从浏览器经过代理到 Spring Boot 的 Playwright 测试 |
| [`docs/`](docs/) | API 契约、AI 对话后端设计、部署和回滚说明 |

| 后端包 | 职责 |
| --- | --- |
| `identity`、`administration` | 用户注册登录、会话、时区和管理员接口 |
| `course`、`progress`、`schedule`、`overview` | 课程、章节进度、日程和概览 |
| `knowledge` | 课程资料解析、切片、向量索引和带引用的问答 |
| `chat` | 通用 AI 对话的会话、消息、生成任务、流式响应和取消 |
| `agent`、`weixin` | 学业工具与提醒、微信账号绑定、消息接收和回复 |
| `infrastructure.ai`、`common` | 模型选择、上游 AI 调用、用量记录及公共异常处理 |

### 设计原则与实现

| 设计 | 代码中的例子 |
| --- | --- |
| 按业务分包与分层 | `CourseController` 接收 HTTP 请求并取出当前用户，`Courses` 执行课程操作，通过 `JdbcClient` 读写 H2。部分业务服务直接持有 SQL。 |
| 依赖注入 | Spring 通过构造器为 `CourseController` 注入 `Courses`，也为 `ChatStreams` 注入 `ChatStore` 和 `ChatModels`。集成测试可通过配置把模型服务指向本地模拟端点。 |
| 网关模式 | `AiGateway` 封装课程知识库和 Agent 的模型及向量调用，`ChatModels` 负责通用聊天的模型选择与流式调用。`WeixinClient` 封装微信 HTTP 协议。 |
| 事务与状态机 | `ChatStore` 在一次事务内写入用户消息、助手占位和生成任务，通过会话锁及唯一约束限制并发任务，用 `clientMessageId` 识别重复发送。任务的进行中状态包括 `pending`、`generating` 和 `stopping`，最终保存为 `completed`、`stopped` 或 `failed`。 |

### 两条 AI 请求链路

- **通用对话**。`Chat.vue` 向 `POST /api/chat/stream` 发送消息。`ChatController` 校验请求，`ChatStore` 持久化任务并组装当前会话上下文，`ChatStreams` 调用模型，通过 SSE 发送 `start`、`delta` 和终止事件。前端逐段显示回复，后端保存生成快照和终态。 [AI 对话接口契约](docs/ai-chat-api-v1.md)
- **课程知识库**。`DocumentIndexing` 解析资料、切片并生成向量。`KnowledgeAnswers` 检索当前课程的相关片段，将片段交给模型组织回答，并校验返回的引用。这是检索增强生成（RAG）的实现。

## 界面截图

以下截图来自实际运行的工作台，使用演示账号、示例课程和模拟 AI 回复。

### 学业概览与日程

在概览中查看待办、截止事项和近期考试，在日程页按天查看详情。

![学业概览中的待办事项和近期考试](docs/screenshots/overview.webp)

![学业日程的按日列表和月历](docs/screenshots/schedule.webp)

### 课程与知识库

按课程管理章节进度，在知识库中上传、查找和预览课程资料。

![课程列表和各章节的学习进度](docs/screenshots/courses.webp)

![课程助手、历史对话和资料列表](docs/screenshots/knowledge.webp)

### AI 对话

在独立的聊天页发送消息、追问和回看历史。

![包含两轮数据库索引问答的 AI 对话页](docs/screenshots/ai-chat.webp)

<details>
<summary>登录与微信 Agent</summary>

![学业工作台登录界面](docs/screenshots/login.webp)

![微信 Agent 的连接状态和模型配置](docs/screenshots/weixin-agent.webp)

</details>

## 本地开发

后端是根目录的 Spring Boot 工程，使用 JDK 21、Maven 和内嵌 H2。前端位于 `frontend/`，使用 Vue 3、Vite 和 Node.js 22.12+（推荐 24）。两个工程独立构建，前端沿用原有哈希路由、样式和本地 Markdown 资源。

在仓库根目录运行后端，默认端口为 8080。首次迁移请执行 clean，避免旧静态资源残留在 target 中。保留项目根目录作为工作目录，以便继续使用原有的 `data/`。

```sh
mvn clean package
java -jar target/academic-workspace-0.1.0-SNAPSHOT.jar
```

在另一个终端从仓库根目录启动前端。

```sh
cd frontend
npm ci
npm run dev
```

从 Vite 输出的地址进入工作台，默认是 `http://127.0.0.1:5173/`。浏览器请求同源的 `/api/*`，Vite 将请求代理至 `http://127.0.0.1:8080`。若后端地址有变化，启动 Vite 前设置 `API_TARGET`。会话 Cookie、CSRF 令牌、上传、下载和流式对话均走同一代理。模型密钥只配置在后端。

### AI 对话

登录后从主导航进入「AI 对话」或打开 `/#chat`。首次发送会创建会话，可以追问、停止生成、查看历史或删除对话。聊天只使用本会话上下文，需要引用课件时请使用「课程知识库」。

平台模型沿用 `ACADEMIC_AGENT_AI_BASE_URL`、`ACADEMIC_AGENT_AI_API_KEY` 和 `ACADEMIC_AGENT_AI_CHAT_MODEL`，未设置时沿用通用 AI 配置。也可以在「微信 Agent」中配置个人模型。没有可用模型时仍可阅读历史消息。详见[接口文档](docs/ai-chat-api-v1.md)和[后端设计](docs/ai-chat-backend-v1.md)。

### 构建与测试

- 在根目录运行 `mvn test` 执行后端测试。
- 在 `frontend/` 运行 `npm run build` 生成 `dist/`，可用 `npm run preview` 配合已启动的后端检查产物。
- 先按上文生成 JAR，在 `frontend/` 运行 `npx playwright install chromium`，再运行 `npm test`。已有 Chromium 时可设置 `CHROMIUM_PATH` 指向可执行文件，跳过浏览器安装。测试自动启动独立的内存 H2 后端和前端预览，使用端口 18081 和 4174。模拟模型监听本机端口 18083，不需要真实密钥。
- 部署时同时发布前端静态文件和后端 JAR。静态服务器必须将 `/api/*` 原路径转发至后端。Windows 和 Cloudflare Tunnel 的具体配置见[部署手册](docs/deployment.md)。

## 微信使用教程

入口：[study.harmon.lol](https://study.harmon.lol/)

### 一、绑定微信机器人

1. 打开学业工作台，注册并登录自己的账号。
2. 在左侧点「微信 Agent」，勾选 AI 授权，模型来源选「平台自带」，然后保存模型配置。
3. 点「扫码绑定」，用自己的微信扫描网页上的二维码，在手机上确认。如果手机显示验证码，就回到网页填写。
4. 网页显示「已绑定」后，在微信里打开机器人私聊，发「你好」或「我这周还有什么没交？」测试收发。

### 二、在微信里设置日程

#### 添加日程

直接发「添加日程，明天中午 12 点到 1 点吃午饭」，或「每周三、周四中午 12 点到 1 点吃午饭，帮我加到日程」。信息有歧义时按机器人提示补充。

机器人回复保存成功后，刷新网页「学业日程」即可查看。每周日程可以指定起止日期，也可以持续重复。想停止重复，可在微信中指定要停止的事项，或点网页「学业日程 → 重复日程」管理。

#### 把通知截图加到日程

把截图发给机器人，再说「帮我加到日程」。它会返回一个草稿；如果缺日期或时间，按提示补上。核对无误后回复「确认添加」，再到网页查看。

### 三、在微信里设置提醒

- **临时提醒**：「一分钟后提醒我吃饭。」不用先建日程。机器人会回复具体提醒时间，可以用这句测试。
- **指定时间提醒**：「明早九点提醒我带实验报告。」
- **已有事项提醒**：「实验报告截止前半小时提醒我。」如果有多个同名事项，机器人会问你是哪一个。

收到「已设置微信提醒」并看到具体时间，就表示保存成功。如果机器人还在追问或让你确认，按提示回复后再看结果。

## 部署

Windows 本机启动、Cloudflare Tunnel 公网发布、验收与回滚见 [部署手册](docs/deployment.md)。

## 课程知识库向量服务

将以下变量设置在应用进程环境中，即可使用 Cloudflare Workers AI 为课程文档和问题生成向量。

| 环境变量 | 配置 |
| --- | --- |
| `ACADEMIC_EMBEDDING_BASE_URL` | `https://api.cloudflare.com/client/v4/accounts/<ACCOUNT_ID>/ai/v1` |
| `ACADEMIC_EMBEDDING_API_KEY` | 由 Cloudflare Workers AI 控制台创建的 API Token |
| `ACADEMIC_EMBEDDING_MODEL` | `@cf/baai/bge-m3` |

应用调用 `POST /embeddings`，BGE-M3 每次提交最多 10 条文档分片。[Cloudflare 兼容接口](https://developers.cloudflare.com/workers-ai/configuration/open-ai-compatibility/) · [BGE-M3 模型](https://developers.cloudflare.com/workers-ai/models/bge-m3/) · [Workers AI Token 设置](https://developers.cloudflare.com/workers-ai/get-started/rest-api/)

向量地址和密钥均未设定时，沿用通用 AI 地址和密钥。独立向量地址需要对应的独立密钥。`ACADEMIC_AI_EMBEDDING_MODEL` 仍可用于设置模型。更换向量地址或模型后，知识库会将旧索引标记为「待重新索引」，可在课程资料列表逐份重建。轮换密钥可以继续使用已有索引。
