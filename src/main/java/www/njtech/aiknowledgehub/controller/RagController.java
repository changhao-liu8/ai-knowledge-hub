package www.njtech.aiknowledgehub.controller;

import dev.langchain4j.data.document.Metadata;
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
import java.nio.charset.StandardCharsets;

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

    public RagController() {
        String apiKey = System.getenv("LLM_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未读到环境变量 LLM_API_KEY，请检查 Run Configurations");
        }
        String baseUrl = "https://ws-17xkduv166e370qz.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";
        String dbPassword = System.getenv("PG_PASSWORD");
        if (dbPassword == null || dbPassword.isBlank()) {
            throw new IllegalStateException("未读到环境变量 PG_PASSWORD，请检查 Run Configurations");
        }

        this.chatModel = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-plus")
                .build();

        // qwen3.7-text-embedding：默认 1024 维，单次批量上限 20 条
        this.embeddingModel = OpenAiEmbeddingModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-text-embedding")
                .dimensions(1024)
                .maxSegmentsPerBatch(20)
                .build();

        // 自动在 ai_rag 库里建表 kb_embeddings（维度必须与上面 1024 严格一致）
        this.embeddingStore = PgVectorEmbeddingStore.builder()
                .host("localhost")
                .port(5432)
                .database("ai_rag")
                .user("postgres")
                .password(dbPassword)
                .table("kb_embeddings")
                .dimension(1024)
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

        List<String> chunks = chunkText(req.text(), 300, 50);
        List<TextSegment> segments = new ArrayList<>();
        for (String chunk : chunks) {
            segments.add(TextSegment.from(chunk, Metadata.from("source", source)));
        }

        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        embeddingStore.addAll(embeddings, segments);

        return Map.of(
                "status", "ok",
                "source", source,
                "chunksStored", segments.size()
        );
    }
    @PostMapping("/ingest/file")
    public Map<String, Object> ingestFile(@RequestParam("file") MultipartFile file) throws IOException {
        if (file==null || file.isEmpty()) {
            return Map.of("status", "error", "message", "file 不能为空");
        }
        String fileName=file.getOriginalFilename();
        if(fileName==null || fileName.isBlank()){
            return Map.of("status", "error", "message", "file 不能为空");
        }
        String lowername=fileName.toLowerCase();
        if(!lowername.endsWith(".txt") && !lowername.endsWith(".md")){
            return Map.of("status", "error", "message", "file 格式错误，仅支持 txt 或 md 格式");
        }
        String content=new String(file.getBytes(), StandardCharsets.UTF_8);
        if (content.isBlank()){
            return Map.of("status", "error", "message", "file 内容为空");
        }
        List<String> chunks = chunkText(content, 300, 50);
        List<TextSegment> segments = new ArrayList<>();
        for(String chunk:chunks){
            segments.add(TextSegment.from(chunk, Metadata.from("source", fileName)));
        }
        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        embeddingStore.addAll(embeddings, segments);
        return Map.of(
                "status", "ok",
                "source", fileName,
                "charcount", content.length(),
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
                .maxResults(3)
                .minScore(0.7)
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
