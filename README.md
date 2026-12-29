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
