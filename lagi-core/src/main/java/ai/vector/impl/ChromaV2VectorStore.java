package ai.vector.impl;

import ai.common.pojo.VectorStoreConfig;
import ai.embedding.Embeddings;
import ai.vector.diagnostics.ChromaHttpPerformanceEventListener;
import ai.vector.diagnostics.VectorSearchPerformanceContext;
import ai.vector.pojo.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class ChromaV2VectorStore extends BaseVectorStore {
    private static final int TIMEOUT = 60 * 3;
    private static final int GET_REQUEST_BODY_LOG_LIMIT = 8 * 1024;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(TIMEOUT, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT, TimeUnit.SECONDS)
            .eventListenerFactory(call -> {
                VectorSearchPerformanceContext.Snapshot snapshot = VectorSearchPerformanceContext.capture();
                return snapshot == null
                        ? okhttp3.EventListener.NONE
                        : new ChromaHttpPerformanceEventListener(snapshot);
            })
            .build();
    private final Embeddings embeddingFunction;
    private final Map<String, Object> colMetadata;
    private final Map<String, String> collectionIdCache = new ConcurrentHashMap<>();
    private volatile String tenantUuid;
    private volatile boolean tenantAndDatabaseReady;

    static {
        OBJECT_MAPPER.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        OBJECT_MAPPER.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public ChromaV2VectorStore(VectorStoreConfig config, Embeddings embeddingFunction) {
        this.config = config;
        this.embeddingFunction = embeddingFunction;
        this.colMetadata = new LinkedHashMap<>();
        this.colMetadata.put("hnsw:space", config.getMetric());
        this.colMetadata.put("embedding_function", embeddingFunction.getClass().getName());
    }

    @Override
    public void upsert(List<UpsertRecord> upsertRecords) {
        upsert(upsertRecords, this.config.getDefaultCategory());
    }

    @Override
    public void upsert(List<UpsertRecord> upsertRecords, String category) {
        if (upsertRecords == null || upsertRecords.isEmpty()) {
            return;
        }
        List<String> documents = new ArrayList<>();
        List<Map<String, Object>> metadatas = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (UpsertRecord upsertRecord : upsertRecords) {
            documents.add(upsertRecord.getDocument());
            metadatas.add(toObjectMap(upsertRecord.getMetadata()));
            ids.add(upsertRecord.getId());
        }
        List<List<Float>> embeddings = this.embeddingFunction.createEmbedding(documents);
        ChromaAddRequest request = ChromaAddRequest.builder()
                .ids(ids)
                .documents(documents)
                .metadatas(metadatas)
                .embeddings(embeddings)
                .build();
        postCollectionAction(category, "upsert", request);
    }

    @Override
    public List<IndexRecord> query(QueryCondition queryCondition) {
        return query(queryCondition, queryCondition.getCategory());
    }

    @Override
    public List<IndexRecord> query(QueryCondition queryCondition, String category) {
        List<String> texts = hasText(queryCondition.getText())
                ? Collections.singletonList(queryCondition.getText()) : Collections.emptyList();
        List<List<IndexRecord>> rows = query(MultiQueryCondition.builder()
                .category(category).texts(texts).where(queryCondition.getWhere())
                .whereDocument(queryCondition.getWhereDocument()).n(queryCondition.getN()).build());
        return rows.isEmpty() ? Collections.emptyList() : rows.get(0);
    }

    @Override
    public List<List<IndexRecord>> query(MultiQueryCondition queryCondition) {
        String category = resolveCategory(queryCondition.getCategory());
        List<String> texts = queryCondition.getTexts();
        long totalStartedNanos = VectorSearchPerformanceContext.startTimer();
        try {
            Map<String, Object> where = normalizeFilterMap(queryCondition.getWhere());
            Map<String, Object> whereDocument = normalizeFilterMap(queryCondition.getWhereDocument());
            VectorSearchPerformanceContext.info(
                    "Chroma query开始：category={}，nResults={}，where条件数={}，whereDocument条件数={}，文本数={}",
                    category, queryCondition.getN(), mapSize(where), mapSize(whereDocument),
                    texts == null ? 0 : texts.size());
            if (texts == null || texts.isEmpty()) {
                GetEmbedding getEmbedding = GetEmbedding.builder()
                        .category(category)
                        .where(where)
                        .limit(queryCondition.getN())
                        .offset(0)
                        .whereDocument(whereDocument)
                        .build();
                return Collections.singletonList(get(getEmbedding));
            }
            List<List<Float>> queryEmbeddings = this.embeddingFunction.createEmbedding(texts);
            int dimension = queryEmbeddings == null || queryEmbeddings.isEmpty() || queryEmbeddings.get(0) == null
                    ? 0 : queryEmbeddings.get(0).size();
            VectorSearchPerformanceContext.info("Chroma query向量准备完成：向量数={}，维度={}",
                    queryEmbeddings == null ? 0 : queryEmbeddings.size(), dimension);
            ChromaQueryRequest request = ChromaQueryRequest.builder()
                    .where(where)
                    .whereDocument(whereDocument)
                    .queryEmbeddings(queryEmbeddings)
                    .nResults(queryCondition.getN())
                    .build();
            String json = withCollectionIdRetry(category, collectionId ->
                    postJson(collectionRecordsPath(collectionId, "query"), toJson(request))
            );
            long parseStartedNanos = VectorSearchPerformanceContext.startTimer();
            List<List<IndexRecord>> records = parseQueryRecords(readTree(json), texts.size());
            VectorSearchPerformanceContext.recordStage("chroma.query.parse", "Chroma query响应解析",
                    VectorSearchPerformanceContext.elapsedMillis(parseStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
            VectorSearchPerformanceContext.info("Chroma query完成：category={}，结果组数={}", category, records.size());
            return records;
        } finally {
            VectorSearchPerformanceContext.recordStage("chroma.query.total", "Chroma query总阶段",
                    VectorSearchPerformanceContext.elapsedMillis(totalStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
    }

    @Override
    public List<IndexRecord> fetch(List<String> ids) {
        return fetch(ids, this.config.getDefaultCategory());
    }

    @Override
    public List<IndexRecord> fetch(List<String> ids, String category) {
        GetEmbedding getEmbedding = GetEmbedding.builder()
                .category(resolveCategory(category))
                .ids(ids)
                .build();
        return get(getEmbedding);
    }

    @Override
    public List<IndexRecord> fetch(Map<String, String> where) {
        return fetch(where, this.config.getDefaultCategory());
    }

    @Override
    public List<IndexRecord> fetch(Map<String, String> where, String category) {
        GetEmbedding getEmbedding = GetEmbedding.builder()
                .category(resolveCategory(category))
                .where(toObjectMap(where))
                .build();
        return get(getEmbedding);
    }

    @Override
    public List<IndexRecord> fetch(int limit, int offset, String category) {
        GetEmbedding getEmbedding = GetEmbedding.builder()
                .category(resolveCategory(category))
                .limit(limit)
                .offset(offset)
                .build();
        return get(getEmbedding);
    }

    @Override
    public void delete(List<String> ids) {
        delete(ids, this.config.getDefaultCategory());
    }

    @Override
    public void delete(List<String> ids, String category) {
        DeleteEmbedding deleteEmbedding = DeleteEmbedding.builder()
                .ids(ids)
                .category(resolveCategory(category))
                .build();
        delete(deleteEmbedding);
    }

    @Override
    public void deleteWhere(List<Map<String, String>> whereList) {
        deleteWhere(whereList, this.config.getDefaultCategory());
    }

    @Override
    public void deleteWhere(List<Map<String, String>> whereList, String category) {
        if (whereList == null || whereList.isEmpty()) {
            return;
        }
        String targetCategory = resolveCategory(category);
        for (Map<String, String> where : whereList) {
            DeleteEmbedding deleteEmbedding = DeleteEmbedding.builder()
                    .category(targetCategory)
                    .where(toObjectMap(where))
                    .build();
            delete(deleteEmbedding);
        }
    }

    @Override
    public void deleteCollection(String category) {
        String targetCategory = resolveCategory(category);
        ensureTenantAndDatabase();
        try {
            deleteJson(collectionPath(targetCategory));
            collectionIdCache.remove(targetCategory);
        } catch (ChromaHttpException e) {
            if (e.getStatusCode() != 404) {
                throw e;
            }
            collectionIdCache.remove(targetCategory);
            resetTenantAndCollectionState();
            ensureTenantAndDatabase();
            String retryCollectionId = findCollectionIdByName(targetCategory);
            if (!hasText(retryCollectionId)) {
                return;
            }
            try {
                deleteJson(collectionPath(retryCollectionId));
                collectionIdCache.remove(targetCategory);
            } catch (ChromaHttpException retryException) {
                if (retryException.getStatusCode() != 404) {
                    throw retryException;
                }
                collectionIdCache.remove(targetCategory);
            }
        }
    }

    @Override
    public List<VectorCollection> listCollections() {
        List<VectorCollection> result = new ArrayList<>();
        JsonNode collectionNodes = listCollectionNodes();
        for (JsonNode node : collectionNodes) {
            String category = readText(node, "name", "collection_name");
            if (!hasText(category)) {
                continue;
            }
            String collectionId = readText(node, "id", "collection_id", "uuid");
            if (hasText(collectionId)) {
                collectionIdCache.put(category, collectionId);
            }
            int vectorCount = 0;
            if (hasText(collectionId)) {
                try {
                    vectorCount = countCollection(collectionId);
                } catch (RuntimeException ignored) {
                    vectorCount = 0;
                }
            }
            result.add(VectorCollection.builder()
                    .category(category)
                    .vectorCount(vectorCount)
                    .build());
        }
        return result;
    }

    @Override
    public List<IndexRecord> get(GetEmbedding getEmbedding) {
        long totalStartedNanos = VectorSearchPerformanceContext.startTimer();
        try {
            String category = resolveCategory(getEmbedding.getCategory());
            Map<String, Object> where = normalizeFilterMap(getEmbedding.getWhere());
            Map<String, Object> whereDocument = normalizeFilterMap(getEmbedding.getWhereDocument());
            VectorSearchPerformanceContext.info(
                    "Chroma get开始：category={}，ID数={}，where条件数={}，whereDocument条件数={}，limit={}，offset={}",
                    category, getEmbedding.getIds() == null ? 0 : getEmbedding.getIds().size(),
                    mapSize(where), mapSize(whereDocument), getEmbedding.getLimit(), getEmbedding.getOffset());
            GetEmbedding request = GetEmbedding.builder()
                    .ids(getEmbedding.getIds())
                    .where(where)
                    .whereDocument(whereDocument)
                    .limit(getEmbedding.getLimit())
                    .offset(getEmbedding.getOffset())
                    .include(getEmbedding.getInclude())
                    .build();
            String json = withCollectionIdRetry(category, collectionId ->
                    postJson(collectionRecordsPath(collectionId, "get"), toJson(request))
            );
            long parseStartedNanos = VectorSearchPerformanceContext.startTimer();
            List<IndexRecord> records = parseGetRecords(json);
            VectorSearchPerformanceContext.recordStage("chroma.get.parse", "Chroma get响应解析",
                    VectorSearchPerformanceContext.elapsedMillis(parseStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
            VectorSearchPerformanceContext.info("Chroma get完成：category={}，结果数={}", category, records.size());
            return records;
        } finally {
            VectorSearchPerformanceContext.recordStage("chroma.get.total", "Chroma get总阶段",
                    VectorSearchPerformanceContext.elapsedMillis(totalStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
    }

    @Override
    public void add(AddEmbedding addEmbedding) {
        String category = resolveCategory(addEmbedding.getCategory());
        ChromaAddRequest request = ChromaAddRequest.builder()
                .ids(new ArrayList<>())
                .documents(new ArrayList<>())
                .metadatas(new ArrayList<>())
                .embeddings(new ArrayList<>())
                .build();
        if (addEmbedding.getData() != null) {
            for (AddEmbedding.AddEmbeddingData data : addEmbedding.getData()) {
                if (!hasText(data.getId())) {
                    data.setId(UUID.randomUUID().toString().replace("-", ""));
                }
                request.getIds().add(data.getId());
                request.getDocuments().add(data.getDocument());
                request.getMetadatas().add(data.getMetadata());
                List<Float> embedding = data.getEmbedding();
                if ((embedding == null || embedding.isEmpty()) && hasText(data.getDocument())) {
                    List<List<Float>> embeddings = this.embeddingFunction.createEmbedding(Collections.singletonList(data.getDocument()));
                    if (embeddings != null && !embeddings.isEmpty()) {
                        embedding = embeddings.get(0);
                    }
                }
                request.getEmbeddings().add(embedding);
            }
        }
        postCollectionAction(category, "add", request);
    }

    @Override
    public void update(UpdateEmbedding updateEmbedding) {
        String category = resolveCategory(updateEmbedding.getCategory());
        ChromaUpdateRequest request = ChromaUpdateRequest.builder()
                .ids(new ArrayList<>())
                .documents(new ArrayList<>())
                .metadatas(new ArrayList<>())
                .embeddings(new ArrayList<>())
                .build();
        if (updateEmbedding.getData() != null) {
            for (UpdateEmbedding.UpdateEmbeddingData data : updateEmbedding.getData()) {
                request.getIds().add(data.getId());
                request.getDocuments().add(data.getDocument());
                request.getMetadatas().add(data.getMetadata());
                List<Float> embedding = data.getEmbedding();
                if ((embedding == null || embedding.isEmpty()) && hasText(data.getDocument())) {
                    List<List<Float>> embeddings = this.embeddingFunction.createEmbedding(Collections.singletonList(data.getDocument()));
                    if (embeddings != null && !embeddings.isEmpty()) {
                        embedding = embeddings.get(0);
                    }
                }
                request.getEmbeddings().add(embedding);
            }
        }
        postCollectionAction(category, "update", request);
    }

    @Override
    public void delete(DeleteEmbedding deleteEmbedding) {
        String category = resolveCategory(deleteEmbedding.getCategory());
        Map<String, Object> where = normalizeFilterMap(deleteEmbedding.getWhere());
        Map<String, Object> whereDocument = normalizeFilterMap(deleteEmbedding.getWhereDocument());
        DeleteEmbedding request = DeleteEmbedding.builder()
                .ids(deleteEmbedding.getIds())
                .where(where)
                .whereDocument(whereDocument)
                .build();
        postCollectionAction(category, "delete", request);
    }

    private void postCollectionAction(String category, String action, Object payload) {
        withCollectionIdRetry(resolveCategory(category), collectionId -> {
            postJson(collectionRecordsPath(collectionId, action), toJson(payload));
            return null;
        });
    }

    private <T> T withCollectionIdRetry(String category, CollectionOperation<T> operation) {
        try {
            String collectionId = getCollectionId(resolveCategory(category), true);
            return operation.call(collectionId);
        } catch (ChromaHttpException e) {
            if (e.getStatusCode() == 404) {
                VectorSearchPerformanceContext.increment("chroma.retry.404");
                VectorSearchPerformanceContext.warn(
                        "Chroma操作收到404，清理tenant/database/collection状态后重试：category={}", category);
                resetTenantAndCollectionState();
                String retryCollectionId = getCollectionId(resolveCategory(category), true);
                return operation.call(retryCollectionId);
            }
            throw e;
        }
    }

    private String getCollectionId(String category, boolean createIfMissing) {
        long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
        String cacheId = collectionIdCache.get(category);
        VectorSearchPerformanceContext.recordCache("chroma-collection", hasText(cacheId),
                VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
        if (hasText(cacheId)) {
            return cacheId;
        }
        long resolveStartedNanos = VectorSearchPerformanceContext.startTimer();
        String collectionId;
        try {
            collectionId = createIfMissing ? createOrGetCollection(category) : findCollectionIdByName(category);
        } finally {
            VectorSearchPerformanceContext.recordStage("chroma.collection.resolve", "Chroma collection解析",
                    VectorSearchPerformanceContext.elapsedMillis(resolveStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
        if (hasText(collectionId)) {
            collectionIdCache.put(category, collectionId);
            VectorSearchPerformanceContext.info("Chroma collection缓存写入：category={}", category);
        }
        if (!hasText(collectionId)) {
            throw new RuntimeException("Collection not found for category: " + category);
        }
        return collectionId;
    }

    private String createOrGetCollection(String category) {
        long startedNanos = VectorSearchPerformanceContext.startTimer();
        ensureTenantAndDatabase();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", category);
        request.put("get_or_create", true);
        request.put("metadata", colMetadata);
        String json = postJson(collectionsPath(), toJson(request));
        JsonNode root = unwrapDataNode(readTree(json));
        String collectionId = readText(root, "id", "collection_id", "uuid");
        if (hasText(collectionId)) {
            VectorSearchPerformanceContext.recordStage("chroma.collection.getOrCreate",
                    "Chroma collection get-or-create", VectorSearchPerformanceContext.elapsedMillis(startedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
            return collectionId;
        }
        String fallbackCollectionId = findCollectionIdByName(category);
        VectorSearchPerformanceContext.recordStage("chroma.collection.getOrCreate",
                "Chroma collection get-or-create及回退查找",
                VectorSearchPerformanceContext.elapsedMillis(startedNanos),
                VectorSearchPerformanceContext.HTTP_WARN_MS);
        return fallbackCollectionId;
    }

    private void ensureTenantAndDatabase() {
        long fastPathStartedNanos = VectorSearchPerformanceContext.startTimer();
        if (tenantAndDatabaseReady && hasText(tenantUuid)) {
            VectorSearchPerformanceContext.recordCache("chroma-tenant-database", true,
                    VectorSearchPerformanceContext.elapsedMillis(fastPathStartedNanos));
            return;
        }
        VectorSearchPerformanceContext.recordCache("chroma-tenant-database", false,
                VectorSearchPerformanceContext.elapsedMillis(fastPathStartedNanos));
        long startedNanos = VectorSearchPerformanceContext.startTimer();
        synchronized (this) {
            if (tenantAndDatabaseReady && hasText(tenantUuid)) {
                VectorSearchPerformanceContext.info("Chroma tenant/database在等待锁期间已初始化");
                return;
            }
            ensureTenant();
            ensureDatabase();
            tenantAndDatabaseReady = true;
        }
        VectorSearchPerformanceContext.recordStage("chroma.tenantDatabase.initialize",
                "Chroma tenant/database初始化", VectorSearchPerformanceContext.elapsedMillis(startedNanos),
                VectorSearchPerformanceContext.HTTP_WARN_MS);
    }

    private void ensureTenant() {
        long startedNanos = VectorSearchPerformanceContext.startTimer();
        String action = "get";
        try {
            tenantUuid = requireTenantUuid(getJson(configuredTenantPath()));
        } catch (ChromaHttpException e) {
            if (e.getStatusCode() != 404) {
                throw e;
            }
            action = "create";
            VectorSearchPerformanceContext.increment("chroma.tenant.createAfter404");
            VectorSearchPerformanceContext.info("Chroma tenant不存在，开始创建：tenant={}", tenantName());
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("name", tenantName());
            String createdTenantUuid = parseTenantUuid(postJson(tenantsPath(), toJson(request)));
            if (!hasText(createdTenantUuid)) {
                createdTenantUuid = requireTenantUuid(getJson(configuredTenantPath()));
            }
            tenantUuid = createdTenantUuid;
        } finally {
            VectorSearchPerformanceContext.recordStage("chroma.tenant." + action,
                    "Chroma tenant初始化(" + action + ")", VectorSearchPerformanceContext.elapsedMillis(startedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
    }

    private void ensureDatabase() {
        long startedNanos = VectorSearchPerformanceContext.startTimer();
        String action = "get";
        try {
            getJson(databasePath());
        } catch (ChromaHttpException e) {
            if (e.getStatusCode() != 404) {
                throw e;
            }
            action = "create";
            VectorSearchPerformanceContext.increment("chroma.database.createAfter404");
            VectorSearchPerformanceContext.info("Chroma database不存在，开始创建：database={}", databaseName());
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("name", databaseName());
            postJson(databasesPath(), toJson(request));
        } finally {
            VectorSearchPerformanceContext.recordStage("chroma.database." + action,
                    "Chroma database初始化(" + action + ")",
                    VectorSearchPerformanceContext.elapsedMillis(startedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
    }

    private String findCollectionIdByName(String category) {
        JsonNode nodes = listCollectionNodes();
        for (JsonNode node : nodes) {
            String name = readText(node, "name", "collection_name");
            if (category.equals(name)) {
                return readText(node, "id", "collection_id", "uuid");
            }
        }
        return null;
    }

    private JsonNode listCollectionNodes() {
        ensureTenantAndDatabase();
        String json = getJson(collectionsPath());
        JsonNode root = unwrapDataNode(readTree(json));
        if (root.isArray()) {
            return root;
        }
        JsonNode collections = root.path("collections");
        if (collections.isArray()) {
            return collections;
        }
        JsonNode data = root.path("data");
        if (data.isArray()) {
            return data;
        }
        return OBJECT_MAPPER.createArrayNode();
    }

    private String requireTenantUuid(String json) {
        String resolvedTenantUuid = parseTenantUuid(json);
        if (!hasText(resolvedTenantUuid)) {
            throw new RuntimeException("Chroma tenant response missing tenant UUID: " + clip(json == null ? "" : json));
        }
        return resolvedTenantUuid;
    }

    private String parseTenantUuid(String json) {
        if (!hasText(json)) {
            return null;
        }
        JsonNode root = unwrapDataNode(readTree(json));
        return readText(root, "name", "id", "uuid", "tenant");
    }

    private void resetTenantAndCollectionState() {
        tenantUuid = null;
        tenantAndDatabaseReady = false;
        collectionIdCache.clear();
        VectorSearchPerformanceContext.info("Chroma tenant/database/collection本地状态已清理");
    }

    private JsonNode unwrapDataNode(JsonNode root) {
        if (root != null && root.isObject()) {
            JsonNode data = root.path("data");
            if (!data.isMissingNode() && !data.isNull()) {
                return data;
            }
        }
        return root;
    }

    private int countCollection(String collectionId) {
        String json = getJson(collectionPath(collectionId) + "/count");
        JsonNode root = unwrapDataNode(readTree(json));
        if (root.isInt() || root.isLong()) {
            return root.asInt();
        }
        if (root.isTextual()) {
            return Integer.parseInt(root.asText());
        }
        JsonNode countNode = root.path("count");
        if (countNode.isInt() || countNode.isLong() || countNode.isTextual()) {
            return countNode.asInt();
        }
        return 0;
    }

    private List<IndexRecord> parseGetRecords(String json) {
        try {
            JsonNode root = unwrapDataNode(readTree(json));
            GetResult result = OBJECT_MAPPER.treeToValue(root, GetResult.class);
            return toIndexRecords(result);
        } catch (IOException e) {
            throw new RuntimeException("Failed to parse Chroma v2 get response", e);
        }
    }

    private List<List<IndexRecord>> parseQueryRecords(JsonNode root, int queryCount) {
        root = unwrapDataNode(root);
        JsonNode ids = root.path("ids");
        JsonNode documents = root.path("documents");
        JsonNode metadatas = root.path("metadatas");
        JsonNode distances = root.path("distances");
        boolean nested = ids.path(0).isArray();
        List<List<IndexRecord>> rows = new ArrayList<>(queryCount);
        for (int i = 0; i < queryCount; i++) {
            List<IndexRecord> records = new ArrayList<>();
            rows.add(records);
            // Older servers may return a flat result for a single query.
            JsonNode row = nested ? ids.path(i) : ids;
            if (row.isArray() && (nested || i == 0)) {
                for (int j = 0; j < row.size(); j++) {
                    records.add(buildQueryIndexRecord(ids, documents, metadatas, distances, i, j, nested));
                }
            }
        }
        return rows;
    }

    private IndexRecord buildQueryIndexRecord(JsonNode idsNode,
                                              JsonNode docsNode,
                                              JsonNode metadatasNode,
                                              JsonNode distancesNode,
                                              int outer,
                                              int inner,
                                              boolean nested) {
        JsonNode idNode = getNodeValue(idsNode, outer, inner, nested);
        JsonNode docNode = getNodeValue(docsNode, outer, inner, nested);
        JsonNode metadataNode = getNodeValue(metadatasNode, outer, inner, nested);
        JsonNode distanceNode = getNodeValue(distancesNode, outer, inner, nested);
        Map<String, Object> metadata = null;
        if (metadataNode != null && metadataNode.isObject()) {
            metadata = OBJECT_MAPPER.convertValue(metadataNode, Map.class);
        }
        Float distance = null;
        if (distanceNode != null && distanceNode.isNumber()) {
            distance = (float) distanceNode.asDouble();
        }
        return IndexRecord.builder()
                .id(idNode == null || idNode.isNull() ? null : idNode.asText())
                .document(docNode == null || docNode.isNull() ? null : docNode.asText())
                .metadata(metadata)
                .distance(distance)
                .build();
    }

    private JsonNode getNodeValue(JsonNode node, int outer, int inner, boolean nested) {
        if (node == null || !node.isArray()) {
            return null;
        }
        if (nested) {
            if (outer >= node.size()) {
                return null;
            }
            JsonNode row = node.get(outer);
            if (row == null || !row.isArray() || inner >= row.size()) {
                return null;
            }
            return row.get(inner);
        }
        if (inner >= node.size()) {
            return null;
        }
        return node.get(inner);
    }

    private List<IndexRecord> toIndexRecords(GetResult result) {
        List<IndexRecord> records = new ArrayList<>();
        if (result == null || result.getIds() == null) {
            return records;
        }
        for (int i = 0; i < result.getIds().size(); i++) {
            records.add(IndexRecord.builder()
                    .id(result.getIds().get(i))
                    .document(getListItem(result.getDocuments(), i))
                    .metadata(getListItem(result.getMetadatas(), i))
                    .embeddings(getListItem(result.getEmbeddings(), i))
                    .build());
        }
        return records;
    }

    private <T> T getListItem(List<T> values, int index) {
        if (values == null || index >= values.size()) {
            return null;
        }
        return values.get(index);
    }

    protected String postJson(String url, String jsonBody) {
        String actualBody = jsonBody == null ? "{}" : jsonBody;
        RequestBody body = RequestBody.create(
                actualBody,
                MediaType.get("application/json; charset=utf-8")
        );
        Request.Builder builder = new Request.Builder().url(url).post(body);
        addHeaders(builder, buildHeaders());
        Request request = builder.build();
        logGetRequestBody(request, actualBody);
        return execute(url, request);
    }

    private void logGetRequestBody(Request request, String body) {
        if (!VectorSearchPerformanceContext.isActive() || !"get".equals(httpOperation(request))) {
            return;
        }
        String escapedBody = VectorSearchPerformanceContext.escapeForSingleLine(body);
        boolean truncated = escapedBody.length() > GET_REQUEST_BODY_LOG_LIMIT;
        String loggedBody = truncated ? escapedBody.substring(0, GET_REQUEST_BODY_LOG_LIMIT) : escapedBody;
        VectorSearchPerformanceContext.info(
                "Chroma get请求body={}，body字符数={}，日志截断={}",
                loggedBody, body.length(), truncated);
    }

    protected String getJson(String url) {
        Request.Builder builder = new Request.Builder().url(url).get();
        addHeaders(builder, buildHeaders());
        return execute(url, builder.build());
    }

    protected String deleteJson(String url) {
        Request.Builder builder = new Request.Builder().url(url).delete();
        addHeaders(builder, buildHeaders());
        return execute(url, builder.build());
    }

    protected Map<String, String> buildHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        if (hasText(this.config.getApiKey())) {
            headers.put("x-chroma-token", this.config.getApiKey().trim());
        }
        return headers;
    }

    private String execute(String url, Request request) {
        long startedNanos = VectorSearchPerformanceContext.startTimer();
        long requestBytes = requestContentLength(request);
        VectorSearchPerformanceContext.info(
                "Chroma HTTP同步调用开始：operation={}，method={}，url={}，请求字节={}，连接池连接数={}，空闲连接数={}，运行调用数={}，排队调用数={}",
                httpOperation(request), request.method(), safeTarget(request), requestBytes,
                HTTP_CLIENT.connectionPool().connectionCount(), HTTP_CLIENT.connectionPool().idleConnectionCount(),
                HTTP_CLIENT.dispatcher().runningCallsCount(), HTTP_CLIENT.dispatcher().queuedCallsCount());
        try (Response response = HTTP_CLIENT.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            long elapsedMs = VectorSearchPerformanceContext.elapsedMillis(startedNanos);
            VectorSearchPerformanceContext.info(
                    "Chroma HTTP同步调用结束：operation={}，method={}，url={}，statusCode={}，总耗时={}ms，响应字节={}，连接池连接数={}，空闲连接数={}，运行调用数={}，排队调用数={}",
                    httpOperation(request), request.method(), safeTarget(request), response.code(), elapsedMs,
                    utf8Length(body), HTTP_CLIENT.connectionPool().connectionCount(),
                    HTTP_CLIENT.connectionPool().idleConnectionCount(), HTTP_CLIENT.dispatcher().runningCallsCount(),
                    HTTP_CLIENT.dispatcher().queuedCallsCount());
            if (!response.isSuccessful()) {
                throw new ChromaHttpException(
                        response.code(),
                        url,
                        "Request failed with status " + response.code() + ", body=" + clip(body)
                );
            }
            return body;
        } catch (IOException e) {
            VectorSearchPerformanceContext.error(
                    "Chroma HTTP同步调用异常：operation=" + httpOperation(request)
                            + "，method=" + request.method() + "，url=" + safeTarget(request)
                            + "，耗时=" + VectorSearchPerformanceContext.elapsedMillis(startedNanos) + "ms", e);
            throw new RuntimeException("Request failed: " + url, e);
        }
    }

    private long requestContentLength(Request request) {
        if (request.body() == null) {
            return 0L;
        }
        try {
            return request.body().contentLength();
        } catch (IOException ignored) {
            return -1L;
        }
    }

    private int utf8Length(String value) {
        try {
            return value == null ? 0 : value.getBytes("UTF-8").length;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private String safeTarget(Request request) {
        HttpUrl httpUrl = request.url();
        return httpUrl.scheme() + "://" + httpUrl.host() + ":" + httpUrl.port() + httpUrl.encodedPath();
    }

    private String httpOperation(Request request) {
        String path = request.url().encodedPath();
        if (path.endsWith("/query")) {
            return "query";
        }
        if (path.endsWith("/get")) {
            return "get";
        }
        if (path.endsWith("/count")) {
            return "count";
        }
        if (path.contains("/collections")) {
            return "collection";
        }
        if (path.contains("/databases")) {
            return "database";
        }
        if (path.contains("/tenants")) {
            return "tenant";
        }
        return "other";
    }

    private int mapSize(Map<?, ?> values) {
        return values == null ? 0 : values.size();
    }

    private void addHeaders(Request.Builder builder, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.addHeader(entry.getKey(), entry.getValue());
        }
    }

    private JsonNode readTree(String json) {
        try {
            return OBJECT_MAPPER.readTree(json);
        } catch (IOException e) {
            throw new RuntimeException("Failed to parse response json", e);
        }
    }

    private String toJson(Object payload) {
        try {
            return OBJECT_MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize request json", e);
        }
    }

    private String resolveCategory(String category) {
        return hasText(category) ? category : this.config.getDefaultCategory();
    }

    private String collectionsPath() {
        return buildBasePath() + "/collections";
    }

    private String collectionPath(String collectionId) {
        return collectionsPath() + "/" + encodePathSegment(collectionId);
    }

    private String collectionRecordsPath(String collectionId, String action) {
        return collectionPath(collectionId) + "/" + action;
    }

    protected String buildBasePath() {
        return rootApiPath()
                + "/tenants/" + encodePathSegment(tenantUuid())
                + "/databases/" + encodePathSegment(databaseName());
    }

    private String rootApiPath() {
        return trimTrailingSlash(this.config.getUrl()) + "/api/v2";
    }

    private String tenantsPath() {
        return rootApiPath() + "/tenants";
    }

    private String tenantPath() {
        return tenantsPath() + "/" + encodePathSegment(tenantUuid());
    }

    private String configuredTenantPath() {
        return tenantsPath() + "/" + encodePathSegment(tenantName());
    }

    private String databasesPath() {
        return tenantPath() + "/databases";
    }

    private String databasePath() {
        return databasesPath() + "/" + encodePathSegment(databaseName());
    }

    private String tenantName() {
        return hasText(this.config.getTenant()) ? this.config.getTenant() : "default_tenant";
    }

    private String tenantUuid() {
        return hasText(this.tenantUuid) ? this.tenantUuid : tenantName();
    }

    private String databaseName() {
        return hasText(this.config.getDatabase()) ? this.config.getDatabase() : "default_database";
    }

    private String trimTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        String result = value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private String encodePathSegment(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            throw new RuntimeException("Failed to encode path segment: " + value, e);
        }
    }

    private String readText(JsonNode node, String... names) {
        if (node == null) {
            return null;
        }
        for (String name : names) {
            JsonNode value = node.path(name);
            if (!value.isMissingNode() && !value.isNull() && hasText(value.asText())) {
                return value.asText();
            }
        }
        return null;
    }

    private Map<String, Object> toObjectMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    private Map<String, Object> normalizeFilterMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            Object normalizedValue = normalizeFilterValue(entry.getValue());
            if (normalizedValue != null) {
                normalized.put(entry.getKey(), normalizedValue);
            }
        }
        return normalized.isEmpty() ? null : normalized;
    }

    private Object normalizeFilterValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map) {
            Map<?, ?> sourceMap = (Map<?, ?>) value;
            Map<String, Object> normalizedMap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : sourceMap.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                Object normalizedValue = normalizeFilterValue(entry.getValue());
                if (normalizedValue != null) {
                    normalizedMap.put(String.valueOf(entry.getKey()), normalizedValue);
                }
            }
            return normalizedMap.isEmpty() ? null : normalizedMap;
        }
        if (value instanceof Collection) {
            Collection<?> sourceCollection = (Collection<?>) value;
            List<Object> normalizedList = new ArrayList<>();
            for (Object item : sourceCollection) {
                Object normalizedItem = normalizeFilterValue(item);
                if (normalizedItem != null) {
                    normalizedList.add(normalizedItem);
                }
            }
            return normalizedList.isEmpty() ? null : normalizedList;
        }
        return value;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String clip(String value) {
        if (value == null) {
            return "";
        }
        int max = 300;
        return value.length() > max ? value.substring(0, max) + "..." : value;
    }

    @FunctionalInterface
    private interface CollectionOperation<T> {
        T call(String collectionId);
    }

    static class ChromaHttpException extends RuntimeException {
        private final int statusCode;
        private final String url;

        ChromaHttpException(int statusCode, String url, String message) {
            super(message);
            this.statusCode = statusCode;
            this.url = url;
        }

        int getStatusCode() {
            return statusCode;
        }

        String getUrl() {
            return url;
        }
    }
}
