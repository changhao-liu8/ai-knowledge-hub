package www.njtech.aiknowledgehub.controller;

import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ChatController {

    private final OpenAiChatModel chatModel;

    public ChatController() {
        // 直接读 IDEA 运行配置里的环境变量，不把 Key 写死在代码里
        String apiKey = System.getenv("LLM_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未读到环境变量 LLM_API_KEY，请检查 Run Configurations");
        }

        this.chatModel = OpenAiChatModel.builder()
                .baseUrl("https://ws-17xkduv166e370qz.cn-beijing.maas.aliyuncs.com/compatible-mode/v1")
                .apiKey(apiKey)
                .modelName("qwen3.7-plus")
                .build();
    }

    // 复用你在 Tlias 学过的 @GetMapping + @RequestParam 接参方式
    @GetMapping("/ai/chat")
    public String chat(@RequestParam(defaultValue = "你好，请用一句话介绍你自己") String message) {
        return chatModel.chat(message);
    }
}