package ai.agent.chat.lydaas;

import ai.common.exception.RRException;
import ai.config.pojo.AgentConfig;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatCompletionResult;
import ai.openai.pojo.ChatMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PekIcdhAgentTest {
    @Test
    void sendsSeparateTenantAndUserAndReusesTheConversationForTheSameSession() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            String finish = "{\"content\":{\"text\":\"answer\"},\"chatStatus\":\"CHAT_STATUS_END\","
                    + "\"chatId\":\"turn-1\",\"conversationId\":\"conversation-1\"}";
            for (int i = 0; i < 3; i++) {
                server.enqueue(events(finish));
            }
            PekIcdhAgent agent = new PekIcdhAgent(config(server.url("/").toString()));
            ChatCompletionRequest firstTurn = request("same-session", false);
            firstTurn.setStream(null); // The public JSON API makes this flag optional.
            assertEquals("answer", content(agent.communicate(firstTurn)));
            RecordedRequest first = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals("POST", first.getMethod());
            assertEquals("/quick/agent/chat/sse", first.getPath());
            assertEquals("test-authorization", first.getHeader("Authorization"));
            JsonObject body = JsonParser.parseString(first.getBody().readUtf8()).getAsJsonObject();
            assertEquals("test-tenant", body.get("tenantId").getAsString());
            assertEquals("test-user", body.get("userId").getAsString());
            assertEquals("test-app", body.get("agentInstanceId").getAsString());
            assertEquals("question", body.get("query").getAsString());
            assertFalse(body.get("isStream").getAsBoolean());
            assertFalse(body.has("dataList"));

            agent.communicate(request("same-session", false));
            JsonObject previous = bodyOf(server).getAsJsonArray("dataList").get(0).getAsJsonObject();
            assertEquals("conversation-1", previous.get("conversationId").getAsString());
            assertEquals("turn-1", previous.get("chatId").getAsString());

            agent.communicate(request("other-session", false));
            assertFalse(bodyOf(server).has("dataList"));
        }
    }

    @Test
    void streamsOnlyNewTextAndAcceptsTheFullConfiguredEndpoint() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(events("{\"content\":{\"docAskContent\":\"A\"}}",
                    "{\"content\":{\"docAskContent\":\"AB\"}}",
                    "{\"content\":{\"docAskContent\":\"AB\"},\"isEnd\":true}"));
            PekIcdhAgent agent = new PekIcdhAgent(config(server.url("/quick/agent/chat/sse").toString()));
            List<ChatCompletionResult> chunks = agent.streamCommunicate(request("stream-session", true))
                    .toList().blockingGet();
            assertEquals(2, chunks.size());
            assertEquals("A", content(chunks.get(0)));
            assertEquals("B", content(chunks.get(1)));
            assertTrue(bodyOf(server).get("isStream").getAsBoolean());
        }
    }

    @Test
    void identifiesMissingTenantAndUserBeforeMakingAnUpstreamRequest() {
        AgentConfig config = config("http://127.0.0.1:1");
        PekIcdhAgent agent = new PekIcdhAgent(config);
        config.setTenantId("");
        assertTrue(assertThrows(RRException.class, () -> agent.communicate(request("s", false)))
                .getMsg().contains("tenantId"));
        config.setTenantId("test-tenant");
        config.setUserId("");
        assertTrue(assertThrows(RRException.class, () -> agent.communicate(request("s", false)))
                .getMsg().contains("userId"));
    }

    private static MockResponse events(String... json) {
        StringBuilder body = new StringBuilder();
        for (String event : json) {
            JsonObject frame = JsonParser.parseString(event).getAsJsonObject();
            frame.addProperty("msgType", "AGENT_CHAT_MESSAGE");
            body.append("data: ").append(frame).append("\n\n");
        }
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body.toString());
    }

    private static JsonObject bodyOf(MockWebServer server) throws InterruptedException {
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        return JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
    }

    private static AgentConfig config(String endpoint) {
        return AgentConfig.builder().endpoint(endpoint).appId("test-app").token("test-authorization")
                .tenantId("test-tenant").userId("test-user").build();
    }

    private static ChatCompletionRequest request(String sessionId, boolean stream) {
        ChatCompletionRequest request = new ChatCompletionRequest();
        request.setSessionId(sessionId);
        request.setStream(stream);
        request.setMessages(Collections.singletonList(ChatMessage.builder().role("user").content("question").build()));
        return request;
    }

    private static String content(ChatCompletionResult result) {
        return result.getChoices().get(0).getMessage().getContent();
    }
}
