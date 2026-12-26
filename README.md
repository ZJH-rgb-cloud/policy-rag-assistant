# 政策智能问答系统（Policy RAG Assistant）

> 面向政策文档的检索增强问答系统：支持**云端 / 本地双线路 A/B 对比**、**Redis 问答缓存**、**JWT 登录鉴权（USER/ADMIN 角色 + 会话按用户隔离）**，并额外提供「仅本地 / 自动 / 联网」三级路由的**智能助手**。

后端 Spring Boot 3.3.5（JDK 21）+ MyBatis + MySQL 8 + Redis + Qdrant，前端 Vue 3 + Vite。支持 PDF 上传与纯文本入库，问答结果附来源片段；自动/联网模式下未入库的问题可交给大模型知识、免费天气接口或联网搜索兜底。

| 登录页 | 智能助手（会话侧栏 + 逐字输出） | A/B 评测可视化 |
|---|---|---|
| ![登录](docs/images/login.png) | ![助手](docs/images/assistant.png) | ![评测](docs/images/eval.png) |

## 核心功能

| 模块 | 说明 | 实现要点 |
|---|---|---|
| 文档入库与检索 | 上传 PDF 或粘贴纯文本 → 分块 → 向量化 → 写入 Qdrant → 检索 top3 生成回答 | PDFBox 解析；`TextSplitter` 按 500 字 / 重叠 100 切块；bge-m3（1024 维）与 nomic-embed-text（768 维）分库存储 |
| 双线路 A/B 对比 | 线路 A：硅基流动云端（bge-m3 + Qwen2.5-7B）；线路 B：Ollama 本地（nomic-embed-text + qwen:7b） | 两条独立 Service + 两份 Qdrant 集合（`policy_docs` / `policy_doc_b`），前端一键切换 |
| 智能助手（三级路由） | `仅本地` / `自动`（默认） / `联网` 三种模式；答案带来源标签（本地 / 天气 / 联网 / 模型知识） | 自动模式先做本地检索并按 top1 相似度阈值分流；未命中时：天气→免费接口（Open-Meteo 主、wttr.in 备），政策/时效类→阿里云百炼原生接口联网搜索并附来源链接，其余→模型直答 |
| 多轮对话 | 同一会话携带最近 3 轮上下文；天气追问「那后天呢」会从历史回溯城市 | `chat_record.user_id + session_id` 按登录用户隔离归组；缺列由启动初始化器自动补齐 |
| 会话管理 | 历史会话列表、切换加载、删除会话、新建会话（只操作当前登录用户自己的会话） | `GET /api/assistant/sessions`、`DELETE /api/assistant/sessions/{id}`；userId 取自 JWT 不信任前端；前端逐字打字机展示（仅展示层） |
| Redis 问答缓存 | 仅本地 RAG 问答结果缓存 30 分钟，命中直接返回 | key = `rag:cache:线路:mode:问题哈希`；联网结果与模型直答**不缓存**；Redis 不可用时自动降级直连 |
| 登录鉴权 | 注册 / 登录 / 退出，PBKDF2 加盐哈希存储密码，JWT（HS256）2 小时有效；USER / ADMIN 两种角色（首个注册用户自动为管理员） | `AuthInterceptor` 拦截 `/api/**`、`/rag/**`、`/eval/**`（排除登录注册与健康检查）；会话按 `user_id` 隔离；`/eval/init`、`/eval/run`、`/eval/summary` 仅 ADMIN，且 `init` 还需 `confirm=true` 与前端二次确认；401 自动退回登录页 |
| A/B 评测与可视化 | 40 题受控评测集（32 可答 + 8 库外应拒答，8 篇文档），自动判分 Recall@3 / 正确率 / 拒答率 / P95 / 缓存命中率，导出 CSV/JSON 供页面展示 | 评测集 `eval/eval-dataset.json` + `EvalScorer` 可解释规则判分；A/B 灌同一份语料；`/eval/init` 需管理员 + `confirm=true`，`/eval/run`、`/eval/summary` 仅 ADMIN；`/eval/latest` 只读；面板含指标卡片、指标对比表、逐题耗时条形图、逐题判定与答案对比 |
| 工程化 | 统一返回结构、全局异常处理、参数校验、角色鉴权、外部调用超时与失败降级 | `GlobalExceptionHandler`（400/403/404/405/415/500 中文原因）、`@Valid`、`ForbiddenException`、`sendAsync().get(timeout)` 硬超时 |

## 系统架构

```
┌────────────────────────── Vue 3 + Vite (5173) ──────────────────────────┐
│  登录/注册   │  政策问答（线路 A/B、入库、缓存统计）  │  智能助手  │  A/B 评测 │
└──────────────┴──────────────────┬────────────────────┴─────┬──────┴────┬─────┘
                                  │ HTTP / JWT                │           │
                    ┌─────────────▼───────────────────────────▼───────────▼─────┐
                    │              Spring Boot 3.3.5 (8080)                      │
                    │  AuthInterceptor  →  Controller  →  Service                │
                    │                                                                
                    │  RagService(A)      OllamaRagService(B)      AssistantService│
                    │     │  bge-m3 + Qwen2.5-7B      │ nomic + qwen:7b  │ 路由判断    │
                    │     │                            │                  ├─ 本地 RAG   │
                    │  CacheService(Redis 6379)                         ├─ 天气工具   │
                    │     │                                              └─ 百炼联网   │
                    └─────┼───────────────┼──────────────────┬──────────────────────┘
                          ▼               ▼                  ▼
                   Qdrant 6333     Ollama 11434       硅基流动 / 阿里云百炼 / Open-Meteo
                   policy_docs     (可选，线路 B)       (外部 API，超时与降级保护)
                   policy_doc_b
                          │
                   MySQL policy_rag（doc_info / chat_record / sys_user）
```

**一次提问的路径（自动模式）**：向量化问题 → Qdrant top3 → 取最高相似度与阈值 0.55 比较 → 命中则把片段拼进提示词由模型基于原文作答（标「本地政策库」）；未命中则按问题类型分流到天气 / 联网 / 模型直答。每个答案都带 `route`、`routeLabel`、耗时与来源信息。

## 技术栈

- **后端**：Java 21、Spring Boot 3.3.5、Maven、MyBatis（注解 SQL）、MySQL 8.0、Redis 5+、Qdrant 1.x、PDFBox、JUnit 5（8 个测试类 / 38 个用例，Mockito）
- **模型服务**：硅基流动（`BAAI/bge-m3`、`Qwen/Qwen2.5-7B-Instruct`）、阿里云百炼（`qwen-plus-latest`，原生联网搜索）、Ollama（`nomic-embed-text`、`qwen:7b`，可选）
- **前端**：Vue 3（`<script setup>`）、Vite 6、axios
- **鉴权**：PBKDF2 密码哈希 + JWT（HS256）
- **部署 / CI**：Docker Compose（MySQL + Redis + Qdrant + 后端 + Nginx 前端）、GitHub Actions（`mvn test` + `npm run build`）

## 快速开始

### 方式一：Docker Compose 一键启动（推荐，无需本机装 MySQL / Redis / Qdrant）

```bash
cp .env.example .env      # 填写 MYSQL_PASSWORD、JWT_SECRET，按需填 SILICONFLOW_API_KEY / BAILIAN_API_KEY
docker compose up -d --build
docker compose logs -f backend   # 看到 Started PolicyRagBackendApplication 即就绪
```

- 前端：`http://localhost`（默认 80，可在 `.env` 改 `FRONTEND_PORT`）；后端：`http://localhost:8080`（`BACKEND_PORT`）。Nginx 已把 `/api`、`/rag`、`/eval` 反代到后端，并把评测超时放宽到 30 分钟。
- MySQL 首次启动会自动执行 `backend/sql/schema.sql` 建库建表；`sys_user` 等由后端启动时自动补齐。数据分别落在 `mysql_data` / `qdrant_data` 数据卷。
- Redis 仅作问答缓存：Compose 中已关闭 RDB/AOF 持久化（`--save "" --appendonly no`），无需额外配置。
- 线路 B：默认让容器通过 `host.docker.internal:11434` 访问**宿主机已启动的 Ollama**。也可以 `docker compose --profile ollama up -d` 在容器里跑 Ollama，然后把 `.env` 的 `OLLAMA_HOST` 改成 `http://ollama:11434`，并拉取模型：
  ```bash
  docker compose exec ollama ollama pull nomic-embed-text
  docker compose exec ollama ollama pull qwen:7b
  ```
- 停止：`docker compose down`；连同数据卷一起清空：`docker compose down -v`（会删库和向量，慎用）。
- 说明：本仓库的 Compose 文件已做 YAML 语法与配置审查，但开发机未安装 Docker，**尚未在容器里实际拉起验证**；首次使用若遇镜像拉取失败或端口冲突，按 `docker compose logs` 排查即可。

### 方式二：本机手动启动（开发 / 答辩本机）

#### 1. 前置依赖

| 组件 | 版本/端口 | 是否必需 |
|---|---|---|
| JDK | 21 | 必需 |
| Maven | 3.9+ | 必需 |
| MySQL | 8.0，3306 | 必需 |
| Redis | 6379（无密码即可） | 必需（不可用时缓存自动降级，不影响问答）；仅作缓存，建议 `save ""` 且 `stop-writes-on-bgsave-error no`，避免 RDB 写盘失败导致拒写 |
| Qdrant | 6333 | 必需（集合首次入库自动创建） |
| Node.js | 20+ | 前端构建 |
| Ollama | 11434，模型 `nomic-embed-text`、`qwen:7b` | 仅线路 B 需要 |

#### 2. 初始化数据库

```bash
mysql -uroot -p < backend/sql/schema.sql
```

`schema.sql` 会创建 `policy_rag` 库以及 `doc_info`、`chat_record` 两张表；`sys_user` 表及其 `role` 列、`chat_record.user_id` 列与索引由后端启动时的 `SchemaInitializer` 自动创建/补齐，无需手工执行。

> **角色约定（2026-12-26 新增）**：全新部署时**第一个注册的账号自动成为 `ADMIN`**，之后注册的都是 `USER`。
> 已有旧库升级时启动即自动加列；如需指定已有账号为管理员：`UPDATE sys_user SET role='ADMIN' WHERE username='demo01';`
> 历史 `chat_record` 的 `user_id` 为 NULL 时不会出现在任何人的会话列表，可按需回填为对应账号 id。

#### 3. 配置密钥（不要写进代码）

`backend/src/main/resources/application.yml` 中所有敏感项均为环境变量占位符：

| 环境变量 | 用途 |
|---|---|
| `MYSQL_PASSWORD` | MySQL 密码（用户名默认 `root`） |
| `SILICONFLOW_API_KEY` | 硅基流动 API Key（线路 A 的 Embedding + 对话） |
| `JWT_SECRET` | JWT 签名密钥（≥32 字节随机串） |
| `BAILIAN_API_KEY` | 阿里云百炼 API Key（智能助手的直答 + 联网搜索） |

> 可选覆盖（都有本机默认值，Docker Compose 会自动传入）：`MYSQL_URL`、`MYSQL_USERNAME`、`REDIS_HOST`、`REDIS_PORT`、`QDRANT_HOST`、`QDRANT_PORT`、`QDRANT_B_HOST`、`QDRANT_B_PORT`、`OLLAMA_HOST`。

Linux / macOS：

```bash
export MYSQL_PASSWORD=...
export SILICONFLOW_API_KEY=...
export JWT_SECRET=$(openssl rand -hex 32)
export BAILIAN_API_KEY=...
```

Windows PowerShell：

```powershell
$env:MYSQL_PASSWORD="..."; $env:SILICONFLOW_API_KEY="..."; $env:JWT_SECRET="..."; $env:BAILIAN_API_KEY="..."
```

也可以自行新建 `application-local.yml`（已被 `.gitignore` 忽略）覆盖对应字段。

#### 4. 启动

```bash
# 后端（8080）
cd backend
mvn -DskipTests package
java -jar target/policy-rag-backend-0.0.1-SNAPSHOT.jar

# 前端（5173，代理 /api /rag /eval 到 8080）
cd frontend
npm install
npm run dev
```

浏览器打开 `http://localhost:5173`，注册账号或登录后即可使用。

> 天气工具走 Open-Meteo / wttr.in，免费无需 Key；首次入库或首次提问时会调用外部接口，请确保网络可访问硅基流动、阿里云百炼。

## 测试与 CI

后端单元测试**不依赖** MySQL / Redis / Qdrant / 网络 / 任何 API Key，直接 `mvn test` 即可（38 个用例，约 2 秒）：

```bash
cd backend
mvn test
```

| 测试类 | 用例数 | 覆盖内容 |
|---|---|---|
| `JwtUtilTest` | 5 | 签发/解析、payload 篡改、错误密钥、过期、格式错误 |
| `PasswordHasherTest` | 4 | PBKDF2 哈希格式、正确/错误密码、随机盐、损坏格式不抛异常 |
| `IntentRouterTest` | 6 | 天气/联网/直答路由顺序、多轮天气追问、日期偏移、城市提取 |
| `TextSplitterTest` | 4 | 空文本、单块、长文本 500/100 重叠切分、按长度切块与非法参数 |
| `CacheServiceTest` | 6 | key 组成、A/B 线路与模式隔离、问题空白归一化、空答案不缓存、Redis 故障降级 |
| `EvalScorerTest` | 7 | NFKC 归一化、拒答正则真/假例、要点覆盖同义词、Recall@3 严格前 3 位、最近秩 P95、round4 |
| `EvalDatasetTest` | 4 | 真实评测集加载校验（8 文档 / 40 题 / 32+8）、重复 key、引用不存在文档、应拒答题误配字段 |
| `EvalServiceTest` | 2 | 汇总指标（正确率/拒答率/P95/冷热缓存/对比差值、错误样本不计延迟）、空列表 |

**GitHub Actions**：`.github/workflows/ci.yml` 在 push 到 `main` 与 PR 时自动执行两个任务：
- `Backend · JUnit`：JDK 21 + `mvn -B test`
- `Frontend · Build`：Node 20 + `npm ci` + `npm run build`

## 配置说明（application.yml）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `siliconflow.llm-model` / `embedding-model` | `Qwen/Qwen2.5-7B-Instruct` / `BAAI/bge-m3` | 线路 A 模型 |
| `ollama.llm-model` / `embed-model` | `qwen:7b` / `nomic-embed-text` | 线路 B 模型 |
| `qdrant.collection-name` / `qdrant-b.collection-name` | `policy_docs` / `policy_doc_b` | 两条线路独立集合 |
| `spring.datasource.url` / `spring.data.redis.host` / `qdrant.host` / `ollama.host` | `localhost`（各端口见 yml） | 均可用环境变量覆盖（见「配置密钥」下方说明），Docker Compose 已覆盖为服务名 |
| `app.jwt.expire-minutes` | `120` | token 有效期 |
| `app.cache.ttl-minutes` | `30` | Redis 缓存有效期 |
| `app.assistant.model` | `qwen-plus-latest` | 智能助手模型 |
| `app.assistant.local-top-score` | `0.55` | 自动模式判定“本地命中”的相似度阈值 |
| `app.assistant.history-turns` | `3` | 多轮对话携带的历史轮数 |

## 接口概览

完整的请求/响应示例、错误码与鉴权范围见 **[接口文档](docs/接口文档.md)**。主要接口：

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| POST | `/api/auth/register`、`/api/auth/login` | 否 | 注册 / 登录，返回 JWT |
| POST | `/rag/loadDoc` | 是 | 线路 A 纯文本入库 |
| POST | `/rag/ask` | 是 | 线路 A 问答 |
| POST | `/api/document/upload` | 是 | 线路 A 上传 PDF 并入库 |
| POST | `/rag/b/ingest`、`/rag/b/chat` | 是 | 线路 B 入库 / 问答 |
| GET | `/rag/cache/stats`、DELETE `/rag/cache` | 是 | 缓存统计 / 清空 |
| GET | `/eval/latest`、`/eval/search` | 是（登录） | 最近评测结果（只读）/ 单条检索（只读） |
| GET | `/eval/init?confirm=true` | 是（管理员 + 二次确认） | 重置 A/B 测试库并灌入 8 篇评测文档（破坏性，必须 `confirm=true`） |
| GET | `/eval/run`、`/eval/summary` | 是（管理员） | 跑 40 题×A/B 批量评测并导出 CSV/JSON / 同链路仅返回汇总指标 |
| POST | `/api/assistant/chat` | 是 | 智能助手提问（`sessionId`、`question`、`mode`；记录归属当前用户） |
| GET | `/api/assistant/sessions`、`/api/assistant/history` | 是 | 当前用户的会话列表 / 会话历史 |
| DELETE | `/api/assistant/sessions/{sessionId}` | 是 | 删除当前用户的会话（不会影响他人同名会话） |

## 项目结构

```
policy-rag-assistant
├── docker-compose.yml                  # MySQL + Redis + Qdrant + 后端 + Nginx 前端（可选 Ollama profile）
├── .env.example                        # Compose / 本机环境变量模板（复制为 .env）
├── .github/workflows/ci.yml            # CI：后端 mvn test + 前端 npm run build
├── backend
│   ├── Dockerfile                      # 多阶段：Maven 构建 → JRE 21 运行
│   ├── pom.xml
│   ├── sql/schema.sql                  # 建库建表脚本
│   └── src
│       ├── main
│       │   ├── java/com/policy/rag
│       │   │   ├── PolicyRagBackendApplication.java
│       │   │   ├── common/             # Result、GlobalExceptionHandler、ForbiddenException
│       │   │   ├── config/             # 拦截器、WebMvc、各 Properties、SchemaInitializer
│       │   │   ├── controller/         # Auth / Document / Chat / Rag / RagB / Eval / Assistant / Test
│       │   │   ├── dto/                # 请求与响应 DTO（含 EvalDataset / EvalRecord）
│       │   │   ├── entity/             # DocInfo / ChatRecord / SysUser
│       │   │   ├── mapper/             # MyBatis 注解 SQL
│       │   │   ├── service/            # RagService / OllamaRagService / CacheService / EvalService / EvalScorer / AssistantService / IntentRouter
│       │   │   └── util/               # SiliconFlowClient / OllamaClient / BailianClient / WeatherClient / QdrantClient / JwtUtil / PasswordHasher / TextSplitter ...
│       │   └── resources/
│       │       ├── application.yml     # 敏感项与主机名均为环境变量占位（带本机默认值）
│       │       └── eval/eval-dataset.json  # 40 题评测集（8 篇文档）
│       └── test/java/com/policy/rag     # 8 个测试类 / 38 个 JUnit 用例
├── frontend
│   ├── Dockerfile                      # Node 构建 → Nginx 托管
│   ├── nginx.conf                      # 静态资源 + /api /rag /eval 反向代理（超时 30 分钟）
│   ├── src/App.vue                     # 政策问答（含 A/B 评测面板）/ 智能助手
│   ├── src/api.js                      # axios 封装 + token 注入 + 401 处理
│   └── src/style.css                   # 红金主题
└── docs
    ├── 接口文档.md
    └── images/                         # 界面截图
```

## 设计取舍与踩坑记录

这一部分是开发过程中真实遇到并解决的主要问题：

| 问题 | 原因 | 解决 |
|---|---|---|
| `/eval/run` 长时间卡死 | `HttpClient` 的 connect/request 超时对某些阻塞读不生效 | 改用 `sendAsync(...).get(timeout)` 做硬超时，固定 HTTP/1.1，失败重试一次 |
| 评测跑完页面不刷新 | 拿到 `/eval/run` 结果后没有重新拉 `/eval/latest` | 前端 `runEval` 串行 `await` 刷新；后端把最近一次结果落盘 `rag_eval_last.json` |
| 不同模式缓存互相干扰 | 同一问题在“仅本地”和“自动”下都命中同一 key | 缓存 key 加入 `mode` 维度；联网结果与模型直答不缓存，避免缓存时效性内容 |
| 天气追问“那后天呢”被模型直答 | 路由规则只检查当前句中是否含天气词 | 增加追问正则，并从同一会话历史中回溯城市；`dayOffset` 支持今天/明天/后天 |
| 百炼兼容接口联网后拿不到来源链接 | OpenAI 兼容模式不返回搜索来源 | 联网走百炼原生接口，读取 `search_info.search_results`（标题/链接/站点） |
| 一键逐字输出后页面不更新 | 直接改刚 push 进数组的原始对象，不触发 Vue 响应式 | 改为修改数组里的代理对象，并配合光标动画与自动滚动 |
| 接口出错时前端只看到 500 白页 | Controller 直接抛 `RuntimeException` | 新增 `@RestControllerAdvice` 统一输出 `{code,msg,data}`，配合 `@Valid` 参数校验 |
| 普通用户能看到并删除所有人的助手会话 | 会话只按 `session_id` 查询，没记录归属，`/eval/**` 也免登录 | 2026-12-26：`chat_record` 加 `user_id`，所有查询/删除按 JWT 里的 userId 过滤；`/eval/**` 纳入登录，`init/run/summary` 仅 ADMIN，`init` 还要 `confirm=true` + 前端二次确认 |
| 同机另一个 MySQL 抢占 3306 导致登录失败 | 两个 MySQL 都默认 3306/33060，启动脚本只看端口不认实例 | 学习库 MySQL 改 3307/33070；桌面启动脚本按 `mysqld.exe` 路径判断归属，端口检测改 `findstr /C:":3306 "`（避免匹配 33060） |
| 评测时热缓存命中率全是 0 | Redis RDB `BGSAVE` 失败后进入 `MISCONF` 状态，拒绝一切写入，`[缓存] Redis 写入失败` 刷屏 | 问答缓存是可丢弃数据：改为不持久化（`save ""`、`stop-writes-on-bgsave-error no`）并重启 Redis；重跑后冷命中 0%、热命中 100% |
| 首轮评测应拒答题被误判 | 最初用「未提及」等子串匹配，把「没有直接提到」漏判、把正常业务表述误伤 | 改为归一化文本上的正则规则（允许「没有/并未/未 + 明确/直接… + 提及/提供/规定…」等常见语式），并保留 CSV 人工打分列抽检 |
| 评测判分口径不透明 | 旧版 6 题靠人工打 0/1 分，无法复现，指标也只有平均耗时 | 重建为 40 题评测集 + 规则判分（Recall@3 / 要点覆盖 / 拒答率 / P95 / 冷热缓存），CSV 留人工复核列；`/eval/latest` 只读，旧格式提示重跑 |
| PDF 解析为空 | 只使用 PDFBox 抽文本，扫描件无文本层 | 已知限制，见下方「局限与改进方向」 |

## 评测结果说明（40 题自动评测，2026-12-26 重建）

> 一句话：**本套 40 题上 A 线 100%、B 线 82.5%**；但这是 8 篇自建语料 + 规则判分 + 单次运行的结果，只能用于回归观察与论文对比，不代表通用政策问答准确率。

**评测集**：`backend/src/main/resources/eval/eval-dataset.json`（`policy-rag-eval-v1`）
- 8 篇自建政策文档（每篇 ≤300 字，保证 1 个切片），两线灌入同一份语料；
- 40 题 = 32 道可答（25 单点事实 + 7 多要点条件）+ 8 道库外应拒答；
- 每题携带 `expectedDocs`（期望命中的文档 key）与 `requiredFacts`（关键要点组，组内用 `|` 分隔同义表达）。

**判分规则（可解释，不调 LLM 裁判）**：
- **答案正确**：可答题未判拒答，且所有要点组至少命中一个同义表达；
- **拒答**：NFKC 归一化（全半角/大小写/空白标点统一）后用 5 条正则识别「无法回答 / 没有提及 / 未明确 / 不得编造」等话术；
- **Recall@3**：期望文档 key 出现在检索前 3 个文档中的比例；
- **耗时**：检索 = 问题向量化 + Qdrant top3；生成 = 模型调用；仅统计成功样本；P95 用最近秩法（nearest-rank）；错误样本按答错计；
- **缓存**：跑批前清空缓存并逐题探测（冷命中应≈0）；答完写缓存；全部跑完后再同题读回比对（热命中）；最后再清一次，避免评测答案污染线上缓存。

**本轮实测**（2026-12-26 17:25，40 题 × A/B，耗时约 431 秒，错误 0）：

| 指标 | 线路 A（硅基流动远程） | 线路 B（Ollama 本地） |
|---|---|---|
| Recall@3（32 道可答） | **100%**（32/32） | 93.75%（30/32） |
| 答案正确率（32 道可答） | **100%**（32/32） | 93.75%（30/32） |
| 要点覆盖率 | 100% | 93.75% |
| 正确拒答率（8 道库外题） | **100%**（8/8） | 37.5%（3/8） |
| 可答题误拒率 | 0% | 0% |
| 综合正确率（答对 + 正确拒答） | **100%**（40/40） | 82.5%（33/40） |
| 平均检索耗时 | 1146 ms | 56 ms |
| 平均生成耗时 | 8252 ms | 1309 ms |
| 平均总耗时 | 9398 ms | **1365 ms** |
| 总耗时 P50 / P95 | 6735 ms / 19619 ms | **1094 ms / 2861 ms** |
| 冷缓存命中率 / 热缓存命中率 | 0% / 100% | 0% / 100% |
| 错误数 | 0 / 40 | 0 / 40 |

**怎么如实读这些数字**：
- A 线 100% 只说明在这 8 篇合成文档、40 道题和规则判分口径下，bge-m3 检索 + Qwen2.5-7B-Instruct 能覆盖这组题；**不是通用政策问答准确率**，也不能外推到真实用户的模糊提问。
- B 线 2 道答错：Q11 没答出「分两年等额发放」（召回对了但答案跑偏）、Q18 把最高 100 万说成 20 万；另有 Q23 top3 未召回 `zscq` 却凭模型记忆答对——所以必须同时看 Recall@3，不能只看答案正确率。
- 8 道库外题 B 线只拒答对 3 题（Q34/Q35/Q36），其余 5 题给出了编造或猜测性答案（例如编造南山区补贴政策、受理部门、到账时间），说明本地 qwen:7b 的「不知道就说不知道」能力不足；A 线 8 题全部识别为库外并拒答。
- 延迟：B 线平均总耗时约为 A 线的 **14.5%**（1365ms vs 9398ms），但 A 线走远程 API 抖动大（本轮出现 1 次硅基流动 `/chat/completions` 超时，客户端重试后成功，故 errorCount 仍为 0），P95 达 19.6 秒；B 线本地稳定（P95 2.86 秒）。A/B 同时改变了 embedding、生成模型和部署方式，**不是控制变量实验**。
- 规则判分有边界：要点同义表达表是人工预设，换述可能漏判；拒答正则可能漏判「通常是…」这类软编造（本轮已按此从严判定）或误伤正常业务表述。CSV 的 `aScore` / `bScore` 两列留空，供人工抽检复核。
- 样本只有 40 题且为单次运行，Qdrant 与远程 API 抖动会影响重复结果，仅用于课程/毕设横向对比与回归观察，**不能当作论文级 benchmark**。

**评测接口与权限**：`/eval/init`、`/eval/run`、`/eval/summary` 仅 ADMIN；`/eval/init` 还必须 `confirm=true`（前端有二次确认），会清空 A/B 向量库与问答缓存并灌入 8 篇评测文档，**答辩前跑完评测要重新入库演示文档**。`/eval/latest`、`/eval/search` 登录即可、只读。结果落盘为 `rag_eval_last.json`（`formatVersion=2`，旧格式自动标 `legacy` 提示重跑）与 `rag_eval_result.csv`（40 行 32 列，含逐题判定、耗时、答案与人工打分列）。

## 局限与改进方向

- Docker Compose 文件与配置已做静态校验，但开发机未安装 Docker，**尚未在容器中实际拉起验证**；首次部署若遇镜像版本/网络/端口问题按 `docker compose logs` 排查。
- 测试为纯单元测试（38 个，不依赖外部服务）；尚未补 Spring MVC 集成测试（MockMvc）与真实 Qdrant/Redis 的端到端测试。
- 评测仍是 40 题、单次运行、规则判分；后续可多轮重复取均值与方差、按 runId 归档结果、把人工抽检分数回填做一致性分析。
- 评测写操作已限制为 ADMIN，但当前没有后台用户管理界面与操作审计日志，管理员由 SQL 或「首个注册用户」指定；评测结果仍是共享的单份 `rag_eval_last.json`。
- 会话已按 `user_id` 隔离（2026-12-26）；但文档库与向量集合仍是全局共享，尚未做按用户/租户的知识库隔离与文档归属。
- 扫描件 PDF 无文本层，需要 OCR；向量入库尚未做文档去重和增量删除。
- 本地命中阈值 0.55 是实测经验值，未做大规模标注校准。
- 智能助手采用**规则 + 阈值路由**，并未使用 Agent 的工具调用（Function Calling）；如果后续要做，可把本地检索、天气、联网封装成工具由模型选择。

## 声明

- 本项目为本科毕业设计，**在 AI 编程工具辅助下完成**；本人负责需求拆解、方案选型、接口联调、问题排查与文档整理。
- 仓库中不包含任何 API Key、数据库密码或 JWT 密钥；如需运行请按上文通过环境变量自行配置。
