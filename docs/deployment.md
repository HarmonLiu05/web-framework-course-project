# Windows 学业工作台部署手册

## 迁移前的公网实例记录

| 项目 | 当前配置 |
| --- | --- |
| 公网地址 | `https://study.harmon.lol` |
| Cloudflare | `harmon.lol` 的代理 CNAME 指向远程管理 Tunnel `academic-workspace-study`，精确主机名规则将 HTTP 以 308 跳转至 HTTPS，并保留路径和查询参数 |
| 回源 | `study.harmon.lol` → `http://127.0.0.1:8082`。Tunnel 的兜底规则为 `http_status:404` |
| 已验收的应用提交 | `7047f40`。部署按固定提交构建，仓库后续提交须独立发布 |
| Windows 启动 | `AcademicWorkbench-Study-Java` 和 `AcademicWorkbench-Study-Tunnel` 都是当前 Windows 用户的交互式登录触发任务，已验证任务运行。重启后须登录该用户 |
| 上传 | 课程资料单文件 90,000,000 字节，整个 multipart 请求 91,000,000 字节。工作区附件和微信入口各自沿用 12 MiB 限制 |

真正的开机无人登录运行需要另行配置 Windows 服务或合适的启动任务及运行身份，并验证该身份对数据目录、密钥和出站网络的访问。从关机状态启动后，应在无人登录时从外网验收。当前本地模型密钥使用当前用户 DPAPI，直接改为其他服务身份会影响解密。

## 从固定提交构建

使用 Java 21、Maven、Node.js 24、Caddy 2 和 PowerShell 7。以下命令在项目根目录执行。每次发布将一个确定的 Git 提交导出到独立目录再构建，避免 Windows 锁定正在运行的 JAR，也避免把工作区改动打进包。

```powershell
$commit = (git rev-parse --verify 'HEAD^{commit}').Trim() # 换成已确认的交付提交
if ($LASTEXITCODE -ne 0) { throw '无法解析交付提交' }
$runtime = Join-Path $env:LOCALAPPDATA 'AcademicWorkbench'
$build = Join-Path $runtime ("build-" + $commit.Substring(0,12) + "-" + (Get-Date -Format yyyyMMddHHmmss))
New-Item -ItemType Directory -Path $build -Force | Out-Null
$archive = Join-Path $build 'source.zip'
git archive --format=zip --output=$archive $commit pom.xml src frontend
if ($LASTEXITCODE -ne 0) { throw '导出失败' }
Expand-Archive -LiteralPath $archive -DestinationPath $build
Push-Location -LiteralPath $build
try {
    npm.cmd --prefix frontend ci
    if ($LASTEXITCODE -ne 0) { throw '前端安装失败' }
    npm.cmd --prefix frontend run build
    if ($LASTEXITCODE -ne 0) { throw '前端构建失败' }
    mvn.cmd -B package
    if ($LASTEXITCODE -ne 0) { throw '构建或测试失败' }
} finally { Pop-Location }
$artifact = Join-Path $build 'target/academic-workspace-0.1.0-SNAPSHOT.jar'
Get-FileHash -Algorithm SHA256 -LiteralPath $artifact
```

将提交、JAR 的 SHA-256、发布时间及回滚包路径记入部署记录。现机 Java 任务通过项目内忽略的 `data/weixin/study-release.ps1` 启动 `%LOCALAPPDATA%\AcademicWorkbench\study-release.jar`，并以项目根目录为工作目录。迁移时可按下列命令重建启动动作，须先把所需环境变量注入同一个进程环境。

```powershell
Set-Location -LiteralPath '<项目根目录>'
$runtime = Join-Path $env:LOCALAPPDATA 'AcademicWorkbench'
$jar = Join-Path $runtime 'study-release.jar'
& java.exe '-Dfile.encoding=UTF-8' -jar $jar '--server.address=127.0.0.1' `
    '--server.port=8080' '--spring.profiles.active=public' '--academic.weixin.agent-enabled=true'
```

`public` profile 应用于 HTTPS 公网回源，开启代理转发头识别和 Secure 会话 Cookie。基础配置使用 HttpOnly 和 SameSite=Lax。保持回环绑定，由同一 Windows 主机上的连接器回源。

## 运行配置和数据

现机启动器从 `data/weixin/` 下的本地 JSON 读取配置。用运行任务的 Windows 用户配置 DPAPI 密文，由启动器解密后注入 Java 子进程。加密前的密钥从获授权的密钥管理渠道取得。环境变量名和字段结构如下。

| 本地配置来源 | 字段及环境变量 |
| --- | --- |
| `model.local.json` | `baseUrl`、`model`、`protectedApiKey` 对应 `ACADEMIC_AGENT_AI_BASE_URL`、`ACADEMIC_AGENT_AI_CHAT_MODEL`、`ACADEMIC_AGENT_AI_API_KEY` |
| `embedding.local.json` | 同名字段对应 `ACADEMIC_EMBEDDING_BASE_URL`、`ACADEMIC_EMBEDDING_MODEL`、`ACADEMIC_EMBEDDING_API_KEY`。Workers AI 设置见 [README](../README.md#课程知识库向量服务) |
| `admin.local.json` | `username`、可选 `rates` 对应 `ACADEMIC_ADMIN_USERNAME`、`ACADEMIC_AI_RATES_JSON`。启用公网注册前须核实管理员账号的归属 |

如需设置主模型回退值，通过同一运行环境提供 `ACADEMIC_AI_BASE_URL`、`ACADEMIC_AI_API_KEY` 和 `ACADEMIC_AI_CHAT_MODEL`。同一个主模型处理文字、图片和工具调用。用户在应用里保存的主模型配置由工作台管理。运行身份和目录保持固定，确保 AI 和微信配置能在重启后解密。

- H2 文件为项目根目录下的 `data/academic.mv.db`。账号、课程资料、工作区附件及微信相关业务数据在数据库中。禁止两个进程同时打开生产库。
- 微信状态默认在 `data/weixin/`。凭据解密依赖原有 `credential.key`，如果设置了 `ACADEMIC_WEIXIN_STATE_KEY`，须保留原密钥来源。微信机器人由应用主动出站轮询。
- Tunnel 令牌保存在 `%LOCALAPPDATA%\AcademicWorkbench\connector.token`，使用 ACL 限制为运行用户和 SYSTEM。连接器传入 `--token-file` 路径。数据库、微信密钥、启动器本地配置和令牌只放在受保护位置并排除在 Git 外。

## 分离部署前端

旧版 Java 独占 8082。迁移后让 Java 监听 8080，Caddy 在 8082 接收同机 Tunnel 请求，保留原有公网域名和回源地址。前端构建目录 `$build/frontend` 中的 `dist` 和 `Caddyfile` 为一组发布产物。每次将两者复制到新的独立版本目录，保留上一版供回滚。切换前验证配置。

```powershell
Set-Location -LiteralPath '<前端版本目录>'
caddy.exe validate --config Caddyfile
if ($LASTEXITCODE -ne 0) { throw '前端配置无效' }
caddy.exe run --config Caddyfile
```

将上面的工作目录和运行命令配置为独立的登录任务。仅在旧版 Java 释放 8082 后启动。此配置假设 Tunnel 已在边缘终止 HTTPS，回源仅监听本机。Caddy 直接提供静态资源，保持入口不缓存、版本化资源长期缓存，并将 `/api/*` 转发给 Spring Boot，流式回答及时刷出。不要将前端开发服务器暴露到公网。

## 配置公网入口

首次搭建或迁移时，在 Cloudflare 目标账号创建专用的远程管理 Tunnel。为 `study.harmon.lol` 添加 Published application，服务 URL 为 `http://127.0.0.1:8082`。在 DNS 中确认该子域为代理 CNAME，指向该 Tunnel 的 `<TUNNEL_ID>.cfargotunnel.com`。在启用路由前确认没有已有记录会被覆盖。配置仅匹配该主机名和明文 HTTP 的 308 重定向，并等待边缘证书生效。

在 Windows 连接器任务中运行下列命令。启动前需允许到 Cloudflare 的出站 7844，Java 端口留在本机回环。

```powershell
$runtime = Join-Path $env:LOCALAPPDATA 'AcademicWorkbench'
& cloudflared.exe tunnel --no-autoupdate --metrics 127.0.0.1:25082 `
    --logfile (Join-Path $runtime 'connector.log') run `
    --token-file (Join-Path $runtime 'connector.token')
```

以部署用户创建三个独立的 Windows 登录触发任务，分别执行配置好环境的 Java 启动器、Caddy 和连接器命令。任务已在运行时保持单实例，异常退出后可由计划任务重试。新装机器须填入实际可执行文件的绝对路径。公网注册与登录由应用提供，保持相关页面和接口可达。

[Cloudflare Tunnel 设置](https://developers.cloudflare.com/tunnel/get-started/) · [连接器运行参数](https://developers.cloudflare.com/tunnel/reference/run-parameters/) · [单主机重定向配置](https://developers.cloudflare.com/rules/url-forwarding/single-redirects/create-api/)

## 发布、备份与回滚

1. 先完成固定提交的构建和测试。保留当前 Java 启动配置与可运行 JAR。进入维护窗口后停止 Java 任务，确认监听已关闭、Java 子进程已退出、数据库没有写入者，再对 H2 和微信状态备份。
2. 将数据库、必要的微信状态和配套密钥放入受保护的备份。保持本地模型配置与原 Windows 用户的解密条件。现机的 `backup-*` 位于运行目录，使用用户作用域 DPAPI，并在备份时核对了解密前后的哈希。异机恢复须另做独立可解密的加密备份，密钥单独保管。用独立数据目录演练恢复，恢复实例关闭微信轮询。
3. 在运行目录临时保留上一版 JAR，将新文件复制到 `study-release.jar`。通过任务启动 Java，切换到配套的前端版本目录并启动或重启 Caddy，先查本机再查公网。连接器路由配置未变时，应用升级无需重建 Tunnel 或修改 DNS。
4. 如需回滚，先暂停本项目的公网入口或停止专用连接器任务，再停止 Java 任务并确认数据库已释放。停用当前 Caddy 任务，恢复上一版 JAR、前端目录和对应启动配置（回退单体版时由 Java 直接监听 8082），优先使用当前数据库。仅在确认数据不兼容或已损坏时才考虑恢复快照，并先保全上线后新增数据。内外网复验通过后恢复公网入口。

## 验收

```powershell
Get-ScheduledTask -TaskName 'AcademicWorkbench-Study-*' | Select-Object TaskName,State
curl.exe --noproxy '*' -fsS -o NUL http://127.0.0.1:8082/
curl.exe --noproxy '*' -fsS -o NUL http://127.0.0.1:8082/api/session/csrf
curl.exe --noproxy '*' -fsS -o NUL http://127.0.0.1:25082/ready
curl.exe -sS -o NUL -w '%{http_code} %{redirect_url}\n' 'http://study.harmon.lol/?verify=tunnel'
curl.exe -fsS -o NUL -w '%{http_code}\n' https://study.harmon.lol/
```

- 预期本机与 HTTPS 均响应 200，HTTP 返回 308 且保留查询参数。检查 `/api/session/csrf` 的会话 Cookie 含 `Secure`、`HttpOnly` 和 `SameSite=Lax`，避免在日志中留下 Cookie 值。
- 使用获准的两个测试账号验证公开注册、登录、退出和账号隔离。匿名访问管理接口应返回 401，普通账号应返回 403。
- 用同一发布包在隔离数据库验证上传边界。已验收版本对 90,000,000 字节文件返回 201，多 1 字节返回 413。公网需要另测课程资料上传和下载，并检查没有被上游提前拦截。当前 Free 套餐代理请求体上限为 100 MB。 [Cloudflare 请求体限制](https://developers.cloudflare.com/support/troubleshooting/http-status-codes/4xx-client-error/error-413/)
- 用获准的微信测试账号完成扫码、收发、工作区隔离和重启后恢复。首次发布确认了应用启动，真实微信收发尚未验收。
