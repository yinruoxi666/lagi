package ai.vector.impl;

import ai.common.pojo.VectorStoreConfig;
import ai.embedding.Embeddings;
import ai.vector.diagnostics.VectorSearchPerformanceContext;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChromaV2VectorStoreRequestBodyLogTest {
    private static final String GET_BODY = "{\"where\":{\"$and\":[" +
            "{\"parent_id\":{\"$in\":[\"parent-123\"]}}," +
            "{\"source\":{\"$in\":[\"file\",\"qa\"]}}]}}";
    private static final String QUERY_VECTOR = "[0.123456,0.654321]";

    private Logger logger;
    private ListAppender<ILoggingEvent> appender;
    private boolean originalAdditive;

    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger(VectorSearchPerformanceContext.class);
        originalAdditive = logger.isAdditive();
        logger.setAdditive(false);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setAdditive(originalAdditive);
        appender.stop();
    }

    @Test
    void logsFullGetBodyOnlyInsidePerformanceContextAndDoesNotLogQueryVector() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ids\":[]}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ids\":[]}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ids\":[]}"));
        server.start();
        try {
            TestStore store = new TestStore(config(server));
            String getUrl = server.url("/api/v2/tenants/default/databases/default/collections/c1/get").toString();
            String queryUrl = server.url("/api/v2/tenants/default/databases/default/collections/c1/query").toString();

            try (VectorSearchPerformanceContext.Scope ignored =
                         VectorSearchPerformanceContext.open("get-body-log-test")) {
                store.post(getUrl, GET_BODY);
                store.post(queryUrl, "{\"query_embeddings\":[" + QUERY_VECTOR + "]}");
            }
            store.post(getUrl, GET_BODY);

            List<String> bodyMessages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("Chroma get请求body="))
                    .collect(java.util.stream.Collectors.toList());
            assertEquals(1, bodyMessages.size());
            assertTrue(bodyMessages.get(0).contains("请求ID=get-body-log-test"));
            assertTrue(bodyMessages.get(0).contains("Chroma get请求body=" + GET_BODY));
            assertTrue(bodyMessages.get(0).contains("日志截断=false"));
            assertFalse(allMessages().contains(QUERY_VECTOR));
        } finally {
            server.shutdown();
        }
    }

    @Test
    void truncatesOversizedGetBody() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ids\":[]}"));
        server.start();
        try {
            TestStore store = new TestStore(config(server));
            String getUrl = server.url("/api/v2/tenants/default/databases/default/collections/c1/get").toString();
            StringBuilder body = new StringBuilder("{\"ids\":[\"");
            for (int i = 0; i < 9000; i++) {
                body.append('x');
            }
            body.append("tail-must-not-appear\"]}");

            try (VectorSearchPerformanceContext.Scope ignored =
                         VectorSearchPerformanceContext.open("large-get-body-log-test")) {
                store.post(getUrl, body.toString());
            }

            String message = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(value -> value.contains("Chroma get请求body="))
                    .findFirst()
                    .orElse("");
            assertTrue(message.contains("日志截断=true"));
            assertFalse(message.contains("tail-must-not-appear"));
        } finally {
            server.shutdown();
        }
    }

    private VectorStoreConfig config(MockWebServer server) throws Exception {
        VectorStoreConfig config = new ObjectMapper().readValue("{}", VectorStoreConfig.class);
        config.setUrl(server.url("/").toString());
        return config;
    }

    private String allMessages() {
        StringBuilder messages = new StringBuilder();
        for (ILoggingEvent event : appender.list) {
            messages.append(event.getFormattedMessage()).append('\n');
        }
        return messages.toString();
    }

    private static final class TestStore extends ChromaV2VectorStore {
        private TestStore(VectorStoreConfig config) {
            super(config, new NoOpEmbeddings());
        }

        private String post(String url, String body) {
            return postJson(url, body);
        }
    }

    private static final class NoOpEmbeddings implements Embeddings {
        @Override
        public List<List<Float>> createEmbedding(List<String> docs) {
            return Collections.emptyList();
        }

        @Override
        public List<Float> createEmbedding(String doc) {
            return Collections.emptyList();
        }
    }
}
