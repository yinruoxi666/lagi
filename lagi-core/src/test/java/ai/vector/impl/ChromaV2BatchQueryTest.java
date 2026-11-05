package ai.vector.impl;

import ai.common.pojo.VectorStoreConfig;
import ai.embedding.Embeddings;
import ai.vector.pojo.IndexRecord;
import ai.vector.pojo.MultiQueryCondition;
import ai.vector.pojo.QueryCondition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChromaV2BatchQueryTest {
    @Test
    void keepsEmptyRowsAndSendsOneQueryThroughTheConcurrencyProxy() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"name\":\"tenant\"}"));
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setBody("{\"id\":\"collection\"}"));
            server.enqueue(new MockResponse().setBody("{\"ids\":[[],[\"answer\"]],"
                    + "\"documents\":[[],[\"match\"]],\"metadatas\":[[],[{\"source\":\"qa\"}]],"
                    + "\"distances\":[[],[0.125]]}"));
            server.enqueue(new MockResponse().setBody("{\"ids\":[\"single\"]}"));
            server.start();

            VectorStoreConfig config = mapper.readValue("{}", VectorStoreConfig.class);
            config.setUrl(server.url("/").toString());
            config.setConcurrency(1);
            ProxyVectorStore store = new ProxyVectorStore(new ChromaV2VectorStore(config, new TestEmbeddings()));
            List<List<IndexRecord>> results = store.query(MultiQueryCondition.builder()
                    .category("qa").texts(Arrays.asList("first", "second")).n(3)
                    .where(Collections.singletonMap("source", "qa")).build());

            assertEquals(2, results.size());
            assertTrue(results.get(0).isEmpty());
            IndexRecord hit = results.get(1).get(0);
            assertEquals("answer", hit.getId());
            assertEquals("match", hit.getDocument());
            assertEquals("qa", hit.getMetadata().get("source"));
            assertEquals(0.125f, hit.getDistance(), 0.00001f);
            assertEquals(4, server.getRequestCount());
            server.takeRequest();
            server.takeRequest();
            server.takeRequest();
            RecordedRequest query = server.takeRequest();
            assertTrue(query.getPath().endsWith("/collections/collection/query"));
            JsonNode body = mapper.readTree(query.getBody().readUtf8());
            assertEquals(2, body.path("query_embeddings").size());
            assertEquals(3, body.path("n_results").asInt());
            assertEquals("qa", body.path("where").path("source").asText());

            List<IndexRecord> single = store.query(QueryCondition.builder().category("qa").text("first").n(1).build());
            assertEquals("single", single.get(0).getId());
        }
    }

    private static class TestEmbeddings implements Embeddings {
        @Override
        public List<List<Float>> createEmbedding(List<String> docs) {
            return Collections.nCopies(docs.size(), Collections.singletonList(0.5f));
        }

        @Override
        public List<Float> createEmbedding(String doc) {
            return Collections.singletonList(0.5f);
        }
    }
}
