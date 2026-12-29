package www.njtech.aiknowledgehub.controller;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.parser.apache.tika.ApacheTikaDocumentParser;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.pgvector.PgVectorEmbeddingStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.springframework.beans.factory.annotation.Value;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/ai/rag")
public class RagController {


    private final OpenAiChatModel chatModel;
    private final OpenAiEmbeddingModel embeddingModel;
    private final PgVectorEmbeddingStore embeddingStore;

    private final String jdbcUrl;
    private final String dbUser;
    private final String dbPassword;
    private final String tableName;
    private final int chunkSize;
    private final int chunkOverlap;
    private final double minScore;
    private final int maxResults;

    public RagController(@Value("${rag.pg.host}") String host,
                         @Value("${rag.pg.port}") int port,
                         @Value("${rag.pg.database}") String database,
                         @Value("${rag.pg.user}") String dbUser,
                         @Value("${rag.pg.password}") String dbPassword,
                         @Value("${rag.pg.table}") String tableName,
                         @Value("${rag.pg.dimension}") int dimension,
                         @Value("${rag.chunk.size}") int chunkSize,
                         @Value("${rag.chunk.overlap}") int chunkOverlap,
                         @Value("${rag.search.min-score}") double minScore,
                         @Value("${rag.search.max-results}") int maxResults
    ) {
        // 防一手没配 PG_PASSWORD 或配成空串
        if (dbPassword == null || dbPassword.isBlank()) {
            throw new IllegalStateException("未读到环境变量 PG_PASSWORD，请检查 Run Configurations");
        }

        // 存起来供 deleteBySource / ingestFile / ask 使用
        this.jdbcUrl = "jdbc:postgresql://" + host + ":" + port + "/" + database;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.tableName = tableName;
        this.chunkSize = chunkSize;
        this.chunkOverlap = chunkOverlap;
        this.minScore = minScore;
        this.maxResults = maxResults;

        // 下面保留你原来的 embeddingModel / chatModel 初始化代码不变
        // 原来构建 embeddingStore 的地方，把写死的 "localhost"、5432、"ai_rag"、"postgres"、dbPassword、"kb_embeddings"、1024
        // 分别换成 host、port、database、dbUser、dbPassword、tableName、dimension 即可




        String apiKey = System.getenv("LLM_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未读到环境变量 LLM_API_KEY，请检查 Run Configurations");
        }
        String baseUrl = "https://ws-17xkduv166e370qz.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";
         dbPassword = System.getenv("PG_PASSWORD");
        if (dbPassword == null || dbPassword.isBlank()) {
            throw new IllegalStateException("未读到环境变量 PG_PASSWORD，请检查 Run Configurations");
        }

        this.chatModel = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-plus")
                .build();

        // qwen3.7-text-embedding：默认 dimension 维，单次批量上限 20 条
        this.embeddingModel = OpenAiEmbeddingModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-text-embedding")
                .dimensions(dimension)
                .maxSegmentsPerBatch(20)
                .build();

        // 自动在 ai_rag 库里建表 kb_embeddings（维度必须与上面 dimension 严格一致）
        this.embeddingStore = PgVectorEmbeddingStore.builder()
                .host(host)
                .port(port)
                .database(database)
                .user(dbUser)
                .password(dbPassword)
                .table(tableName)
                .dimension(dimension)
                .createTable(true)
                .build();
    }

    // 请求体模型（Java 17 record，省掉手写 getter/setter）
    public record IngestRequest(String source, String text) {}

    // ① 录入接口：切块 -> 调 Embedding 转 1024 维向量 -> 存入 pgvector
    @PostMapping("/ingest")
    public Map<String, Object> ingest(@RequestBody IngestRequest req) {
        if (req == null || req.text() == null || req.text().isBlank()) {
            return Map.of("status", "error", "message", "text 不能为空");
        }
        String source = (req.source() == null || req.source().isBlank()) ? "manual-note" : req.source();

        List<String> chunks = chunkText(req.text(), chunkSize, chunkOverlap);
        List<TextSegment> segments = new ArrayList<>();
        for (String chunk : chunks) {
            segments.add(TextSegment.from(chunk, Metadata.from("source", source)));
        }

        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        int deletedOldChunks = deleteBySource(source);
        embeddingStore.addAll(embeddings, segments);

        return Map.of(
                "status", "ok",
                "source", source,
                "chunksStored", segments.size()
        );
    }

    // ③ 录入文件接口：上传 txt 或 md 文件 -> 切块 -> 调 Embedding 转 1024 维向量 -> 存入 pgvector
    @PostMapping("/ingest/file")
    public Map<String, Object> ingestFile(@RequestParam("file") MultipartFile file) throws IOException {
        if (file==null || file.isEmpty()) {
            return Map.of("status", "error", "message", "file 不能为空");
        }
        String fileName=file.getOriginalFilename();
        if(fileName==null || fileName.isBlank()){
            return Map.of("status", "error", "message", "file 不能为空");
        }
        String lowerName = fileName.toLowerCase();
        String content;
        if (lowerName.endsWith(".txt") || lowerName.endsWith(".md")) {
            content = new String(file.getBytes(), StandardCharsets.UTF_8);
        } else if (lowerName.endsWith(".pdf") || lowerName.endsWith(".docx")) {
            // 万能拆箱器：自动识别 PDF / Word 并抽出纯文本
            ApacheTikaDocumentParser parser = new ApacheTikaDocumentParser();
            try (InputStream is = file.getInputStream()) {
                content = parser.parse(is).text();
            }
        } else {
            return Map.of("status", "error", "message", "仅支持 .txt / .md / .pdf / .docx 文件");
        }

        if (content == null || content.isBlank()) {
            return Map.of("status", "error", "message", "未能从文件中提取到文本（若是纯图片扫描版 PDF 需额外接入 OCR）");
        }
        List<String> chunks = chunkText(content, chunkSize, chunkOverlap);
        List<TextSegment> segments = new ArrayList<>();
        for(String chunk:chunks){
            segments.add(TextSegment.from(chunk, Metadata.from("source", fileName)));
        }
        // 把 deleteBySource 放在 embedAll 后面，而不是刚进来就先删——万一你上传中途百炼 API 超时了，库里原来的有效旧版本不会被误清空。
        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        int deletedOldChunks = deleteBySource(fileName);
        embeddingStore.addAll(embeddings, segments);

        return Map.of(
                "status", "ok",
                "source", fileName,
                "charcount", content.length(),
                "deletedOldChunks", deletedOldChunks,
                "chunksStored", segments.size()
        );
    }

    // ② 问答接口：问题转向量 -> 召回 Top-3 -> 拼进 Prompt 调 qwen3.7-plus
    @GetMapping("/ask")
    public Map<String, Object> ask(@RequestParam String question) {
        Embedding queryEmbedding = embeddingModel.embed(question).content();

        // 首轮先不设 minScore 门槛，方便直接看到真实得分分布
        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .maxResults(maxResults)
                .minScore(minScore)
                .build();

        EmbeddingSearchResult<TextSegment> result = embeddingStore.search(searchRequest);
        List<EmbeddingMatch<TextSegment>> matches = result.matches();
        // 【改动 2】：短路门卫——如果一条过线的片段都没有，直接返回“未找到”，根本不去调 chatModel
        if (matches.isEmpty()) {
            Map<String, Object> emptyResp = new LinkedHashMap<>();
            emptyResp.put("question", question);
            emptyResp.put("answer", "当前知识库中未找到相关依据");
            emptyResp.put("matches", List.of());
            return emptyResp;
        }

        StringBuilder context = new StringBuilder();
        List<Map<String, Object>> sources = new ArrayList<>();
        for (EmbeddingMatch<TextSegment> match : matches) {
            String src = match.embedded().metadata().getString("source");
            String text = match.embedded().text();
            context.append("[来源: ").append(src).append("]\n").append(text).append("\n\n");

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("source", src);
            item.put("score", match.score());
            item.put("snippet", text);
            sources.add(item);
        }

        String prompt = """
                你是企业内部知识库助手。请严格根据下方【参考资料】回答用户问题。
                如果参考资料中没有足够信息回答，请直接说“当前知识库中未找到相关依据”，不要编造。

                【参考资料】
                %s

                【用户问题】
                %s
                """.formatted(context.toString(), question);// 格式化 Prompt

        String answer = chatModel.chat(prompt);// 调用wen3.7-plus 模型

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("question", question);
        resp.put("answer", answer);
        resp.put("matches", sources);
        return resp;
    }

    // ④ 按来源文件名删掉旧切片（实现“同名重传直接覆盖”）
    private int deleteBySource(String source) {
        // metadata 列是 json 类型，->> 'source' 的意思是“把 json 里的 source 字段当纯文本掏出来比对”
        String sql = "DELETE FROM " + tableName + " WHERE metadata->>'source' = ?";

        // try (...) 是 try-with-resources，用完数据库连接会自动关闭，不用手动 close 防止泄漏
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
             PreparedStatement ps = conn.prepareStatement(sql)) {

            // 用 ? 占位符传用户上传的文件名，既防止 SQL 注入，又能安全处理文件名里的特殊符号
            ps.setString(1, source);
            return ps.executeUpdate(); // 返回一共删掉了几条旧记录
        } catch (SQLException e) {
            throw new RuntimeException("清理旧文档切片失败: " + source, e);
        }
    }

    // 纯 Java 滑动窗口切块（chunkSize = 切块字符数，overlap = 相邻块重叠字符数）
    private List<String> chunkText(String text, int chunkSize, int overlap) {
        List<String> chunks = new ArrayList<>();
        int step = chunkSize - overlap;
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + chunkSize, text.length());
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                chunks.add(piece);
            }
            if (end == text.length()) {
                break;
            }
            start += step;
        }
        return chunks;
    }
}
