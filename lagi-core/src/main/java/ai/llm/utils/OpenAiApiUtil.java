package ai.llm.utils;

import ai.common.utils.ObservableList;
import ai.llm.pojo.LlmApiResponse;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatCompletionResult;
import ai.openai.utils.MultiModalContentUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import cn.hutool.core.text.StrFormatter;
import com.google.gson.Gson;
import io.reactivex.Observable;
import okhttp3.*;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OpenAiApiUtil {

    private static final Gson gson = new Gson();
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final ConnectionPool CONNECTION_POOL = new ConnectionPool(
            10, // 最大空闲连接数
            60, // 保持连接的时间
            TimeUnit.MINUTES
    );
    private static final Logger log = LoggerFactory.getLogger(OpenAiApiUtil.class);
    private static final Pattern MODEL = Pattern.compile("\"model\"\\s*:\\s*\"([^\"\\\\\\p{Cntrl}]{1,200})\"");

    public static LlmApiResponse completions(String apikey, String apiUrl,
                                             Integer timeout,
                                             ChatCompletionRequest req,
                                             Function<String, ChatCompletionResult> convertResponseFunc,
                                             Function<Response, Integer> convertErrorFunc) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer " + apikey);
        return completions(apikey, apiUrl, timeout, req, convertResponseFunc, convertErrorFunc, headers);
    }

    public static LlmApiResponse streamCompletions(String apikey, String apiUrl,
                                                   Integer timeout,
                                                   ChatCompletionRequest req,
                                                   Function<String, ChatCompletionResult> convertResponseFunc,
                                                   Function<Response, Integer> convertErrorFunc) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + apikey);
        return streamCompletions(apikey, apiUrl, timeout, req, convertResponseFunc, convertErrorFunc, headers);
    }

    public static LlmApiResponse completions(String apikey, String apiUrl,
                                             Integer timeout,
                                             ChatCompletionRequest req,
                                             Function<String, ChatCompletionResult> convertResponseFunc,
                                             Function<Response, Integer> convertErrorFunc,
                                             Map<String, String> headers) {
        return completions(apikey, apiUrl, timeout, serializeChatCompletionRequest(req), convertResponseFunc,
                convertErrorFunc, headers, null);
    }

    public static LlmApiResponse completions(String apikey, String apiUrl,
                                             Integer timeout,
                                             String json,
                                             Function<String, ChatCompletionResult> convertResponseFunc,
                                             Function<Response, Integer> convertErrorFunc,
                                             Map<String, String> headers, Proxy proxy) {
        String diagnosticId = CompletionDiagnostics.requestId();
        long diagnosticStarted = System.nanoTime();
        log.info("[QA-DIAG-0908] upstream_start id={} endpoint={} timeoutSeconds={} request={}",
                diagnosticId, CompletionDiagnostics.endpoint(apiUrl), timeout,
                CompletionDiagnostics.requestSummary(json));
        HttpUrl url = HttpUrl.get(apiUrl);
        LlmHttpPerformanceListener perf = new LlmHttpPerformanceListener(diagnosticId, modelName(json), url, false);
        OkHttpClient client = new OkHttpClient.Builder()
                .eventListener(perf)
                .connectTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(timeout, TimeUnit.SECONDS)
                .writeTimeout(timeout, TimeUnit.SECONDS)
                .connectionPool(CONNECTION_POOL)
//                .proxy(proxy)
                .build();
        MediaType mediaType = MediaType.get("application/json");
        RequestBody body = RequestBody.create(json, mediaType);
        Request.Builder requestBuilder = new Request.Builder()
                .url(url)
                .post(body);
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                requestBuilder.addHeader(header.getKey(), header.getValue());
            }
        }
        Request request = requestBuilder.build();
        LlmApiResponse result = LlmApiResponse.builder().build();
        perf.start();
        try (Response response = client.newCall(request).execute();) {
            log.info("[QA-DIAG-0908] upstream_headers id={} httpStatus={} elapsedMs={}",
                    diagnosticId, response.code(), CompletionDiagnostics.elapsedMs(diagnosticStarted));
            String bodyStr = response.body().string();
            log.info("[QA-DIAG-0908] upstream_response id={} httpStatus={} bodyChars={} shape={} elapsedMs={}",
                    diagnosticId, response.code(), bodyStr.length(),
                    CompletionDiagnostics.responseSummary(bodyStr), CompletionDiagnostics.elapsedMs(diagnosticStarted));
            if (response.code() != 200) {
                Integer code = convertErrorFunc.apply(response);
                perf.failure(null, response, code);
                result.setCode(code);
                result.setMsg(bodyStr);
                return result;
            }
            perf.headers();
            result.setCode(200);
            result.setData(convertResponseFunc.apply(bodyStr));
            log.info("[QA-DIAG-0908] upstream_converted id={} resultNull={} elapsedMs={}",
                    diagnosticId, result.getData() == null, CompletionDiagnostics.elapsedMs(diagnosticStarted));
        } catch (IOException e) {
            result.setCode(LLMErrorConstants.TIME_OUT);
            result.setMsg(e.getMessage());
            perf.failure(e, null, result.getCode());
        } catch (RuntimeException e) {
            log.error("[QA-DIAG-0908] upstream_processing_error id={} exception={} elapsedMs={}",
                    diagnosticId, e.getClass().getName(), CompletionDiagnostics.elapsedMs(diagnosticStarted));
            throw e;
        }
        return result;
    }

    public static LlmApiResponse streamCompletions(String apikey, String apiUrl,
                                                   Integer timeout,
                                                   ChatCompletionRequest req,
                                                   Function<String, ChatCompletionResult> convertResponseFunc,
                                                   Function<Response, Integer> convertErrorFunc, Map<String, String> headers) {
        return streamCompletions(apikey, apiUrl, timeout, serializeChatCompletionRequest(req), convertResponseFunc,
                convertErrorFunc, headers, null);
    }

    /**
     * The public API stores multimodal message content as a JSON string so the
     * internal request type can serve both text and image inputs. Gson does not
     * honour {@code ContentSerializer}, so convert only recognised multimodal
     * content back to an array before forwarding an OpenAI-compatible request.
     */
    public static String serializeChatCompletionRequest(ChatCompletionRequest request) {
        String payload = gson.toJson(request);
        try {
            JsonNode root = JSON_MAPPER.readTree(payload);
            if (root instanceof ObjectNode && !Boolean.TRUE.equals(request.getStream())) {
                // OpenAI-compatible providers reject stream_options on regular
                // completions. Some clients send it unconditionally.
                ((ObjectNode) root).remove("stream_options");
            }
            if (root instanceof ObjectNode && doesNotSupportTemperature(request.getModel())) {
                // Claude's current OpenAI-compatible endpoint rejects this
                // deprecated parameter, even when it has the default value.
                ((ObjectNode) root).remove("temperature");
                removeOpenAiStrictFlagsFromClaudeTools((ObjectNode) root);
            }
            JsonNode messages = root.get("messages");
            if (messages == null || !messages.isArray()) {
                return JSON_MAPPER.writeValueAsString(root);
            }
            for (JsonNode message : messages) {
                if (!(message instanceof ObjectNode)) {
                    continue;
                }
                ObjectNode objectMessage = (ObjectNode) message;
                JsonNode content = objectMessage.get("content");
                if (content == null || !content.isTextual()) {
                    continue;
                }
                ArrayNode multimodal = MultiModalContentUtil.parseOpenAiContent(content.asText());
                if (multimodal != null) {
                    objectMessage.set("content", multimodal);
                }
            }
            return JSON_MAPPER.writeValueAsString(root);
        } catch (Exception ignored) {
            // Plain text may look like JSON. Keep the original Gson payload if
            // it is not a valid recognised multimodal message.
            return payload;
        }
    }

    private static boolean doesNotSupportTemperature(String model) {
        if (model == null) {
            return false;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        int providerSeparator = normalized.lastIndexOf('/');
        String modelName = providerSeparator >= 0 ? normalized.substring(providerSeparator + 1) : normalized;
        return modelName.startsWith("claude");
    }

    /**
     * Claude's OpenAI-compatible endpoint accepts function tools but rejects
     * OpenAI's optional {@code strict} extension. The internal Function POJO
     * defaults it to true, so remove it only for Claude requests at the final
     * outbound serialization boundary.
     */
    private static void removeOpenAiStrictFlagsFromClaudeTools(ObjectNode root) {
        JsonNode tools = root.get("tools");
        if (tools == null || !tools.isArray()) {
            return;
        }
        for (JsonNode tool : tools) {
            if (!(tool instanceof ObjectNode)) {
                continue;
            }
            ObjectNode objectTool = (ObjectNode) tool;
            objectTool.remove("strict");
            JsonNode function = objectTool.get("function");
            if (function instanceof ObjectNode) {
                ((ObjectNode) function).remove("strict");
            }
        }
    }

    public static LlmApiResponse streamCompletions(String apikey, String apiUrl,
                                                   Integer timeout,
                                                   String json,
                                                   Function<String, ChatCompletionResult> convertResponseFunc,
                                                   Function<Response, Integer> convertErrorFunc, Map<String, String> headers) {
        return streamCompletions(apikey, apiUrl, timeout, json, convertResponseFunc, convertErrorFunc, headers, null);
    }
    public static LlmApiResponse streamCompletions(String apikey, String apiUrl,
                                                   Integer timeout,
                                                   String json,
                                                   Function<String, ChatCompletionResult> convertResponseFunc,
                                                   Function<Response, Integer> convertErrorFunc, Map<String, String> headers,
                                                   Proxy proxy) {
        String model = modelName(json);
        HttpUrl url = HttpUrl.get(apiUrl);
        LlmHttpPerformanceListener perf = new LlmHttpPerformanceListener(CompletionDiagnostics.requestId(), model, url, true);
        OkHttpClient client = perf.observeStream(createStreamingClient(timeout, proxy));
        MediaType mediaType = MediaType.get("application/json");
        RequestBody body = RequestBody.create(json, mediaType);
        Request.Builder requestBuilder = new Request.Builder()
                .url(url)
                .header("Accept", "text/event-stream")
                .header("timestamp", String.valueOf(System.currentTimeMillis()))
                .post(perf.observeBody(body));
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                requestBuilder.addHeader(header.getKey(), header.getValue());
            }
        }
        Request request = requestBuilder.build();
        LlmApiResponse result = LlmApiResponse.builder().build();
        EventSource.Factory factory = EventSources.createFactory(client);
        ObservableList<ChatCompletionResult> res = new ObservableList<>();
        perf.start();
        factory.newEventSource(request, new EventSourceListener() {
            private boolean recorded;

            @Override
            public void onOpen(@NotNull EventSource eventSource, @NotNull Response response) {
//                log.info("ServerSentEventUtil streamCompletions onOpen: response = {}", response);
                int code = response.code();
                if (code != 200) {
                    result.setCode(convertErrorFunc.apply(response));
                    perf.failure(null, response, result.getCode());
                    result.setMsg(readResponseBody(response));
                    closeConnection(eventSource);
                } else {
                    // EventSource owns this body. Reading it here drains the SSE
                    // stream before onEvent can receive any model chunks.
                    result.setCode(code);
                }
            }
            @Override
            public void onEvent(@NotNull EventSource eventSource, @Nullable String id, @Nullable String type, @NotNull String data) {
//                log.info("ServerSentEventUtil streamCompletions onEvent: data = {}" , data);
                long elapsed = recorded ? -1 : perf.elapsedMs();
                ChatCompletionResult chatCompletionResult = convertResponseFunc.apply(data);
                if (!recorded) {
                    recorded = true;
                    log.info("model:{}, First stream data received after {} ms", model, elapsed);
                    perf.firstEvent(elapsed, chatCompletionResult == null ? null : chatCompletionResult.getId());
                }
                if (chatCompletionResult != null) {
                    res.add(chatCompletionResult);
                }
            }
            @Override
            public void onFailure(@NotNull EventSource eventSource, @Nullable Throwable t, @Nullable Response response) {
                if (hasSocketTimeout(t)) {
                    result.setCode(LLMErrorConstants.TIME_OUT);
                    result.setMsg(errorMessage(t));
                } else if (response != null) {
                    result.setCode(convertErrorFunc.apply(response));
                    result.setMsg(readResponseBody(response));
                } else {
                    result.setCode(LLMErrorConstants.OTHER_ERROR);
                    result.setMsg(errorMessage(t));
                }
                perf.failure(t, response, result.getCode());
                closeConnection(eventSource);
            }

            @Override
            public void onClosed(@NotNull EventSource eventSource) {
                if (!recorded) perf.failure(null, null, null);
                closeConnection(eventSource);
            }

            private void closeConnection(EventSource eventSource) {
                res.onComplete();
                eventSource.cancel();
                client.dispatcher().executorService().shutdown();
            }
        });
        Iterable<ChatCompletionResult> iterable = res.getObservable().blockingIterable();
        iterable.iterator().hasNext();
        result.setStreamData(Observable.fromIterable(iterable));
//        result.setStreamData(res.getObservable());
        return result;
    }

    private static String modelName(String json) {
        Matcher match = MODEL.matcher(json);
        return match.find() ? match.group(1) : "unknown";
    }

    static OkHttpClient createStreamingClient(Integer timeout, Proxy proxy) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(timeout, TimeUnit.SECONDS)
                .writeTimeout(timeout, TimeUnit.SECONDS)
                .connectionPool(CONNECTION_POOL);
        if (proxy != null) {
            builder.proxy(proxy);
        }
        return builder.build();
    }

    private static boolean hasSocketTimeout(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String readResponseBody(Response response) {
        if (response.body() == null) {
            return "";
        }
        try {
            return response.body().string();
        } catch (IOException e) {
            return errorMessage(e);
        }
    }

    private static String errorMessage(Throwable throwable) {
        String message = throwable == null ? "model request failed" : throwable.getMessage();
        return StrFormatter.format("{\"error\":\"{}\"}", message == null ? "model request failed" : message);
    }


}
