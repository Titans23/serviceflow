package com.serviceflow.agent;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;
import static org.bsc.langgraph4j.action.AsyncNodeActionWithConfig.node_async;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.ai.AiGateway;
import com.serviceflow.ai.AiGateway.ProductReference;
import com.serviceflow.ai.AiGateway.ProductRouting;
import com.serviceflow.ai.AiGateway.ProductTarget;
import com.serviceflow.ai.OrderCancellationIntent;
import com.serviceflow.ai.PreferenceLanguage;
import com.serviceflow.model.ChatActionModels;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.PreferenceModels;
import com.serviceflow.model.ProductModels;
import com.serviceflow.model.TicketModels;
import com.serviceflow.rag.RagService;
import com.serviceflow.security.CurrentPrincipal;
import com.serviceflow.service.ActionDecisionService;
import com.serviceflow.service.CustomerPreferences;
import com.serviceflow.service.OrderService;
import com.serviceflow.service.ProductService;
import com.serviceflow.service.TicketService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.checkpoint.RedisSaver;
import org.bsc.langgraph4j.serializer.plain_text.jackson.JacksonStateSerializer;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public final class CustomerWorkflow {

    private static final Duration CHECKPOINT_TTL = Duration.ofMinutes(30);
    private static final Pattern PAGE_PRODUCT_REFERENCE = Pattern.compile(
            "这款|这个|该机|这台|它|充电|电池|续航|防水|防尘|屏幕|拍照|相机|摄像|存储|内存|重量|尺寸|适配|兼容|支持|功能|使用|配对|连接|重置|恢复出厂|重启|按键|手势|触控|音量");
    private static final String GRAPH_ID = "serviceflow-customer";
    private static final String CONVERSATION_CONTEXT = "conversationContext";
    private static final String PROMPT_MEMORY = "promptMemory";
    private static final Logger log = LoggerFactory.getLogger(CustomerWorkflow.class);
    private static final Pattern ORDER_NO = Pattern.compile("SF\\d{12,}", Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL = Pattern.compile(
            "(?:[A-Za-z]+\\s+)*[A-Za-z]+\\s*\\d+(?:\\s*(?:Pro\\s*Max|Pro\\+?|Ultra|Plus|Max|Air|Mini))?",
            Pattern.CASE_INSENSITIVE);
    private static final String SKU_CODE = "(?:[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2,}|S76-[A-Za-z0-9]+)";
    private static final Pattern SKU =
            Pattern.compile("(?<![A-Za-z0-9])" + SKU_CODE + "(?![A-Za-z0-9])", Pattern.CASE_INSENSITIVE);
    private static final Pattern SKU_DIFFERENCE = Pattern.compile(
            "(?:请问|(?:请|麻烦|帮我)(?:帮我)?(?:看一下|看看)?)?\\s*(" + SKU_CODE + ")\\s*(?:和|与|跟)\\s*(" + SKU_CODE + ")"
                    + "\\s*(?:这(?:两|2)(?:个|台|款)(?:型号|商品|产品)?)?(?:的(?:处理器|存储|内存|屏幕|价格|配置|规格|参数))?"
                    + "有(?:什么|哪些|何)(?:区别|差别|不同|差异)[。！？?!\\s]*",
            Pattern.CASE_INSENSITIVE);
    private final AiGateway ai;
    private final ProductService products;
    private final ProductReferenceResolver productReferences;
    private final ProductComparisonConversation comparison;
    private final OrderConversation orderConversation;
    private final ActionDecisionService actions;
    private final TicketService tickets;
    private final CustomerPreferences preferences;
    private final RagService rag;
    private final boolean comparisonSemanticFallbackEnabled;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final CompiledGraph<WorkflowGraphState> graph;

    public CustomerWorkflow(
            AiGateway ai,
            ProductService products,
            ProductReferenceResolver productReferences,
            OrderService orders,
            ActionDecisionService actions,
            TicketService tickets,
            CustomerPreferences preferences,
            RagService rag,
            ObjectMapper objectMapper,
            RedisProperties redisProperties,
            StringRedisTemplate redis,
            @Value("${serviceflow.product-resolution.comparison-semantic-fallback-enabled:true}")
                    boolean comparisonSemanticFallbackEnabled) {
        this.ai = ai;
        this.products = products;
        this.productReferences = productReferences;
        this.comparison = new ProductComparisonConversation(products, productReferences);
        this.orderConversation = new OrderConversation(ai, orders, actions, productReferences);
        this.actions = actions;
        this.tickets = tickets;
        this.preferences = preferences;
        this.rag = rag;
        this.comparisonSemanticFallbackEnabled =
                comparisonSemanticFallbackEnabled && productReferences.semanticEnabled();
        this.objectMapper = objectMapper;
        this.redis = redis;
        try {
            RedisSaver saver = RedisSaver.builder()
                    .host(redisProperties.getHost())
                    .port(redisProperties.getPort())
                    .database(redisProperties.getDatabase())
                    .ttl(30, TimeUnit.MINUTES)
                    // LangGraph registers raw List/Map deserializers; isolate them from business DTOs.
                    .stateSerializer(
                            new JacksonStateSerializer<WorkflowGraphState>(
                                    WorkflowGraphState::new, objectMapper.copy()) {})
                    .build();
            this.graph = new StateGraph<>(WorkflowGraphState.SCHEMA, WorkflowGraphState::new)
                    // 所有请求先经过 router：识别意图并把结果写入图状态的 intent 字段。
                    .addNode("router", node_async(this::route))
                    .addNode("product", node_async((s, config) -> branch(s, config, this::product)))
                    .addNode("knowledge", node_async((s, config) -> branch(s, config, this::knowledge)))
                    .addNode("order", node_async((s, config) -> branch(s, config, this::order)))
                    .addNode("complaint", node_async((s, config) -> branch(s, config, this::complaint)))
                    .addNode(
                            "chat",
                            node_async(s ->
                                    result(new Result("您好，我可以帮助您了解商品、比较型号、查询订单或处理售后问题。", List.of()), List.of(), false)))
                    .addEdge(START, "router")
                    .addConditionalEdges(
                            "router",
                            edge_async(WorkflowGraphState::intent),
                            Map.of(
                                    Intent.PRODUCT_QUERY.name(), "product",
                                    Intent.KNOWLEDGE_QUERY.name(), "knowledge",
                                    Intent.ORDER_QUERY.name(), "order",
                                    Intent.COMPLAINT.name(), "complaint",
                                    Intent.CHAT.name(), "chat"))
                    .addEdge("product", END)
                    .addEdge("knowledge", END)
                    .addEdge("order", END)
                    .addEdge("complaint", END)
                    .addEdge("chat", END)
                    .compile(CompileConfig.builder()
                            .checkpointSaver(saver)
                            .graphId(GRAPH_ID)
                            .build());
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot compile customer workflow", exception);
        }
    }

    public Result execute(ServiceFlowState state, BiConsumer<String, Object> events) {
        try {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("sessionId", state.sessionId());
            input.put("subject", state.principal().subject());
            input.put("role", state.principal().role());
            input.put(
                    "customerId",
                    state.principal().customerId() == null
                            ? 0L
                            : state.principal().customerId());
            input.put("query", state.query());
            input.put("pageProductId", state.pageProductId() == null ? 0L : state.pageProductId());
            input.put("selectedProductId", state.selectedProductId() == null ? 0L : state.selectedProductId());
            // 商品片段属于本轮输入，进入工作流时清空上一轮检查点里的摘录。
            input.put("productRouting", "");
            input.put(
                    "comparisonSelection",
                    state.comparisonSelection() == null ? "" : writeJson(state.comparisonSelection()));
            input.put("clientRequestId", state.clientRequestId() == null ? "" : state.clientRequestId());
            input.put("activeOrderNo", state.activeOrderNo() == null ? "" : state.activeOrderNo());
            input.put(
                    "orderSelectionQuery",
                    state.orderSelection() == null ? "" : state.orderSelection().queryId());
            input.put(
                    "orderSelectionNo",
                    state.orderSelection() == null ? "" : state.orderSelection().orderNo());
            WorkflowGraphState finalState;
            try {
                finalState = graph.invoke(
                                input,
                                RunnableConfig.builder()
                                        .threadId(state.sessionId())
                                        // 从会话事件读取的状态只供本轮使用，避免再写入图检查点。
                                        .putMetadata(CONVERSATION_CONTEXT, state.conversation())
                                        .putMetadata(PROMPT_MEMORY, (Supplier<String>) state::promptContext)
                                        .build())
                        .orElseThrow();
            } finally {
                expireCheckpointThread(state.sessionId());
            }
            // 工作流结束后，将图状态中的意图复制回业务状态，供后续回答生成、审计和持久化使用。
            Intent intent = Intent.valueOf(finalState.intent());
            state.intent(intent);
            state.productIds().addAll(finalState.productIds());
            state.clearProductContext(finalState.clearProductContext());
            events.accept(
                    "meta",
                    Map.of(
                            "intent",
                            intent.name(),
                            "degraded",
                            finalState.degraded(),
                            "citations",
                            finalState.citations(),
                            "productIds",
                            state.productIds()));
            List<String> names = finalState.eventNames();
            List<String> payloads = finalState.eventPayloads();
            for (int i = 0; i < Math.min(names.size(), payloads.size()); i++) {
                events.accept(names.get(i), objectMapper.readValue(payloads.get(i), Object.class));
            }
            return new Result(
                    finalState.answer(), finalState.citations(), finalState.degraded(), finalState.groundingContext());
        } catch (Exception exception) {
            throw new IllegalStateException("Customer workflow failed", exception);
        }
    }

    private void expireCheckpointThread(String sessionId) {
        try {
            String activeKey = "langgraph4j:thread:name:" + sessionId + ":active";
            String threadId = redis.opsForValue().get(activeKey);
            redis.expire(activeKey, CHECKPOINT_TTL);
            if (threadId != null && !threadId.isBlank()) {
                redis.expire("langgraph4j:thread:" + threadId, CHECKPOINT_TTL);
                redis.expire("langgraph4j:thread:" + threadId + ":checkpoints", CHECKPOINT_TTL);
            }
        } catch (RuntimeException exception) {
            log.warn("Could not refresh checkpoint TTL for session {}", sessionId, exception);
        }
    }

    private Map<String, Object> branch(WorkflowGraphState graphState, RunnableConfig config, Branch branch) {
        List<Event> events = new ArrayList<>();
        ServiceFlowState runtime = graphState.runtime(objectMapper, config);
        Result result = branch.apply(runtime, (name, value) -> events.add(new Event(name, writeJson(value))));
        return result(result, events, runtime.clearProductContext());
    }

    private Map<String, Object> route(WorkflowGraphState state, RunnableConfig config) {
        ServiceFlowState runtime = state.runtime(objectMapper, config);
        Intent intent = routeIntent(state, runtime);
        return Map.of(
                "intent",
                intent.name(),
                "productRouting",
                runtime.productRouting() == null ? "" : writeJson(runtime.productRouting()));
    }

    /**
     * 先由 AI 判断用户问题的基础意图，再结合当前商品页面和型号信息进行项目规则修正。
     */
    private Intent routeIntent(WorkflowGraphState state, ServiceFlowState runtime) {
        if (runtime.comparisonSelection() != null) return Intent.PRODUCT_QUERY;
        if (runtime.orderSelection() != null || OrderConversation.isSelection(state.query())) return Intent.ORDER_QUERY;
        boolean pendingOrders =
                !runtime.principal().guest() && runtime.conversation().orders() != null;
        boolean currentOrder = runtime.activeOrderNo() != null
                || (!runtime.principal().guest()
                        && (runtime.conversation().orderNo() != null
                                || !runtime.conversation().orderNos().isEmpty()));
        if (OrderConversation.isExactLookup(state.query())
                || OrderCancellationIntent.directOrderRequest(state.query())
                || OrderConversation.isLastRefundLookup(state.query())
                || (!pendingOrders && currentOrder && OrderConversation.isCurrentLookup(state.query())))
            return Intent.ORDER_QUERY;
        if (runtime.selectedProductId() != null) return Intent.PRODUCT_QUERY;
        if (SKU.matcher(state.query().strip()).matches()) return Intent.PRODUCT_QUERY;
        var difference = skuDifferenceTargets(state.query());
        if (!difference.isEmpty()) {
            runtime.productRouting(new ProductRouting(Intent.PRODUCT_QUERY, true, difference));
            return Intent.PRODUCT_QUERY;
        }
        StringBuilder classificationContext = new StringBuilder();
        try {
            var contextProduct = productReferences.find(runtime.pageProductId());
            if (contextProduct != null)
                classificationContext
                        .append("当前商品：")
                        .append(contextProduct.name())
                        .append("。\n");
        } catch (org.springframework.dao.DataAccessException unavailable) {
            log.debug("Product context unavailable for intent routing");
        }
        if (pendingOrders) classificationContext.append("当前有本人订单候选，可按位置查询。\n");
        else if (currentOrder) classificationContext.append("当前会话关联本人订单详情。\n");
        var comparison = runtime.conversation().comparison();
        if (comparison != null) {
            classificationContext.append("当前商品清单（按位置）：\n");
            for (int index = 0; index < comparison.targets().size(); index++) {
                var item = comparison.targets().get(index);
                classificationContext
                        .append(index + 1)
                        .append(". ")
                        .append(
                                item.confirmed() == null
                                        ? (item.skipped() ? "已跳过" : "待确认 " + item.label())
                                        : item.confirmed().name() + "（"
                                                + item.confirmed().sku() + "）")
                        .append('\n');
            }
        }
        var planned = classifyIntent(
                        ai,
                        state.query(),
                        classificationContext.append(runtime.promptContext()).toString())
                .or(() -> PreferenceLanguage.fallback(state.query()));
        if (planned.isPresent()) {
            runtime.productRouting(planned.get());
            return planned.get().intent();
        }
        // 只有模型未给出有效计划时，才使用明确编号、商品页和原有规则降级。
        Intent classified = Intent.fromKeywords(state.query());
        if (OrderSearchRules.searchesPreviousMonth(state.query())) return Intent.ORDER_QUERY;
        if (state.query().contains("退货")
                && currentOrder
                && !state.query().contains("政策")
                && !state.query().contains("投诉")) return Intent.ORDER_QUERY;
        if (state.query().contains("工单")
                && (currentOrder || state.query().contains("退款"))
                && !state.query().contains("投诉")) return Intent.ORDER_QUERY;
        if (classified != Intent.COMPLAINT && ORDER_NO.matcher(state.query()).find()) {
            return Intent.ORDER_QUERY;
        }
        Intent pageAware = prioritizePageProduct(classified, state.pageProductId(), state.query());
        if (pageAware != classified) {
            return pageAware;
        }
        if (classified == Intent.CHAT
                && (state.pageProductId() > 0
                        || !modelMentions(state.query()).isEmpty()
                        || !skuMentions(state.query()).isEmpty()
                        || ProductReferenceResolver.hasHanModel(state.query())
                        || (comparisonSemanticFallbackEnabled
                                && ProductReferenceRules.completeExplicitList(
                                        state.query(),
                                        ProductReferenceRules.expectedCount(state.query()),
                                        ProductReferenceRules.comparisonTargets(state.query())))
                        || !products.resolve(state.query()).isEmpty())) {
            return Intent.PRODUCT_QUERY;
        }
        return classified;
    }

    static Optional<ProductRouting> classifyIntent(AiGateway ai, String query, String context) {
        try {
            return ai.classifyProductReference(query, context);
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            log.debug(
                    "Intent classification unavailable ({})", failure.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    static Intent prioritizePageProduct(Intent classified, long pageProductId, String query) {
        if (pageProductId <= 0 || classified == Intent.ORDER_QUERY || classified == Intent.COMPLAINT) {
            return classified;
        }
        if (query == null || query.isBlank()) {
            return classified;
        }
        if (query.contains("政策")) return Intent.KNOWLEDGE_QUERY;
        return PAGE_PRODUCT_REFERENCE.matcher(query).find()
                        || !modelMentions(query).isEmpty()
                ? Intent.PRODUCT_QUERY
                : classified;
    }

    static List<String> modelMentions(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> mentions = new ArrayList<>();
        Matcher matcher = MODEL.matcher(
                SKU.matcher(ORDER_NO.matcher(query).replaceAll("")).replaceAll(""));
        while (matcher.find()) {
            mentions.add(matcher.group().trim());
        }
        return mentions;
    }

    static List<String> skuMentions(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> mentions = new ArrayList<>();
        Matcher matcher = SKU.matcher(query);
        while (matcher.find()) {
            mentions.add(matcher.group().trim());
        }
        return mentions;
    }

    static List<ProductTarget> skuDifferenceTargets(String query) {
        Matcher pair = SKU_DIFFERENCE.matcher(query.strip());
        if (!pair.matches() || pair.group(1).equalsIgnoreCase(pair.group(2))) return List.of();
        return List.of(
                new ProductTarget(ProductReference.NEW, pair.group(1)),
                new ProductTarget(ProductReference.NEW, pair.group(2)));
    }

    private Map<String, Object> result(Result result, List<Event> events, boolean clearProductContext) {
        return Map.of(
                "answer", result.answer(),
                "citations", result.citations(),
                "degraded", result.degraded(),
                "groundingContext", result.groundingContext() == null ? "" : result.groundingContext(),
                "productIds", result.productIds(),
                "clearProductContext", clearProductContext,
                "eventNames", events.stream().map(Event::name).toList(),
                "eventPayloads", events.stream().map(Event::payload).toList());
    }

    private Result product(ServiceFlowState state, BiConsumer<String, Object> events) {
        // 点卡直接续接已提交的目标位置，不重新解析原问题。
        if (state.comparisonSelection() != null) return comparison.continueComparison(state, events);
        ProductRouting routing = state.productRouting();
        List<ProductTarget> targets = routing == null ? List.of() : routing.targets();
        if (routing != null) {
            switch (routing.operation()) {
                case PREFERENCE -> {
                    return rememberPreferences(state, routing.preferences(), events);
                }
                case RECOMMEND -> {
                    return recommend(state, routing.recommendation(), events);
                }
                case APPEND, REPLACE -> {
                    return comparison.amend(state, routing, events);
                }
                case COMPARE -> {
                    int expected = ProductReferenceRules.expectedCount(state.query());
                    return comparison.start(state, targets, expected, true, events);
                }
                case QUERY -> {
                    if (targets.size() > 1) return comparison.listProducts(state, targets, events);
                }
            }
        }
        if (routing == null && state.selectedProductId() == null && requestsProductComparison(state.query())) {
            List<ProductTarget> rules = ProductReferenceRules.comparisonTargets(state.query());
            int expected = ProductReferenceRules.expectedCount(state.query());
            if (ProductReferenceRules.comparesProducts(state.query(), rules, expected)) {
                return comparison.start(
                        state,
                        rules,
                        expected,
                        comparisonSemanticFallbackEnabled
                                && ProductReferenceRules.completeExplicitList(state.query(), expected, rules),
                        events);
            }
        }
        // 先确定商品范围。需要澄清时直接返回，等用户选择后再查说明书。
        ProductTarget target = targets.size() == 1 ? targets.getFirst() : null;
        Long selectedProduct = state.selectedProductId();
        if (target != null && target.reference() == ProductReference.COLLECTION_ITEM) {
            var source = state.conversation().comparison();
            var confirmed = source == null ? null : source.confirmedAt(target.position());
            if (confirmed == null) return new Result("请确认你指的是清单中的哪一款商品。", List.of());
            selectedProduct = confirmed.id();
        }
        var resolution = productReferences.resolve(
                state.query(),
                state.pageProductId(),
                selectedProduct,
                target == null ? ProductReference.UNCLEAR : target.reference(),
                target == null ? null : target.mention());
        state.clearProductContext(resolution.clearCurrent());
        if (!resolution.resolved()) {
            events.accept("product_selection_required", resolution.products());
            String reply = "请确认你指的是哪一款商品。";
            if (resolution.products().isEmpty()) {
                reply = resolution.degraded() ? "暂时无法确认对应商品，请提供 SKU 或完整型号。" : "没有找到对应商品，请提供 SKU、型号或从商品页发起咨询。";
            }
            return new Result(reply, List.of(), resolution.degraded(), null);
        }
        List<Long> ids = resolution.products().stream()
                .map(ProductModels.ProductView::id)
                .toList();
        state.productIds().addAll(ids);
        if (resolution.comparison()) {
            if (ids.size() < 2) {
                return new Result("请明确选择至少两个同类别商品后再比较。", List.of(), ids.stream().toList());
            }
            if (ids.size() > ProductModels.MAX_CHAT_COMPARISON) {
                return new Result(
                        "一次最多比较 10 个商品，请缩小比较范围。", List.of(), ids.stream().toList());
            }
            events.accept("product_comparison", products.compareForChat(ids));
            return new Result(
                    "已按结构化规格列出差异。表格仅展示事实，不包含推荐排序。", List.of(), ids.stream().toList());
        }
        ProductModels.ProductView product = resolution.products().getFirst();
        // 只检索当前商品的有效说明书分块，避免其他型号的文档混入回答依据。
        RagService.SearchResult docs = rag.search(state.query(), "PRODUCT_MANUAL", List.of(product.id()));
        events.accept("rag_evidence", evidenceTrace(docs));
        if (docs.diagnosticId() != null) events.accept("rag_diagnostic", Map.of("traceId", docs.diagnosticId()));
        // 数据库中的价格、型号和规格属于结构化事实，回答时优先级高于说明书文本。
        Map<String, Object> customerFacts = customerFacts(product);
        // 云端大模型不可用或不支持可信生成时，使用这段确定性的后端答案。
        String fallback = product.name() + "（" + product.model() + "），"
                + (product.listPrice() == null ? "暂无报价" : "标价 ¥" + product.listPrice())
                + "，状态 " + product.saleStatus() + "，规格：" + customerFacts.get("规格") + "。"
                + (docs.evidence().isEmpty()
                        ? "当前知识库没有该商品的说明文档，无法确认使用、适配或保修细节。"
                        : "\n说明文档摘要："
                                + docs.evidence().stream()
                                        .map(RagService.Evidence::content)
                                        .reduce((a, b) -> a + "\n" + b)
                                        .orElse(""));
        return new Result(
                fallback,
                docs.evidence().stream()
                        .map(RagService.Evidence::source)
                        .distinct()
                        .toList(),
                docs.degraded(),
                // groundingContext 是交给大模型的可信依据，不是预先生成的最终答案。
                writeJson(com.serviceflow.ai.GroundedAnswerComposer.context(customerFacts, docs.evidence())),
                ids.stream().toList());
    }

    private Result rememberPreferences(
            ServiceFlowState state, List<PreferenceModels.Edit> requested, BiConsumer<String, Object> events) {
        if (!"CUSTOMER".equals(state.principal().role())) {
            return new Result("登录客户账号后，可以在不同会话中使用你的商品偏好。", List.of());
        }
        if (requested.isEmpty()) return new Result("请告诉我需要记住的品牌、品类或屏幕偏好。", List.of());
        try {
            var edits = requested.stream().map(preferences::normalize).toList();
            events.accept(ChatModels.PREFERENCE_EDITS, edits);
            boolean delete = edits.getFirst().value() == null;
            String items = edits.stream()
                    .map(edit -> {
                        String label =
                                switch (edit.kind()) {
                                    case BRAND -> "品牌";
                                    case CATEGORY -> "品类";
                                    case SCREEN -> "屏幕";
                                };
                        if (edit.value() == null) return label;
                        String value = edit.kind() == PreferenceModels.Kind.SCREEN
                                ? ("SMALL".equals(edit.value()) ? "小屏" : "大屏")
                                : edit.value();
                        return label + " " + value;
                    })
                    .collect(java.util.stream.Collectors.joining("、"));
            return new Result((delete ? "已删除偏好 " : "已记住偏好 ") + items + "。", List.of());
        } catch (org.springframework.web.server.ResponseStatusException invalid) {
            return new Result("该偏好值不在可选范围内。你可以在「偏好记忆」中选择目录里的品牌、品类或屏幕偏好。", List.of());
        }
    }

    private Result recommend(
            ServiceFlowState state, PreferenceModels.Recommendation criteria, BiConsumer<String, Object> events) {
        var result = preferences.recommend(state.principal(), criteria);
        if (result.isEmpty()) return new Result("当前目录中没有符合本轮要求的在售商品。", List.of());
        events.accept("products", result);
        return new Result(
                "按本轮要求给你列出这些商品。",
                List.of(),
                result.stream().map(ProductModels.ProductView::id).toList());
    }

    static boolean isProductComparison(String query, List<ProductModels.ProductView> candidates) {
        // Multiple capacity SKUs inferred from one model name do not imply a cross-product comparison.
        // A question about a device's inner/outer screen or left/right earbud still needs its manual.
        return requestsProductComparison(query)
                && (candidates.stream()
                                        .map(ProductModels.ProductView::model)
                                        .distinct()
                                        .count()
                                > 1
                        || skuMentions(query).stream()
                                        .map(s -> s.toUpperCase(Locale.ROOT))
                                        .distinct()
                                        .count()
                                > 1);
    }

    static boolean requestsProductComparison(String query) {
        return query.contains("对比") || query.contains("区别") || query.contains("比较");
    }

    static List<Map<String, String>> evidenceTrace(RagService.SearchResult result) {
        // Trace immutable chunk identifiers without exposing the retrieved document body in SSE metadata.
        return result.evidence().stream()
                .map(item -> Map.of("chunkId", item.chunkId(), "source", item.source()))
                .toList();
    }

    static Map<String, Object> customerFacts(ProductModels.ProductView product) {
        Map<String, Object> specs = new LinkedHashMap<>(product.specs());
        // Keep provenance in the catalog, without turning import/audit metadata into customer answers.
        specs.keySet()
                .removeIf(
                        key -> key.startsWith("source_") || key.equals("price_note") || key.equals("sale_status_note"));
        return Map.of(
                "名称",
                product.name(),
                "型号",
                product.model(),
                "SKU",
                product.sku(),
                "品牌",
                product.brand(),
                "类别",
                product.category(),
                "报价",
                product.listPrice() == null ? "暂无报价" : "¥" + product.listPrice().toPlainString(),
                "店铺销售状态",
                product.saleStatus(),
                "规格",
                specs);
    }

    private Result knowledge(ServiceFlowState state, BiConsumer<String, Object> events) {
        if (state.query().contains("上传")
                && (state.query().contains("知识") || state.query().contains("文档"))
                && !"ADMIN".equals(state.principal().role())) {
            return new Result("知识库上传与版本管理仅允许管理员操作，请联系管理员处理。", List.of());
        }
        RagService.SearchResult result = rag.search(state.query(), "POLICY", List.of());
        events.accept("rag_evidence", evidenceTrace(result));
        if (result.diagnosticId() != null) events.accept("rag_diagnostic", Map.of("traceId", result.diagnosticId()));
        if (!result.sufficient()) {
            if (state.principal().guest()) {
                return new Result("暂未找到可靠政策依据；如需人工协助，请先登录客户账号。", List.of());
            }
            String actionId = actions.prepare(
                    new ChatActionModels.Pending(
                            "CREATE_TICKET",
                            state.principal().subject(),
                            state.principal().requireCustomerId(),
                            state.sessionId(),
                            null,
                            state.query()),
                    state.clientRequestId());
            events.accept(
                    "action_required",
                    Map.of(
                            "actionId", actionId,
                            "actionType", "CREATE_TICKET",
                            "message", "未找到充分依据，是否转人工？"));
            return new Result("暂未找到充分依据，您可以确认转人工处理。", List.of(), result.degraded());
        }
        return new Result(
                result.evidence().stream()
                        .map(RagService.Evidence::content)
                        .reduce((a, b) -> a + "\n" + b)
                        .orElse(""),
                result.evidence().stream()
                        .map(RagService.Evidence::source)
                        .distinct()
                        .toList(),
                result.degraded());
    }

    private Result order(ServiceFlowState state, BiConsumer<String, Object> events) {
        return orderConversation.respond(state, events);
    }

    private Result complaint(ServiceFlowState state, BiConsumer<String, Object> events) {
        if (state.principal().guest()) {
            return new Result("创建人工工单前请先登录客户账号。", List.of());
        }
        String requestId = state.clientRequestId() == null ? UUID.randomUUID().toString() : state.clientRequestId();
        TicketModels.TicketView ticket = tickets.createFromAction(
                requestId, state.principal().requireCustomerId(), state.sessionId(), "客户投诉", state.query());
        events.accept("ticket", ticket);
        return new Result("已创建人工工单 " + ticket.publicId() + "，客服将继续处理。", List.of());
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot serialize graph event", exception);
        }
    }

    public record Result(
            String answer, List<String> citations, boolean degraded, String groundingContext, List<Long> productIds) {
        public Result(String answer, List<String> citations) {
            this(answer, citations, false, null, List.of());
        }

        public Result(String answer, List<String> citations, boolean degraded) {
            this(answer, citations, degraded, null, List.of());
        }

        public Result(String answer, List<String> citations, List<Long> productIds) {
            this(answer, citations, false, null, productIds);
        }

        public Result(String answer, List<String> citations, boolean degraded, String groundingContext) {
            this(answer, citations, degraded, groundingContext, List.of());
        }
    }

    private record Event(String name, String payload) {}

    @FunctionalInterface
    private interface Branch {
        Result apply(ServiceFlowState state, BiConsumer<String, Object> events);
    }

    static final class WorkflowGraphState extends AgentState {
        static final Map<String, Channel<?>> SCHEMA = Map.ofEntries(
                Map.entry("sessionId", Channels.base(() -> "")),
                Map.entry("subject", Channels.base(() -> "")),
                Map.entry("role", Channels.base(() -> "GUEST")),
                Map.entry("customerId", Channels.base(() -> 0L)),
                Map.entry("query", Channels.base(() -> "")),
                Map.entry("pageProductId", Channels.base(() -> 0L)),
                Map.entry("selectedProductId", Channels.base(() -> 0L)),
                Map.entry("productRouting", Channels.base(() -> "")),
                Map.entry("comparisonSelection", Channels.base(() -> "")),
                Map.entry("clearProductContext", Channels.base(() -> false)),
                Map.entry("clientRequestId", Channels.base(() -> "")),
                Map.entry("activeOrderNo", Channels.base(() -> "")),
                Map.entry("orderSelectionQuery", Channels.base(() -> "")),
                Map.entry("orderSelectionNo", Channels.base(() -> "")),
                Map.entry("intent", Channels.base(() -> Intent.CHAT.name())),
                Map.entry("answer", Channels.base(() -> "")),
                Map.entry("citations", Channels.base(ArrayList::new)),
                Map.entry("productIds", Channels.base(ArrayList::new)),
                Map.entry("degraded", Channels.base(() -> false)),
                Map.entry("groundingContext", Channels.base(() -> "")),
                Map.entry("eventNames", Channels.base(ArrayList::new)),
                Map.entry("eventPayloads", Channels.base(ArrayList::new)));

        WorkflowGraphState(Map<String, Object> initData) {
            super(initData);
        }

        String query() {
            return value("query", "");
        }

        long pageProductId() {
            return value("pageProductId")
                    .map(Number.class::cast)
                    .map(Number::longValue)
                    .orElse(0L);
        }

        String intent() {
            return value("intent", Intent.CHAT.name());
        }

        String answer() {
            return value("answer", "");
        }

        boolean degraded() {
            return value("degraded", false);
        }

        boolean clearProductContext() {
            return value("clearProductContext", false);
        }

        String groundingContext() {
            return value("groundingContext", "");
        }

        @SuppressWarnings("unchecked")
        List<String> citations() {
            return value("citations").map(v -> (List<String>) v).orElse(List.of());
        }

        List<Long> productIds() {
            return value("productIds")
                    .map(value -> ((List<?>) value)
                            .stream()
                                    .map(Number.class::cast)
                                    .map(Number::longValue)
                                    .toList())
                    .orElse(List.of());
        }

        @SuppressWarnings("unchecked")
        List<String> eventNames() {
            return value("eventNames").map(v -> (List<String>) v).orElse(List.of());
        }

        @SuppressWarnings("unchecked")
        List<String> eventPayloads() {
            return value("eventPayloads").map(v -> (List<String>) v).orElse(List.of());
        }

        ServiceFlowState runtime(ObjectMapper mapper, RunnableConfig config) {
            Number customerId = value("customerId").map(Number.class::cast).orElse(0L);
            Number productId = value("pageProductId").map(Number.class::cast).orElse(0L);
            String requestId = value("clientRequestId", "");
            CurrentPrincipal principal = new CurrentPrincipal(
                    value("subject", ""),
                    value("role", "GUEST"),
                    customerId.longValue() <= 0 ? null : customerId.longValue());
            ServiceFlowState runtime = new ServiceFlowState(
                    value("sessionId", ""),
                    principal,
                    query(),
                    productId.longValue() <= 0 ? null : productId.longValue(),
                    requestId.isBlank() ? null : requestId);
            String orderNo = value("activeOrderNo", "");
            runtime.activeOrderNo(orderNo.isBlank() ? null : orderNo);
            runtime.conversation((ChatModels.ConversationContext)
                    config.metadata(CONVERSATION_CONTEXT).orElse(ChatModels.ConversationContext.EMPTY));
            if (config.metadata(PROMPT_MEMORY).orElse(null) instanceof Supplier<?> loader) {
                runtime.memoryLoader(() -> (String) loader.get());
            }
            Number selectedId =
                    value("selectedProductId").map(Number.class::cast).orElse(0L);
            runtime.selectedProductId(selectedId.longValue() > 0 ? selectedId.longValue() : null);
            runtime.productRouting(readInput(mapper, value("productRouting", ""), ProductRouting.class));
            runtime.comparisonSelection(
                    readInput(mapper, value("comparisonSelection", ""), ChatModels.ComparisonSelection.class));
            String selection = value("orderSelectionQuery", "");
            if (!selection.isBlank())
                runtime.orderSelection(
                        new com.serviceflow.model.ChatModels.OrderSelection(selection, value("orderSelectionNo", "")));
            return runtime;
        }

        private static <T> T readInput(ObjectMapper mapper, String value, Class<T> type) {
            if (value.isBlank()) return null;
            try {
                return mapper.readValue(value, type);
            } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
                throw new IllegalStateException("Cannot read workflow state", error);
            }
        }
    }
}
