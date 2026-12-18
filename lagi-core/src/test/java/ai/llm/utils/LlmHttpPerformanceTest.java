package ai.llm.utils;

import ai.llm.pojo.LlmApiResponse;
import ai.openai.pojo.ChatCompletionResult;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class LlmHttpPerformanceTest {
    private final MockWebServer server = new MockWebServer();
    private final Logger logger = (Logger) LoggerFactory.getLogger(OpenAiApiUtil.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private String url;
    private static final String BODY = "{\"model\":\"deepseek-flash\",\"messages\":[{\"content\":\"secret-prompt\"}]}";

    @BeforeEach void start() throws Exception {
        server.start();
        url = server.url("/v1/chat/completions?key=secret-query").toString();
        events.start();
        logger.addAppender(events);
        MDC.put(CompletionDiagnostics.MDC_KEY, "probe-request");
    }

    @AfterEach void stop() throws Exception {
        MDC.remove(CompletionDiagnostics.MDC_KEY);
        logger.detachAppender(events);
        events.stop();
        server.shutdown();
    }

    private List<String> diagnostics() {
        return events.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(s -> s.contains("[LLM_HTTP_PERF]")).collect(Collectors.toList());
    }

    private LlmApiResponse stream() {
        return OpenAiApiUtil.streamCompletions("secret-key", url, 8, BODY, data -> {
            if (data.equals("[DONE]")) return null;
            ChatCompletionResult chunk = new ChatCompletionResult();
            chunk.setId("completion-123");
            return chunk;
        }, r -> 503, Collections.singletonMap("Authorization", "Bearer secret-key"));
    }

    private MockResponse sse() {
        return new MockResponse().addHeader("Content-Type", "text/event-stream")
                .setBody("data: secret-reply\n\ndata: more\n\ndata: [DONE]\n\n");
    }

    @Test void fastStreamKeepsSingleExistingLog() {
        server.enqueue(sse());
        assertEquals(2, stream().getStreamData().toList().blockingGet().size());
        assertTrue(diagnostics().isEmpty());
        assertEquals(1, events.list.size());
        assertTrue(events.list.get(0).getFormattedMessage().contains("First stream data received"));
    }

    @Test void delayedFirstEventIsDifferentFromDelayedHeaders() {
        server.enqueue(sse().setBodyDelay(3150, TimeUnit.MILLISECONDS));
        assertEquals(2, stream().getStreamData().toList().blockingGet().size());
        assertEquals(1, diagnostics().size());
        String line = diagnostics().get(0);
        assertTrue(line.contains("requestId=probe-request"));
        assertTrue(line.contains("completionId=completion-123"));
        assertTrue(line.contains("stream=true"));
        assertTrue(line.contains("reused=false"));
        assertTrue(line.matches(".*tcpMs=\\d+ .*"));
        assertTrue(line.matches(".*headersMs=\\d{1,3} .*"));
        assertTrue(line.matches(".*firstEventMs=[3-9]\\d{3} .*"));
        assertFalse(line.contains("secret-"));
    }

    @Test void delayedSynchronousHeadersIncludeNetworkBreakdown() {
        server.enqueue(new MockResponse().setBody("{}").setHeadersDelay(3150, TimeUnit.MILLISECONDS));
        assertEquals(200, OpenAiApiUtil.completions("secret-key", url, 8, BODY,
                s -> new ChatCompletionResult(), r -> 500, Collections.emptyMap(), null).getCode());
        assertEquals(1, diagnostics().size());
        String line = diagnostics().get(0);
        assertTrue(line.contains("stream=false"));
        assertTrue(line.matches(".*headersMs=[3-9]\\d{3} .*"));
        assertTrue(line.contains("firstEventMs=-1"));
        assertFalse(line.contains("secret-"));
    }

    @Test void rejectedStreamReportsOneSanitizedFailure() {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("secret-reply"));
        assertEquals(503, stream().getCode());
        assertEquals(1, diagnostics().size());
        assertTrue(diagnostics().get(0).contains("status=503"));
        assertFalse(diagnostics().get(0).contains("secret-"));
    }

    @Test void w3cTraceFallsBackSafelyAndScopeRestoresOuterIds() {
        String trace = "abcde000112233445566778899abcdef";
        try (CompletionDiagnostics.Scope scope = new CompletionDiagnostics.Scope(
                "bad\nsecret-tlog", null, "00-" + trace + "-0123456789abcdef-01")) {
            server.enqueue(new MockResponse().setResponseCode(429));
            stream();
            assertTrue(diagnostics().get(0).contains("traceId=" + trace));
            assertFalse(diagnostics().get(0).contains("secret-tlog"));
            assertTrue(diagnostics().get(0).contains("requestId=" + CompletionDiagnostics.requestId()));
        }
        assertEquals("probe-request", CompletionDiagnostics.requestId());
        assertNull(MDC.get(CompletionDiagnostics.TRACE_KEY));
    }

    private CompletableFuture<String> rejected(String tlog) {
        return CompletableFuture.supplyAsync(() -> {
            try (CompletionDiagnostics.Scope scope = new CompletionDiagnostics.Scope(tlog, "ignore", null)) {
                stream();
                return CompletionDiagnostics.requestId();
            }
        });
    }

    @Test void concurrentCallbacksKeepSeparateTraceIds() {
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        CompletableFuture<String> one = rejected("trace001");
        CompletableFuture<String> two = rejected("trace002");
        CompletableFuture.allOf(one, two).join();
        assertNotEquals(one.join(), two.join());
        assertEquals(2, diagnostics().size());
        assertTrue(diagnostics().stream().anyMatch(s -> s.contains("traceId=trace001 requestId=" + one.join())));
        assertTrue(diagnostics().stream().anyMatch(s -> s.contains("traceId=trace002 requestId=" + two.join())));
    }

    @Test void timeoutKeepsMappingAndDoesNotLogRawUrl() {
        server.enqueue(sse().setHeadersDelay(1500, TimeUnit.MILLISECONDS));
        LlmApiResponse result = OpenAiApiUtil.streamCompletions("secret-key", url, 1, BODY,
                d -> null, r -> 503, Collections.emptyMap());
        assertEquals(LLMErrorConstants.TIME_OUT, result.getCode());
        assertEquals(1, diagnostics().size());
        assertTrue(diagnostics().get(0).contains("error=SocketTimeoutException"));
        assertFalse(diagnostics().get(0).contains("secret-"));
    }

    @Test void slowStreamWithHttpFailureStillEmitsOneError() {
        server.enqueue(new MockResponse().setResponseCode(429)
                .setHeadersDelay(3100, TimeUnit.MILLISECONDS).setBody("secret-error"));
        stream();
        assertEquals(1, diagnostics().size());
        assertTrue(diagnostics().get(0).contains("status=429"));
        assertTrue(events.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR));
    }

    @Test void fastSyncDoesNotAddNetworkSummary() {
        server.enqueue(new MockResponse().setBody("{}"));
        assertEquals(200, OpenAiApiUtil.completions("secret-key", url, 8, BODY,
                s -> new ChatCompletionResult(), r -> 503, Collections.emptyMap(), null).getCode());
        assertTrue(diagnostics().isEmpty());
    }

    @Test void directSyncFailureUsesSameIdAsExistingDiagnostics() {
        MDC.remove(CompletionDiagnostics.MDC_KEY);
        server.enqueue(new MockResponse().setResponseCode(502).setBody("{}"));
        OpenAiApiUtil.completions("secret-key", url, 8, BODY.replace(":", ": "),
                s -> new ChatCompletionResult(), r -> 503, Collections.emptyMap(), null);
        String start = events.list.get(0).getFormattedMessage();
        String id = start.split("id=")[1].split(" ")[0];
        assertEquals(1, diagnostics().size());
        String line = diagnostics().get(0);
        assertTrue(line.contains("requestId=" + id));
        assertTrue(line.contains("model=deepseek-flash"));
        assertTrue(line.contains("mappedCode=503"));
    }
}
