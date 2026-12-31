# 学业工作台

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
