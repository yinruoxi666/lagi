package ai.servlet.api;

import ai.common.exception.RRException;
import ai.config.pojo.AgentConfig;
import ai.openai.pojo.ChatCompletionChoice;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatCompletionResult;
import ai.openai.pojo.ChatMessage;
import ai.utils.YmlLoader;
import ai.worker.PekIcdhAgentWorker;
import cn.hutool.core.lang.TypeReference;
import com.google.gson.JsonParser;
import io.reactivex.Observable;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class WorkerApiServletPekIcdhTest {
    private final PekIcdhAgentWorker worker = mock(PekIcdhAgentWorker.class);
    private final HttpServletResponse response = mock(HttpServletResponse.class);

    @Test
    void missingStreamFlagReturnsJson() throws Exception {
        when(worker.completions(any())).thenReturn(chunk("answer"));
        String body = post("{\"messages\":[{\"role\":\"user\",\"content\":\"question\"}]}");
        assertEquals("answer", JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("choices")
                .get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString());
        verify(response).setContentType("application/json;charset=utf-8");
        verify(worker).completions(any(ChatCompletionRequest.class));
    }

    @Test
    void streamsDataAndTerminatesExactlyOnce() throws Exception {
        when(worker.work(eq("pek-icdh"), any())).thenReturn(Observable.just(chunk("A"), chunk("B")));
        String[] frames = post("{\"stream\":true}").split("\n\n");
        assertEquals(3, frames.length);
        assertTrue(frames[0].contains("\"content\":\"A\""));
        assertTrue(frames[1].contains("\"content\":\"B\""));
        assertEquals("data: [DONE]", frames[2]);
        verify(response).setHeader("Content-Type", "text/event-stream;charset=utf-8");
    }

    @Test
    void writesTheUpstreamErrorAfterAnyPartialAnswerAndThenTerminates() throws Exception {
        when(worker.work(eq("pek-icdh"), any())).thenReturn(Observable.just(chunk("partial"))
                .concatWith(Observable.error(new RRException(503, "upstream unavailable"))));
        String[] frames = post("{\"stream\":true}").split("\n\n");
        assertEquals(3, frames.length);
        assertTrue(frames[0].contains("\"content\":\"partial\""));
        assertEquals(503, JsonParser.parseString(frames[1].substring(6)).getAsJsonObject().get("code").getAsInt());
        assertEquals("data: [DONE]", frames[2]);
    }

    @Test
    void terminatesAnEmptyStream() throws Exception {
        when(worker.work(eq("pek-icdh"), any())).thenReturn(Observable.empty());
        assertEquals("data: [DONE]\n\n", post("{\"stream\":true}"));
    }

    @Test
    void bundledConfigRegistersTheAgentWithNoDeploymentCredentials() {
        List<AgentConfig> agents = YmlLoader.loaderProperties("agent.yml", "agents",
                new TypeReference<List<AgentConfig>>() {});
        AgentConfig agent = agents.stream().filter(item -> "pek_icdh".equals(item.getName())).findFirst().get();
        assertEquals("ai.agent.chat.lydaas.PekIcdhAgent", agent.getDriver());
        assertEquals("", agent.getToken());
        assertEquals("", agent.getAppId());
        assertEquals("", agent.getTenantId());
        assertEquals("", agent.getUserId());
    }

    private String post(String json) throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/v1/worker/pekIcdhCompletions");
        StringWriter output = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(output));
        new WorkerApiServlet(worker) {
            @Override
            protected String requestToJson(HttpServletRequest req) {
                return json;
            }
        }.doPost(request, response);
        return output.toString();
    }

    private static ChatCompletionResult chunk(String content) {
        ChatCompletionChoice choice = new ChatCompletionChoice();
        choice.setMessage(ChatMessage.builder().role("assistant").content(content).build());
        ChatCompletionResult result = new ChatCompletionResult();
        result.setChoices(Collections.singletonList(choice));
        return result;
    }
}
