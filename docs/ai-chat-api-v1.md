# AI 多轮对话接口文档 V1

本文面向 Web 前端联调，覆盖模型列表、会话创建、历史会话、历史消息、流式发送、停止生成和删除会话。前端每次发送当前用户输入及会话 ID。后端根据已保存的消息组装模型上下文。

## 1. 接口总览

| 方法 | 路径 | 用途 | 成功响应 |
| --- | --- | --- | --- |
| GET | `/api/models` | 获取模型列表和默认模型 | `200` JSON |
| POST | `/api/conversations` | 显式创建会话 | `201` JSON |
| GET | `/api/conversations` | 分页加载会话列表 | `200` JSON |
| GET | `/api/conversations/{id}/messages` | 分页加载当前会话的消息 | `200` JSON |
| POST | `/api/chat/stream` | 发送用户消息并流式接收回答 | `200` SSE |
| POST | `/api/chat/runs/{runId}/stop` | 停止指定的生成任务 | `202` 或 `200` JSON |
| DELETE | `/api/conversations/{id}` | 删除会话 | `204`，空响应体 |

用户在空白聊天页首次发送时，可以省略 `conversationId`，由流式接口创建会话。需要提前获得会话 ID 的页面可以显式调用创建接口。

## 2. 通用约定

- 基础地址由联调环境配置。下文路径均相对于服务域名。
- 沿用现有登录会话，同源请求携带 Session Cookie。写请求先通过 `GET /api/session/csrf` 获取 `headerName` 和 `token`，按返回的头名发送令牌。登录后重新获取令牌。有 JSON 请求体时，发送 `Content-Type: application/json`。
- JSON 成功响应使用 `{code, message, data}`，其中 `code` 为 HTTP 状态码，`message` 为 `"success"`。SSE 和 `204` 使用各自的格式。
- 时间使用 UTC ISO 8601，例如 `2026-05-01T10:00:00Z`。ID 与分页游标均为不透明字符串。
- 分页使用 `limit` 和 `cursor`。首次请求省略 `cursor`，后续传回上一页的 `nextCursor`。末页返回 `hasMore: false`、`nextCursor: null`。
- 资源归属按当前用户校验。资源不存在、已删除或属于其他用户时统一返回 `404`，删除接口的幂等规则见 3.7。
- `conversationId` 标识会话，`messageId` 标识一条用户或 AI 消息，`runId` 标识一次生成任务，`clientMessageId` 由前端生成，用于发送请求幂等。

SSE 开始前发生的错误，以及普通接口的错误，均使用相应 HTTP 状态码和 JSON 错误体。错误体的 `code` 是供前端判断的字符串，`message` 是可展示文案，`details` 按错误类型提供。

```json
{
  "code": "CONVERSATION_BUSY",
  "message": "当前会话正在生成回答，请稍后再试",
  "details": {
    "runId": "run_001"
  }
}
```

| HTTP 状态 | 错误码 | 触发条件 |
| --- | --- | --- |
| `400` | `INVALID_ARGUMENT` | 缺少字段、类型或取值错误 |
| `400` | `INVALID_CURSOR` | 游标无效、已过期或与当前列表不匹配 |
| `400` | `MODEL_UNAVAILABLE` | 选择的模型不在当前用户可用模型列表中 |
| `401` | `UNAUTHENTICATED` | 登录凭证缺失、无效或已过期 |
| `403` | `INVALID_CSRF` | 写请求缺少有效的 CSRF 令牌 |
| `404` | `NOT_FOUND` | 目标资源不可访问 |
| `409` | `CONVERSATION_BUSY` | 同一个会话已有生成任务进行中，`details.runId` 为该任务 ID |
| `409` | `STALE_PARENT_MESSAGE` | 显式传入的父消息已不是当前会话末尾，需刷新消息列表 |
| `409` | `DUPLICATE_REQUEST` | 同一个发送请求已经受理，返回原任务标识，见 3.5 |
| `409` | `IDEMPOTENCY_CONFLICT` | 相同的 `clientMessageId` 对应不同的请求参数 |
| `413` | `PAYLOAD_TOO_LARGE` | 请求体超过部署环境的 HTTP 大小上限 |
| `429` | `RATE_LIMITED` | 服务限流，如有 `Retry-After` 可按其等待 |
| `500` | `INTERNAL_ERROR` | 服务内部异常 |

## 3. 接口详情

### 3.1 获取模型列表

`GET /api/models`

无路径参数、查询参数或请求体。仅返回当前用户可用的模型。列表非空时有且仅有一个默认模型。界面可用 `default` 设置初始选择，提交时使用 `id`。

| 响应字段（位于 `data[]`） | 类型 | 说明 |
| --- | --- | --- |
| `id` | string | 提交给后端的模型 ID |
| `name` | string | 界面展示名称 |
| `description` | string | 模型说明 |
| `default` | boolean | 是否默认选择 |
| `capabilities` | object | `vision`、`file`、`thinking`、`webSearch` 均为布尔值。V1 仅开放文本输入，这四项均为 `false` |

**HTTP 200**

```json
{
  "code": 200,
  "message": "success",
  "data": [
    {
      "id": "model-a",
      "name": "通用模型",
      "description": "适合日常问答和编程",
      "default": true,
      "capabilities": {
        "vision": false,
        "file": false,
        "thinking": false,
        "webSearch": false
      }
    }
  ]
}
```

如果 `data` 为空数组，界面禁用发送并提示当前无可用模型。

### 3.2 创建会话

`POST /api/conversations`

| 请求体字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `title` | string | 否 | 标题。省略时为「新对话」。去除首尾空白后长度须为 1–100 个 Unicode 字符 |
| `model` | string | 否 | 会话初始模型。省略时使用当前默认模型 |

所有字段均可省略，仍需发送 JSON 对象 `{}`。

**请求示例**

```json
{
  "title": "Redis 学习",
  "model": "model-a"
}
```

**HTTP 201**

```json
{
  "code": 201,
  "message": "success",
  "data": {
    "conversationId": "conv_10001",
    "title": "Redis 学习",
    "model": "model-a",
    "createdAt": "2026-05-01T10:00:00Z",
    "updatedAt": "2026-05-01T10:00:00Z"
  }
}
```

`data.model` 表示当前会话记录的模型。后续发送请求中的 `model` 可以切换模型，后端在受理该请求时更新会话记录。显式创建每次成功都会新建会话，前端应防止重复点击或自动重发。

### 3.3 获取会话列表

`GET /api/conversations?limit=20`

| 查询参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `limit` | integer | 否 | 默认 20，范围 1–100 |
| `cursor` | string | 否 | 从上一页取得的游标，用于加载更早的会话 |

**HTTP 200**

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "items": [
      {
        "conversationId": "conv_10001",
        "title": "Redis 学习",
        "model": "model-a",
        "pinned": false,
        "createdAt": "2026-05-01T10:00:00Z",
        "updatedAt": "2026-05-01T10:01:03Z"
      }
    ],
    "nextCursor": null,
    "hasMore": false
  }
}
```

`items[]` 使用创建会话返回的字段，并返回 `pinned`，V1 固定为 `false`。会话按 `updatedAt`、`conversationId` 降序。新的发送请求受理后及任务进入终态时，会话更新时间会更新。后端可在首轮结束后为默认标题的会话生成标题，通过会话列表返回。前端刷新首页可同步顺序和标题，追加分页时按 `conversationId` 去重。没有会话时返回 `items: []`。

### 3.4 获取历史消息

`GET /api/conversations/conv_10001/messages?limit=50`

| 参数 | 位置 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | path | string | 是 | 会话 ID |
| `limit` | query | integer | 否 | 默认 50，范围 1–100 |
| `cursor` | query | string | 否 | 从上一页取得的该会话的消息游标，用于加载更早的消息 |

首屏返回最近一页，每页内部按消息顺序从早到晚排列。上滑加载更早的消息时，将返回的整页插入现有列表顶部。分页边界按消息顺序确定，生成中的内容更新不会移动消息位置。

**HTTP 200**

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "conversationId": "conv_10001",
    "activeMessageId": "msg_002",
    "messages": [
      {
        "messageId": "msg_001",
        "parentMessageId": null,
        "role": "user",
        "content": "什么是 Redis？",
        "status": "completed",
        "createdAt": "2026-05-01T10:01:00Z"
      },
      {
        "messageId": "msg_002",
        "parentMessageId": "msg_001",
        "role": "assistant",
        "content": "Redis 是一个开源的内存数据存储系统。",
        "status": "completed",
        "model": "model-a",
        "runId": "run_001",
        "createdAt": "2026-05-01T10:01:00Z"
      }
    ],
    "hasMore": false,
    "nextCursor": null
  }
}
```

| 响应字段 | 类型 | 说明 |
| --- | --- | --- |
| `activeMessageId` | string 或 null | 本次读取时会话末尾消息的 ID。空会话为 `null` |
| `messages[].messageId` | string | 消息 ID |
| `messages[].parentMessageId` | string 或 null | 上一条消息的 ID，首条为 `null` |
| `messages[].role` | string | `user` 或 `assistant` |
| `messages[].content` | string | 用户原文，或 AI 回答的 Markdown 文本。生成中是当前已保存的快照，可以为空 |
| `messages[].status` | string | 用户消息为 `completed`。AI 消息状态见下表 |
| `messages[].createdAt` | string | 消息创建时间 |
| `messages[].model` | string | 本次生成使用的模型，仅 AI 消息返回 |
| `messages[].runId` | string | 生成任务 ID，仅 AI 消息返回 |

| AI 消息状态 | 含义 | 界面处理 |
| --- | --- | --- |
| `pending` | 已受理，等待模型开始 | 显示加载状态 |
| `generating` | 正在生成 | 展示当前内容与加载状态 |
| `completed` | 生成完成 | 展示完整回答 |
| `stopped` | 主动停止或断连后取消 | 保留已保存内容，并标记已停止 |
| `failed` | 生成失败 | 保留已保存内容，并标记生成失败 |

### 3.5 发送消息并接收流式回答

`POST /api/chat/stream`

**请求头**

```http
Cookie: JSESSIONID=<session_id>
X-CSRF-TOKEN: <token>
Content-Type: application/json
Accept: text/event-stream
```

| 请求体字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `conversationId` | string 或 null | 否 | 已有会话 ID。省略或传 `null` 时自动创建，标题初始为「新对话」 |
| `clientMessageId` | string | 是 | 前端为本次发送生成的 UUID，例如 `crypto.randomUUID()`。同一次发送遇到网络重试时复用原 ID |
| `parentMessageId` | string | 否 | 显式指定接续位置时，填当前会话的 `activeMessageId`。省略时接到服务端当前会话末尾，空会话或自动建会话时省略 |
| `model` | string | 是 | 选中的模型 ID |
| `content` | string | 是 | 当前用户输入。去除首尾空白后必须有内容，原文最多 10,000 个 Unicode 字符 |

`parentMessageId` 必须属于当前会话。显式指定了同会话内的旧消息时返回 `409 STALE_PARENT_MESSAGE`。前端可用这个字段发现历史消息加载后被其他标签页推进的情况。

**请求示例**

```json
{
  "conversationId": "conv_10001",
  "clientMessageId": "9d746539-12d2-4b49-86be-1256ac5ae68d",
  "model": "model-a",
  "content": "什么是 Redis？"
}
```

首次发送到空白聊天页时，省略 `conversationId` 和 `parentMessageId`。界面从 `start.conversationId` 获取新创建的会话 ID。

**HTTP 200**

响应类型为 `text/event-stream; charset=utf-8`，事件字段、样例及解析规则见第 4 节。服务端保存用户消息并创建 AI 消息及生成任务后发送 `start`。历史消息由后端按会话组装，客户端仅提交本轮输入。

**并发与重复提交**

- 同一会话最多有一个进行中的任务。并发的不同请求返回 `409 CONVERSATION_BUSY`。
- 幂等范围是当前用户和 `clientMessageId`。已受理的请求以相同参数重发时，返回 `409 DUPLICATE_REQUEST`，并在 `details` 中返回原会话、任务和消息 ID。重复检查先于新的并发检查和父消息位置检查，因此原请求已推进会话也能返回正确结果。
- 相同 ID 携带不同的参数时返回 `409 IDEMPOTENCY_CONFLICT`。例如，首发省略了 `conversationId`，重试仍应省略该字段。用户明确发起新的发送时生成新 ID。
- 已受理的重复请求不会再次调用模型，也不会重放 SSE。拿到原会话 ID 后，通过历史消息接口读取当前结果。

**HTTP 409，重复请求示例**

```json
{
  "code": "DUPLICATE_REQUEST",
  "message": "该发送请求已受理",
  "details": {
    "conversationId": "conv_10001",
    "runId": "run_001",
    "userMessageId": "msg_001",
    "assistantMessageId": "msg_002"
  }
}
```

### 3.6 停止生成

`POST /api/chat/runs/run_001/stop`

| 参数 | 位置 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- | --- |
| `runId` | path | string | 是 | `start` 或历史 AI 消息返回的任务 ID |

请求体为空。接口按照 `runId` 幂等处理，重复请求返回任务当前的停止进度或最终状态。

**HTTP 202，已受理停止请求**

```json
{
  "code": 202,
  "message": "success",
  "data": {
    "runId": "run_001",
    "status": "stopping"
  }
}
```

**HTTP 200，任务已进入终态**

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "runId": "run_001",
    "status": "completed"
  }
}
```

- `202 stopping` 表示后端正在取消上游模型请求。前端可显示「正在停止」，保留原 SSE 连接以接收终止事件。
- 停止成功后，服务端保存已生成的文本，更新 AI 消息为 `stopped`，在原 SSE 连接上发送 `done`，其中 `finishReason` 为 `cancelled`。
- 停止与模型完成可能同时发生。任务已有终态时，HTTP 200 返回实际状态 `completed`、`stopped` 或 `failed`。原流有终止事件时按该事件刷新界面，原流已断开时重新读取历史消息。
- 如果用户在收到 `start` 前点击停止，前端可记录停止意图，在拿到 `runId` 后立即调用停止接口。浏览器关闭流连接与后端收到取消请求是两个步骤。

### 3.7 删除会话

`DELETE /api/conversations/conv_10001`

| 参数 | 位置 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | path | string | 是 | 会话 ID |

请求体为空。删除成功后返回 **HTTP 204 No Content**，响应体为空。前端可从侧栏移除此会话，当前页正显示该会话时返回空白聊天页。

已删除的自有会话重复删除仍返回 `204`。资源不存在或属于其他用户时返回 `404`。删除会话后，其消息和任务不再可访问。服务端应取消该会话尚未结束的生成任务，前端可在删除成功后关闭对应的本地流。

## 4. SSE 事件协议

### 4.1 响应头与帧格式

```http
Content-Type: text/event-stream; charset=utf-8
Cache-Control: no-cache
X-Accel-Buffering: no
```

流使用 UTF-8。每帧包含一行 `event: <名称>`、一行 `data: <JSON 对象>`，并使用一个空行结束。HTTP 数据块可以在任意字节边界分割，也可能一次包含多个事件。前端应使用 SSE 解析器和流式 UTF-8 解码，保留解析器状态直到帧完整。

本接口使用 POST。浏览器可通过 `fetch`、`ReadableStream` 和 SSE 解析器读取。在开始解析前检查 HTTP 状态码及 Content-Type。收到 HTTP JSON 错误体时按第 2 节处理。后端和代理需将事件及时发出。服务端可使用 `: ping` 加空行发送 SSE 注释保活，前端可忽略注释。

### 4.2 事件与字段

| 事件 | JSON 字段 | 处理方式 |
| --- | --- | --- |
| `start` | `conversationId`、`runId`、`userMessageId`、`assistantMessageId`、`model` 均为字符串 | 已受理流的首个业务事件。记录 ID，将临时用户消息和 AI 占位消息与服务端 ID 对应 |
| `delta` | `content` 为字符串 | 按接收顺序追加内容。分片可能包含 Markdown、空格或换行，原样拼接 |
| `done` | `runId`、`messageId`、`status`、`finishReason` 为字符串。可选 `usage` 对象包含三个非负整数 `inputTokens`、`outputTokens`、`totalTokens` | 终止事件。成功为 `completed`，主动停止为 `stopped`。`messageId` 对应 AI 消息 |
| `error` | `runId`、`code`、`message` 为字符串，`retryable` 为布尔值 | 流内失败的终止事件。将 AI 消息标记为 `failed`，保留已接收内容并展示错误 |

`finishReason` 的 V1 取值为 `stop`（模型正常结束）、`length`（达到输出上限）或 `cancelled`（任务取消）。前两种对应 `completed`，取消对应 `stopped`。`usage` 仅在后端取得统计时返回，界面可按可选字段处理。

服务端在连接可用时发送一次 `start`，之后发送零个或多个 `delta`，保存最终状态和内容后发送一个 `done` 或 `error`，随后关闭流。

### 4.3 正常完成示例

下面每个事件后都有一个空行。

```text
event: start
data: {"conversationId":"conv_10001","runId":"run_001","userMessageId":"msg_001","assistantMessageId":"msg_002","model":"model-a"}

event: delta
data: {"content":"Redis 是一个开源的"}

event: delta
data: {"content":"内存数据存储系统。"}

event: done
data: {"runId":"run_001","messageId":"msg_002","status":"completed","finishReason":"stop","usage":{"inputTokens":120,"outputTokens":32,"totalTokens":152}}

```

### 4.4 主动停止示例

收到停止请求后，原 SSE 流可能先送达已经在途的增量，随后以这一帧结束。

```text
event: done
data: {"runId":"run_001","messageId":"msg_002","status":"stopped","finishReason":"cancelled"}

```

### 4.5 生成失败示例

SSE 已开始时，HTTP 状态仍是 `200`，从 `error` 事件判断失败。

```text
event: error
data: {"runId":"run_001","code":"MODEL_TIMEOUT","message":"模型响应超时，请稍后再试","retryable":true}

```

| SSE 错误码 | 含义 | `retryable` |
| --- | --- | --- |
| `MODEL_TIMEOUT` | 等待模型响应超时 | `true` |
| `MODEL_UNAVAILABLE` | 模型服务暂时不可用 | `true` |
| `CONTEXT_TOO_LONG` | 当前输入无法放入模型上下文 | `false` |
| `INTERNAL_ERROR` | 生成处理失败 | `false` |

`retryable` 用于决定是否提示用户稍后再发送。用户明确再次发送时，由前端提交一次新的请求并生成新的 `clientMessageId`，这会新增一轮对话。

## 5. 前端联调流程

1. **打开聊天页**。加载模型列表和会话列表。选择旧会话后加载最近一页消息。点击「新聊天」可直接显示空白页，首发时由流式接口建会话。
2. **发送消息**。暂时禁用当前会话的发送按钮，展示本地用户消息和 AI 占位。生成并保存本次的 `clientMessageId` 与原请求参数。收到 `start` 后绑定返回的 ID，新会话可刷新侧栏。
3. **展示回答**。按顺序拼接 `delta.content`，使用经过 HTML 清洗的 Markdown 渲染。收到 `done` 或 `error` 后结束加载并恢复发送按钮。可重新获取最新一页消息和会话列表，同步服务端保存结果。
4. **主动停止**。调用停止接口，等待流的终止事件或查询历史消息确认最终状态。保留已显示的部分内容。
5. **断线或刷新**。流在终止事件前结束时，界面标记连接中断。V1 在服务端检测到原流断开后取消上游任务并保存已生成内容。若任务已经完成，保留其实际终态。已知 `conversationId` 时读取最新历史消息，仍处于 `pending` 或 `generating` 可短暂轮询最新页确认。流式连接不提供事件续传。
6. **发送结果不明且没有收到 `start`**。可使用原参数与原 `clientMessageId` 做受控重试。原请求已受理时，使用 `DUPLICATE_REQUEST` 中的 `conversationId` 查询历史消息。原请求未受理时，重试可正常建立流。关闭 SSE 客户端库针对该 POST 的自动重连，避免界面把重复请求当成新流。
