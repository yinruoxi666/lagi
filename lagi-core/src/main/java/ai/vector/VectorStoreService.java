package ai.vector;

import ai.bigdata.BigdataService;
import ai.bigdata.pojo.TextIndexData;
import ai.common.pojo.*;
import ai.common.utils.FileUtils;
import ai.common.utils.ThreadPoolManager;
import ai.embedding.impl.QwenEmbeddings;
import ai.intent.IntentService;
import ai.intent.enums.IntentStatusEnum;
import ai.intent.impl.SampleIntentServiceImpl;
import ai.intent.pojo.IntentResult;
import ai.manager.VectorStoreManager;
import ai.openai.pojo.ChatCompletionRequest;
import ai.openai.pojo.ChatMessage;
import ai.utils.LagiGlobal;
import ai.utils.StoppingWordUtil;
import ai.utils.qa.ChatCompletionUtil;
import ai.vector.impl.BaseVectorStore;
import ai.vector.diagnostics.VectorSearchPerformanceContext;
import ai.vector.loader.DocumentLoader;
import ai.vector.loader.impl.*;
import ai.vector.loader.pojo.SplitConfig;
import ai.vector.loader.util.DocQaExtractor;
import ai.vector.pojo.*;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static ai.vector.VectorStoreConstant.FileChunkSource.*;

@Slf4j
public class VectorStoreService {
    private final Gson gson = new Gson();
    private final BaseVectorStore vectorStore;
    private static final ThreadPoolExecutor executor;
    private final Map<String, DocumentLoader> loaderMap = new HashMap<>();
    private static final List<String> DEFAULT_SOURCES = new ArrayList<>();

    static {
        ThreadPoolManager.registerExecutor(
                "vector-service",
                new ThreadPoolExecutor(
                        30, 100, 10, TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(100),
                        VectorSearchPerformanceContext.diagnosticThreadFactory("vector-service"),
                        new ThreadPoolExecutor.CallerRunsPolicy() // ★ 队列满时在提交线程执行
                ));
        executor = (ThreadPoolExecutor) ThreadPoolManager.getExecutor("vector-service");
        DEFAULT_SOURCES.add(FILE_CHUNK_SOURCE_FILE);
        DEFAULT_SOURCES.add(FILE_CHUNK_SOURCE_QA);
    }

    private final IntentService intentService = new SampleIntentServiceImpl();
    private final BigdataService bigdataService = new BigdataService();
    private static final VectorCache vectorCache = VectorCache.getInstance();

    public VectorStoreService() {
        this.vectorStore = (BaseVectorStore) VectorStoreManager.getInstance().getAdapter();
        TxtLoader txtLoader = new TxtLoader();
        loaderMap.put("txt", txtLoader);

        ExcelLoader excelLoader = new ExcelLoader();
        loaderMap.put("xls", excelLoader);
        loaderMap.put("xlsx", excelLoader);

        CsvLoader csvLoader = new CsvLoader();
        loaderMap.put("csv", csvLoader);

        ImageLoader imageLoader = new ImageLoader();
        loaderMap.put("jpg", imageLoader);
        loaderMap.put("jpeg", imageLoader);
        loaderMap.put("webp", imageLoader);
        loaderMap.put("png", imageLoader);
        loaderMap.put("gif", imageLoader);
        loaderMap.put("bmp", imageLoader);

        DocLoader docLoader = new DocLoader();
        loaderMap.put("doc", docLoader);
        loaderMap.put("docx", docLoader);

        PptLoader pptLoader = new PptLoader();
        loaderMap.put("pptx", pptLoader);
        loaderMap.put("ppt", pptLoader);

        PdfLoader pdfLoader = new PdfLoader();
        loaderMap.put("pdf", pdfLoader);
        loaderMap.put("common", docLoader);

        HtmlLoader htmlLoader = new HtmlLoader();
        loaderMap.put("html", htmlLoader);

        MarkdownLoader mdLoader = new MarkdownLoader();
        loaderMap.put("md", mdLoader);
    }

    public VectorStoreConfig getVectorStoreConfig() {
        if (vectorStore == null) {
            return null;
        }
        return vectorStore.getConfig();
    }


    public List<List<String>> addFileVectors(File file, Map<String, Object> metadatas, String category) throws IOException {
        Integer wenben_type = 512;
        Integer biaoge_type = 512;
        Integer tuwen_type = 512;
        String suffix = file.getName().toLowerCase().split("\\.")[1];
        DocumentLoader documentLoader = loaderMap.getOrDefault(suffix, loaderMap.get("common"));
        List<List<FileChunkResponse.Document>> docs = documentLoader.load(file.getPath(), new SplitConfig(wenben_type, tuwen_type, biaoge_type, category, metadatas));
        String fileName = file.getName();

        boolean enableExcelToMd = (fileName.endsWith(".xls") || fileName.endsWith(".xlsx")) && VectorStoreConstant.ENABLE_EXCEL_TO_MD;

        if (fileName.endsWith(".docx") || fileName.endsWith(".doc") || fileName.endsWith(".txt") || fileName.endsWith(".pdf") || enableExcelToMd) {
            docs = DocQaExtractor.parseText(docs);
        }
        List<Future<?>> futures = new ArrayList<>();
        List<List<FileInfo>> fileParseList = new ArrayList<>();
        for (List<FileChunkResponse.Document> docList : docs) {
            List<FileInfo> fileList = getFileInfoList(metadatas, docList);
            fileParseList.add(fileList);
            futures.add(executor.submit(() -> {
                try {
                    upsertFileVectors(fileList, category);
                } catch (IOException e) {
                    log.error("Error processing document chunk", e);
                }
            }));
        }

        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException | ExecutionException e) {
                log.error("Error waiting for task completion", e);
            }
        }
        List<List<String>> results = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            List<String> vectorIds = fileParseList.get(i).stream().filter(fileInfo -> fileInfo.getOrder() != null && fileInfo.getOrder() > 0)
                    .sorted(Comparator.comparing(FileInfo::getOrder))
                    .map(FileInfo::getEmbedding_id)
                    .collect(Collectors.toList());
            results.add(vectorIds);
        }
        return results;
    }

    public CompletableFuture<List<List<String>>> addFileVectorsAsync(
            File file, Map<String, Object> metadatas, String category, IngestListener listener) {

        String fileId = (String) metadatas.computeIfAbsent("file_id",
                k -> UUID.randomUUID().toString().replace("-", ""));

        // 1) 切片放到线程池里跑
        CompletableFuture<List<List<FileChunkResponse.Document>>> splitFuture =
                CompletableFuture.supplyAsync(() -> {
                    Integer wenben_type = 512, biaoge_type = 512, tuwen_type = 256;
                    String suffix = file.getName().toLowerCase().split("\\.")[1];
                    DocumentLoader loader = loaderMap.getOrDefault(suffix, loaderMap.get("common"));
                    return loader.load(file.getPath(),
                            new SplitConfig(wenben_type, tuwen_type, biaoge_type, category, metadatas));
                }, executor).whenComplete((docs, ex) -> {
                    if (listener != null) {
                        if (ex == null) listener.onSplitReady(fileId, docs);    // —— 切片完成立刻可见 —— //
                        else listener.onError(fileId, ex);
                    }
                });

        // 2) 切片后→问答抽取（组级回调）
        CompletableFuture<List<List<FileChunkResponse.Document>>> qaFuture =
                splitFuture.thenCompose(docs -> {
                    String name = file.getName().toLowerCase();
                    boolean enableExcelToMd = (name.endsWith(".xls") || name.endsWith(".xlsx")) && VectorStoreConstant.ENABLE_EXCEL_TO_MD;
                    if (name.endsWith(".docx") || name.endsWith(".doc")
                            || name.endsWith(".txt") || name.endsWith(".pdf") || enableExcelToMd) {
                        return DocQaExtractor.parseTextAsync(
                                docs, executor,
                                (gIdx, cIdx, block) -> {
//                                    ProgressTrackerEntity t = LRUCacheUtil.get(taskId);
//                                    if (t != null) {
//                                        t.saveQaChunk(file.getName(), gIdx, cIdx, block);
//                                        LRUCacheUtil.put(taskId, t);
//                                    }
                                    if (listener != null) listener.onQaChunk(fileId, gIdx, cIdx, block);
                                },
                                (groupIdx, qaDocs) -> { // —— 每组完成立刻回调 —— //
                                    if (listener != null) listener.onQaGroupReady(fileId, groupIdx, qaDocs);
                                });
                    } else {
                        // 非文本类，直接透传
                        return CompletableFuture.completedFuture(docs);
                    }
                });

        // 3) （可选）在这之后你再继续 upsert，每组 upsert 完成也可以回调 vectorIds
        return qaFuture.thenCompose(qaDocs -> {
            // 维持你原来的：把 qaDocs -> fileParseList -> 并发 upsert -> 归并 vectorIds 的逻辑
            List<CompletableFuture<List<String>>> upserts = new ArrayList<>();

            for (int i = 0; i < qaDocs.size(); i++) {
                final int idx = i;
                final List<FileChunkResponse.Document> group = qaDocs.get(i);
                final List<FileInfo> fileList = getFileInfoList(metadatas, group);

                CompletableFuture<List<String>> f = CompletableFuture.supplyAsync(() -> {
                    try {
                        upsertFileVectors(fileList, category);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                    // 组内按 order 归并 vectorId
                    return fileList.stream()
                            .filter(fi -> fi.getOrder() != null && fi.getOrder() > 0)
                            .sorted(Comparator.comparing(FileInfo::getOrder))
                            .map(FileInfo::getEmbedding_id)
                            .collect(Collectors.toList());
                }, executor)
                        // 如果你也想“每组 upsert 完就把 vectorIds 回传”，这里再加一个 listener 方法：
                        // .whenComplete((vectorIds, ex) -> { if (listener != null) ... })
                        ;
                upserts.add(f);
            }

            return CompletableFuture
                    .allOf(upserts.toArray(new CompletableFuture[0]))
                    .thenApply(v -> upserts.stream().map(CompletableFuture::join).collect(Collectors.toList()));
        }).whenComplete((r, ex) -> {
            if (listener != null && ex != null) listener.onError(fileId, ex);
        });
    }

    public List<String> addSingleDocumentVectors(String fileId, String category) {
        return null;
    }

    private List<FileInfo> getFileInfoList(Map<String, Object> metadatas, List<FileChunkResponse.Document> docList) {
        List<FileInfo> fileList = new ArrayList<>();
//        String fileName = metadatas.get("filename").toString();
//        if (fileName != null) {
//            int dotIndex = fileName.lastIndexOf(".");
//            if (dotIndex != -1) {
//                fileName = fileName.substring(0, dotIndex);
//            }
//            FileInfo fi1 = new FileInfo();
//            String e1 = UUID.randomUUID().toString().replace("-", "");
//            fi1.setEmbedding_id(e1);
//            fi1.setText(fileName);
//            Map<String, Object> t1 = new HashMap<>(metadatas);
//            t1.remove("parent_id");
//            fi1.setMetadatas(t1);
//            fileList.add(fi1);
//        }
        Map<String, String> refrenceDocMap = new HashMap<>();
        Map<String, String> extraMetadatas = new HashMap<>();
        for (FileChunkResponse.Document doc : docList) {
            FileInfo fileInfo = new FileInfo();
            String embeddingId = UUID.randomUUID().toString().replace("-", "");
            fileInfo.setEmbedding_id(embeddingId);
            fileInfo.setText(doc.getText());
            fileInfo.setOrder(doc.getOrder());
            if (fileInfo.getOrder() != null && fileInfo.getOrder() > 0) {
                refrenceDocMap.put(fileInfo.getOrder().toString(), embeddingId);
            } else {
                if (doc.getReferenceDocumentId() != null && !doc.getReferenceDocumentId().isEmpty()) {
                    extraMetadatas.put(embeddingId, doc.getReferenceDocumentId());
                }
            }
            Map<String, Object> tmpMetadatas = new HashMap<>(metadatas);
            if (doc.getImages() != null) {
                tmpMetadatas.put("image", gson.toJson(doc.getImages()));
            }
            if (doc.getSource() != null) {
                tmpMetadatas.put("source", doc.getSource());
            } else {
                tmpMetadatas.put("source", FILE_CHUNK_SOURCE_FILE);
            }
            fileInfo.setMetadatas(tmpMetadatas);
            fileList.add(fileInfo);
        }

        sortFileListByOrder(fileList);

        String parentId = "";
        for (FileInfo fileInfo : fileList) {
            String source = (String) fileInfo.getMetadatas().get("source");
            if (FILE_CHUNK_SOURCE_FILE.equals(source)) {
                fileInfo.getMetadatas().put("parent_id", parentId);
                parentId = fileInfo.getEmbedding_id();
            } else {
                if (extraMetadatas.containsKey(fileInfo.getEmbedding_id())) {
                    String referenceId = refrenceDocMap.get(extraMetadatas.get(fileInfo.getEmbedding_id()));
                    if (referenceId != null) {
                        fileInfo.getMetadatas().put("reference_document_id", referenceId);
                        fileInfo.getMetadatas().put("parent_id", referenceId);
                    }
                }
            }
        }

        return fileList;
    }

    /**
     * Sort file list by order field in ascending order.
     * Items with null order values are placed at the end of the list.
     *
     * @param fileList the list of FileInfo objects to sort
     */
    private void sortFileListByOrder(List<FileInfo> fileList) {
        fileList.sort((f1, f2) -> {
            Integer order1 = f1.getOrder();
            Integer order2 = f2.getOrder();

            // Handle null orders - put them at the end
            if (order1 == null && order2 == null) {
                return 0;
            }
            if (order1 == null) {
                return 1;
            }
            if (order2 == null) {
                return -1;
            }

            return order1.compareTo(order2);
        });
    }

    public void upsertCustomVectors(List<UpsertRecord> upsertRecords, String category) {
        this.upsertCustomVectors(upsertRecords, category, false);
    }

    public void upsertCustomVectors(List<UpsertRecord> upsertRecords, String category, boolean isContextLinked) {
        for (UpsertRecord upsertRecord : upsertRecords) {
            String embeddingId = UUID.randomUUID().toString().replace("-", "");
            if (upsertRecord.getId() != null && !upsertRecord.getId().isEmpty()) {
                embeddingId = upsertRecord.getId();
            }
            upsertRecord.setId(embeddingId);
        }
        if (isContextLinked) {
            if (!upsertRecords.isEmpty()) {
                upsertRecords.get(0).getMetadata().put("parent_id", "");
                upsertRecords.get(0).getMetadata().put("source", FILE_CHUNK_SOURCE_QA);
            }
            for (int i = 1; i < upsertRecords.size(); i++) {
                String parentId = upsertRecords.get(i - 1).getId();
                upsertRecords.get(i).getMetadata().put("parent_id", parentId);
                upsertRecords.get(i).getMetadata().put("source", FILE_CHUNK_SOURCE_QA);
            }
        }
        this.upsert(upsertRecords, category);
    }

    private void upsertFileVectors(List<FileInfo> fileList, String category) throws IOException {
        List<UpsertRecord> upsertRecords = new ArrayList<>();
        for (FileInfo fileInfo : fileList) {
            upsertRecords.add(convertToUpsertRecord(fileInfo));
        }
        this.upsert(upsertRecords, category);
    }

    public UpsertRecord convertToUpsertRecord(FileInfo fileInfo) {
        UpsertRecord upsertRecord = new UpsertRecord();
        upsertRecord.setDocument(fileInfo.getText());
        upsertRecord.setId(fileInfo.getEmbedding_id());

        Map<String, String> metadata = new HashMap<>();
        for (Map.Entry<String, Object> entry : fileInfo.getMetadatas().entrySet()) {
            String value = entry.getValue() == null ? "" : entry.getValue().toString();
            metadata.put(entry.getKey(), value);
        }
        upsertRecord.setMetadata(metadata);

        return upsertRecord;
    }

    public void upsert(List<UpsertRecord> upsertRecords) {
        this.upsert(upsertRecords, vectorStore.getConfig().getDefaultCategory());
    }

    public void upsert(List<UpsertRecord> upsertRecords, String category) {
        for (UpsertRecord upsertRecord : upsertRecords) {
            TextIndexData data = new TextIndexData();
            data.setId(upsertRecord.getId());
            data.setText(upsertRecord.getDocument());
            data.setCategory(category);
            bigdataService.upsert(data);
        }
        this.vectorStore.upsert(upsertRecords, category);
    }

    public List<IndexRecord> query(QueryCondition queryCondition) {
        return this.vectorStore.query(queryCondition);
    }

    public List<List<IndexRecord>> query(MultiQueryCondition queryCondition) {
        return this.vectorStore.query(queryCondition);
    }

    public List<List<IndexSearchData>> search(MultiQueryCondition queryCondition) {
        double similarityCutoff = vectorStore.getConfig().getSimilarityCutoff();
        List<List<IndexRecord>> indexRecords = this.query(queryCondition);
        List<List<IndexSearchData>> indexSearchDataList = new ArrayList<>();
        for (List<IndexRecord> indexRecord : indexRecords) {
            indexSearchDataList.add(indexRecord.stream()
                    .map(this::toIndexSearchData)
                    .filter(indexSearchData -> indexSearchData.getDistance() <= similarityCutoff)
                    .collect(Collectors.toList()));
        }
        return indexSearchDataList;
    }

    public List<IndexRecord> fetch(List<String> ids, String category) {
        return this.vectorStore.fetch(ids, category);
    }

    public IndexRecord fetch(String id, String category) {
        List<String> ids = Collections.singletonList(id);
        List<IndexRecord> indexRecords = this.vectorStore.fetch(ids, category);
        IndexRecord result = null;
        if (indexRecords.size() == 1) {
            result = indexRecords.get(0);
        }
        return result;
    }

    public List<IndexRecord> fetch(Map<String, String> where) {
        return this.vectorStore.fetch(where);
    }

    public List<IndexRecord> fetch(Map<String, String> where, String category) {
        return this.vectorStore.fetch(where, category);
    }

    public List<IndexRecord> fetch(int limit, int offset, String category) {
        return this.vectorStore.fetch(limit, offset, category);
    }

    public void delete(List<String> ids) {
        this.vectorStore.delete(ids);
    }

    public void delete(List<String> ids, String category) {
        this.vectorStore.delete(ids, category);
    }

    public void deleteWhere(List<Map<String, String>> whereList) {
        this.vectorStore.deleteWhere(whereList);
    }

    public void deleteWhere(List<Map<String, String>> whereList, String category) {
        this.vectorStore.deleteWhere(whereList, category);
    }

    public void deleteCollection(String category) {
        this.vectorStore.deleteCollection(category);
    }

    public List<IndexSearchData> searchByIds(List<String> ids, String category) {
        List<IndexRecord> fetch = fetch(ids, category);
        if (fetch == null) {
            return Collections.emptyList();
        }
        List<IndexSearchData> indexSearchDataList = fetch.stream()
                .map(this::toIndexSearchData)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        return processFutureResults(indexSearchDataList, category);
    }

    public List<IndexSearchData> search(ChatCompletionRequest request) {
        String lastMessage = ChatCompletionUtil.getLastMessage(request);
        List<IndexSearchData> indexSearchDataList = search(lastMessage, request.getCategory());
        return indexSearchDataList;
    }

    public List<IndexSearchData> searchByContext(ChatCompletionRequest request) {
        return searchByContext(request, null);
    }

    public List<IndexSearchData> searchByContext(ChatCompletionRequest request, Map<String, Object> where) {
        List<ChatMessage> messages = request.getMessages();
        log.info("intent detect start");
        VectorSearchPerformanceContext.info("上下文检索开始：消息数={}，category={}",
                messages == null ? 0 : messages.size(), request.getCategory());
        long intentStartedNanos = VectorSearchPerformanceContext.startTimer();
        IntentResult intentResult;
        try {
            intentResult = intentService.detectIntent(request, where);
        } finally {
            VectorSearchPerformanceContext.recordStage("intent.detect", "意图识别",
                    VectorSearchPerformanceContext.elapsedMillis(intentStartedNanos),
                    VectorSearchPerformanceContext.TASK_EXECUTION_WARN_MS);
        }
        VectorSearchPerformanceContext.info("意图识别结果：type={}，status={}，continuedIndex={}，已返回检索结果={}",
                intentResult.getType(), intentResult.getStatus(), intentResult.getContinuedIndex(),
                intentResult.getIndexSearchDataList() != null);
        if (intentResult.getIndexSearchDataList() != null) {
            return intentResult.getIndexSearchDataList();
        }
        String question = null;
        if (intentResult.getStatus() != null && intentResult.getStatus().equals(IntentStatusEnum.CONTINUE.getName())) {
            if (intentResult.getContinuedIndex() != null) {
                ChatMessage chatMessage = messages.get(intentResult.getContinuedIndex());
                String content = chatMessage.getContent();
                String[] split = content.split("[， ,.。！!?？]");
                String source = Arrays.stream(split).filter(StoppingWordUtil::containsStoppingWorlds).findAny().orElse("");
                if (StrUtil.isBlank(source)) {
                    source = content;
                }
                if (chatMessage.getRole().equals(LagiGlobal.LLM_ROLE_SYSTEM)) {
                    source = "";
                }
                question = source + ChatCompletionUtil.getLastMessage(request);
            } else {
                List<ChatMessage> userMessages = messages.stream().filter(m -> m.getRole().equals("user")).collect(Collectors.toList());
                if (userMessages.size() > 1) {
                    question = userMessages.get(userMessages.size() - 2).getContent().trim();
                }
            }
        }
        if (question == null) {
            question = ChatCompletionUtil.getLastMessage(request);
        }
        // fix invalid conditional query
        return search(question, where, request.getCategory());
    }

    public List<IndexSearchData> search(String question, String category) {
        return search(question, new HashMap<>(), category);
    }

    public List<IndexSearchData> search(String question, Map<String, Object> where, String category) {
        long searchStartedNanos = VectorSearchPerformanceContext.startTimer();
        try {
            int similarity_top_k = vectorStore.getConfig().getSimilarityTopK();
            double similarity_cutoff = vectorStore.getConfig().getSimilarityCutoff();
            String targetCategory = ObjectUtils.defaultIfNull(category, vectorStore.getConfig().getDefaultCategory());
            VectorSearchPerformanceContext.info(
                    "向量检索业务开始：category={}，问题字符数={}，where条件数={}，topK={}，cutoff={}",
                    targetCategory, question == null ? 0 : question.length(), where == null ? 0 : where.size(),
                    similarity_top_k, similarity_cutoff);
            log.info("VectorStoreService search | question: {}, category: {}, where: {}, similarity_top_k: {}, similarity_cutoff: {}",
                    question, targetCategory, where, similarity_top_k, similarity_cutoff);

            long vectorSearchStartedNanos = VectorSearchPerformanceContext.startTimer();
            List<IndexSearchData> indexSearchDataList;
            try {
                indexSearchDataList = search(question, similarity_top_k, similarity_cutoff, where, targetCategory);
            } finally {
                VectorSearchPerformanceContext.recordStage("search.vector", "向量召回与cutoff过滤",
                        VectorSearchPerformanceContext.elapsedMillis(vectorSearchStartedNanos),
                        VectorSearchPerformanceContext.HTTP_WARN_MS);
            }
            log.info("VectorStoreService search | question: {}, category: {}, where: {}, result size: {}",
                    question, targetCategory, where, indexSearchDataList.size());

            long esStartedNanos = VectorSearchPerformanceContext.startTimer();
            Set<String> esIds;
            try {
                esIds = bigdataService.getIds(question, targetCategory);
            } finally {
                VectorSearchPerformanceContext.recordStage("search.es", "ES候选ID查询",
                        VectorSearchPerformanceContext.elapsedMillis(esStartedNanos),
                        VectorSearchPerformanceContext.HTTP_WARN_MS);
            }

            long esFilterStartedNanos = VectorSearchPerformanceContext.startTimer();
            if (esIds != null && !esIds.isEmpty()) {
                Set<String> indexIds = indexSearchDataList.stream().map(IndexSearchData::getId).collect(Collectors.toSet());
                indexIds.retainAll(esIds);
                indexSearchDataList = indexSearchDataList.stream()
                        .filter(indexSearchData -> indexIds.contains(indexSearchData.getId()))
                        .collect(Collectors.toList());
            }
            VectorSearchPerformanceContext.recordStage("search.esFilter", "ES结果本地过滤",
                    VectorSearchPerformanceContext.elapsedMillis(esFilterStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
            log.info("VectorStoreService search | question: {}, category: {}, where: {}, after es filter result size: {}",
                    question, targetCategory, where, indexSearchDataList.size());

            long resultLogStartedNanos = VectorSearchPerformanceContext.startTimer();
            indexSearchDataList.forEach(indexSearchData -> {
                log.info("VectorStoreService search result | id: {}, distance: {}, text: {}",
                        indexSearchData.getId(), indexSearchData.getDistance(), indexSearchData.getText());
            });
            VectorSearchPerformanceContext.recordStage("search.resultLog", "召回结果日志输出",
                    VectorSearchPerformanceContext.elapsedMillis(resultLogStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);

            long extensionStartedNanos = VectorSearchPerformanceContext.startTimer();
            try {
                return processFutureResults(indexSearchDataList, targetCategory);
            } finally {
                VectorSearchPerformanceContext.recordStage("search.extension", "结果扩展总阶段",
                        VectorSearchPerformanceContext.elapsedMillis(extensionStartedNanos),
                        VectorSearchPerformanceContext.TASK_EXECUTION_WARN_MS);
            }
        } finally {
            VectorSearchPerformanceContext.recordStage("search.total", "单次VectorStoreService.search",
                    VectorSearchPerformanceContext.elapsedMillis(searchStartedNanos),
                    VectorSearchPerformanceContext.ENDPOINT_WARN_MS);
        }
    }

    private List<IndexSearchData> processFutureResults(List<IndexSearchData> indexSearchDataList, String category) {
        long startedAt = VectorSearchPerformanceContext.startTimer();
        ContextExpansionSummary summary = new ContextExpansionSummary();
        VectorSearchPerformanceContext.info("扩展批量处理开始：输入数={}，category={}，线程池状态={}",
                indexSearchDataList.size(), category, VectorSearchPerformanceContext.poolStats(executor));
        long batchStartedNanos = VectorSearchPerformanceContext.startTimer();
        List<List<IndexSearchData>> extendedResults;
        try {
            extendedResults = extendIndexSearchDataBatch(indexSearchDataList, category, summary);
        } finally {
            VectorSearchPerformanceContext.recordStage("extension.batch", "父子节点批量扩展",
                    VectorSearchPerformanceContext.elapsedMillis(batchStartedNanos),
                    VectorSearchPerformanceContext.TASK_EXECUTION_WARN_MS);
        }

        long aggregateStartedNanos = VectorSearchPerformanceContext.startTimer();
        Set<String> seenTexts = new HashSet<>();
        List<IndexSearchData> result = new ArrayList<>();

        for (List<IndexSearchData> dataList : extendedResults) {
            if (dataList == null || dataList.isEmpty()) {
                continue;
            }
            List<IndexSearchData> filteredList = dataList.stream()
                    .filter(data -> seenTexts.add(data.getText()))
                    .collect(Collectors.toList());
            if (!filteredList.isEmpty()) {
                result.add(mergeIndexSearchData(filteredList));
            }
        }
        VectorSearchPerformanceContext.recordStage("extension.aggregate", "扩展结果去重与合并",
                VectorSearchPerformanceContext.elapsedMillis(aggregateStartedNanos),
                VectorSearchPerformanceContext.TASK_EXECUTION_WARN_MS);

        long elapsedMs = VectorSearchPerformanceContext.elapsedMillis(startedAt);
        String message = "Vector context expansion completed: category={}, initialHits={}, linkCacheHits={}, " +
                "linkCacheMisses={}, parentBatchQueries={}, childBatchQueries={}, elapsedMs={}";
        if (elapsedMs >= 1000) {
            log.warn(message, category, indexSearchDataList.size(), summary.vectorLinkCacheHits,
                    summary.vectorLinkCacheMisses, summary.parentBatchQueries, summary.childBatchQueries, elapsedMs);
        } else {
            log.debug(message, category, indexSearchDataList.size(), summary.vectorLinkCacheHits,
                    summary.vectorLinkCacheMisses, summary.parentBatchQueries, summary.childBatchQueries, elapsedMs);
        }
        VectorSearchPerformanceContext.info("扩展批量处理完成：输入数={}，输出数={}，vectorLink命中={}，" +
                        "vectorLink未命中={}，父节点批量查询={}，子节点批量查询={}，总耗时={}ms，线程池状态={}",
                indexSearchDataList.size(), result.size(), summary.vectorLinkCacheHits,
                summary.vectorLinkCacheMisses, summary.parentBatchQueries, summary.childBatchQueries,
                elapsedMs, VectorSearchPerformanceContext.poolStats(executor));
        return result;
    }

    private IndexSearchData mergeIndexSearchData(List<IndexSearchData> indexSearchDataList) {
        IndexSearchData mergedIndexSearchData = new IndexSearchData();
        BeanUtil.copyProperties(indexSearchDataList.get(0), mergedIndexSearchData);
        String splitChar = "";
        if (mergedIndexSearchData.getFilename() != null && mergedIndexSearchData.getFilename().size() == 1
                && mergedIndexSearchData.getFilename().get(0).isEmpty()) {
            splitChar = "\n";
        }
        if (mergedIndexSearchData.getSource() != null && mergedIndexSearchData.getSource().equals(FILE_CHUNK_SOURCE_QA)) {
            splitChar = "$$$";
        }
        StringBuilder sb = new StringBuilder(mergedIndexSearchData.getText());
        // 如果image不为空，则合并image
        JsonArray mergedImages = new JsonArray();
        if (mergedIndexSearchData.getImage() != null && !mergedIndexSearchData.getImage().isEmpty()) {
            try {
                JsonArray images = gson.fromJson(mergedIndexSearchData.getImage(), JsonArray.class);
                if (images != null) {
                    for (int i = 0; i < images.size(); i++) {
                        mergedImages.add(images.get(i));
                    }
                }
            } catch (Exception e) {
                log.error("mergeIndexSearchData | id: {}, image parse error: {}",
                        mergedIndexSearchData.getId(), e.getMessage());
            }
        }
        // 设置初始文本偏移offset
        int offset = sb.length();
        for (int i = 1; i < indexSearchDataList.size(); i++) {
            sb.append(splitChar).append(indexSearchDataList.get(i).getText());
            // 合并image
            if (indexSearchDataList.get(i).getImage() != null && !indexSearchDataList.get(i).getImage().isEmpty()) {
                try {
                    JsonArray images = gson.fromJson(indexSearchDataList.get(i).getImage(), JsonArray.class);
                    if (images != null) {
                        for (int j = 0; j < images.size(); j++) {
                            // 修改image中的文本偏移offset
                            JsonObject image = images.get(j).getAsJsonObject();
                            if (image.has("offset")) {
                                int imageOffset = image.get("offset").getAsInt();
                                image.addProperty("offset", imageOffset + offset + splitChar.length());
                            }
                            mergedImages.add(images.get(j));
                        }
                    }
                } catch (Exception e) {
                    log.error("mergeIndexSearchData | id: {}, image parse error: {}",
                            indexSearchDataList.get(i).getId(), e.getMessage());
                }
            }
            // 更新文本偏移offset
            offset += splitChar.length() + indexSearchDataList.get(i).getText().length();
        }
        mergedIndexSearchData.setText(sb.toString());
        if (mergedImages.size() > 0) {
            mergedIndexSearchData.setImage(mergedImages.toString());
        }
        return mergedIndexSearchData;
    }

    private List<List<IndexSearchData>> extendIndexSearchDataBatch(List<IndexSearchData> indexSearchDataList,
                                                                     String category,
                                                                     ContextExpansionSummary summary) {
        List<List<IndexSearchData>> results = new ArrayList<>(Collections.nCopies(indexSearchDataList.size(), null));
        List<ContextExpansion> pendingExpansions = new ArrayList<>();

        for (int index = 0; index < indexSearchDataList.size(); index++) {
            IndexSearchData data = indexSearchDataList.get(index);
            long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
            List<IndexSearchData> cached = vectorCache.getFromVectorLinkCache(data.getId());
            VectorSearchPerformanceContext.recordCache("vector-link", cached != null,
                    VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
            if (cached != null) {
                summary.vectorLinkCacheHits++;
                results.set(index, VectorLinkCacheData.copyWithDistance(cached, data.getDistance()));
                continue;
            }
            summary.vectorLinkCacheMisses++;
            pendingExpansions.add(new ContextExpansion(index, data));
        }

        if (pendingExpansions.isEmpty()) {
            return results;
        }

        int parentDepth = vectorStore.getConfig().getParentDepth();
        int childDepth = vectorStore.getConfig().getChildDepth();
        resolveLlmOrigins(pendingExpansions, category, summary);
        expandParentNodes(pendingExpansions, parentDepth, category, summary);
        expandChildNodes(pendingExpansions, parentDepth, childDepth, category, summary);

        for (ContextExpansion expansion : pendingExpansions) {
            List<IndexSearchData> extended = materializeContext(expansion);
            long cachePutStartedNanos = VectorSearchPerformanceContext.startTimer();
            vectorCache.putToVectorLinkCache(expansion.requestedData.getId(), extended);
            VectorSearchPerformanceContext.recordStage("cache.vectorLink.put", "vector-link缓存写入",
                    VectorSearchPerformanceContext.elapsedMillis(cachePutStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
            results.set(expansion.resultIndex, extended);
        }
        return results;
    }

    private void resolveLlmOrigins(List<ContextExpansion> expansions, String category,
                                   ContextExpansionSummary summary) {
        Set<String> originIds = expansions.stream()
                .filter(expansion -> FILE_CHUNK_SOURCE_LLM.equals(expansion.requestedData.getSource()))
                .map(expansion -> expansion.requestedData.getParentId())
                .filter(this::hasText)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, IndexSearchData> origins = resolveParentElements(originIds, category, summary);

        for (ContextExpansion expansion : expansions) {
            if (!FILE_CHUNK_SOURCE_LLM.equals(expansion.requestedData.getSource())) {
                continue;
            }
            IndexSearchData origin = origins.get(expansion.requestedData.getParentId());
            if (origin == null) {
                log.warn("Unable to resolve source document for llm vector result: id={}, parentId={}, category={}",
                        expansion.requestedData.getId(), expansion.requestedData.getParentId(), category);
                expansion.nextParentId = null;
                continue;
            }
            expansion.originalData = origin;
            expansion.nextParentId = origin.getParentId();
        }
    }

    private void expandParentNodes(List<ContextExpansion> expansions, int parentDepth, String category,
                                   ContextExpansionSummary summary) {
        while (true) {
            Set<String> parentIds = expansions.stream()
                    .filter(expansion -> expansion.parentCount < parentDepth && hasText(expansion.nextParentId))
                    .map(expansion -> expansion.nextParentId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (parentIds.isEmpty()) {
                return;
            }

            Map<String, IndexSearchData> parents = resolveParentElements(parentIds, category, summary);
            boolean advanced = false;
            for (ContextExpansion expansion : expansions) {
                if (expansion.parentCount >= parentDepth || !hasText(expansion.nextParentId)) {
                    continue;
                }
                IndexSearchData parent = parents.get(expansion.nextParentId);
                if (parent == null) {
                    expansion.nextParentId = null;
                    continue;
                }
                if (isRawData(parent)) {
                    expansion.parentNodes.add(0, parent);
                    expansion.parentCount++;
                }
                expansion.nextParentId = parent.getParentId();
                advanced = true;
            }
            if (!advanced) {
                return;
            }
        }
    }

    private void expandChildNodes(List<ContextExpansion> expansions, int parentDepth, int childDepth,
                                  String category, ContextExpansionSummary summary) {
        for (ContextExpansion expansion : expansions) {
            expansion.targetChildDepth = childDepth + Math.max(0, parentDepth - expansion.parentCount);
            expansion.nextChildParentId = expansion.originalData.getId();
        }

        while (true) {
            Set<String> parentIds = expansions.stream()
                    .filter(expansion -> expansion.childCount < expansion.targetChildDepth &&
                            hasText(expansion.nextChildParentId))
                    .map(expansion -> expansion.nextChildParentId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (parentIds.isEmpty()) {
                return;
            }

            Map<String, List<IndexSearchData>> childrenByParent = resolveChildElements(parentIds, category, summary);
            boolean advanced = false;
            for (ContextExpansion expansion : expansions) {
                if (expansion.childCount >= expansion.targetChildDepth || !hasText(expansion.nextChildParentId)) {
                    continue;
                }
                IndexSearchData child = selectFirstChild(childrenByParent.get(expansion.nextChildParentId));
                if (child == null) {
                    expansion.nextChildParentId = null;
                    continue;
                }
                if (isRawData(child)) {
                    expansion.childNodes.add(child);
                    expansion.childCount++;
                }
                expansion.nextChildParentId = child.getId();
                advanced = true;
            }
            if (!advanced) {
                return;
            }
        }
    }

    private Map<String, IndexSearchData> resolveParentElements(Collection<String> ids, String category,
                                                                 ContextExpansionSummary summary) {
        Map<String, IndexSearchData> result = new HashMap<>();
        List<String> cacheMisses = new ArrayList<>();
        for (String id : ids) {
            if (!hasText(id)) {
                continue;
            }
            long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
            IndexSearchData cached = vectorCache.getFromParentElementCache(id);
            VectorSearchPerformanceContext.recordCache("parent", cached != null,
                    VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
            if (cached == null) {
                cacheMisses.add(id);
            } else {
                result.put(id, cached);
            }
        }
        if (cacheMisses.isEmpty()) {
            return result;
        }

        summary.parentBatchQueries++;
        long fetchStartedNanos = VectorSearchPerformanceContext.startTimer();
        List<IndexRecord> indexRecords;
        try {
            indexRecords = fetch(cacheMisses, category);
        } finally {
            VectorSearchPerformanceContext.recordStage("parent.fetch", "父节点Chroma批量查询",
                    VectorSearchPerformanceContext.elapsedMillis(fetchStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
        if (indexRecords == null) {
            return result;
        }
        for (IndexRecord indexRecord : indexRecords) {
            IndexSearchData data = toIndexSearchData(indexRecord);
            if (data != null) {
                result.put(data.getId(), data);
                vectorCache.putToParentElementCache(data.getId(), data);
            }
        }
        return result;
    }

    private Map<String, List<IndexSearchData>> resolveChildElements(Collection<String> parentIds, String category,
                                                                      ContextExpansionSummary summary) {
        Map<String, List<IndexSearchData>> result = new HashMap<>();
        List<String> cacheMisses = new ArrayList<>();
        for (String parentId : parentIds) {
            if (!hasText(parentId)) {
                continue;
            }
            long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
            List<IndexSearchData> cached = vectorCache.getFromChildElementCache(parentId);
            VectorSearchPerformanceContext.recordCache("child", cached != null,
                    VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
            if (cached == null) {
                cacheMisses.add(parentId);
            } else {
                result.put(parentId, cached);
            }
        }
        if (cacheMisses.isEmpty()) {
            return result;
        }

        summary.childBatchQueries++;
        Map<String, Object> conditions = new HashMap<>();
        Map<String, Object> parentIdIn = new HashMap<>();
        parentIdIn.put("$in", cacheMisses);
        conditions.put("parent_id", parentIdIn);
        Map<String, Object> sourceIn = new HashMap<>();
        sourceIn.put("$in", DEFAULT_SOURCES);
        conditions.put("source", sourceIn);
        GetEmbedding getEmbedding = GetEmbedding.builder()
                .category(category)
                .where(buildAndQueryCondition(conditions))
                .build();
        long getStartedNanos = VectorSearchPerformanceContext.startTimer();
        List<IndexRecord> indexRecords;
        try {
            indexRecords = get(getEmbedding);
        } finally {
            VectorSearchPerformanceContext.recordStage("child.get", "子节点Chroma批量查询",
                    VectorSearchPerformanceContext.elapsedMillis(getStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
        Map<String, List<IndexSearchData>> loaded = new HashMap<>();
        if (indexRecords != null) {
            for (IndexRecord indexRecord : indexRecords) {
                IndexSearchData data = toIndexSearchData(indexRecord);
                if (data != null && hasText(data.getParentId())) {
                    loaded.computeIfAbsent(data.getParentId(), key -> new ArrayList<>()).add(data);
                }
            }
        }
        for (String parentId : cacheMisses) {
            List<IndexSearchData> children = loaded.getOrDefault(parentId, Collections.emptyList());
            List<IndexSearchData> sortedChildren = new ArrayList<>(children);
            sortedChildren.sort(this::compareChildOrder);
            result.put(parentId, sortedChildren);
            vectorCache.putToChildElementCache(parentId, sortedChildren);
        }
        return result;
    }

    private List<IndexSearchData> materializeContext(ContextExpansion expansion) {
        List<IndexSearchData> sourceNodes = new ArrayList<>();
        sourceNodes.addAll(expansion.parentNodes);
        sourceNodes.add(expansion.originalData);
        sourceNodes.addAll(expansion.childNodes);

        List<IndexSearchData> result = new ArrayList<>(sourceNodes.size());
        for (IndexSearchData sourceNode : sourceNodes) {
            IndexSearchData output = new IndexSearchData();
            BeanUtil.copyProperties(expansion.requestedData, output);
            output.setText(sourceNode.getText());
            result.add(output);
        }
        return result;
    }

    private IndexSearchData selectFirstChild(List<IndexSearchData> children) {
        return children == null || children.isEmpty() ? null : children.get(0);
    }

    private int compareChildOrder(IndexSearchData left, IndexSearchData right) {
        int fileIdComparison = compareNullableStrings(left.getFileId(), right.getFileId());
        if (fileIdComparison != 0) {
            return fileIdComparison;
        }
        int sequenceComparison = Long.compare(left.getSeq() == null ? 0L : left.getSeq(),
                right.getSeq() == null ? 0L : right.getSeq());
        if (sequenceComparison != 0) {
            return sequenceComparison;
        }
        return compareNullableStrings(left.getId(), right.getId());
    }

    private int compareNullableStrings(String left, String right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        return left.compareTo(right);
    }

    private boolean hasText(String value) {
        return !StrUtil.isBlank(value);
    }

    public void preloadParentAndChildCaches(Collection<String> parentIds, Collection<String> childParentIds,
                                            String category) {
        ContextExpansionSummary summary = new ContextExpansionSummary();
        resolveParentElements(parentIds, category, summary);
        resolveChildElements(childParentIds, category, summary);
        log.debug("Vector cache preload batch completed: category={}, parentIds={}, childParentIds={}, " +
                        "parentBatchQueries={}, childBatchQueries={}",
                category, parentIds.size(), childParentIds.size(), summary.parentBatchQueries, summary.childBatchQueries);
    }

    private static class ContextExpansion {
        private final int resultIndex;
        private final IndexSearchData requestedData;
        private IndexSearchData originalData;
        private String nextParentId;
        private String nextChildParentId;
        private int parentCount;
        private int childCount;
        private int targetChildDepth;
        private final List<IndexSearchData> parentNodes = new ArrayList<>();
        private final List<IndexSearchData> childNodes = new ArrayList<>();

        private ContextExpansion(int resultIndex, IndexSearchData requestedData) {
            this.resultIndex = resultIndex;
            this.requestedData = requestedData;
            this.originalData = requestedData;
            this.nextParentId = requestedData.getParentId();
        }
    }

    private static class ContextExpansionSummary {
        private int vectorLinkCacheHits;
        private int vectorLinkCacheMisses;
        private int parentBatchQueries;
        private int childBatchQueries;
    }

    public List<IndexSearchData> search(String question, int similarity_top_k, double similarity_cutoff,
                                        Map<String, Object> where, String category) {
        List<IndexSearchData> result = new ArrayList<>();
        QueryCondition queryCondition = new QueryCondition();
        queryCondition.setText(question);
        queryCondition.setN(similarity_top_k);
        queryCondition.setWhere(where);
        queryCondition.setCategory(category);
        long queryStartedNanos = VectorSearchPerformanceContext.startTimer();
        List<IndexRecord> indexRecords;
        try {
            indexRecords = this.query(queryCondition);
        } finally {
            VectorSearchPerformanceContext.recordStage("vectorStore.query", "VectorStore.query外部调用",
                    VectorSearchPerformanceContext.elapsedMillis(queryStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
        VectorSearchPerformanceContext.info("VectorStore.query返回：记录数={}", indexRecords.size());
        long transformStartedNanos = VectorSearchPerformanceContext.startTimer();
        for (IndexRecord indexRecord : indexRecords) {
            if (indexRecord.getDistance() > similarity_cutoff) {
                continue;
            }
            log.info("打印匹配到向量 | 文本: {}, 距离: {}",
                    indexRecord.getDocument(), indexRecord.getDistance());
            IndexSearchData indexSearchData = toIndexSearchData(indexRecord);
            if (indexSearchData != null) {
                result.add(indexSearchData);
            }
        }
        VectorSearchPerformanceContext.recordStage("vectorStore.transform", "向量结果cutoff与对象转换",
                VectorSearchPerformanceContext.elapsedMillis(transformStartedNanos),
                VectorSearchPerformanceContext.HTTP_WARN_MS);
        VectorSearchPerformanceContext.info("向量结果转换完成：原始数={}，保留数={}", indexRecords.size(), result.size());
        return result;
    }

    public IndexSearchData toIndexSearchData(IndexRecord indexRecord) {
        if (indexRecord == null) {
            return null;
        }
        IndexSearchData indexSearchData = new IndexSearchData();
        indexSearchData.setId(indexRecord.getId());
        indexSearchData.setText(indexRecord.getDocument());
        indexSearchData.setCategory((String) indexRecord.getMetadata().get("category"));
        indexSearchData.setLevel((String) indexRecord.getMetadata().get("level"));
        indexSearchData.setFileId((String) indexRecord.getMetadata().get("file_id"));
        indexSearchData.setMetadata(indexRecord.getMetadata());
        String filename = (String) indexRecord.getMetadata().get("filename");
        Long seq = indexRecord.getMetadata().get("seq") == null ? 0L : Long.parseLong((String) indexRecord.getMetadata().get("seq"));
        indexSearchData.setSeq(seq);
        if (filename != null) {
            indexSearchData.setFilename(Collections.singletonList(filename));
        }
        if (indexRecord.getMetadata().get("filepath") != null) {
            indexSearchData.setFilepath(Collections.singletonList((String) indexRecord.getMetadata().get("filepath")));
        }
        indexSearchData.setImage((String) indexRecord.getMetadata().get("image"));
        indexSearchData.setDistance(indexRecord.getDistance());
        indexSearchData.setParentId((String) indexRecord.getMetadata().get("parent_id"));
        indexSearchData.setSource((String) indexRecord.getMetadata().get("source"));
        return indexSearchData;
    }

    public IndexSearchData getParentIndex(String parentId) {
        return getParentIndex(parentId, vectorStore.getConfig().getDefaultCategory());
    }

    public IndexSearchData getParentIndex(String parentId, String category) {
        if (!hasText(parentId)) {
            return null;
        }
        long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
        IndexSearchData indexSearchData = vectorCache.getFromParentElementCache(parentId);
        VectorSearchPerformanceContext.recordCache("parent", indexSearchData != null,
                VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
        if (indexSearchData == null) {
            long fetchStartedNanos = VectorSearchPerformanceContext.startTimer();
            try {
                indexSearchData = toIndexSearchData(this.fetch(parentId, category));
            } finally {
                VectorSearchPerformanceContext.recordStage("parent.fetch", "父节点Chroma查询",
                        VectorSearchPerformanceContext.elapsedMillis(fetchStartedNanos),
                        VectorSearchPerformanceContext.HTTP_WARN_MS);
            }
            log.info("update parent cache | id: {}, data: {}",
                    parentId, indexSearchData != null ? indexSearchData.getId() : "miss");
            if (indexSearchData != null) {
                vectorCache.putToParentElementCache(parentId, indexSearchData);
            }
        }
        return indexSearchData;
    }

    public List<IndexSearchData> getChildIndex(String parentId, String category) {
        return getChildIndex(parentId, category, DEFAULT_SOURCES);
    }

    public List<IndexSearchData> getChildIndex(String parentId, String category, List<String> sourceList) {
        List<IndexSearchData> result = Collections.emptyList();
        if (!hasText(parentId)) {
            return result;
        }
        long cacheStartedNanos = VectorSearchPerformanceContext.startTimer();
        result = vectorCache.getFromChildElementCache(parentId);
        VectorSearchPerformanceContext.recordCache("child", result != null,
                VectorSearchPerformanceContext.elapsedMillis(cacheStartedNanos));
        if (result != null) {
            return result;
        }
        Map<String, Object> conditions = new HashMap<>();
        conditions.put("parent_id", parentId);
        Map<String, Object> inMap = new HashMap<>();
        inMap.put("$in", sourceList);
        conditions.put("source", inMap);
        Map<String, Object> where = buildAndQueryCondition(conditions);
        GetEmbedding getEmbedding = GetEmbedding.builder()
                .category(category)
                .where(where)
                .build();
        long getStartedNanos = VectorSearchPerformanceContext.startTimer();
        List<IndexRecord> indexRecords;
        try {
            indexRecords = this.get(getEmbedding);
        } finally {
            VectorSearchPerformanceContext.recordStage("child.get", "子节点Chroma查询",
                    VectorSearchPerformanceContext.elapsedMillis(getStartedNanos),
                    VectorSearchPerformanceContext.HTTP_WARN_MS);
        }
        if (indexRecords != null && !indexRecords.isEmpty()) {
            result = indexRecords.stream()
                    .map(this::toIndexSearchData)
                    .filter(Objects::nonNull)
                    .sorted(this::compareChildOrder)
                    .collect(Collectors.toList());
            vectorCache.putToChildElementCache(parentId, result);
        }
        return result;
    }

    public List<IndexSearchData> extendText(IndexSearchData data, String category) {
        int parentDepth = vectorStore.getConfig().getParentDepth();
        int childDepth = vectorStore.getConfig().getChildDepth();
        return extendText(parentDepth, childDepth, data, category);
    }

    public List<IndexSearchData> extendText(int parentDepth, int childDepth, IndexSearchData data, String category) {
        long extendStartedNanos = VectorSearchPerformanceContext.startTimer();
        VectorSearchPerformanceContext.info(
                "父子扩展开始：结果ID={}，source={}，parentId={}，parentDepth={}，childDepth={}",
                data.getId(), data.getSource(), data.getParentId(), parentDepth, childDepth);
        List<IndexSearchData> resultList = new ArrayList<>();
        String parentId = data.getParentId();
        IndexSearchData originalDocData = data;

        if (FILE_CHUNK_SOURCE_LLM.equals(data.getSource())) {
            originalDocData = getParentIndex(parentId, category);
            if (originalDocData != null) {
                parentId = originalDocData.getParentId();
            }
            else {
                originalDocData = data;
            }
        }

        List<IndexSearchData> parentNodes = new ArrayList<>();
        int parentCount = 0;
        int i = 0;
        while (i < parentDepth) {
            IndexSearchData parentData = getParentIndex(parentId, category);
            if (parentData != null) {
                if (isRawData(parentData)) {
                    parentNodes.add(0, parentData);
                    parentCount++;
                    i++;
                }
                parentId = parentData.getParentId();
            } else {
                break;
            }
        }
        if (parentCount < parentDepth) {
            childDepth = childDepth + parentDepth - parentCount;
        }

        resultList.addAll(parentNodes);
        resultList.add(originalDocData);

        parentId = originalDocData.getId();
        int j = 0;
        while (j < childDepth) {
            List<IndexSearchData> childDataList = getChildIndex(parentId, category);
            if (childDataList != null && !childDataList.isEmpty()) {
                log.info("extendText - child {} : {}", j, childDataList.get(0).getId());
                IndexSearchData childData = childDataList.get(0);
                if (isRawData(childData)) {
                    resultList.add(childData);
                    j++;
                }
                parentId = childData.getId();
            } else {
                break;
            }
        }
        List<IndexSearchData> copyList = new ArrayList<>();
        for (IndexSearchData indexSearchData : resultList) {
            IndexSearchData indexSearchDataCopy = new IndexSearchData();
            BeanUtil.copyProperties(indexSearchData, indexSearchDataCopy);
            BeanUtil.copyProperties(data, indexSearchDataCopy, "text","image","distance");
            log.info("打印原数据text内容{},distance距离：{}",data.getText(),data.getDistance());
            log.info("打印复制后text内容{},distance距离：{}",indexSearchDataCopy.getText(),indexSearchDataCopy.getDistance());
            copyList.add(indexSearchDataCopy);
        }
        VectorSearchPerformanceContext.info(
                "父子扩展结束：结果ID={}，实际父节点数={}，实际子循环数={}，输出节点数={}，耗时={}ms",
                data.getId(), parentCount, j, copyList.size(),
                VectorSearchPerformanceContext.elapsedMillis(extendStartedNanos));
        return copyList;
    }

    private boolean isRawData(IndexSearchData data) {
        return FILE_CHUNK_SOURCE_FILE.equals(data.getSource()) ||
                FILE_CHUNK_SOURCE_QA.equals(data.getSource()) || data.getSource() == null;
    }

    public List<String> getImageFiles(IndexSearchData indexData) {
        List<String> imageList = null;

        if (indexData.getImage() != null && !indexData.getImage().isEmpty()) {
            imageList = new ArrayList<>();
            List<JsonObject> imageObjectList = gson.fromJson(indexData.getImage(), new TypeToken<List<JsonObject>>() {
            }.getType());
            for (JsonObject image : imageObjectList) {
                String url = image.get("path").getAsString();
                imageList.add(url);
            }
        }
        return imageList;
    }

    public List<VectorCollection> listCollections() {
        return this.vectorStore.listCollections();
    }

    public List<IndexRecord> get(GetEmbedding getEmbedding) {
        return this.vectorStore.get(getEmbedding);
    }

    public void add(AddEmbedding addEmbedding) {
        this.vectorStore.add(addEmbedding);
    }

    public void update(UpdateEmbedding updateEmbedding) {
        this.vectorStore.update(updateEmbedding);
    }

    public void delete(DeleteEmbedding deleteEmbedding) {
        this.vectorStore.delete(deleteEmbedding);
    }

    public AddEmbedding chunkAdd(AddChunkEmbedding addChunkEmbedding) {
        if (addChunkEmbedding == null || addChunkEmbedding.getData() == null || addChunkEmbedding.getData().isEmpty()) {
            return null;
        }
        String category = addChunkEmbedding.getCategory();
        if (category == null) {
            category = vectorStore.getConfig().getDefaultCategory();
        }
        List<AddEmbedding.AddEmbeddingData> addDataList = getAddEmbeddingData(addChunkEmbedding);
        for (AddEmbedding.AddEmbeddingData addData : addDataList) {
            updateChildNodesParentId(addData, category);
        }
        AddEmbedding addEmbedding = AddEmbedding.builder()
                .category(category)
                .data(addDataList)
                .build();
        this.add(addEmbedding);
        extractQuestionsFromDocument(addDataList,category);
        return addEmbedding;
    }

    private List<AddEmbedding.AddEmbeddingData> getAddEmbeddingData(AddChunkEmbedding addChunkEmbedding) {
        List<AddEmbedding.AddEmbeddingData> addDataList = new ArrayList<>();
        for (AddChunkEmbedding.AddChunkEmbeddingData chunkData : addChunkEmbedding.getData()) {
            Map<String, Object> metadata = new HashMap<>();
            if (chunkData.getExtraMetadatas() != null) {
                metadata.putAll(chunkData.getExtraMetadatas());
            }
            if (chunkData.getParentId() != null) {
                metadata.put("parent_id", chunkData.getParentId());
            } else {
                metadata.put("parent_id", "");
            }
            if (chunkData.getFileId() == null) {
                throw new RuntimeException("File id is required");
            }
            metadata.put("file_id", chunkData.getFileId());
            metadata.put("source", FILE_CHUNK_SOURCE_FILE);
            AddEmbedding.AddEmbeddingData addData = new AddEmbedding.AddEmbeddingData();
            if (chunkData.getId() != null) {
                addData.setId(chunkData.getId());
            } else {
                addData.setId(FileUtils.generateId());
            }
            addData.setDocument(chunkData.getDocument());
            addData.setMetadata(metadata);
            addDataList.add(addData);
        }
        return addDataList;
    }

    private Map<String, Object> buildAndQueryCondition(Map<String, Object> conditions) {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> addList = new ArrayList<>();
        for (String key : conditions.keySet()) {
            Map<String, Object> item = new HashMap<>();
            item.put(key, conditions.get(key));
            addList.add(item);
        }
        result.put("$and", addList);
        return result;
    }

    private void updateChildNodesParentId(AddEmbedding.AddEmbeddingData addData, String category) {
        String oldParentId = (String) addData.getMetadata().get("parent_id");
        String newParentId = addData.getId();
        String fileId = (String) addData.getMetadata().get("file_id");
        vectorCache.removeFromAllCache(oldParentId);
        try {
            Map<String, Object> conditions = new HashMap<>();
            conditions.put("parent_id", oldParentId);
            conditions.put("file_id", fileId);
            conditions.put("source", FILE_CHUNK_SOURCE_FILE);
            Map<String, Object> where = buildAndQueryCondition(conditions);
            List<String> includeList = new ArrayList<>();
            includeList.add(VectorStoreConstant.IncludeFields.DOCUMENTS);
            includeList.add(VectorStoreConstant.IncludeFields.EMBEDDINGS);
            GetEmbedding getEmbedding = GetEmbedding.builder()
                    .category(category)
                    .where(where)
                    .include(includeList)
                    .build();
            List<IndexRecord> childNodes = this.get(getEmbedding);
            if (childNodes != null && !childNodes.isEmpty()) {
                List<UpdateEmbedding.UpdateEmbeddingData> updateDataList = new ArrayList<>();
                for (IndexRecord childNode : childNodes) {
                    Map<String, Object> metadata = new HashMap<>();
                    metadata.put("parent_id", newParentId);
                    UpdateEmbedding.UpdateEmbeddingData updateData = new UpdateEmbedding.UpdateEmbeddingData();
                    updateData.setId(childNode.getId());
                    updateData.setMetadata(metadata);
                    updateData.setDocument(childNode.getDocument());
                    updateData.setEmbedding(childNode.getEmbeddings());
                    updateDataList.add(updateData);
                    vectorCache.removeFromAllCache(childNode.getId());
                }
                UpdateEmbedding updateEmbedding = UpdateEmbedding.builder()
                        .category(category)
                        .data(updateDataList)
                        .build();
                this.update(updateEmbedding);
            }
        } catch (Exception e) {
            log.error("Failed to update child nodes parent_id from {} to {}", oldParentId, newParentId, e);
            throw new RuntimeException("Failed to update child nodes parent_id from " + oldParentId + " to " + newParentId, e);
        }
    }

    public void chunkUpdate(UpdateChunkEmbedding updateChunkEmbedding) {
        if (updateChunkEmbedding == null || updateChunkEmbedding.getData() == null || updateChunkEmbedding.getData().isEmpty()) {
            return;
        }
        String category = updateChunkEmbedding.getCategory();
        if (category == null) {
            category = vectorStore.getConfig().getDefaultCategory();
        }
        List<UpdateEmbedding.UpdateEmbeddingData> updateDataList = getUpdateEmbeddingData(updateChunkEmbedding);
        UpdateEmbedding updateEmbedding = UpdateEmbedding.builder()
                .category(category)
                .data(updateDataList)
                .build();
        this.update(updateEmbedding);
    }

    private List<UpdateEmbedding.UpdateEmbeddingData> getUpdateEmbeddingData(UpdateChunkEmbedding updateChunkEmbedding) {
        List<UpdateEmbedding.UpdateEmbeddingData> updateDataList = new ArrayList<>();
        for (UpdateChunkEmbedding.UpdateChunkEmbeddingData chunkData : updateChunkEmbedding.getData()) {
            UpdateEmbedding.UpdateEmbeddingData updateData = new UpdateEmbedding.UpdateEmbeddingData();
            if (chunkData.getId() == null) {
                throw new RuntimeException("Id is required for update operation");
            }
            updateData.setId(chunkData.getId());
            updateData.setDocument(chunkData.getDocument());
            updateDataList.add(updateData);
            IndexSearchData parentIndex = getParentIndex(chunkData.getId(), updateChunkEmbedding.getCategory());
            List<IndexSearchData> childIndexList = getChildIndex(chunkData.getId(), updateChunkEmbedding.getCategory());
            vectorCache.removeFromAllCache(chunkData.getId());
            vectorCache.removeFromAllCache(parentIndex.getId());
            if (childIndexList != null && !childIndexList.isEmpty()) {
                for (IndexSearchData indexSearchData : childIndexList) {
                    vectorCache.removeFromAllCache(indexSearchData.getId());
                }
            }
        }
        return updateDataList;
    }

    public void chunkDelete(DeleteChunkEmbedding deleteChunkEmbedding) {
        if (deleteChunkEmbedding == null) {
            return;
        }
        String category = deleteChunkEmbedding.getCategory();
        if (category == null) {
            category = vectorStore.getConfig().getDefaultCategory();
        }

        if (deleteChunkEmbedding.getIds() != null && !deleteChunkEmbedding.getIds().isEmpty()) {
            updateChildNodesParentIdOnDelete(deleteChunkEmbedding.getIds(), category);
        }

        DeleteEmbedding deleteEmbedding = DeleteEmbedding.builder()
                .category(category)
                .ids(deleteChunkEmbedding.getIds())
                .build();
        this.delete(deleteEmbedding);
    }

    private void updateChildNodesParentIdOnDelete(List<String> deletedIds, String category) {
        try {
            for (String deletedId : deletedIds) {
                IndexSearchData parentIndex = getParentIndex(deletedId, category);
                String newParentId = parentIndex.getParentId();
                deleteChildNodesByLlm(deletedId, category);
                updateChildNodesParentId(deletedId, category, newParentId);
            }
        } catch (Exception e) {
            log.error("Failed to update child nodes parent_id on delete", e);
            throw new RuntimeException("Failed to update child nodes parent_id on delete", e);
        }
    }

    private void updateChildNodesParentId(String parentId, String category, String newParentId) {
        vectorCache.removeFromAllCache(parentId);
        vectorCache.removeFromAllCache(newParentId);
        try {
            Map<String, Object> conditions = new HashMap<>();
            conditions.put("parent_id", parentId);
            conditions.put("source", VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_FILE);
            Map<String, Object> where = buildAndQueryCondition(conditions);
            List<String> includeList = new ArrayList<>();
            includeList.add(VectorStoreConstant.IncludeFields.DOCUMENTS);
            includeList.add(VectorStoreConstant.IncludeFields.EMBEDDINGS);
            GetEmbedding getEmbedding = GetEmbedding.builder()
                    .category(category)
                    .where(where)
                    .include(includeList)
                    .build();
            List<IndexRecord> childNodes = this.get(getEmbedding);
            if (childNodes != null && !childNodes.isEmpty()) {
                List<UpdateEmbedding.UpdateEmbeddingData> updateDataList = new ArrayList<>();
                for (IndexRecord childNode : childNodes) {
                    Map<String, Object> metadata = new HashMap<>();
                    metadata.put("parent_id", newParentId);
                    UpdateEmbedding.UpdateEmbeddingData childUpdateData = new UpdateEmbedding.UpdateEmbeddingData();
                    childUpdateData.setId(childNode.getId());
                    childUpdateData.setMetadata(metadata);
                    childUpdateData.setDocument(childNode.getDocument());
                    childUpdateData.setEmbedding(childNode.getEmbeddings());
                    updateDataList.add(childUpdateData);
                    vectorCache.removeFromAllCache(childNode.getId());
                }
                UpdateEmbedding updateEmbedding = UpdateEmbedding.builder()
                        .category(category)
                        .data(updateDataList)
                        .build();
                this.update(updateEmbedding);
                log.info("Updated {} child nodes with source {} to set parent_id to {}",
                        childNodes.size(), VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_FILE, newParentId);
            }
        } catch (Exception e) {
            log.error("Failed to update child nodes parent_id from {} to {} with source {}",
                    parentId, newParentId, VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_FILE, e);
            throw new RuntimeException("Failed to update child nodes parent_id", e);
        }
    }

    private void deleteChildNodesByLlm(String parentId, String category) {
        try {
            Map<String, Object> conditions = new HashMap<>();
            conditions.put("parent_id", parentId);
            conditions.put("source", VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_LLM);
            Map<String, Object> where = buildAndQueryCondition(conditions);
            List<String> includeList = new ArrayList<>();
            includeList.add(VectorStoreConstant.IncludeFields.DOCUMENTS);
            includeList.add(VectorStoreConstant.IncludeFields.EMBEDDINGS);
            GetEmbedding getEmbedding = GetEmbedding.builder()
                    .category(category)
                    .where(where)
                    .include(includeList)
                    .build();
            List<IndexRecord> childNodes = this.get(getEmbedding);
            if (childNodes != null && !childNodes.isEmpty()) {
                List<String> childIds = childNodes.stream()
                        .map(IndexRecord::getId)
                        .collect(Collectors.toList());
                DeleteEmbedding deleteChildren = DeleteEmbedding.builder()
                        .category(category)
                        .ids(childIds)
                        .build();
                this.delete(deleteChildren);
                log.info("Deleted {} child nodes with source {} for parent {}",
                        childNodes.size(), VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_LLM, parentId);
            }
        } catch (Exception e) {
            log.error("Failed to delete child nodes with source {} for parent {}",
                    VectorStoreConstant.FileChunkSource.FILE_CHUNK_SOURCE_LLM, parentId, e);
            throw new RuntimeException("Failed to delete child nodes", e);
        }
    }
    private void extractQuestionsFromDocument(List<AddEmbedding.AddEmbeddingData> addDataList, String category) {
        //        // 生成扩展相关问题
        for (AddEmbedding.AddEmbeddingData addData : addDataList) {
            String json = DocQaExtractor.extractDocument(addData.getDocument());
            if (json == null) {
                log.warn("Failed to extract JSON from LLM response for document {}. Using original document.", addData.getDocument());
                continue;
            }
            List<FileChunkResponse.Document> qaDocs = new ArrayList<>();
            ObjectMapper objectMapper = new ObjectMapper();
            try {
                List<Map<String, String>> dataList = objectMapper.readValue(json, new TypeReference<List<Map<String, String>>>() {
                });

                List<FileInfo> fileList = new ArrayList<>();
                for (Map<String, String> map : dataList) {
                    String instruction = map.get("instruction");
                    if (instruction != null && !instruction.trim().isEmpty()) {
                        FileInfo fileInfo = new FileInfo();
                        String embeddingId = UUID.randomUUID().toString().replace("-", "");
                        fileInfo.setEmbedding_id(embeddingId);
                        fileInfo.setText(instruction);
                        Map<String, Object> tmpMetadatas = new HashMap<>(addData.getMetadata());
                        tmpMetadatas.put("reference_document_id", addData.getId());
                        tmpMetadatas.put("parent_id", addData.getId());
                        tmpMetadatas.put("source", FILE_CHUNK_SOURCE_LLM);
                        fileInfo.setMetadatas(tmpMetadatas);
                        fileList.add(fileInfo);
                    }
                }
                upsertFileVectors(fileList, category);
            } catch (JsonProcessingException e) {
                log.error("JSON parsing error for document {}: {}", addData.getDocument(), e.getMessage());
            } catch (IOException e) {
                log.error("Error processing document chunk", e);
            }
        }
    }


}
