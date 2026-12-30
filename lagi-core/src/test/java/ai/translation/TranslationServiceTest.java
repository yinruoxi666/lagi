package ai.translation;

import ai.config.GlobalConfigurations;
import ai.config.pojo.TranslationConfig;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranslationServiceTest {
    private static final String REQUEST = "{\"model\":\"qwen-mt-flash\",\"top_p\":0.9,"
            + "\"messages\":[{\"role\":\"user\",\"content\":\"正在为您查询航班信息。\"}],"
            + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}";
    private static final String RESPONSE = "{\"id\":\"cmpl-1\",\"model\":\"qwen-mt-flash-2025-08-01\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Checking your flight.\"}}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":5,\"total_tokens\":17}}";

    private MockWebServer upstream;
    private TranslationConfig config;
    private List<String> recorded;
    private TranslationService service;

    @BeforeEach
    void setUp() throws Exception {
        upstream = new MockWebServer();
        upstream.start();
        config = new TranslationConfig();
        config.setEnabled(true);
        config.setEndpoint(upstream.url("/compatible-mode/v1/chat/completions").toString());
        config.setModel("qwen-mt-flash");
        config.setApiKey("provider-key");
        config.setTimeoutMs(1000);
        recorded = new ArrayList<String>();
        service = new TranslationService(() -> config, (model, prompt, completion, total) ->
                recorded.add(model + ":" + prompt + ":" + completion + ":" + total));
    }

    @AfterEach
    void tearDown() throws Exception {
        upstream.close();
    }

    @Test
    void forwardsRequestWithProviderCredentialAndRecordsUsage() throws Exception {
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        TranslationService.Result result = service.translate(REQUEST);
        assertEquals(200, result.getStatus());
        assertEquals(RESPONSE, result.getBody());
        RecordedRequest sent = upstream.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(sent);
        assertEquals("POST", sent.getMethod());
        assertEquals("/compatible-mode/v1/chat/completions", sent.getPath());
        assertEquals("Bearer provider-key", sent.getHeader("Authorization"));
        assertEquals(REQUEST, sent.getBody().readUtf8());
        assertEquals(Collections.singletonList("qwen-mt-flash:12:5:17"), recorded);
    }

    @Test
    void acceptsOptionalChatParametersAndMissingUsage() throws Exception {
        String optionalParamsRequest = "{\"model\":\"qwen-mt-flash\",\"top_p\":0.9,\"temperature\":0.2,"
                + "\"presence_penalty\":0.0,\"frequency_penalty\":0.0,\"max_tokens\":128,\"stream\":false,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}],"
                + "\"translation_options\":{\"source_lang\":\"auto\",\"target_lang\":\"ja\"}}";
        String noUsageResponse = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"こんにちは\"}}]}";
        upstream.enqueue(new MockResponse().setBody(noUsageResponse));
        TranslationService.Result result = service.translate(optionalParamsRequest);
        assertEquals(200, result.getStatus());
        assertEquals(noUsageResponse, result.getBody());
        assertEquals(Collections.singletonList("qwen-mt-flash:0:0:0"), recorded);

        String partialUsageResponse = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"}}],"
                + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3}}";
        upstream.enqueue(new MockResponse().setBody(partialUsageResponse));
        assertEquals(200, service.translate(REQUEST).getStatus());
        assertEquals("qwen-mt-flash:7:3:10", recorded.get(1));
    }

    @Test
    void invalidRequestsNeverReachProviderOrUsageRecorder() {
        for (String invalid : Arrays.asList(
                null, "", "null", "{}", "{broken", "{} {}",
                "{\"model\":\"other\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\" \",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":123}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\",\"extra\":\"x\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"\",\"target_lang\":\"en\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\",\"extra\":\"x\"}}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"},\"stream\":true}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"},\"max_tokens\":0}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"},\"top_p\":\"0.9\"}",
                "{\"model\":\"qwen-mt-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"},\"apiKey\":\"x\"}",
                "{\"model\":\"qwen-mt-flash\",\"model\":\"qwen-mt-flash\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"translation_options\":{\"source_lang\":\"zh\",\"target_lang\":\"en\"}}")) {
            TranslationService.Result result = service.translate(invalid);
            assertEquals(400, result.getStatus(), String.valueOf(invalid));
            assertFalse(result.getBody().contains("apiKey"));
        }
        assertEquals(0, upstream.getRequestCount());
        assertTrue(recorded.isEmpty());
    }

    @Test
    void rotatesConfiguredKeyPoolAcrossCalls() throws Exception {
        config.setApiKey(null);
        config.setApiKeys(Collections.singletonList("key-one,key-two"));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        assertEquals(200, service.translate(REQUEST).getStatus());
        assertEquals(200, service.translate(REQUEST).getStatus());
        assertEquals(200, service.translate(REQUEST).getStatus());
        assertEquals("Bearer key-one", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals("Bearer key-two", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals("Bearer key-one", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals(3, recorded.size());
    }

    @Test
    void mapsUpstreamFailuresWithoutLeakingBodyOrRetrying() {
        upstream.enqueue(new MockResponse().setResponseCode(401).setHeader("Retry-After", "0")
                .setBody("secret provider response"));
        TranslationService.Result unauthorized = service.translate(REQUEST);
        assertEquals(502, unauthorized.getStatus());
        assertFalse(unauthorized.getBody().contains("secret provider"));
        assertEquals(1, upstream.getRequestCount());

        upstream.enqueue(new MockResponse().setResponseCode(429).setBody("limited"));
        assertEquals(429, service.translate(REQUEST).getStatus());

        upstream.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("unavailable"));
        assertEquals(502, service.translate(REQUEST).getStatus());
        assertEquals(3, upstream.getRequestCount());
        assertTrue(recorded.isEmpty());
    }

    @Test
    void invalidUpstreamResponsesAreRejectedWithoutBeingCounted() {
        for (String invalid : Arrays.asList("not-json", "[]", "{}",
                "{\"choices\":[]}",
                "{\"choices\":[{\"message\":{}}]}",
                "{\"choices\":[{\"message\":{\"content\":123}}]}",
                "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"choices\":[]}")) {
            upstream.enqueue(new MockResponse().setBody(invalid));
            TranslationService.Result result = service.translate(REQUEST);
            assertEquals(502, result.getStatus(), invalid);
        }
        assertTrue(recorded.isEmpty());
    }

    @Test
    void timeoutIsReportedAsGatewayTimeoutWithoutCountingUsage() {
        config.setTimeoutMs(120);
        upstream.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        long started = System.nanoTime();
        TranslationService.Result result = service.translate(REQUEST);
        assertEquals(504, result.getStatus());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs >= 50 && elapsedMs < 2000, "Elapsed: " + elapsedMs);
        assertEquals(1, upstream.getRequestCount());
        assertTrue(recorded.isEmpty());
    }

    @Test
    void usageRecorderFailureDoesNotChangeTranslationResponse() {
        TranslationService failingRecorder = new TranslationService(() -> config, (model, p, c, t) -> {
            throw new IllegalStateException("statistics unavailable");
        });
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        TranslationService.Result result = failingRecorder.translate(REQUEST);
        assertEquals(200, result.getStatus());
        assertEquals(RESPONSE, result.getBody());
    }

    @Test
    void disabledOrUnconfiguredServiceReturns503WithoutCallingProvider() {
        config.setEnabled(false);
        assertEquals(503, service.translate(REQUEST).getStatus());
        config.setEnabled(true);
        config.setApiKey(null);
        config.setApiKeys(null);
        assertEquals(503, service.translate(REQUEST).getStatus());
        config.setApiKey("provider-key");
        config.setEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions?foo=bar");
        assertEquals(503, service.translate(REQUEST).getStatus());
        config.setEndpoint(upstream.url("/compatible-mode/v1/chat/completions").toString());
        config.setTimeoutMs(60_001);
        assertEquals(503, service.translate(REQUEST).getStatus());
        assertEquals(0, upstream.getRequestCount());
    }

    @Test
    void bindsSnakeCaseYamlConfigurationIntoGlobalConfigurations() throws Exception {
        String yaml = "translation:\n"
                + "  enabled: true\n"
                + "  endpoint: https://example.invalid/compatible-mode/v1/chat/completions\n"
                + "  model: qwen-mt-flash\n"
                + "  api_keys:\n"
                + "    - k1, k2\n"
                + "  timeout_ms: 3500\n";
        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        GlobalConfigurations parsed = mapper.readValue(yaml, GlobalConfigurations.class);
        assertNotNull(parsed.getTranslation());
        assertTrue(parsed.getTranslation().isEnabled());
        assertEquals("https://example.invalid/compatible-mode/v1/chat/completions",
                parsed.getTranslation().getEndpoint());
        assertEquals("qwen-mt-flash", parsed.getTranslation().getModel());
        assertEquals(Arrays.asList("k1", "k2"), parsed.getTranslation().usableKeys());
        assertEquals(Integer.valueOf(3500), parsed.getTranslation().getTimeoutMs());
    }
}
