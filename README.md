<div align="center">
  <h1>知帧 · FrameMind</h1>
  <p>长视频 → 结构化知识 · 可检索 · 可追溯 · 可追问</p>
  <p>
    <a href="https://github.com/linyanzhi591-afk/FrameMind/stargazers"><img src="https://img.shields.io/github/stars/linyanzhi591-afk/FrameMind?style=flat-square" alt="Stars"></a>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot">
    <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
    <img src="https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square" alt="MySQL">
    <img src="https://img.shields.io/badge/Redis-7-DC382D?style=flat-square" alt="Redis">
    <img src="https://img.shields.io/badge/RocketMQ-5.3-D77310?style=flat-square" alt="RocketMQ">
    <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
    <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT"></a>
  </p>
</div>

## 这是什么

知帧（FrameMind）是一个把长视频变成「可查、可问、可回看」知识的 Video Agent。

上传课程录像或导入在线视频链接，输入「总结二叉树遍历并出三道自测题」，即可生成结构化分析结果。结果中的时间戳可定位原视频，便于核对结论；还可以检索视频证据，或结合当前视频上下文继续追问。

核心矛盾在于：长视频天然耗时长、烧资源、模型调用贵。知帧的全部设计都在解这个矛盾。

## 当前功能与使用流程

1. **登录或注册**：在网页右上角创建账号并登录，查看自己的视频资料库。
2. **导入视频**：支持选择或拖入 MP4、MOV、MKV、AVI、WebM、M4V 文件，也可粘贴在线视频链接。本地上传展示进度，支持取消、失败后继续上传；链接是否可下载取决于 yt-dlp、站点限制与登录态。
3. **管理资料库**：按视频名称搜索、查看处理状态、删除视频；处理完成后可下载音频或提取文字，转写结果支持复制和导出文本。
4. **打开分析工作区**：选择自动、通用、学习、审查或创作模式，填写分析目标，也可使用预设目标。任务阶段通过 SSE 更新，关闭面板后任务仍在服务端继续。
5. **核对与追问**：在工作区播放原视频，点击分析结果的时间戳回看；输入关键词定位讲解、字幕、PPT 或代码相关证据，再继续追问。分析结果支持复制和导出 Markdown。

浏览器侧边栏入口见 [Chrome 扩展说明](extension/README.md)。扩展复用后端服务，目前不提供网页端的本地分片上传与追问功能。

## 它怎么工作

```
视频上传 → 分片+断点续传 → RocketMQ 异步消费 → 双分支抽取（ASR + OCR）
    → 时间轴融合为 VideoContext → 混合检索召回证据 → AgentLoop（规划→生成→校验）
    → 每条结论绑定时间戳 → SSE 推送结果 → 可继续追问
```

### 四个关键设计

**1. 提交即走，不阻塞用户**

上传走 5MB 分片 + Redis 断点记录，分析任务进 RocketMQ 队列，接口立刻返回 202。用户不用盯着等，弱网断了能续传。Redisson 按「内容指纹 + 目标」加锁，同一个任务不会被重复消费烧钱。

**2. 语音和画面双路并行，单路挂了照样跑**

FFmpeg 把音频切 60 秒片段送 ASR，同时检测场景变化抽关键帧送 OCR。两路用独立线程池并行，相邻画面用感知哈希去重。ASR 挂了 OCR 还在跑，反过来也一样——最后融合成统一的 `VideoSegment`，不依赖哪个模型的输出格式。

**3. 结论不能空口无凭**

AgentLoop 分三个角色：Planner 拆任务、Executor 出结论、Critic 检查覆盖度和时间戳证据。Critic 不通过就按缺失内容定向补检索，最多两轮——既给修正机会，又用轮次上限卡住成本。最终每条结论都能追溯到视频里的某一帧、某一句话。

**4. 长视频分段检索，断了能恢复**

每 5 分钟生成片段摘要 + 关键词 + Embedding，用关键词匹配和 Qdrant 语义召回选 TopK 证据。Qdrant 挂了就退化到本地关键词排序，不阻断主链路。Checkpoint 以 MySQL 为真源、Redis 为热缓存，进程崩了能从最近阶段恢复。

## 技术选型

| 层 | 选了什么 | 为什么 |
| :--- | :--- | :--- |
| 前端 | Vue 3 + Vite + SSE + Marked | 分片上传、实时进度、安全渲染 Markdown 结果 |
| 后端 | Java 21 + Spring Boot 3.5.9 + Undertow + MyBatis-Plus | 鉴权、媒体归属校验、任务编排 |
| 异步 | RocketMQ 5.3 + Redis 7 + Redisson | 削峰、热缓存、限流锁、消费幂等 |
| 存储 | MySQL 8 + MinIO + Qdrant | 业务数据、视频对象、向量检索 |
| 音视频 | FFmpeg + Tesseract | 音频切分、关键帧 OCR |
| AI | LangChain4j + DeepSeek + TeleSpeech ASR + BGE-M3 | Agent 推理、语音识别、文本向量化 |
| 部署 | Docker Compose | 一条命令拉起全部中间件 |

## 跑起来

### 前置条件

| 需要 | 版本 | 干什么用 |
| :--- | :--- | :--- |
| JDK | 21 | 后端 |
| Node.js | 22 | 前端构建 |
| Docker | Compose v2 | 拉中间件 |
| FFmpeg | 终端可调用 | 音频切分、关键帧 |
| Tesseract | 装 `chi_sim` + `eng` | 中英文 OCR |
| yt-dlp | 可选 | 解析在线视频链接 |

### 配置准备

在项目根目录将 `.env.example` 复制为 `.env`，填写 `SILICONFLOW_API_KEY`，并替换 MySQL、Redis、MinIO、Qdrant 的示例密码。首次初始化数据库时，`DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致；默认数据库端口为 `3307`，Qdrant HTTP 端口为 `16333`。

### Windows 启动

配置完成后，在项目根目录双击 `启动知帧.bat`，或执行：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-windows.ps1
```

脚本会读取根目录 `.env`，检查 Docker、Java、Node 命令，尝试启动 Docker Desktop 并等待 Linux 引擎就绪，拉起中间件；缺少前端依赖时执行 `npm ci`。随后打开后端终端，等待 `/health` 返回就绪，再启动前端并打开浏览器。首次缺少 `.env` 时会复制模板并退出，填写后需重新运行。

请提前安装 FFmpeg、Tesseract 及所需语言包，链接导入还需 yt-dlp。Windows 脚本目前没有 Bash 脚本中的 RocketMQ 卷权限修正与显式建主题步骤；首次启动如遇 Broker 退出或分析任务不消费，见下方排错说明。

### Linux / macOS 启动

```bash
# 1. 拷配置，填密钥
cp .env.example .env
#   至少改：DB/Redis/MinIO/Qdrant 密码 + SILICONFLOW_API_KEY

# 2. 拉中间件并初始化 RocketMQ 分析主题
./scripts/dev-up.sh

# 3. 在另一个终端，从项目根目录加载配置并启动后端
set -a
source .env
set +a
cd server && ./mvnw spring-boot:run
#   默认 http://localhost:9090，curl http://localhost:9090/health 确认

# 4. 再开一个终端，从项目根目录启动前端
cd client && npm ci && npm run dev
#   默认 http://localhost:5173
```

`dev-up.sh` 负责中间件、卷权限处理、健康检查和分析主题创建，不会启动前后端。它加载的环境变量不会传回调用它的终端，因此后端启动前仍需执行上面的 `source .env`；前端 Vite 会读取根目录 `.env`。

只想看前端工作台不跑后端？在 `client/` 执行 `npm ci`、`npm run dev`，打开 `http://localhost:5173/?demo` 使用内置示例数据。该模式用于展示界面与交互，不代表真实视频处理或 AI 分析已经完成。

### 在线视频下载

`YTDLP_PATH` 指定 yt-dlp 命令或可执行文件路径，`FFMPEG_DIR` 可指定 FFmpeg 所在目录。需要登录态的站点可配置 `YTDLP_COOKIES`（cookie 文件路径）或 `YTDLP_COOKIES_FROM_BROWSER`（例如 `chrome`）；两者同时设置时文件配置优先，修改后重启后端。

链接下载优先选择 H.264/AVC + AAC，并优先尝试不超过 1080p、30fps 的视频，再逐级回退到其他可用规格。下载临时文件位于后端工作目录的 `target/url-downloads/`；这些策略不能保证所有站点链接都可下载。

### 默认 LLM

`deepseek-ai/DeepSeek-V3.2`，通过硅基流动调用。`LLM_TIMEOUT_SECONDS` 默认 300 秒，避免长视频证据分析过早超时。改了模型或超时要重启后端。

### 中间件只听本机

默认全部绑定 `127.0.0.1`，不暴露到局域网。要远程部署再改 `SERVER_ADDRESS` + 反向代理。

### 排错速查

| 现象 | 怎么办 |
| :--- | :--- |
| 连不上 MySQL/Redis | `docker compose --env-file .env ps` 看健康状态，核对 `.env` 密码 |
| 页面说连不上后端 | 先 `curl /health`，再看 `VITE_DEV_PROXY_TARGET` |
| 解析报命令不存在 | 确认 `ffmpeg`、`tesseract` 在 PATH，或设 `FFMPEG_DIR`、`OCR_COMMAND` |
| AI 返回 401 | 检查 `SILICONFLOW_API_KEY` 和模型名，改完重启 |
| 链接导入失败或站点返回 HTTP 412 | 确认 yt-dlp 可执行、链接可访问；需要登录态时配置 cookie，检查服务端 `target/url-downloads/` 写入权限 |
| RocketMQ Broker 退出或任务一直等待 | 查看 `docker compose --env-file .env logs --tail 80 rmqbroker`；检查存储卷写权限、Broker 注册和分析主题。Bash 启动脚本包含权限初始化及主题创建步骤 |
| Maven 报 `maven-default-http-blocker` | `./mvnw -s .mvn/central-settings.xml spring-boot:run` 绕过失效镜像 |

### 停服务

```bash
docker compose --env-file .env down
```

不删数据卷。要完全重置：`down --volumes` + 手动清 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data`。

上述命令只停止中间件；前后端需在各自终端按 `Ctrl+C` 停止。重置数据会丢失已有记录和文件，日常停服务无需执行。

## 代码在哪

```
FrameMind/
├── client/       # Vue 3 工作台（上传、进度、结果展示、追问）
├── server/       # Spring Boot（鉴权、媒体、任务编排、AgentLoop、消费者）
├── extension/    # 浏览器扩展，可选入口
├── docs/alpha-sprint/ # Alpha 冲刺博客、答辩材料与验证说明
├── rocketmq/     # Broker 配置
├── scripts/      # 开发脚本
├── 启动知帧.bat   # Windows 启动入口
├── .env.example  # 配置模板
└── docker-compose.yml
```

Alpha 材料入口见 [冲刺作业材料说明](docs/alpha-sprint/README.md)。其中的冲刺日期、每日进展与投入数据为回顾性重构，具体口径与验证边界以该目录说明为准。

## 团队

**五等分的计科队**

| 学号 | 姓名 | 角色 |
| :--- | :--- | :--- |
| 3124007214 | 陈建志 | 需求与项目协调 |
| 3124004160 | 陈信儒 | 交互与前端 |
| 3124004184 | 肖琳瀚 | 后端与数据库 |
| 3124004159 | 陈康泓 | 原型与交互 |
| 3124004050 | 陈憬乐 | 测试与发布验证 |

## License

MIT，见 [LICENSE](LICENSE)。
