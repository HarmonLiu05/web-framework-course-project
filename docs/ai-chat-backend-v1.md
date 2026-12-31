# 通用 AI 多轮对话 V1 后端开发文档

已实现 [接口契约](./ai-chat-api-v1.md) 的 7 个接口和 Vue 页面 `#chat`。后端入口为 `chat/ChatController`、`ChatStore`、`ChatStreams` 和 `infrastructure/ai/ChatModels`。

模型列表优先使用已启用的个人配置（personal），其次使用平台配置（platform，沿用 ACADEMIC_AGENT_AI_BASE_URL、ACADEMIC_AGENT_AI_API_KEY、ACADEMIC_AGENT_AI_CHAT_MODEL 及原有回退配置）。无可用模型时返回空列表。每个用户最多同时生成 4 个回答。上下文最多取 12 轮已完成对话，按 UTF-8 字节保守估算输入预算，预留 2048 个输出 token。当前采用单实例 H2，每 500 毫秒保存变更，重启时恢复未结束任务。

## 1. 通用对话与课程助手

| 通用聊天契约 | 当前项目中的相关能力 | 通用聊天能力 |
| --- | --- | --- |
| `GET /api/models` | `GET /api/ai` 返回 AI 服务可用性 | 用户可用模型列表、默认项、可选模型的实际路由 |
| `POST /api/conversations` | `POST /api/courses/{courseId}/knowledge/chat/new` 切换到新的课程会话 | 独立的用户聊天会话，支持标题和初始模型 |
| `GET /api/conversations` | 课程下的 `GET /chat/threads` 列出最多 30 条会话摘要 | 用户级会话列表、稳定游标分页 |
| `GET /api/conversations/{id}/messages` | 课程下的 `GET /chat` 读取当前会话，`PUT /chat/threads/{threadId}` 切换并读取另一会话 | 按 ID 直接读取、用户和 AI 消息分开存储、向上分页 |
| `POST /api/chat/stream` | 课程下的 `POST /chat/live`，使用 Spring MVC `SseEmitter` | 请求幂等、生成任务持久化、统一 SSE 协议、自动建会话 |
| `POST /api/chat/runs/{runId}/stop` | 课程下的 `DELETE /chat/live/{requestId}`，进程内取消；在持久化前取消时不保存该轮 | 后端生成 `runId`，记录停止状态，保留已生成内容 |
| `DELETE /api/conversations/{id}` | 课程聊天控制器无单独删除会话的路由 | 按归属删除、幂等返回 `204`、取消仍在进行的生成 |

### 当前代码入口

- `KnowledgeController` 定义课程聊天路由。路径前缀是 `/api/courses/{courseId}/knowledge`。
- `CourseChats` 负责课程归属校验、历史上下文和问答落库。它从课程的当前会话读取最近 6 轮作为上下文。
- `CourseChatStreams` 处理课程内并发、增量输出和取消。现有事件为 `progress`、`reset`、`delta`、`reply`、`problem`，其中 `delta` 使用 `{"text":"…"}`。
- `AiGateway` 和 `ModelEventStream` 已有上游模型调用及流事件解析。通用聊天可复用这些能力，并为选定的模型 ID 新增对应的调用入口。浏览器只接收应用侧模型 ID。
- `SecurityConfiguration` 沿用现有登录会话和 CSRF，详见接口契约。

## 2. 模块和数据设计

按当前项目的 Java 21、Spring Boot、Spring MVC、JDBC 和 H2 设计通用聊天模块。

| 表 | 关键字段 | 约束与索引 |
| --- | --- | --- |
| `ai_conversation` | `id`、`user_id`、`title`、`model`、`active_message_id`、`created_at`、`updated_at`、`deleted_at` | 会话列表按更新时间与 ID 降序，索引从 `user_id` 开始 |
| `ai_message` | `id`、`conversation_id`、`parent_message_id`、`role`、`content`、`status`、`model`、`created_at`、会话内顺序字段 | 会话内顺序唯一。父消息属于同一会话。历史分页使用不可变的顺序字段 |
| `ai_chat_run` | `id`、`user_id`、`conversation_id`、`client_message_id`、请求指纹、用户消息 ID、AI 消息 ID、模型、状态、完成原因、用量、时间字段 | `(user_id, client_message_id)` 唯一。按会话和状态检索进行中任务。只允许每个会话同时存在一个进行中的任务 |

模块包含控制器、聊天业务服务、数据访问层、生成任务协调器及模型调用入口。控制器负责请求验证和 SSE 编码，业务服务负责会话归属、分页、上下文和状态流转。使用新表来保存通用消息与任务，课程问答包含引用，且按整轮保存，继续使用课程表和原有路由。

## 3. 核心处理流程

### 接受发送请求

1. 鉴权并校验输入。对当前用户的 `clientMessageId` 执行幂等检查。已受理且参数一致时返回原任务 ID，参数不同则返回幂等冲突。请求指纹要覆盖会话、父消息、模型和内容，并按接口约定处理省略值。
2. 在短事务中创建或锁定会话，检查资源归属、删除状态、预期父消息及是否已有进行中的任务。写入用户消息、AI 占位消息和任务。自动建会话及上述写入放在同一事务里。
3. 以数据库唯一约束处理同时到达的同 ID 请求。出现唯一约束冲突时回滚本次写入，再读取已受理的任务并生成相应的 `409`。同一会话的不同请求通过会话行锁或等效数据库机制串行检查。
4. 提交事务后发送 `start`，释放数据库锁后调用模型。按历史消息组装上下文并预留输出 Token，本轮用户输入只加入一次。流式增量先累计到缓冲区，按固定周期保存快照。

### 完成、失败和取消

- **正常完成**。将内容、用量（若有）和最终状态写入数据库，提交后发送 `done`。
- **模型失败**。SSE 已开始时保存当前文本和失败状态，提交后发送 `error`。参数或权限错误在 SSE 开始前用 HTTP 错误响应。
- **用户停止或流断开**。定位仍在运行的任务，取消上游调用，保存部分文本。流仍可用时发送 `done`，状态为 `stopped`。已正常完成的任务保留原终态。
- **完成和停止同时发生**。通过条件更新保证任务只进入一次终态。在同一事务更新关联的 AI 消息和会话时间，前端看到的任务状态与历史消息状态应一致。
- **删除时仍在生成**。在同一事务标记会话已删除并记录取消意图，再通知生成任务中止。完成写入需检查会话状态，已删除的会话不会被再次展示。
- **进程重启**。启动或定期恢复时将确认已失去执行者的任务转为终态并保留快照，避免会话永久处于忙碌状态。单实例可以在内存维护上游取消句柄，任务仍需持久化。多实例部署时增加任务归属和跨实例取消通知。

## 4. 开发顺序和验收

| 阶段 | 开发内容 | 验收场景 |
| --- | --- | --- |
| 1 | 确认鉴权，建立数据表和模型配置，实现模型列表、建会话、会话列表、历史消息及删除 | 默认模型可用、空列表结构正确、游标分页无重复、跨用户读取和删除返回 `404` |
| 2 | 接入上游流，完成生成任务和四种 SSE 事件 | 首发自动建会话、第二轮看到第一轮上下文、流式内容拼接与历史记录一致、请求错误和流内错误可区分 |
| 3 | 增加幂等、停止、断线处理和任务恢复验证 | 同 ID 重发只调用一次模型、同会话并发只能有一个任务、重复停止不改写终态、停止或断流后的部分内容可回显、删除与生成并发时会话保持删除状态 |

运行 `mvn test` 验证聊天状态、权限和模拟模型调用。运行 `mvn package` 后在 frontend 执行 `npm ci && npm test`，通过 Vite 代理检查浏览器流式响应。
