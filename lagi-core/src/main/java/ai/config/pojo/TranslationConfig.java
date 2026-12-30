package ai.config.pojo;

import com.fasterxml.jackson.annotation.JsonSetter;
import lombok.Data;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Provider configuration for the translation gateway. Credentials live in
 * Lagi; callers send OpenAI-compatible chat payloads with
 * {@code translation_options}.
 */
@Data
public class TranslationConfig {
    private boolean enabled;
    private String endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    private String model = "qwen-mt-flash";
    private String apiKey;
    private List<String> apiKeys;
    private Integer timeoutMs = 10000;

    @JsonSetter("api_keys")
    public void setApiKeys(List<String> apiKeys) {
        if (apiKeys != null && apiKeys.size() == 1 && apiKeys.get(0) != null
                && apiKeys.get(0).contains(",")) {
            this.apiKeys = Arrays.stream(apiKeys.get(0).split(","))
                    .map(String::trim).filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        } else {
            this.apiKeys = apiKeys;
        }
    }

    public List<String> usableKeys() {
        LinkedHashSet<String> keys = new LinkedHashSet<String>();
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            keys.add(apiKey.trim());
        }
        if (apiKeys != null) {
            for (String key : apiKeys) {
                if (key != null && !key.trim().isEmpty()) {
                    keys.add(key.trim());
                }
            }
        }
        return new ArrayList<String>(keys);
    }
}
