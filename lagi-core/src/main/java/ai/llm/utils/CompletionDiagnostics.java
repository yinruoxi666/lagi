package ai.llm.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.HttpUrl;
import org.slf4j.MDC;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Temporary metadata-only probes for the 2026-09-08 document QA incident. */
public final class CompletionDiagnostics {
    public static final String MDC_KEY = "lagiCompletionDiagnosticId";

    private CompletionDiagnostics() {
    }

    public static String requestId() {
        String id = MDC.get(MDC_KEY);
        return id == null ? UUID.randomUUID().toString() : id;
    }

    public static long elapsedMs(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    public static String token(String value) {
        if (value == null) return "null";
        String cleaned = value.replaceAll("[\\r\\n\\t\\p{Cntrl}]", "_");
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }

    public static String endpoint(String value) {
        HttpUrl url = value == null ? null : HttpUrl.parse(value);
        return url == null ? "invalid" : url.scheme() + "://" + url.host() + ":" + url.port() + url.encodedPath();
    }

    public static String requestSummary(String json) {
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            return "model=" + field(obj, "model") + ",stream=" + field(obj, "stream")
                    + ",maxTokens=" + field(obj, "max_tokens") + ",messages=" + arraySize(obj, "messages");
        } catch (RuntimeException ignored) {
            return "unparseable,chars=" + (json == null ? 0 : json.length());
        }
    }

    public static String responseSummary(String body) {
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            int count = arraySize(obj, "choices");
            String summary = "errorPresent=" + (obj.has("error") && !obj.get("error").isJsonNull())
                    + ",choices=" + count;
            if (count > 0) {
                JsonObject choice = obj.getAsJsonArray("choices").get(0).getAsJsonObject();
                summary += ",finishReason=" + field(choice, "finish_reason");
                if (choice.has("message") && choice.get("message").isJsonObject()) {
                    JsonObject message = choice.getAsJsonObject("message");
                    summary += ",contentChars=" + stringLength(message, "content")
                            + ",reasoningChars=" + stringLength(message, "reasoning_content")
                            + ",toolCalls=" + arraySize(message, "tool_calls");
                }
            }
            return summary;
        } catch (RuntimeException ignored) {
            return "non_object_or_invalid_json";
        }
    }

    private static String field(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        return value == null || value.isJsonNull() ? "null"
                : value.isJsonPrimitive() ? token(value.getAsString()) : "non_scalar";
    }

    private static int arraySize(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        return value != null && value.isJsonArray() ? value.getAsJsonArray().size() : 0;
    }

    private static int stringLength(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString().length() : -1;
    }
}
