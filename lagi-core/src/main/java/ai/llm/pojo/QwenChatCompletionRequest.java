package ai.llm.pojo;

import ai.openai.pojo.ChatCompletionRequest;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.Map;

@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
@ToString(callSuper = true)
public class QwenChatCompletionRequest extends ChatCompletionRequest {
    @Builder
    public QwenChatCompletionRequest(Map<String, Object> chat_template_kwargs) {
        setChat_template_kwargs(chat_template_kwargs);
    }
}
