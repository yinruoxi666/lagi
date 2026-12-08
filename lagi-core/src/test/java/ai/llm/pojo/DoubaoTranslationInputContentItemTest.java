package ai.llm.pojo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.model.responses.content.InputContentItemText;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DoubaoTranslationInputContentItemTest {
    @Test
    void serializesTextAndBothLanguagesWithTheArkSdk() {
        InputContentItemText item = DoubaoTranslationInputContentItem.translationBuilder()
                .text("hello").transFromTo("en", "zh").build();
        JsonNode json = new ObjectMapper().valueToTree(item);
        assertEquals("input_text", json.path("type").asText());
        assertEquals("hello", json.path("text").asText());
        assertEquals("en", json.at("/translation_options/source_language").asText());
        assertEquals("zh", json.at("/translation_options/target_language").asText());
    }
}
