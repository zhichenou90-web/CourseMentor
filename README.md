# CourseMentor — 基于 RAG 智能体的多课程答疑与个性化学习规划系统

> 本项目为本科毕业设计作品与可运行教学平台：**《基于 RAG 智能体的课程答疑与个性化学习规划系统的设计与开发》**，面向大众自学者提供「课程资料阅读 + 可追溯 RAG 智能答疑 + 聊天即时练题 + 正式题库练习 + 错题分析 + 学情统计 + 个性化学习规划」一体化学习工作台。

---

## 一、核心特性

### 学生端（智能学习工作台）
- **多课程广场与「我的课程」管理**：
  - 顶部「继续学习」横排 + 侧栏最近 3 门活跃课程同步；
  - 页内「全部课程 / 我的课程」双视图切换，支持按课程名称、简介与课程编码关键词筛选；
  - 一键星标收藏课程至「我的课程」（取消收藏不影响已有答题、错题、对话或学习计划，已下架课程保留只读历史入口）。
- **网页内多格式连续阅读器**：
  - 统一适配 `PDF`、`PPTX`、`DOCX`（后台无头转码预览 PDF，支持 HTTP `Range` 分片加载）、`Markdown`、`TXT` 与 `Image`；
  - Markdown 阅读支持代码块一键复制、放大弹窗核对与 `KaTeX` 数学公式渲染；支持点击 **「问 AI 第 N 页」** 携带页级上下文聚焦提问。
- **SSE 流式 AI 伴学与零幻觉句级引用**：
  - 支持固定意图路由（课程答疑、错题查询、学情分析、学情+知识辅导、即时出题/点评、学习计划引导）；
  - 长会话采用「早期滚动摘要 + 近期完整原文窗口」，按学生、课程与会话严格隔离，支持单删或批量删除会话；
  - 回答引用卡片展示**从真实知识切片正文抽取的句级原文摘录（`quoteText`）**、格式化出处（Markdown 展示完整小节标题、PDF 展示物理页与书页）及受权示意图；点击引用卡片直达左侧阅读器，Markdown 按完整标题路径定位对应小节并居中高亮原句，PDF 跳页后顶部展示引用原文对照条。
- **练习、错题、统计与学习计划闭环**：
  - 正式练习支持按章节、知识点与难度筛选及全卷答题卡，判分幂等防重；
  - 错题自动归并与历史溯源，支持按知识点与时间窗口统计正确率；
  - 结合课程目录、本人学情统计与错题摘要生成可执行学习计划草案，学生独立确认保存（每名学生每门课程最多 1 份进行中且未到期计划）。

### 管理员端（内容与质量管理后台）
- **课程与大纲管理**：维护课程（草稿 / 已发布 / 已下架）、章节与知识点及乐观锁修订号校验。
- **多格式资料入库与编辑**：原始文件与解析产物分离存储；支持本地 Markdown 零成本直通、Office 自动转码预览 PDF，以及按授权调用阿里云 **DocMind** 生成标准图文 Markdown（带省额度跳空页、双层微课二维码去噪、VLM 图注回嵌与文档归属调整）。
- **知识库管理**：在线编辑/审校 Markdown、切片质检分级、停用/重切分/重新索引及课内混合检索测试面板。
- **题库与用户管理**：正式单选题单题带图录入与 UTF-8 CSV 批量预检导入、审核发布流转，以及学生账号检索与启停管理。

### 安全、限流与工程边界
- **认证与访问控制**：同源 HTTP Session（`HttpOnly` + `SameSite=Lax`，预留 HTTPS `SESSION_COOKIE_SECURE` 与反代头策略）+ `X-CSRF-Token` 校验，邮箱验证码注册/登录/重置密码与账号/IP 双维度滑动窗口登录限流。
- **AI 流量与异常边界**：
  - Python AI 服务**不直连 MySQL**，必须携带双向独立服务凭据与短期 HMAC 执行凭据经 Spring Boot `/internal/v1/**` 访问业务数据；
  - 同会话 90 秒单轮并发互斥锁、用户级 AI 滑动窗口配额（`429`）与全局并发信号量降载（`503`）；
  - SSE 专用有界异步线程池、请求生命周期幂等清理（防拒绝/取消泄漏）、响应正文空闲/总时长看门狗及 `RestClient` 超时因果链映射（`504 AI_TIMEOUT`）；
  - DocMind 图片下载强制 HTTPS、阿里云域名后缀白名单、连接级公网 IP 绑定（防 DNS 重绑定）、禁用重定向及流式 4 MiB 上限。

---

## 二、总体架构与技术栈

```mermaid
flowchart LR
    U["Vue 3 + Element Plus<br/>(Port 5173)"] -->|"/api/v1 (同源 Session + CSRF)"| S["Spring Boot 4.1.3 MVC<br/>(Port 8080)"]
    S -->|"MyBatis / JdbcTemplate"| M[("MySQL 8.0.46<br/>course_mentor (V013)")]
    S -->|"HTTP / SSE + 内部双向凭据 + 短期执行凭据"| A["FastAPI + LangGraph<br/>(Port 8001)"]
    A -->|"/internal/v1 (受限工具集与课程隔离)"| S
    A -->|"Chroma 向量 + jieba/BM25"| V[("./data/ 本地受控存储")]
    A -->|"HTTPS API"| Q["阿里云百炼 & DocMind<br/>(qwen3.8-flash / embedding-v4 / qwen3-rerank)"]
```

| 分层 | 核心技术与版本 | 职责边界 |
|---|---|---|
| **前端** | Vite 6.4.6 · Vue 3 · Element Plus · Vue Router · Pinia · Axios · `pdfjs-dist` · `markdown-it` · `dompurify` · `katex` | 学生端工作台、连续阅读器、SSE 分屏伴学与管理员后台 |
| **业务后端** | JDK 17 · Spring Boot 4.1.3 · MyBatis / MyBatis-Plus 3.5.18 · Spring Security · MySQL 8.0.46 | 认证授权、课程与版本管理、幂等事务、审计、流量控制与内部接口代理 |
| **AI 服务** | Python 3.13 (`uv`) · FastAPI 0.165 · LangGraph 1.2 · Chroma 1.5 · `rank-bm25` · PyMuPDF · `jieba` · DocMind SDK · LibreOffice | 多格式转码、文档解析与切分、混合检索与重排、Agent 编排与计划/习题生成 |

---

## 三、仓库目录结构

```text
CourseMentor/
├── frontend/                   # Vue 3 + Vite 前端工程（端口 5173）
├── backend/                    # Spring Boot 业务后端工程（端口 8080）
│   └── src/main/resources/db/  # schema.sql 与 V002~V013 增量迁移脚本
├── ai-service/                 # FastAPI + LangGraph AI 服务工程（端口 8001）
├── courses/
│   └── python-basics/          # 原创《Python 程序设计基础》完整教学包（13 章 Markdown + 108 题配套 CSV + 大纲 JSON）
├── scripts/                    # 教材构建校验、题库校验与 RAG 评测脚本
└── docs/                       # 需求、总体架构、前后端/RAG/Agent/数据库/接口/测试与上线评估文档（00~12）
```

> **隐私与存储说明**：
> - 仓库仅收录自编公开教学样本 **`courses/python-basics/`**（完整 `Python 程序设计基础` 分章 Markdown 教材与 108 道正式单选题 CSV）。
> - 所有本地运行数据（`/data/` 下的数据库备份、用户头像、会话导出、第三方教材原件与 Chroma 向量库）及密钥配置文件（`**/.env`）均已通过 `.gitignore` 严格隔离，不纳入版本库。

---

## 四、快速开始（本地开发运行）

### 1. 环境准备
- JDK 17+、MySQL 8.0+
- Node.js 20+、`pnpm`
- Python 3.13+、`uv`
- （可选）本机安装 LibreOffice（用于 `PPTX` / `DOCX` 转码预览 PDF）
- （可选）邮箱调试工具（如 Mailpit，用于本地免真实 SMTP 测试注册/验证码登录）

### 2. 初始化数据库
在本地 MySQL 8.0 创建库 `course_mentor` 并执行全量表结构：
```sql
CREATE DATABASE IF NOT EXISTS course_mentor DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE course_mentor;
SOURCE backend/src/main/resources/db/schema.sql;
```
（若从旧版本升级，按编号顺序执行 `backend/src/main/resources/db/migrations/V002` ~ `V013`。）

### 3. 配置环境变量（勿提交真实凭据）
分别复制模板生成本地 `.env` 并填入自己的数据库密码、两枚独立内部通讯密钥及阿里云百炼 Key：
```bash
cp backend/.env.example backend/.env
cp ai-service/.env.example ai-service/.env
```
需确保：
- `backend/.env` 中的 `SPRING_TO_AI_TOKEN` 与 `ai-service/.env` 中的 `INBOUND_SERVICE_TOKEN` 一致；
- `backend/.env` 中的 `AI_TO_SPRING_TOKEN` 与 `ai-service/.env` 中的 `OUTBOUND_SERVICE_TOKEN` 一致，且两枚令牌互不相同；
- 在 `ai-service/.env` 填入自己的 `DASHSCOPE_API_KEY`（及按需填入 `DASHSCOPE_BASE_URL`）。

### 4. 启动三端服务
```bash
# 1) 启动 AI 服务（端口 8001）
cd ai-service
uv sync
uv run uvicorn main:app --host 127.0.0.1 --port 8001 --workers 1

# 2) 启动 Spring Boot 业务后端（端口 8080）
cd backend
./mvnw.cmd spring-boot:run

# 3) 启动前端开发服务器（端口 5173）
cd frontend
pnpm install
pnpm dev
```
> 提示：因本地嵌入式 Chroma 与进程内 BM25 缓存存在进程状态约束，启动 Uvicorn 请保持 `--workers 1`；部署与并发边界详情见 [docs/12-对外上线评估与并发部署注意事项.md](./docs/12-对外上线评估与并发部署注意事项.md)。

### 5. 导入内置 Python 示例课程
使用管理员账号登录后，可在后台「课程管理」新建课程《Python 程序设计基础》，参考 [courses/python-basics/README.md](./courses/python-basics/README.md) 依次创建章节与知识点，上传 `courses/python-basics/chapters/` 下的 13 份 Markdown 教材完成审校发布，并批量导入 `courses/python-basics/Python程序设计基础-配套题库.csv`（108 道单选题）。

---

## 五、自动化测试与构建验证

```bash
# Java 后端单元测试与集成测试（需本机 MySQL 就绪）
cd backend && ./mvnw.cmd test

# Python AI 服务单元与状态图测试
cd ai-service && uv run --with pytest python -m pytest -q

# 前端生产构建
cd frontend && pnpm build
```

---

## 六、设计文档索引

- [00 - 项目上下文与需求说明](./docs/00-项目上下文与需求说明.md)
- [01 - 需求规格说明书](./docs/01-需求规格说明书.md) · [02 - 系统总体架构设计](./docs/02-系统总体架构设计.md)
- [03 - 管理员端详细设计](./docs/03-管理员端详细设计.md) · [04 - 学生端详细设计](./docs/04-学生端详细设计.md)
- [05 - RAG 知识库设计](./docs/05-RAG知识库设计.md) · [06 - AI Agent 设计](./docs/06-AI-Agent设计.md)
- [07 - 数据库设计](./docs/07-数据库设计.md) · [08 - 接口设计](./docs/08-接口设计.md)
- [09 - 系统测试方案](./docs/09-系统测试方案.md) · [10 - 本机运行与骨架验收](./docs/10-本机运行与骨架验收.md)
- [11 - 系统验收与 RAG 对照实验报告](./docs/11-系统验收与RAG对照实验报告.md) · [12 - 对外上线评估与并发部署注意事项](./docs/12-对外上线评估与并发部署注意事项.md)
