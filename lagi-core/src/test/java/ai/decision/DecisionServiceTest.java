package ai.decision;

import ai.config.pojo.DecisionConfig;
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

class DecisionServiceTest {
    private static final String REQUEST = "{\"model\":\"decision-model\",\"state\":{\"current_utterance_to_classify\":\"你好\"},"
            + "\"questions\":{\"SHOULD_REPLY\":{\"type\":\"choice\"}}}";
    private static final String RESPONSE = "{\"model\":\"decision-model\",\"request_id\":\"r1\",\"latency_ms\":12.5,"
            + "\"answers\":{\"SHOULD_REPLY\":{\"type\":\"choice\",\"choice\":\"yes\",\"probabilities\":{\"yes\":0.8,\"no\":0.2}}}}";

    private MockWebServer upstream;
    private DecisionConfig config;
    private List<String> recordedModels;
    private List<Long> recordedTokens;
    private DecisionService service;

    @BeforeEach
    void setUp() throws Exception {
        upstream = new MockWebServer();
        upstream.start();
        config = new DecisionConfig();
        config.setEnabled(true);
        config.setEndpoint(upstream.url("/v1/decision").toString());
        config.setModel("decision-model");
        config.setApiKey("provider-key");
        config.setTimeoutMs(1000);
        config.setTokenPerCall(3);
        recordedModels = new ArrayList<String>();
        recordedTokens = new ArrayList<Long>();
        service = new DecisionService(() -> config, (model, tokens) -> {
            recordedModels.add(model);
            recordedTokens.add(tokens);
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        upstream.close();
    }

    @Test
    void forwardsRequestWithProviderCredentialAndRecordsOneLocalCall() throws Exception {
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        DecisionService.Result result = service.evaluate(REQUEST);
        assertEquals(200, result.getStatus());
        assertEquals(RESPONSE, result.getBody());
        RecordedRequest sent = upstream.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(sent);
        assertEquals("POST", sent.getMethod());
        assertEquals("/v1/decision", sent.getPath());
        assertEquals("Bearer provider-key", sent.getHeader("Authorization"));
        assertEquals(REQUEST, sent.getBody().readUtf8());
        assertEquals(Collections.singletonList("decision-model"), recordedModels);
        assertEquals(Collections.singletonList(3L), recordedTokens);
    }

    @Test
    void invalidRequestsNeverReachProviderOrUsageRecorder() throws Exception {
        for (String invalid : Arrays.asList(
                null, "", "null", "{}", "{broken", "{} {}",
                "{\"model\":\"other\",\"state\":\"s\",\"questions\":{\"p\":{}}}",
                "{\"model\":\"decision-model\",\"state\":\"s\",\"questions\":{}}",
                "{\"model\":\"decision-model\",\"state\":\"s\",\"questions\":{\"p\":{}},\"apiKey\":\"x\"}",
                "{\"model\":\"decision-model\",\"state\":\"s\",\"questions\":{\"p\":{}},\"model\":\"decision-model\"}")) {
            DecisionService.Result result = service.evaluate(invalid);
            assertEquals(400, result.getStatus(), String.valueOf(invalid));
            assertFalse(result.getBody().contains("apiKey"));
        }
        assertEquals(0, upstream.getRequestCount());
        assertTrue(recordedModels.isEmpty());
    }

    @Test
    void rotatesConfiguredKeyPoolAcrossCalls() throws Exception {
        config.setApiKey(null);
        config.setApiKeys(Collections.singletonList("key-one,key-two"));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        assertEquals(200, service.evaluate(REQUEST).getStatus());
        assertEquals(200, service.evaluate(REQUEST).getStatus());
        assertEquals(200, service.evaluate(REQUEST).getStatus());
        assertEquals("Bearer key-one", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals("Bearer key-two", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals("Bearer key-one", upstream.takeRequest(1, TimeUnit.SECONDS).getHeader("Authorization"));
        assertEquals(3, recordedModels.size());
    }

    @Test
    void mapsUpstreamFailuresWithoutLeakingBodyOrRetrying() throws Exception {
        upstream.enqueue(new MockResponse().setResponseCode(401).setHeader("Retry-After", "0")
                .setBody("secret provider response"));
        DecisionService.Result unauthorized = service.evaluate(REQUEST);
        assertEquals(502, unauthorized.getStatus());
        assertFalse(unauthorized.getBody().contains("secret provider"));
        assertEquals(1, upstream.getRequestCount());

        upstream.enqueue(new MockResponse().setResponseCode(429).setBody("limited"));
        assertEquals(429, service.evaluate(REQUEST).getStatus());

        upstream.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("unavailable"));
        assertEquals(502, service.evaluate(REQUEST).getStatus());
        assertEquals(3, upstream.getRequestCount());
        assertTrue(recordedModels.isEmpty());
    }

    @Test
    void invalidUpstreamResponsesAreRejectedWithoutBeingCounted() throws Exception {
        for (String invalid : Arrays.asList("not-json", "[]", "{}",
                "{\"model\":\"decision-model\"}",
                "{\"model\":\"other\",\"answers\":{}}",
                "{\"model\":\"decision-model\",\"model\":\"decision-model\",\"answers\":{}}")) {
            upstream.enqueue(new MockResponse().setBody(invalid));
            DecisionService.Result result = service.evaluate(REQUEST);
            assertEquals(502, result.getStatus(), invalid);
        }
        assertTrue(recordedModels.isEmpty());
    }

    @Test
    void timeoutIsReportedAsGatewayTimeoutWithoutCountingUsage() throws Exception {
        config.setTimeoutMs(120);
        upstream.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        long started = System.nanoTime();
        DecisionService.Result result = service.evaluate(REQUEST);
        assertEquals(504, result.getStatus());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs >= 50 && elapsedMs < 2000, "Elapsed: " + elapsedMs);
        assertEquals(1, upstream.getRequestCount());
        assertTrue(recordedModels.isEmpty());
    }

    @Test
    void usageRecorderFailureDoesNotChangeDecisionResponse() throws Exception {
        DecisionService failingRecorder = new DecisionService(() -> config, (model, tokens) -> {
            throw new IllegalStateException("statistics unavailable");
        });
        upstream.enqueue(new MockResponse().setBody(RESPONSE));
        DecisionService.Result result = failingRecorder.evaluate(REQUEST);
        assertEquals(200, result.getStatus());
        assertEquals(RESPONSE, result.getBody());
    }

    @Test
    void disabledOrUnconfiguredServiceReturns503WithoutCallingProvider() {
        config.setEnabled(false);
        assertEquals(503, service.evaluate(REQUEST).getStatus());
        config.setEnabled(true);
        config.setApiKey(null);
        config.setApiKeys(null);
        assertEquals(503, service.evaluate(REQUEST).getStatus());
        config.setApiKey("provider-key");
        config.setEndpoint(null);
        assertEquals(503, service.evaluate(REQUEST).getStatus());
        assertEquals(0, upstream.getRequestCount());
    }
}
