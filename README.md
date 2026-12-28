# ai-knowledge-hub

基于 **Java 17 + Spring Boot + LangChain4j + PostgreSQL (pgvector)** 构建的企业知识库问答（RAG）后端服务，支持 SSE 流式对话、文本/Markdown 文档上传入库、同名覆盖去重、相似度阈值拦截与来源溯源。

## 项目架构

```text
文档上传 (.txt / .md)
   │
   ▼
[后缀/空文件校验 & UTF-8 解码]
   │
   ▼
[滑动窗口切块 chunkSize=300 / overlap=50] ──► [qwen3.7-text-embedding (1024 维)]
                                                        │
                                                        ▼ (先算新向量，成功后再删旧)
                                            [deleteBySource 同名去重]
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

- **基础对话与 SSE 流式输出**：基于 `SseEmitter` 实现 `/ai/chat/stream` 逐段推送，减少用户首字等待感。
- **RAG 最小闭环与来源溯源**：对接 `qwen3.7-text-embedding`（1024 维）与 `qwen3.7-plus`，在 `pgvector` 中自动建表（`kb_embeddings`）存储向量、原文及 `source` 元数据，回答时返回命中片段、来源文件名与相似度得分。
- **文档上传与幂等去重**：支持 `POST /ai/rag/ingest/file` 上传 `.txt` / `.md`（校验后缀、空文件及 UTF-8 解码），手写滑动窗口切块；采用“**先完成远程向量化，再按 `source` 删除旧切片并写入新切片**”的顺序，防止重传导致重复切片占满 Top-3，同时避免远程调用失败误删旧数据。
- **配置外置与幻觉抑制**：将数据库、切块、检索参数抽离至 `application.yml`，敏感信息通过环境变量注入；基于实测得分分布标定 `minScore = 0.70` 并配合空结果短路判断，降低无关提问引发的幻觉与无效 Token 消耗。

## 核心接口

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `GET` | `/ai/chat` | 基础问答接口 |
| `GET` | `/ai/chat/stream` | SSE 流式对话接口 |
| `POST` | `/ai/rag/ingest` | JSON 文本直接入库（手动录入测试） |
| `POST` | `/ai/rag/ingest/file` | `form-data`（字段 `file`）上传 `.txt` / `.md` 自动切块并覆盖入库 |
| `GET` | `/ai/rag/ask?question=...` | 向量检索 + 阈值短路 + 严格依据问答 |

## 切块与阈值对比实验

测试文档：模拟工业运维手册 `factory-sop.md`（约 532 字符）；模型：`qwen3.7-text-embedding`（1024 维）；检索配置：`maxResults = 3`。实验先在关闭 `minScore` 条件下采集真实得分分布，再确定门卫阈值。

| chunkSize / overlap | 入库块数 | 召回条数 | Top-1 score | 最低召回 score | 观察与结论 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `300 / 50` | 2 | 2 | `0.8394` | `0.7719` (Top-2) | 上下文连贯，仅在 LOTO 章节处断开；单块跨两章，向量语义略被稀释 |
| `100 / 20` | 7 (6×100 + 1×52) | 3 | `0.8398` | `0.8027` (Top-3) | 关键预警句恰好未超 100 字故 Top-1 略高，但多处断词断句，且第 3 条因含“轴承”高分混入第三章润滑脂噪音 |

**`minScore = 0.70` 取舍依据**（`300 / 50` 环境下实测）：
- 相关提问（“轴承温度到 80 度怎么处理，找谁？”）：Top-1 `0.8394`，Top-2 `0.7719`。
- 无关提问（“今年公司年会抽什么奖？”）：Top-1 `0.6331`，Top-2 `0.6282`。
- 选定 `0.70` 位于 `0.63` 与 `0.77` 之间，兼顾拦截无关噪音与为口语化改写留出余量；结合 `matches.isEmpty()` 短路逻辑，未过线时不再调用对话模型。

## 环境与启动方式

### 1. 前置依赖
- JDK 17、Maven Wrapper
- Docker（运行带 `pgvector` 扩展的 PostgreSQL 16，数据库 `ai_rag`，端口 `5432`，并执行 `CREATE EXTENSION IF NOT EXISTS vector;`）
- 阿里云百炼 API Key（启用 `qwen3.7-plus` 与 `qwen3.7-text-embedding`）

### 2. 配置环境变量
请勿将真实密钥写入代码或配置文件，在 IDEA `Run Configurations -> Environment variables` 或系统环境中设置：

```text
LLM_API_KEY=<your-dashscope-api-key>
PG_PASSWORD=<your-pg-password>
```

### 3. 核心参数（`src/main/resources/application.yml`）
- `rag.pg.*`：数据库连接、表名 `kb_embeddings`、向量维度 `1024`
- `rag.chunk.size` / `rag.chunk.overlap`：默认 `300 / 50`
- `rag.search.min-score` / `rag.search.max-results`：默认 `0.70 / 3`

### 4. 启动项目
在 IDEA 中运行 `AiKnowledgeHubApplication`，或使用命令行（需提前导出上述环境变量）：

```bash
./mvnw spring-boot:run
```

## 踩坑记录

- **构造器与 `@Value` 注入时机**：`@Value` 若写在普通字段上，构造方法执行时仍为 `null`；改为写在构造方法参数上，即可在初始化 `PgVectorEmbeddingStore` 时正确读到配置。
- **未清空测试表导致实验失真**：调整 `chunkSize` 后若不先清空表（或未加去重），新旧切片混存会导致高分旧切片持续霸榜；最终通过 `deleteBySource` 覆盖写入解决重复入库问题。
- **向量得分整体偏高不能盲设阈值**：实测中完全无关的问题得分也能达到 `0.63`，因此阈值必须基于真实数据标定，不能拍脑袋填 `0.5`。

## 后续规划

- [ ] 接入 Apache Tika 支持 `.pdf` / `.docx` 文档解析
- [ ] 补齐 `docker-compose.yml` 一键编排模板与全局异常处理
- [ ] 增加向量 + BM25 混合检索、Rerank 与 Redis 问答缓存
- [ ] 接入 Function Calling 实现简单工具调用（如内部工单查询）