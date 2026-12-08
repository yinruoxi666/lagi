package ai.llm.adapter.impl;

import ai.annotation.LLM;
import ai.common.pojo.Driver;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatCompletionResult;
import ai.openai.pojo.ChatMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import ai.wrapper.impl.AlibabaAdapter;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ProviderModelRegistrationTest {
    @Test
    void qwenModelsAreRoutedByTheWrapperAndByAnnotation() {
        String models = "qwen-flash,qwen3.5-flash,qwen3.5-397b-a17b,qwen3.5-122b-a10b,"
                + "qwen3-coder-plus,qwen3-coder-flash,qwen3.6-plus";
        List<Driver> drivers = new AlibabaAdapter().getDrivers(models);
        assertEquals(1, drivers.size());
        assertEquals(QwenAdapter.class.getName(), drivers.get(0).getDriver());
        Set<String> expected = new HashSet<>(Arrays.asList(models.split(",")));
        assertEquals(expected, new HashSet<>(Arrays.asList(drivers.get(0).getModel().split(","))));
        assertTrue(Arrays.asList(QwenAdapter.class.getAnnotation(LLM.class).modelNames()).containsAll(expected));
    }

    @Test
    void configuredResponseProtocolWinsForQwen36() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(
                    "{\"id\":\"resp_test\",\"status\":\"completed\",\"output\":[{\"type\":\"message\","
                            + "\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}"));
            QwenAdapter adapter = new QwenAdapter();
            adapter.setApiKey("test-only");
            adapter.setApiAddress(server.url("/v1/responses").toString());
            adapter.setProtocol("response");
            adapter.setModel("qwen3.6-plus");
            ChatCompletionRequest request = new ChatCompletionRequest();
            request.setMessages(Collections.singletonList(ChatMessage.builder().role("user").content("hello").build()));
            ChatCompletionResult result = adapter.completions(request);
            assertEquals("ok", result.getChoices().get(0).getMessage().getContent());
            RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(recorded);
            assertEquals("/v1/responses", recorded.getPath());
            JsonObject body = JsonParser.parseString(recorded.getBody().readUtf8()).getAsJsonObject();
            assertEquals("qwen3.6-plus", body.get("model").getAsString());
            assertTrue(body.has("input"));
        }
    }

    @Test
    void zhipuRegistersBothAlltoolsAndGlm46() {
        List<String> models = Arrays.asList(ZhipuAdapter.class.getAnnotation(LLM.class).modelNames());
        assertTrue(models.containsAll(Arrays.asList("glm-4-alltools", "glm-4.6")));
    }
}
