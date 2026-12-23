package ai.common;


import ai.common.utils.LRUCache;
import ai.llm.pojo.EnhanceChatCompletionRequest;
import ai.llm.responses.ResponseProtocolConstants;
import ai.openai.pojo.ChatCompletionRequest;
import cn.hutool.core.bean.BeanUtil;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Data
public class ModelService implements ModelVerify {
    protected String appId;
    protected String backend;
    protected String apiKey;
    protected String secretKey;
    protected String appKey;
    protected String accessKeyId;
    protected String accessKeySecret;
    protected Integer priority;
    protected String model;
    protected String type;
    protected String apiAddress;
    protected String endpoint;
    protected String deployment;
    protected String apiVersion;
    protected String securityKey;
    protected String accessToken;
    private String others;
    protected String alias;
    protected Boolean enable;
    protected String router;
    protected Integer concurrency;
    protected String protocol = ResponseProtocolConstants.COMPLETION;
    protected Boolean function;
    protected List<String> apiKeys;
    protected String keyRoute;
    private transient final AtomicInteger keyCounter = new AtomicInteger(-1);
    private transient final LRUCache<String, String> sessionKeyCache = new LRUCache<>(1000, 30, TimeUnit.DAYS);

    @Override
    public boolean verify() {
        if (apiKeys != null && !apiKeys.isEmpty()) {
            return apiKeys.stream().anyMatch(k -> k != null && !k.startsWith("you"));
        }
        return getApiKey() != null && !getApiKey().startsWith("you");
    }

    public String getApiKey(ChatCompletionRequest request) {
        if (request != null && request.getSelectedBackendApiKey() != null) {
            return request.getSelectedBackendApiKey();
        }
        return apiKey;
    }

    /**
     * Select one key per conversation and retain that assignment for the
     * conversation's lifetime. Calls without a session identity retain the
     * original per-request round-robin behaviour.
     */
    public synchronized String selectNextKey(ChatCompletionRequest request) {
        if (apiKeys == null || apiKeys.isEmpty()) {
            return apiKey;
        }
        String sessionKey = extractSessionKey(request);
        if (sessionKey != null) {
            String cached = sessionKeyCache.get(sessionKey);
            if (cached != null && apiKeys.contains(cached)) {
                return cached;
            }
        }
        int current, next;
        do {
            current = keyCounter.get();
            next = (current + 1) % apiKeys.size();
        } while (!keyCounter.compareAndSet(current, next));
        String selected = apiKeys.get(next);
        if (sessionKey != null) {
            sessionKeyCache.put(sessionKey, selected);
        }
        return selected;
    }

    private String extractSessionKey(ChatCompletionRequest request) {
        if (request == null) {
            return null;
        }
        String servletSessionId = request.getKeyPoolSessionId();
        if (servletSessionId != null && !servletSessionId.trim().isEmpty()) {
            return servletSessionId;
        }
        String sessionId = request.getSessionId();
        if (sessionId != null && !sessionId.trim().isEmpty()) {
            return sessionId;
        }
        return null;
    }

    public static Map<String, String> parseAliasMap(String aliasConfig) {
        Map<String, String> mapping = new LinkedHashMap<>();
        if (aliasConfig == null || aliasConfig.trim().isEmpty()) {
            return mapping;
        }
        for (String pair : aliasConfig.split(",")) {
            if (pair == null) {
                continue;
            }
            String[] parts = pair.split("=", 2);
            if (parts.length == 2) {
                String source = parts[0].trim();
                String target = parts[1].trim();
                if (!source.isEmpty() && !target.isEmpty()) {
                    mapping.putIfAbsent(source, target);
                }
            }
        }
        return mapping;
    }

    public static String mergeAlias(String baseAlias, String overrideAlias) {
        Map<String, String> merged = new LinkedHashMap<>(parseAliasMap(baseAlias));
        merged.putAll(parseAliasMap(overrideAlias));
        if (merged.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return builder.toString();
    }

    public Map<String, String> getAliasMap() {
        return parseAliasMap(this.alias);
    }

    public String resolveModelAlias(String requestedModel) {
        String effectiveModel = requestedModel != null ? requestedModel : getModel();
        if (effectiveModel == null) {
            return null;
        }
        String trimmed = effectiveModel.trim();
        if (trimmed.isEmpty() || alias == null || alias.trim().isEmpty()) {
            return effectiveModel;
        }
        String mapped = parseAliasMap(alias).get(trimmed);
        return mapped != null ? mapped : effectiveModel;
    }

    public static ChatCompletionRequest copyRequest(ChatCompletionRequest source) {
        if (source == null) {
            return null;
        }
        ChatCompletionRequest target;
        try {
            target = source.getClass().getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            target = new ChatCompletionRequest();
        }
        BeanUtil.copyProperties(source, target);
        if (source.getStream_options() != null) {
            target.setStream_options(new HashMap<>(source.getStream_options()));
        }
        target.setEnableHook(source.getEnableHook());
        target.setEnableAfter(source.getEnableAfter());
        target.setPreserveInputMessages(source.getPreserveInputMessages());
        target.setLocalCompletionResult(source.getLocalCompletionResult());
        target.setEnabledHooks(source.getEnabledHooks());
        target.setApiKey(source.getApiKey());
        target.setUserApiKey(source.getUserApiKey());
        source.copyAccountAttributionTo(target);
        target.setKeyPoolSessionId(source.getKeyPoolSessionId());
        target.setSelectedBackendApiKey(source.getSelectedBackendApiKey());
        target.setUseCallerProvidedApiKey(source.getUseCallerProvidedApiKey());
        target.setTraceId(source.getTraceId());
        target.setModelAliasResolved(source.isModelAliasResolved());
        target.setOriginalModel(source.getOriginalModel());
        return target;
    }

    public void applyModelAlias(ChatCompletionRequest request) {
        if (request == null || request.isModelAliasResolved()) {
            return;
        }
        String requestedModel = request.getModel();
        String baseModel = requestedModel != null ? requestedModel : getModel();
        String resolvedModel = resolveModelAlias(baseModel);
        if (resolvedModel != null) {
            if (baseModel != null && !resolvedModel.equals(baseModel)) {
                request.setOriginalModel(baseModel);
            }
            request.setModel(resolvedModel);
        }
        request.setModelAliasResolved(true);
    }

    protected void setDefaultField(ChatCompletionRequest request) {
        applyModelAlias(request);
        if (request instanceof EnhanceChatCompletionRequest) {
            ((EnhanceChatCompletionRequest) request).setIp(null);
            ((EnhanceChatCompletionRequest) request).setBrowserIp(null);
        }
        request.setCategory(null);
        request.setApiKey(null);
        if (function != null && !function) {
            request.setTools(null);
            request.setTool_choice(null);
            request.setParallel_tool_calls(null);
        }
        request.setExtraBody(null);
        request.setUserApiKey(null);
    }
}
