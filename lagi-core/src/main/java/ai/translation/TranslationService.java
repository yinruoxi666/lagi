package ai.translation;

import ai.config.ContextLoader;
import ai.config.pojo.TranslationConfig;
import ai.llm.dao.TokenStatisticsDao;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Forwards dedicated machine-translation requests (OpenAI-compatible chat
 * payloads with {@code translation_options}) to the configured provider
 * endpoint. Provider credentials stay in Lagi; token usage is recorded locally
 * in {@code llm_token_statistics} without touching chat caches or RAG.
 */
public class TranslationService {
    private static final Logger LOG = LoggerFactory.getLogger(TranslationService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_TIMEOUT_MS = 60_000;
    private static final OkHttpClient BASE_CLIENT = new OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            // OkHttp may follow 503 Retry-After: 0 even when retries are disabled.
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                return response.code() == 503
                        ? response.newBuilder().header("Retry-After", "1").build() : response;
            })
            .build();
    private static final ExecutorService USAGE_SAVE = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "translation-token-statistics");
        thread.setDaemon(true);
        return thread;
    });
    private static final UsageRecorder LOCAL_STATISTICS = (model, promptTokens, completionTokens, totalTokens) ->
            USAGE_SAVE.execute(() -> {
                try {
                    StatisticsHolder.DAO.insert(promptTokens, completionTokens, totalTokens, 0L,
                            "Translation", model, null, null, null, "translation");
                } catch (Throwable error) {
                    LOG.warn("translation token statistics insert failed", error);
                }
            });

    private final Supplier<TranslationConfig> configs;
    private final UsageRecorder usageRecorder;
    private final AtomicInteger keyCounter = new AtomicInteger();

    public TranslationService() {
        this(() -> ContextLoader.configuration == null ? null : ContextLoader.configuration.getTranslation(),
                LOCAL_STATISTICS);
    }

    TranslationService(Supplier<TranslationConfig> configs, UsageRecorder usageRecorder) {
        this.configs = configs;
        this.usageRecorder = usageRecorder;
    }

    public Result translate(String rawBody) {
        TranslationConfig config = configs.get();
        String configError = validateConfig(config);
        if (configError != null) {
            return Result.error(503, configError);
        }
        JsonNode request;
        try {
            request = parseStrict(rawBody);
        } catch (IOException error) {
            return Result.error(400, "invalid translation request");
        }
        String requestError = validateRequest(request, config.getModel());
        if (requestError != null) {
            return Result.error(400, requestError);
        }
        List<String> keys = config.usableKeys();
        String key = keys.get(Math.floorMod(keyCounter.getAndIncrement(), keys.size()));
        int timeoutMs = config.getTimeoutMs();
        OkHttpClient client = BASE_CLIENT.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build();
        Request upstreamRequest = new Request.Builder()
                .url(config.getEndpoint())
                .header("Authorization", "Bearer " + key)
                .post(RequestBody.create(rawBody, JSON_TYPE))
                .build();
        long started = System.nanoTime();
        try (Response response = client.newCall(upstreamRequest).execute()) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (!response.isSuccessful()) {
                LOG.info("translation upstream failed model={} httpStatus={} elapsedMs={}",
                        config.getModel(), response.code(), elapsedMs);
                if (response.code() == 429) {
                    return Result.error(429, "translation provider rate limited");
                }
                return Result.error(502, "translation provider request failed");
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                return Result.error(502, "invalid translation provider response");
            }
            byte[] bytes = readLimited(responseBody.byteStream(), MAX_RESPONSE_BYTES);
            if (bytes == null) {
                return Result.error(502, "invalid translation provider response");
            }
            String responseText = new String(bytes, StandardCharsets.UTF_8);
            JsonNode upstream;
            try {
                upstream = parseStrict(responseText);
            } catch (IOException error) {
                return Result.error(502, "invalid translation provider response");
            }
            if (!validUpstreamResponse(upstream)) {
                return Result.error(502, "invalid translation provider response");
            }
            recordUsageSafely(config.getModel(), upstream.get("usage"));
            LOG.info("translation upstream succeeded model={} elapsedMs={}", config.getModel(), elapsedMs);
            return new Result(200, responseText);
        } catch (InterruptedIOException error) {
            return Result.error(504, "translation provider timeout");
        } catch (IOException error) {
            return Result.error(502, "translation provider network error");
        }
    }

    private void recordUsageSafely(String model, JsonNode usage) {
        long promptTokens = 0L;
        long completionTokens = 0L;
        long totalTokens = 0L;
        if (usage != null && usage.isObject()) {
            promptTokens = nonNegativeLong(usage.get("prompt_tokens"));
            completionTokens = nonNegativeLong(usage.get("completion_tokens"));
            JsonNode totalNode = usage.get("total_tokens");
            totalTokens = (totalNode != null && totalNode.isIntegralNumber() && totalNode.asLong() >= 0L)
                    ? totalNode.asLong()
                    : promptTokens + completionTokens;
        }
        try {
            usageRecorder.record(model, promptTokens, completionTokens, totalTokens);
        } catch (RuntimeException error) {
            LOG.warn("translation usage recorder failed model={}", model, error);
        }
    }

    private static long nonNegativeLong(JsonNode node) {
        if (node != null && node.isIntegralNumber() && node.asLong() >= 0L) {
            return node.asLong();
        }
        return 0L;
    }

    private static String validateConfig(TranslationConfig config) {
        if (config == null || !config.isEnabled()) {
            return "translation service is disabled";
        }
        HttpUrl endpoint = config.getEndpoint() == null ? null : HttpUrl.parse(config.getEndpoint());
        if (endpoint == null || !endpoint.username().isEmpty() || !endpoint.password().isEmpty()
                || endpoint.query() != null || endpoint.fragment() != null) {
            return "translation service is not configured";
        }
        String model = config.getModel();
        if (model == null || model.trim().isEmpty()) {
            return "translation service is not configured";
        }
        Integer timeout = config.getTimeoutMs();
        if (timeout == null || timeout < 1 || timeout > MAX_TIMEOUT_MS) {
            return "translation service is not configured";
        }
        if (config.usableKeys().isEmpty()) {
            return "translation service is not configured";
        }
        return null;
    }

    private static String validateRequest(JsonNode request, String configuredModel) {
        if (request == null || !request.isObject()) {
            return "invalid translation request";
        }
        JsonNode model = request.get("model");
        if (model == null || !model.isTextual() || !configuredModel.equals(model.textValue())) {
            return "invalid translation request";
        }
        if (!validMessages(request.get("messages"))) {
            return "invalid translation request";
        }
        if (!validTranslationOptions(request.get("translation_options"))) {
            return "invalid translation request";
        }
        Iterator<String> fields = request.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            JsonNode value = request.get(name);
            if ("model".equals(name) || "messages".equals(name) || "translation_options".equals(name)) {
                continue;
            } else if ("top_p".equals(name) || "temperature".equals(name)
                    || "presence_penalty".equals(name) || "frequency_penalty".equals(name)) {
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    return "invalid translation request";
                }
            } else if ("max_tokens".equals(name)) {
                if (!value.isIntegralNumber() || value.asLong() < 1L) {
                    return "invalid translation request";
                }
            } else if ("stream".equals(name)) {
                if (!value.isBoolean() || value.booleanValue()) {
                    return "invalid translation request";
                }
            } else {
                return "invalid translation request";
            }
        }
        return null;
    }

    private static boolean validMessages(JsonNode messages) {
        if (messages == null || !messages.isArray() || messages.size() == 0) {
            return false;
        }
        for (int i = 0; i < messages.size(); i++) {
            JsonNode message = messages.get(i);
            if (message == null || !message.isObject()) {
                return false;
            }
            JsonNode role = message.get("role");
            JsonNode content = message.get("content");
            if (role == null || !role.isTextual() || role.textValue().trim().isEmpty()) {
                return false;
            }
            if (content == null || !content.isTextual()) {
                return false;
            }
            Iterator<String> fields = message.fieldNames();
            while (fields.hasNext()) {
                String name = fields.next();
                if (!"role".equals(name) && !"content".equals(name)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean validTranslationOptions(JsonNode options) {
        if (options == null || !options.isObject()) {
            return false;
        }
        JsonNode sourceLang = options.get("source_lang");
        JsonNode targetLang = options.get("target_lang");
        if (sourceLang == null || !sourceLang.isTextual() || sourceLang.textValue().trim().isEmpty()) {
            return false;
        }
        if (targetLang == null || !targetLang.isTextual() || targetLang.textValue().trim().isEmpty()) {
            return false;
        }
        Iterator<String> fields = options.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!"source_lang".equals(name) && !"target_lang".equals(name)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validUpstreamResponse(JsonNode upstream) {
        if (upstream == null || !upstream.isObject()) {
            return false;
        }
        JsonNode choices = upstream.get("choices");
        if (choices == null || !choices.isArray() || choices.size() == 0) {
            return false;
        }
        JsonNode first = choices.get(0);
        if (first == null || !first.isObject()) {
            return false;
        }
        JsonNode message = first.get("message");
        if (message == null || !message.isObject()) {
            return false;
        }
        JsonNode content = message.get("content");
        return content != null && content.isTextual();
    }

    private static JsonNode parseStrict(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        return JSON.reader()
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(raw);
    }

    private static byte[] readLimited(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    interface UsageRecorder {
        void record(String model, long promptTokens, long completionTokens, long totalTokens);
    }

    private static final class StatisticsHolder {
        private static final TokenStatisticsDao DAO = new TokenStatisticsDao();
    }

    public static final class Result {
        private final int status;
        private final String body;

        Result(int status, String body) {
            this.status = status;
            this.body = body;
        }

        static Result error(int status, String message) {
            return new Result(status, "{\"error\":\"" + message + "\"}");
        }

        public int getStatus() {
            return status;
        }

        public String getBody() {
            return body;
        }
    }
}
