package ai.llm.adapter.impl;

import ai.common.ModelService;
import ai.common.pojo.Backend;
import ai.common.pojo.Driver;
import ai.config.ConfigUtil;
import ai.config.GlobalConfigurations;
import ai.config.pojo.ModelFunction;
import ai.config.pojo.ModelFunctions;
import ai.llm.adapter.ILlmAdapter;
import ai.llm.pojo.EnhanceChatCompletionRequest;
import ai.llm.routing.BringYourOwnKeyRouter;
import ai.manager.Html2ContentManager;
import ai.manager.LlmInstructionManager;
import ai.manager.LlmManager;
import ai.manager.MultimodalAIManager;
import ai.openai.pojo.ChatCompletionChoice;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatCompletionResult;
import ai.openai.pojo.ChatMessage;
import ai.openai.pojo.ExtraBody;
import ai.wrapper.impl.AlibabaAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.reactivex.Observable;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ModelAliasSupportTest {

    @AfterEach
    void tearDown() {
        LlmManager.getInstance().clear();
        Html2ContentManager.getInstance().clear();
        LlmInstructionManager.getInstance().clear();
        ConfigUtil.setAppHost(null);
        ConfigUtil.setAppPort(0);
        ConfigUtil.APP_CONTAINER_URL = null;
    }

    @Test
    void parsesAndMergesAliasConfigSafely() {
        Map<String, String> parsed = ModelService.parseAliasMap(
                " deepseek-flash = deepseek-v4.1-flash-1214 ,\n"
                        + "invalid_pair, =missingKey, missingVal= , "
                        + "deepseek-flash=ignored-duplicate, qwen-fast=qwen3.6-plus ");
        assertEquals(2, parsed.size());
        assertEquals("deepseek-v4.1-flash-1214", parsed.get("deepseek-flash"));
        assertEquals("qwen3.6-plus", parsed.get("qwen-fast"));

        String merged = ModelService.mergeAlias(
                "deepseek-flash=old-target,other=keep-me",
                "deepseek-flash=deepseek-v4.1-flash-1214,new-alias=new-target");
        Map<String, String> mergedMap = ModelService.parseAliasMap(merged);
        assertEquals("deepseek-v4.1-flash-1214", mergedMap.get("deepseek-flash"));
        assertEquals("keep-me", mergedMap.get("other"));
        assertEquals("new-target", mergedMap.get("new-alias"));
    }

    @Test
    void applyModelAliasIsSingleHopAndIdempotent() {
        OpenAIStandardAdapter adapter = new OpenAIStandardAdapter();
        adapter.setModel("a");
        adapter.setAlias("a=b,b=c");

        ChatCompletionRequest request = userRequest(null);
        adapter.applyModelAlias(request);
        assertEquals("b", request.getModel());
        assertEquals("a", request.getOriginalModel());
        assertTrue(request.isModelAliasResolved());

        // Calling again must not double-hop b -> c
        adapter.applyModelAlias(request);
        assertEquals("b", request.getModel());
    }

    @Test
    void deepSeekAdapterRewritesAliasInCompletionAndStream() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"id\":\"cmpl-1\",\"model\":\"deepseek-v4.1-flash-1214\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}"));
            server.enqueue(sseResponse("deepseek-v4.1-flash-1214", "stream-hi"));

            DeepSeekAdapter adapter = new DeepSeekAdapter();
            adapter.setApiKey("sk-test");
            adapter.setApiAddress(server.url("/v1/chat/completions").toString());
            adapter.setModel("deepseek-flash");
            adapter.setAlias("deepseek-flash=deepseek-v4.1-flash-1214");

            ChatCompletionResult syncResult = adapter.completions(userRequest("deepseek-flash"));
            assertEquals("deepseek-v4.1-flash-1214", syncResult.getModel());
            assertEquals("hi", syncResult.getChoices().get(0).getMessage().getContent());

            RecordedRequest syncReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(syncReq);
            JsonObject syncBody = JsonParser.parseString(syncReq.getBody().readUtf8()).getAsJsonObject();
            assertEquals("deepseek-v4.1-flash-1214", syncBody.get("model").getAsString());
            // Resolved model contains deepseek-v4, so enable_thinking=false should apply (not thinking.disabled)
            assertFalse(syncBody.get("enable_thinking").getAsBoolean());
            assertFalse(syncBody.has("thinking"));

            ChatCompletionRequest streamRequest = userRequest("deepseek-flash");
            streamRequest.setStream(true);
            List<ChatCompletionResult> chunks = adapter.streamCompletions(streamRequest)
                    .timeout(5, TimeUnit.SECONDS)
                    .toList()
                    .blockingGet();
            assertFalse(chunks.isEmpty());
            assertEquals("deepseek-v4.1-flash-1214", chunks.get(0).getModel());

            RecordedRequest streamReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(streamReq);
            JsonObject streamBody = JsonParser.parseString(streamReq.getBody().readUtf8()).getAsJsonObject();
            assertEquals("deepseek-v4.1-flash-1214", streamBody.get("model").getAsString());
        }
    }

    @Test
    void openAIStandardAdapterSupportsAliasForCompletionStreamRetryAndResponseProtocol() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            // 1. Empty stream then real stream on retry
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"id\":\"empty\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}\n\n"
                            + "data: [DONE]\n\n"));
            server.enqueue(sseResponse("deepseek-v4.1-flash-1214", "retried-ok"));
            // 2. Response protocol
            server.enqueue(jsonResponse("{\"id\":\"resp-1\",\"model\":\"deepseek-v4.1-flash-1214\",\"status\":\"completed\","
                    + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"resp-ok\"}]}]}"));

            OpenAIStandardAdapter adapter = new OpenAIStandardAdapter();
            adapter.setApiKey("sk-yitu");
            adapter.setApiAddress(server.url("/v1/chat/completions").toString());
            adapter.setModel("deepseek-flash");
            adapter.setAlias("deepseek-flash=deepseek-v4.1-flash-1214");

            // Direct buildRequestJson without setDefaultField also resolves alias
            JsonObject directPayload = JsonParser.parseString(
                    adapter.buildRequestJson(userRequest("deepseek-flash"))).getAsJsonObject();
            assertEquals("deepseek-v4.1-flash-1214", directPayload.get("model").getAsString());

            ChatCompletionRequest streamReq = userRequest("deepseek-flash");
            streamReq.setStream(true);
            List<ChatCompletionResult> streamResults = adapter.streamCompletions(streamReq)
                    .timeout(5, TimeUnit.SECONDS)
                    .toList()
                    .blockingGet();
            assertTrue(streamResults.stream().anyMatch(r -> r.getChoices() != null
                    && !r.getChoices().isEmpty()
                    && r.getChoices().get(0).getDelta() != null
                    && "retried-ok".equals(r.getChoices().get(0).getDelta().getContent())));

            RecordedRequest attempt1 = server.takeRequest(2, TimeUnit.SECONDS);
            RecordedRequest attempt2 = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(attempt1);
            assertNotNull(attempt2);
            assertEquals("deepseek-v4.1-flash-1214",
                    JsonParser.parseString(attempt1.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());
            assertEquals("deepseek-v4.1-flash-1214",
                    JsonParser.parseString(attempt2.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());

            // Response protocol
            adapter.setProtocol("response");
            ChatCompletionResult respResult = adapter.completions(userRequest("deepseek-flash"));
            assertEquals("resp-ok", respResult.getChoices().get(0).getMessage().getContent());

            RecordedRequest responseApiReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(responseApiReq);
            assertEquals("/v1/responses", responseApiReq.getPath());
            assertEquals("deepseek-v4.1-flash-1214",
                    JsonParser.parseString(responseApiReq.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());
        }
    }

    @Test
    void doubaoAdapterSupportsAliasInBothCompletionAndResponseProtocols() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"id\":\"c1\",\"model\":\"ep-2026-prod\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"));
            server.enqueue(jsonResponse("{\"id\":\"r1\",\"model\":\"ep-2026-prod\",\"status\":\"completed\","
                    + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok-resp\"}]}]}"));

            DoubaoAdapter adapter = new DoubaoAdapter();
            adapter.setApiKey("ark-key");
            adapter.setApiAddress(server.url("/api/v3/chat/completions").toString());
            adapter.setModel("doubao-pro-4k");
            adapter.setAlias("doubao-pro-4k=ep-2026-prod");

            adapter.completions(userRequest("doubao-pro-4k"));
            RecordedRequest completionReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(completionReq);
            JsonObject completionBody = JsonParser.parseString(completionReq.getBody().readUtf8()).getAsJsonObject();
            assertEquals("ep-2026-prod", completionBody.get("model").getAsString());
            assertEquals("disabled", completionBody.getAsJsonObject("thinking").get("type").getAsString());

            adapter.setProtocol("response");
            adapter.completions(userRequest("doubao-pro-4k"));
            RecordedRequest responseReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(responseReq);
            assertEquals("/api/v3/responses", responseReq.getPath());
            JsonObject responseBody = JsonParser.parseString(responseReq.getBody().readUtf8()).getAsJsonObject();
            assertEquals("ep-2026-prod", responseBody.get("model").getAsString());
        }
    }

    @Test
    void qwenAndAzureAndOtherNonStandardAdaptersApplyAlias() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            // Qwen response protocol
            server.enqueue(jsonResponse("{\"id\":\"q1\",\"model\":\"qwen3.6-plus\",\"status\":\"completed\","
                    + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"qwen-ok\"}]}]}"));
            // Azure completion protocol
            server.enqueue(jsonResponse("{\"id\":\"az1\",\"model\":\"gpt-4o-deploy\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"azure-ok\"},\"finish_reason\":\"stop\"}]}"));
            // Azure response protocol
            server.enqueue(jsonResponse("{\"id\":\"az2\",\"model\":\"gpt-4o-deploy\",\"status\":\"completed\","
                    + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"azure-resp-ok\"}]}]}"));

            QwenAdapter qwen = new QwenAdapter();
            qwen.setApiKey("sk-qwen");
            qwen.setApiAddress(server.url("/v1/responses").toString());
            qwen.setProtocol("response");
            qwen.setModel("qwen-fast");
            qwen.setAlias("qwen-fast=qwen3.6-plus");
            qwen.completions(userRequest("qwen-fast"));
            RecordedRequest qwenReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(qwenReq);
            assertEquals("qwen3.6-plus",
                    JsonParser.parseString(qwenReq.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());

            GPTAzureAdapter azure = new GPTAzureAdapter();
            azure.setApiKey("az-key");
            azure.setEndpoint(server.url("/").toString());
            azure.setDeployment("default-deploy");
            azure.setApiVersion("2025-01-01-preview");
            azure.setModel("my-gpt");
            azure.setAlias("my-gpt=gpt-4o-deploy");

            azure.completions(userRequest("my-gpt"));
            RecordedRequest azCompReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(azCompReq);
            assertTrue(azCompReq.getPath().startsWith("/openai/deployments/gpt-4o-deploy/chat/completions"));
            assertEquals("gpt-4o-deploy",
                    JsonParser.parseString(azCompReq.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());

            azure.setProtocol("response");
            azure.completions(userRequest("my-gpt"));
            RecordedRequest azRespReq = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(azRespReq);
            assertEquals("/openai/v1/responses", azRespReq.getPath());
            assertEquals("gpt-4o-deploy",
                    JsonParser.parseString(azRespReq.getBody().readUtf8()).getAsJsonObject().get("model").getAsString());
        }

        // Verify all remaining ModelService-based adapters resolve alias in setDefaultField
        List<ModelService> adapters = Arrays.asList(
                new ClaudeAdapter(),
                new GPTAdapter(),
                new GeminiAdapter(),
                new GrokAdapter(),
                new SenseChatAdapter(),
                new SparkAdapter(),
                new QwenCompatibleAdapter(),
                new MoonshotAdapter(),
                new ZhipuAdapter(),
                new MiniMaxAdapter(),
                new OpenRouterAdapter(),
                new BaichuanAdapter(),
                new ErnieAdapter(),
                new HunYuanAdapter(),
                new StepFunAdapter(),
                new XiaoMiAdapter(),
                new VicunaAdapter(),
                new MetaModelAdapter()
        );
        for (ModelService adapter : adapters) {
            adapter.setAlias("deepseek-flash=deepseek-v4.1-flash-1214");
            ChatCompletionRequest req = userRequest("deepseek-flash");
            adapter.applyModelAlias(req);
            assertEquals("deepseek-v4.1-flash-1214", req.getModel(),
                    "Expected alias rewrite for " + adapter.getClass().getSimpleName());
        }
    }

    @Test
    void proxyLlmAdapterRewritesForDelegateWhilePreservingCallerRequest() {
        CapturingAdapter delegate = new CapturingAdapter();
        delegate.setModel("deepseek-flash");
        delegate.setAlias("deepseek-flash=deepseek-v4.1-flash-1214");
        ProxyLlmAdapter proxy = new ProxyLlmAdapter(delegate);

        EnhanceChatCompletionRequest request = new EnhanceChatCompletionRequest();
        request.setModel("deepseek-flash");
        request.setEnableHook(false);
        request.setEnableAfter(false);
        ExtraBody extraBody = new ExtraBody();
        extraBody.setUserId("u-1");
        request.setExtraBody(extraBody);
        request.setMessages(Collections.singletonList(ChatMessage.builder().role("user").content("hello").build()));

        proxy.completions(request);
        assertEquals("deepseek-v4.1-flash-1214", delegate.lastSyncModel);
        // Caller's request remains intact for hooks/billing/statistics/caching
        assertEquals("deepseek-flash", request.getModel());
        assertNotNull(request.getExtraBody());
        assertFalse(request.isModelAliasResolved());

        request.setStream(true);
        proxy.streamCompletions(request).blockingFirst();
        assertEquals("deepseek-v4.1-flash-1214", delegate.lastStreamModel);
        assertEquals("deepseek-flash", request.getModel());
    }

    @Test
    void localQwenIsExplicitOnlyAndForwardsMinimalThinking() throws Exception {
        String alias = "qwen4-35b-a3b-local";
        String model = "local/Qwen4-35B-A3B";
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"id\":\"local\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"));
            Backend provider = Backend.builder().name("qwen-local").enable(true).model(alias)
                    .driver(OpenAIStandardAdapter.class.getName()).alias(alias + "=" + model)
                    .apiAddress(server.url("/v1/chat/completions").toString()).apiKey("test-key").build();
            Backend backend = Backend.builder().backend("qwen-local").model(alias)
                    .enable(true).stream(true).priority(0).build();
            ModelFunction chat = new ModelFunction(false, null, null, null, null, false, false, false, false, null);
            chat.setBackends(Collections.singletonList(backend));
            ModelFunctions functions = new ModelFunctions(null, chat, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);
            MultimodalAIManager.register(Collections.singletonList(provider), functions);

            ILlmAdapter adapter = LlmManager.getInstance().getAdapter(alias);
            assertNotNull(adapter);
            assertFalse(LlmManager.getInstance().getAdapters().contains(adapter));
            assertFalse(BringYourOwnKeyRouter.configuredModels().contains(model));
            adapter.completions(noHookRequest(alias));
            RecordedRequest sent = server.takeRequest(3, TimeUnit.SECONDS);
            assertNotNull(sent);
            JsonObject body = new JsonParser().parse(sent.getBody().readUtf8()).getAsJsonObject();
            assertEquals(model, body.get("model").getAsString());
            assertEquals("minimal", body.getAsJsonObject("chat_template_kwargs").get("reasoning_effort").getAsString());
        }
    }

    @Test
    void multimodalRegistrationSupportsAllAliasConfigPatternsEndToEnd() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            for (int i = 0; i < 4; i++) {
                server.enqueue(jsonResponse("{\"id\":\"c-" + i + "\",\"model\":\"deepseek-v4.1-flash-1214\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"));
            }
            String endpoint = server.url("/v1/chat/completions").toString();

            // Pattern A: models[].model lists alias name ("deepseek-flash"), alias maps to upstream
            Backend patternAModel = Backend.builder()
                    .name("deepseek-a")
                    .enable(true)
                    .model("deepseek-flash")
                    .driver(DeepSeekAdapter.class.getName())
                    .apiAddress(endpoint)
                    .apiKey("sk-a")
                    .alias("deepseek-flash=deepseek-v4.1-flash-1214")
                    .build();
            Backend patternAChat = Backend.builder()
                    .backend("deepseek-a")
                    .model("deepseek-flash")
                    .enable(true)
                    .priority(100)
                    .build();

            // Pattern B: models[].model lists upstream model ("yitu-real-v4"), alias introduces "yitu-flash=yitu-real-v4"
            Backend patternBModel = Backend.builder()
                    .name("yitu-b")
                    .enable(true)
                    .drivers(Collections.singletonList(Driver.builder()
                            .model("yitu-real-v4")
                            .driver(OpenAIStandardAdapter.class.getName())
                            .apiAddress(endpoint)
                            .alias("yitu-flash=yitu-real-v4")
                            .build()))
                    .apiKey("sk-b")
                    .build();
            Backend patternBChat = Backend.builder()
                    .backend("yitu-b")
                    .model("yitu-real-v4")
                    .enable(true)
                    .priority(90)
                    .build();

            // Pattern C: models[].model lists upstream model ("c-real-v4"), functions.chat.backends[] enables alias ("c-flash")
            Backend patternCModel = Backend.builder()
                    .name("yitu-c")
                    .enable(true)
                    .model("c-real-v4")
                    .driver(OpenAIStandardAdapter.class.getName())
                    .apiAddress(endpoint)
                    .apiKey("sk-c")
                    .build();
            Backend patternCChat = Backend.builder()
                    .backend("yitu-c")
                    .model("c-flash")
                    .alias("c-flash=c-real-v4")
                    .enable(true)
                    .priority(80)
                    .build();

            ModelFunction chatFn = new ModelFunction(false, null, null, null, null, false, false, false, false, null);
            chatFn.setBackends(Arrays.asList(patternAChat, patternBChat, patternCChat));
            ModelFunctions functions = new ModelFunctions(
                    null, chatFn, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);

            MultimodalAIManager.register(Arrays.asList(patternAModel, patternBModel, patternCModel), functions);

            // Pattern A: "deepseek-flash" registered, upstream target not leaked into /v1/models
            Set<String> models = BringYourOwnKeyRouter.configuredModels();
            assertTrue(models.contains("deepseek-flash"));
            assertFalse(models.contains("deepseek-v4.1-flash-1214"));
            // Pattern B: both canonical and alias registered, sharing same ProxyLlmAdapter (no duplicate in getAdapters)
            assertTrue(models.contains("yitu-real-v4"));
            assertTrue(models.contains("yitu-flash"));
            assertSame(LlmManager.getInstance().getAdapter("yitu-real-v4"),
                    LlmManager.getInstance().getAdapter("yitu-flash"));
            assertEquals(3, LlmManager.getInstance().getAdapters().size());
            // Pattern C: alias registered
            assertTrue(models.contains("c-flash"));

            LlmManager.getInstance().getAdapter("deepseek-flash").completions(noHookRequest("deepseek-flash"));
            LlmManager.getInstance().getAdapter("yitu-flash").completions(noHookRequest("yitu-flash"));
            LlmManager.getInstance().getAdapter("yitu-real-v4").completions(noHookRequest("yitu-real-v4"));
            LlmManager.getInstance().getAdapter("c-flash").completions(noHookRequest("c-flash"));

            assertEquals("deepseek-v4.1-flash-1214", takeModel(server));
            assertEquals("yitu-real-v4", takeModel(server));
            assertEquals("yitu-real-v4", takeModel(server));
            assertEquals("c-real-v4", takeModel(server));
        }
    }

    @Test
    void wrapperResolvesAliasedModelToMatchingDriver() {
        List<Driver> drivers = new AlibabaAdapter().getDrivers("qwen-fast", "qwen-fast=qwen3.5-flash");
        assertEquals(1, drivers.size());
        assertEquals(QwenAdapter.class.getName(), drivers.get(0).getDriver());
        assertEquals("qwen-fast", drivers.get(0).getModel());
    }

    @Test
    void landingFinalServerDelegatesToDownstreamAdapterWithAlias() {
        CapturingAdapter deepSeek = new CapturingAdapter();
        deepSeek.setApiKey("sk-ds");
        deepSeek.setModel("deepseek-flash");
        deepSeek.setAlias("deepseek-flash=deepseek-v4.1-flash-1214");
        LlmManager.getInstance().register("deepseek-flash", deepSeek);

        ConfigUtil.setAppHost(null);
        ConfigUtil.APP_CONTAINER_URL = "http://localhost:25007";
        LandingAdapter landing = new LandingAdapter();
        landing.setApiAddress("http://localhost:25007/v1/chat/completions");
        ProxyLlmAdapter landingProxy = new ProxyLlmAdapter(landing);

        ChatCompletionRequest req = userRequest("DeepSeek/deepseek-flash");
        req.setEnableHook(false);
        req.setEnableAfter(false);
        landingProxy.completions(req);

        assertEquals("deepseek-v4.1-flash-1214", deepSeek.lastSyncModel);
        assertEquals("DeepSeek/deepseek-flash", req.getModel());
    }

    @Test
    void yamlConfigReloadUpdatesAliasWithoutRebuild() throws Exception {
        Path tempYaml = Files.createTempFile("lagi-alias-test-", ".yml");
        ObjectMapper yamlMapper = new YAMLMapper();
        yamlMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"id\":\"r1\",\"model\":\"deepseek-v4.1-flash-1214\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"v1\"},\"finish_reason\":\"stop\"}]}"));
            server.enqueue(jsonResponse("{\"id\":\"r2\",\"model\":\"deepseek-v4.2-flash-0101\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"v2\"},\"finish_reason\":\"stop\"}]}"));
            String endpoint = server.url("/v1/chat/completions").toString();

            Files.write(tempYaml, buildMinimalYaml(endpoint, "deepseek-flash=deepseek-v4.1-flash-1214")
                    .getBytes(StandardCharsets.UTF_8));
            GlobalConfigurations cfg1 = yamlMapper.readValue(tempYaml.toFile(), GlobalConfigurations.class);
            LlmManager.getInstance().clear();
            MultimodalAIManager.register(cfg1.getModels(), cfg1.getFunctions());

            ILlmAdapter adapter1 = LlmManager.getInstance().getAdapter("deepseek-flash");
            assertNotNull(adapter1);
            ChatCompletionResult res1 = adapter1.completions(noHookRequest("deepseek-flash"));
            assertEquals("deepseek-v4.1-flash-1214", res1.getModel());
            assertEquals("deepseek-v4.1-flash-1214", takeModel(server));

            // Edit YAML only and re-register (simulating config edit + restart/reload without rebuild)
            Files.write(tempYaml, buildMinimalYaml(endpoint, "deepseek-flash=deepseek-v4.2-flash-0101")
                    .getBytes(StandardCharsets.UTF_8));
            GlobalConfigurations cfg2 = yamlMapper.readValue(tempYaml.toFile(), GlobalConfigurations.class);
            LlmManager.getInstance().clear();
            MultimodalAIManager.register(cfg2.getModels(), cfg2.getFunctions());

            ILlmAdapter adapter2 = LlmManager.getInstance().getAdapter("deepseek-flash");
            assertNotNull(adapter2);
            ChatCompletionResult res2 = adapter2.completions(noHookRequest("deepseek-flash"));
            assertEquals("deepseek-v4.2-flash-0101", res2.getModel());
            assertEquals("deepseek-v4.2-flash-0101", takeModel(server));
        } finally {
            Files.deleteIfExists(tempYaml);
        }
    }

    @Test
    void explicitModelRegistrationTakesPrecedenceOverImplicitAlias() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"id\":\"r1\",\"model\":\"explicit-target\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"));
            String endpoint = server.url("/v1/chat/completions").toString();

            // Backend 1 registers real model "b1-real" with implicit alias "shared-name=b1-real"
            Backend backend1 = Backend.builder()
                    .name("b1")
                    .enable(true)
                    .model("b1-real")
                    .driver(OpenAIStandardAdapter.class.getName())
                    .apiAddress(endpoint)
                    .apiKey("sk-1")
                    .alias("shared-name=b1-real")
                    .build();
            // Backend 2 explicitly registers "shared-name" with alias "shared-name=explicit-target"
            Backend backend2 = Backend.builder()
                    .name("b2")
                    .enable(true)
                    .model("shared-name")
                    .driver(OpenAIStandardAdapter.class.getName())
                    .apiAddress(endpoint)
                    .apiKey("sk-2")
                    .alias("shared-name=explicit-target")
                    .build();

            ModelFunction chatFn = new ModelFunction(false, null, null, null, null, false, false, false, false, null);
            chatFn.setBackends(Arrays.asList(
                    Backend.builder().backend("b1").model("b1-real").enable(true).priority(100).build(),
                    Backend.builder().backend("b2").model("shared-name").enable(true).priority(90).build()));
            ModelFunctions functions = new ModelFunctions(
                    null, chatFn, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);

            MultimodalAIManager.register(Arrays.asList(backend1, backend2), functions);

            ILlmAdapter shared = LlmManager.getInstance().getAdapter("shared-name");
            assertNotNull(shared);
            shared.completions(noHookRequest("shared-name"));
            assertEquals("explicit-target", takeModel(server));
        }
    }

    private static String buildMinimalYaml(String apiAddress, String alias) {
        return "system_title: LinkMind\n"
                + "models:\n"
                + "  - name: deepseek\n"
                + "    type: DeepSeek\n"
                + "    enable: true\n"
                + "    model: deepseek-flash\n"
                + "    driver: ai.llm.adapter.impl.DeepSeekAdapter\n"
                + "    api_address: " + apiAddress + "\n"
                + "    api_key: sk-test-key\n"
                + "    alias: \"" + alias + "\"\n"
                + "stores:\n"
                + "  rag:\n"
                + "    enable: false\n"
                + "  medusa:\n"
                + "    enable: false\n"
                + "functions:\n"
                + "  chat:\n"
                + "    route: best(deepseek)\n"
                + "    backends:\n"
                + "      - backend: deepseek\n"
                + "        model: deepseek-flash\n"
                + "        enable: true\n"
                + "        stream: true\n"
                + "        priority: 100\n"
                + "agents:\n"
                + "  enable: false\n"
                + "routers:\n"
                + "  enable: false\n"
                + "skills:\n"
                + "  enable: false\n"
                + "filters:\n"
                + "  enable: false\n";
    }

    private static String takeModel(MockWebServer server) throws Exception {
        RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(recorded);
        return JsonParser.parseString(recorded.getBody().readUtf8()).getAsJsonObject().get("model").getAsString();
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }

    private static MockResponse sseResponse(String model, String content) {
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"id\":\"chunk-1\",\"model\":\"" + model
                        + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\""
                        + content + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n");
    }

    private static ChatCompletionRequest noHookRequest(String model) {
        ChatCompletionRequest request = userRequest(model);
        request.setEnableHook(false);
        request.setEnableAfter(false);
        return request;
    }

    private static ChatCompletionRequest userRequest(String model) {
        ChatCompletionRequest request = new ChatCompletionRequest();
        request.setModel(model);
        request.setMessages(Collections.singletonList(ChatMessage.builder()
                .role("user")
                .content("hello")
                .build()));
        return request;
    }

    private static class CapturingAdapter extends ModelService implements ILlmAdapter {
        String lastSyncModel;
        String lastStreamModel;

        @Override
        public ChatCompletionResult completions(ChatCompletionRequest request) {
            lastSyncModel = request.getModel();
            return simpleResult(request.getModel());
        }

        @Override
        public Observable<ChatCompletionResult> streamCompletions(ChatCompletionRequest request) {
            lastStreamModel = request.getModel();
            return Observable.just(simpleResult(request.getModel()));
        }

        private ChatCompletionResult simpleResult(String model) {
            ChatCompletionChoice choice = new ChatCompletionChoice();
            choice.setMessage(ChatMessage.builder().role("assistant").content("ok").build());
            choice.setDelta(ChatMessage.builder().role("assistant").content("ok").build());
            ChatCompletionResult result = new ChatCompletionResult();
            result.setModel(model);
            result.setChoices(Collections.singletonList(choice));
            return result;
        }
    }
}
