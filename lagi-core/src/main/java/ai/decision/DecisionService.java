package ai.decision;

import ai.config.ContextLoader;
import ai.config.pojo.DecisionConfig;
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
 * Forwards Bailian decision-model requests to the configured provider endpoint.
 * Provider credentials stay in Lagi; successful calls are counted locally in
 * {@code llm_token_statistics} without pushing usage to SaaS billing.
 */
public class DecisionService {
    private static final Logger LOG = LoggerFactory.getLogger(DecisionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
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
        Thread thread = new Thread(runnable, "decision-token-statistics");
        thread.setDaemon(true);
        return thread;
    });
    private static final UsageRecorder LOCAL_STATISTICS = (model, tokensPerCall) -> USAGE_SAVE.execute(() -> {
        try {
            StatisticsHolder.DAO.insert(tokensPerCall, 0L, tokensPerCall, 0L,
                    "Decision", model, null, null, null, "decision");
        } catch (Throwable error) {
            LOG.warn("decision token statistics insert failed", error);
        }
    });

    private final Supplier<DecisionConfig> configs;
    private final UsageRecorder usageRecorder;
    private final AtomicInteger keyCounter = new AtomicInteger();

    public DecisionService() {
        this(() -> ContextLoader.configuration == null ? null : ContextLoader.configuration.getDecision(),
                LOCAL_STATISTICS);
    }

    DecisionService(Supplier<DecisionConfig> configs, UsageRecorder usageRecorder) {
        this.configs = configs;
        this.usageRecorder = usageRecorder;
    }

    public Result evaluate(String rawBody) {
        DecisionConfig config = configs.get();
        String configError = validateConfig(config);
        if (configError != null) {
            return Result.error(503, configError);
        }
        JsonNode request;
        try {
            request = parseStrict(rawBody);
        } catch (IOException error) {
            return Result.error(400, "invalid decision request");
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
                LOG.info("decision upstream failed model={} httpStatus={} elapsedMs={}",
                        config.getModel(), response.code(), elapsedMs);
                if (response.code() == 429) {
                    return Result.error(429, "decision provider rate limited");
                }
                return Result.error(502, "decision provider request failed");
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                return Result.error(502, "invalid decision provider response");
            }
            byte[] bytes = readLimited(responseBody.byteStream(), MAX_RESPONSE_BYTES);
            if (bytes == null) {
                return Result.error(502, "invalid decision provider response");
            }
            String responseText = new String(bytes, StandardCharsets.UTF_8);
            JsonNode upstream;
            try {
                upstream = parseStrict(responseText);
            } catch (IOException error) {
                return Result.error(502, "invalid decision provider response");
            }
            if (!validUpstreamResponse(upstream, config.getModel())) {
                return Result.error(502, "invalid decision provider response");
            }
            try {
                usageRecorder.record(config.getModel(), config.getTokenPerCall());
            } catch (RuntimeException error) {
                LOG.warn("decision usage recorder failed model={}", config.getModel(), error);
            }
            LOG.info("decision upstream succeeded model={} elapsedMs={}", config.getModel(), elapsedMs);
            return new Result(200, responseText);
        } catch (InterruptedIOException error) {
            return Result.error(504, "decision provider timeout");
        } catch (IOException error) {
            return Result.error(502, "decision provider network error");
        }
    }

    private static String validateConfig(DecisionConfig config) {
        if (config == null || !config.isEnabled()) {
            return "decision service is disabled";
        }
        HttpUrl endpoint = config.getEndpoint() == null ? null : HttpUrl.parse(config.getEndpoint());
        if (endpoint == null || !endpoint.username().isEmpty() || !endpoint.password().isEmpty()
                || endpoint.query() != null || endpoint.fragment() != null) {
            return "decision service is not configured";
        }
        String model = config.getModel();
        if (model == null || model.trim().isEmpty()) {
            return "decision service is not configured";
        }
        Integer timeout = config.getTimeoutMs();
        if (timeout == null || timeout < 1 || timeout > 30_000) {
            return "decision service is not configured";
        }
        Integer tokensPerCall = config.getTokenPerCall();
        if (tokensPerCall == null || tokensPerCall < 1) {
            return "decision service is not configured";
        }
        if (config.usableKeys().isEmpty()) {
            return "decision service is not configured";
        }
        return null;
    }

    private static String validateRequest(JsonNode request, String configuredModel) {
        if (request == null || !request.isObject()) {
            return "invalid decision request";
        }
        JsonNode model = request.get("model");
        if (model == null || !model.isTextual() || !configuredModel.equals(model.textValue())) {
            return "invalid decision request";
        }
        JsonNode state = request.get("state");
        if (state == null || !(state.isObject() || state.isTextual())) {
            return "invalid decision request";
        }
        JsonNode questions = request.get("questions");
        if (questions == null || !questions.isObject() || questions.size() == 0) {
            return "invalid decision request";
        }
        Iterator<String> fields = request.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!"model".equals(name) && !"state".equals(name) && !"questions".equals(name)) {
                return "invalid decision request";
            }
        }
        return null;
    }

    private static boolean validUpstreamResponse(JsonNode upstream, String configuredModel) {
        if (upstream == null || !upstream.isObject()) {
            return false;
        }
        JsonNode model = upstream.get("model");
        JsonNode answers = upstream.get("answers");
        return model != null && model.isTextual() && configuredModel.equals(model.textValue())
                && answers != null && answers.isObject();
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
        void record(String model, long tokensPerCall);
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
