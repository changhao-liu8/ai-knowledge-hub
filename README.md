# ai-knowledge-hub

基于 **Java 17 + Spring Boot + LangChain4j + PostgreSQL (pgvector) + Apache Tika** 构建的企业知识库问答（RAG）后端服务，支持 SSE 流式对话、`.txt / .md / .pdf / .docx` 文档解析入库、同名覆盖去重、相似度阈值拦截与来源溯源。

## 项目架构

```text
文档上传 (.txt / .md / .pdf / .docx)
   │
   ▼
[后缀/空文件校验] ──► (.txt/.md: UTF-8 解码 | .pdf/.docx: Apache Tika 文本抽取)
   │
   ▼
[滑动窗口切块 chunkSize=300 / overlap=50] ──► [qwen3.7-text-embedding (1024 维)]
                                                        │
                                                        ▼ (先算新向量，成功后再删旧)
                                            [deleteBySource 同名覆盖去重]
                                                        │
                                                        ▼
                                            [PostgreSQL / pgvector (kb_embeddings)]

用户提问 (/ai/rag/ask)
   │
   ▼
[问题向量化] ──► [pgvector Top-3 召回 & minScore=0.70 过滤]
                        │
          ┌─────────────┴─────────────┐
       无命中                       有命中
          │                           │
          ▼                           ▼
   [短路返回“未找到依据”]      [拼接原文与来源 Metadata]
   (不调用 LLM，省耗时/防幻觉)          │
                                      ▼
                            [qwen3.7-plus 约束生成]
```

## 已实现功能

- **基础对话与 SSE 流式输出**：基于 `SseEmitter` 实现 `/ai/chat/stream` 逐段推送，减少首字等待感。
- **多格式文档解析与边界防护**：`POST /ai/rag/ingest/file` 支持 `.txt / .md / .pdf / .docx` 上传；通过 Apache Tika 抽取 PDF / Word 文本，对空文件、不支持的后缀及无文字层（如纯图片扫描版 PDF）返回友好提示。
- **RAG 最小闭环与来源溯源**：对接 `qwen3.7-text-embedding`（1024 维）与 `qwen3.7-plus`，在 `pgvector` 自动建表（`kb_embeddings`）存储向量、原文及 `source` 元数据，回答时附带命中片段、来源文件名与相似度得分。
- **幂等覆盖去重**：采用“**先完成远程向量化，再按 `source` 删除旧切片并写入新切片**”的顺序，防止重传导致重复切片占满 Top-3，同时避免远程 API 失败时误删旧数据。
- **配置外置与幻觉抑制**：将数据库、切块、检索参数抽离至 `application.yml`，敏感信息通过环境变量注入；基于实测得分分布标定 `minScore = 0.70` 并配合空结果短路判断，降低无关提问引发的幻觉与无效 Token 消耗。
- **可复现部署模板**：提供根目录 `docker-compose.yml`、`docker/init.sql`（首次启动空卷自动启用 `vector` 扩展）及 `.env.example` 环境变量模板。

## 核心接口

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `GET` | `/ai/chat` | 基础问答接口 |
| `GET` | `/ai/chat/stream` | SSE 流式对话接口 |
| `POST` | `/ai/rag/ingest` | JSON 文本直接入库（手动录入测试） |
| `POST` | `/ai/rag/ingest/file` | `form-data`（字段 `file`）上传 `.txt / .md / .pdf / .docx` 自动切块并覆盖入库 |
| `GET` | `/ai/rag/ask?question=...` | 向量检索 + 阈值短路 + 严格依据问答 |

## 切块、格式与阈值对比实验

测试文档：模拟工业运维手册 `factory-sop.md`（约 532 字符）及其导出版本 `factory-sop.pdf`；模型：`qwen3.7-text-embedding`（1024 维）；检索配置：`maxResults = 3`。先在关闭 `minScore` 条件下采集真实得分分布，再标定门卫阈值。

| 文档 / 配置 (`chunkSize / overlap`) | 入库块数 | 召回条数 | Top-1 score | 最低召回 score | 观察与结论 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `.md` · `300 / 50` | 2 | 2 | `0.8394` | `0.7719` (Top-2) | 上下文连贯，仅在 LOTO 章节处断开；单块跨两章，向量语义略被稀释 |
| `.md` · `100 / 20` | 7 (6×100 + 1×52) | 3 | `0.8398` | `0.8027` (Top-3) | 关键预警句恰好未超 100 字故 Top-1 略高，但存在明显断词断句及跨章“轴承”噪音 |
| `.pdf` (Tika) · `300 / 50` | 2 | — | `0.8446` | — | 中文解析无乱码，问答准确；但导出 PDF 固化了行尾排版换行（如 `温度\n\n正常`），待增加文本清洗 |

**`minScore = 0.70` 取舍依据**（`300 / 50` 环境下实测）：
- 相关提问（“轴承温度到 80 度怎么处理，找谁？”）：Top-1 `0.8394`（`.md`）/ `0.8446`（`.pdf`），Top-2 `0.7719`。
- 无关提问（“今年公司年会抽什么奖？”）：Top-1 `0.6331`，Top-2 `0.6282`。
- 选定 `0.70` 位于 `0.63` 与 `0.77` 之间，兼顾拦截无关噪音与为口语化改写留出余量；结合 `matches.isEmpty()` 短路逻辑，未过线时不再调用对话模型。

## 快速启动

### 1. 前置依赖
- JDK 17、Maven Wrapper
- Docker（启用 `pgvector/pgvector:pg16`）
- 阿里云百炼 API Key（启用 `qwen3.7-plus` 与 `qwen3.7-text-embedding`）

### 2. 启动向量数据库
复制 `.env.example` 为 `.env` 并填入本地测试密码（`.env` 已被 `.gitignore` 忽略，请勿提交）：

```bash
cp .env.example .env
docker compose up -d
```

### 3. 配置应用环境变量并启动
在 IDEA `Run Configurations -> Environment variables` 或系统环境中配置（切勿硬编码进代码或 `application.yml`）：

```text
LLM_API_KEY=<your-dashscope-api-key>
PG_PASSWORD=<your-pg-password>
```

主要可调参数位于 `src/main/resources/application.yml`（`rag.pg.*`、`rag.chunk.*`、`rag.search.*`）。运行 `AiKnowledgeHubApplication` 或执行 `./mvnw spring-boot:run` 启动服务。

## 踩坑与工程记录

- **构造器与 `@Value` 注入时机**：`@Value` 若写在普通字段上，构造方法执行时仍为 `null`；改为写在构造方法参数上，即可在初始化 `PgVectorEmbeddingStore` 时正确读到配置。
- **未清理旧切片导致实验失真**：调整 `chunkSize` 或切换测试文件后缀（`.md` vs `.pdf`）后，旧切片混存会导致高分旧数据霸榜；同名重传已通过 `deleteBySource` 自动覆盖解决，不同文件名测试时需先清理测试库。
- **PDF 排版换行截断词语**：Tika 解析导出型 PDF 时会保留原行尾换行符（如 `须立\n\n即停机泄压`），后续计划按文件类型引入轻量空白与异常换行清洗策略。
- **向量得分整体偏高不能盲设阈值**：实测中无关问题得分也可达 `0.63`，阈值需基于真实样本分布标定。

## 后续规划

- [ ] PDF 抽取文本清洗（合并异常断行）与全局异常处理复用
- [ ] 接入 Redis 实现高频问答缓存，降低重复提问延迟与 Token 消耗
- [ ] 探索向量 + BM25 混合检索与 Rerank 重排序
- [ ] 接入 Function Calling 实现简单工具调用（如内部工单查询）