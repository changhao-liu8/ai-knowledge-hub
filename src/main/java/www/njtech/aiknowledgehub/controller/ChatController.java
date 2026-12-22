package www.njtech.aiknowledgehub.controller;

import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

@RestController
public class ChatController {

    private final OpenAiChatModel chatModel;
    private final OpenAiStreamingChatModel streamingChatModel;


    public ChatController() {
        // 直接读 IDEA 运行配置里的环境变量，不把 Key 写死在代码里
        String apiKey = System.getenv("LLM_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未读到环境变量 LLM_API_KEY，请检查 Run Configurations");
        }
        String baseUrl="https://ws-17xkduv166e370qz.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";
        this.chatModel = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-plus")
                .build();

    this.streamingChatModel = OpenAiStreamingChatModel.builder()
            .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName("qwen3.7-plus")
                .build();
}

    // 复用你在 Tlias 学过的 @GetMapping + @RequestParam 接参方式
    @GetMapping("/ai/chat")
    public String chat(@RequestParam(defaultValue = "你好，请用一句话介绍你自己") String message) {
        return chatModel.chat(message);
    }
    // ① 告诉浏览器：别一次等全部返回，我要按 SSE 流式格式持续推数据，编码用 UTF-8
    @GetMapping(value = "/ai/chat/stream", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chatStream(@RequestParam(defaultValue = "请用150字左右介绍一下你自己") String message) {

        // ② 创建一根“单向输水管”，最多保持连接 120000 毫秒（2 分钟）
        SseEmitter emitter = new SseEmitter(120_000L);
        // ③ 登记超时规矩：万一 2 分钟还没说完，自动把管子关掉
        emitter.onTimeout(emitter::complete);

        // ④ 调大模型开始流式生成：第 1 个参数是提问，第 2 个参数是“临时现写的一个监听器对象”
        streamingChatModel.chat(message, new StreamingChatResponseHandler() {

            // ⑤ 规矩一：大模型每吐出一小段字，就执行这里
            @Override
            public void onPartialResponse(String partialResponse) {
                try {
                    // 打包成 SSE 的 data: 格式，顺着水管立刻发给浏览器
                    emitter.send(SseEmitter.event().data(partialResponse));
                } catch (IOException e) {
                    // 浏览器那边可能中途关页面了，写不进去，就按异常收尾关闭管子
                    emitter.completeWithError(e);
                }
            }

            // ⑥ 规矩二：大模型全部回答完时，执行这里
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                // 正常关掉水管，通知浏览器“我说完了”
                emitter.complete();
            }

            // ⑦ 规矩三：调大模型途中网络断了、Key 错了或额度没了，执行这里
            @Override
            public void onError(Throwable error) {
                // 带着错误原因关掉水管，释放连接资源
                emitter.completeWithError(error);
            }
        }); // ← 这个 ); 才是 ④ 那行 streamingChatModel.chat(...) 的收尾括号

        // ⑧ 把水管先交回给 Spring/浏览器（此时上面 ⑤⑥⑦ 往往还没开始跑）
        return emitter;
    }
}