package com.serviceflow.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.agent.CustomerWorkflow;
import com.serviceflow.agent.Intent;
import com.serviceflow.agent.ProductReferenceResolver;
import com.serviceflow.agent.ServiceFlowState;
import com.serviceflow.ai.AiGateway;
import com.serviceflow.infrastructure.redis.ChatMemory;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.ProductModels;
import com.serviceflow.rag.RagService;
import com.serviceflow.rag.RerankerClient;
import com.serviceflow.security.CurrentPrincipal;
import com.serviceflow.service.AiAuditService;
import com.serviceflow.service.ChatSessionService;
import com.serviceflow.service.ProductService;
import com.serviceflow.service.impl.support.ChatEventCodec;
import com.serviceflow.service.impl.support.ChatRequestStore;
import com.serviceflow.service.impl.support.ConversationMemory;
import com.serviceflow.web.sse.SseEventWriter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Real context resolution, product branch and grounded composition; deterministic models/storage only. */
class ProductContextFlowTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductService products = mock(ProductService.class);
    private final RagService rag = mock(RagService.class);
    private final ChatMemory memory = mock(ChatMemory.class);
    private final CustomerWorkflow workflow = mock(CustomerWorkflow.class, CALLS_REAL_METHODS);
    private final AiGateway ai = mock(AiGateway.class);
    private final SseEventWriter events = mock(SseEventWriter.class);
    private final ChatRequestStore requests = mock(ChatRequestStore.class);
    private final AtomicReference<Long> remembered = new AtomicReference<>();
    private final AtomicReference<CustomerWorkflow.Result> result = new AtomicReference<>();
    private final AtomicReference<String> selectionPrompt = new AtomicReference<>();
    private ChatServiceImpl service;

    @BeforeEach
    void setup() {
        var sessions = mock(ChatSessionService.class);
        ReflectionTestUtils.setField(workflow, "products", products);
        ReflectionTestUtils.setField(
                workflow,
                "productReferences",
                new ProductReferenceResolver(products, mock(RerankerClient.class), false, "demo", 0));
        ReflectionTestUtils.setField(workflow, "rag", rag);
        ReflectionTestUtils.setField(workflow, "objectMapper", mapper);
        var apple = product(29, "APPLE-IP16-US-128", "iPhone 16");
        var samsung = product(30, "SAMSUNG-S24-US-128", "Galaxy S24");
        when(products.get(29)).thenReturn(apple);
        when(products.get(30)).thenReturn(samsung);
        when(products.resolve(anyString())).thenReturn(List.of());
        when(products.resolve("APPLE-IP16-US-128")).thenReturn(List.of(apple));
        when(products.resolve("SAMSUNG-S24-US-128")).thenReturn(List.of(samsung));
        when(products.search(null, null, 0, 50))
                .thenReturn(new ProductModels.ProductPage(List.of(apple, samsung), 0, 50, 2));
        when(requests.eventContext(1L))
                .thenAnswer(call -> remembered.get() == null ? null : "{\"product_state\":\"previous\"}");
        when(requests.completedMetadata(1L, "previous")).thenAnswer(call -> new ChatEventCodec(mapper)
                .write(Map.of(
                        "contextExpiresAt",
                                java.time.Instant.now().minusSeconds(86_400).toEpochMilli(),
                        "events",
                                List.of(Map.of(
                                        "name",
                                        ChatModels.PRODUCT_STATE,
                                        "state",
                                        ChatModels.PRODUCT_STATE,
                                        "data",
                                        remembered.get())))));
        doAnswer(call -> {
                    for (var event :
                            mapper.readTree((String) call.getArgument(6)).path("events")) {
                        if (ChatModels.PRODUCT_STATE.equals(event.path("state").asText())) {
                            var data = event.path("data");
                            remembered.set(data.isIntegralNumber() ? data.longValue() : null);
                        }
                    }
                    return null;
                })
                .when(requests)
                .complete(
                        eq(1L),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        anyList());
        when(sessions.requireCustomerSession(any(), anyString())).thenReturn(1L);
        when(requests.begin(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ChatRequestStore.BeginResult("execution-1", true, null));
        when(rag.search(anyString(), eq("PRODUCT_MANUAL"), anyList())).thenAnswer(call -> {
            long id = ((List<Long>) call.getArgument(2)).getFirst();
            return new RagService.SearchResult(
                    List.of(new RagService.Evidence(
                            "chunk-" + id,
                            "current manual",
                            "manual-" + id + ".md",
                            id == 29 ? "标准矩形6.12英寸，实际可视区域较小。" : "实际可视区域因圆角和摄像头开孔而较小。",
                            1)),
                    true,
                    false);
        });
        doAnswer(call -> {
                    ServiceFlowState state = call.getArgument(0);
                    state.intent(Intent.PRODUCT_QUERY);
                    CustomerWorkflow.Result current =
                            ReflectionTestUtils.invokeMethod(workflow, "product", state, call.getArgument(1));
                    result.set(current);
                    return current;
                })
                .when(workflow)
                .execute(any(), any());
        when(ai.supportsGroundedGeneration()).thenReturn(true);
        doAnswer(call -> {
                    selectionPrompt.set(call.getArgument(1));
                    var facts = mapper.readTree(result.get().groundingContext()).path("facts");
                    int id = facts.size() - 1;
                    java.util.function.Consumer<String> consumer = call.getArgument(2);
                    consumer.accept("{\"factIds\":[" + id + "],\"insufficient\":false}");
                    return null;
                })
                .when(ai)
                .streamAnswer(anyString(), anyString(), any());
        service = new ChatServiceImpl(
                memory,
                sessions,
                requests,
                new ConversationMemory(memory, requests, ai, mapper),
                workflow,
                ai,
                mapper,
                mock(AiAuditService.class),
                events);
    }

    @Test
    void explicitSkuOverridesOldPageAndNextDayPronounUsesPersistedProduct() {
        String query = "改问 SAMSUNG-S24-US-128，圆角也都算可视区吗？";
        send(query, 29L);
        verify(rag).search(query, "PRODUCT_MANUAL", List.of(30L));
        assertThat(remembered.get()).isEqualTo(30L);
        assertThat(result.get().groundingContext())
                .contains("SAMSUNG-S24-US-128", "manual-30.md")
                .doesNotContain("manual-29.md");
        assertThat(selectionPrompt.get()).contains("当前用户问题：\n" + query);
        send("它的圆角限制还适用吗？", null);
        verify(rag).search("它的圆角限制还适用吗？", "PRODUCT_MANUAL", List.of(30L));
    }

    @Test
    void unknownExplicitSkuMustNotFallBackToPageManual() {
        remembered.set(29L);
        send("改问 UNKNOWN-PHONE-999 的可视面积。", 29L);
        verifyNoInteractions(rag);
        assertThat(result.get().groundingContext()).isNull();
        assertThat(result.get().answer()).contains("没有找到");
        assertThat(remembered.get()).isNull();
        send("它的屏幕呢？", null);
        verifyNoInteractions(rag);
    }

    @Test
    void pronounWithoutExplicitSwitchStillUsesSuppliedPage() {
        send("它的圆角算可视区吗？", 29L);
        verify(rag).search("它的圆角算可视区吗？", "PRODUCT_MANUAL", List.of(29L));
    }

    @Test
    void typoUpdatesTheProductThatNextTurnSearches() {
        send("GalxyS24 的屏幕呢？", 29L);
        verify(rag).search("GalxyS24 的屏幕呢？", "PRODUCT_MANUAL", List.of(30L));
        assertThat(remembered.get()).isEqualTo(30L);
        send("这款屏幕的圆角呢？", null);
        verify(rag).search("这款屏幕的圆角呢？", "PRODUCT_MANUAL", List.of(30L));
    }

    @Test
    void missingVariantClearsOldProductAndSelectedIdAnswersOriginalQuestion() {
        remembered.set(29L);
        String query = "苹果16promax 的屏幕是什么规格？";
        send(query, null);
        assertThat(remembered.get()).isNull();
        verifyNoInteractions(rag);
        send("这款的屏幕呢？", null);
        verifyNoInteractions(rag);

        service.stream(
                new CurrentPrincipal("owner", "CUSTOMER", 1L),
                "session",
                new ChatModels.MessageRequest(query, UUID.randomUUID().toString(), null, null, 30L),
                new SseEmitter());
        verify(rag).search(query, "PRODUCT_MANUAL", List.of(30L));
        assertThat(remembered.get()).isEqualTo(30L);
    }

    @Test
    void duplicateRequestReplaysCandidatesWithoutRunningTheWorkflow() throws Exception {
        var completed = new ChatModels.Message(
                "reply",
                "ASSISTANT",
                "请选择规格。",
                "PRODUCT_QUERY",
                "{\"productCandidates\":[{\"id\":30}]}",
                java.time.Instant.now());
        when(requests.begin(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ChatRequestStore.BeginResult(null, false, completed));
        var emitter = new SseEmitter();
        service.stream(
                new CurrentPrincipal("owner", "CUSTOMER", 1L),
                "session",
                new ChatModels.MessageRequest(
                        "Galaxy S24 的屏幕呢？", UUID.randomUUID().toString(), null),
                emitter);
        verify(events).send(emitter, "product_selection_required", mapper.readTree("[{\"id\":30}]"));
        verify(workflow, never()).execute(any(), any());
        verifyNoInteractions(rag);
    }

    @Test
    void lostDoneReplaysTheSameModelAnswerAndMessageId() {
        var saved = new AtomicReference<ChatModels.Message>();
        var principal = new CurrentPrincipal("owner", "CUSTOMER", 1L);
        var request = new ChatModels.MessageRequest("你好", UUID.randomUUID().toString(), null);
        doAnswer(call -> {
                    ServiceFlowState state = call.getArgument(0);
                    state.intent(Intent.CHAT);
                    return new CustomerWorkflow.Result("unused", List.of());
                })
                .when(workflow)
                .execute(any(), any());
        doAnswer(call -> {
                    java.util.function.Consumer<String> consumer = call.getArgument(2);
                    consumer.accept("你好，");
                    consumer.accept(" 欢迎。\n下一行");
                    return null;
                })
                .when(ai)
                .streamAnswer(anyString(), eq(request.message()), any());
        when(requests.begin(eq(1L), eq(request.clientRequestId()), eq(request.message()), anyString()))
                .thenAnswer(call -> saved.get() == null
                        ? new ChatRequestStore.BeginResult("attempt", true, null)
                        : new ChatRequestStore.BeginResult(null, false, saved.get()));
        doAnswer(call -> {
                    saved.set(new ChatModels.Message(
                            call.getArgument(3),
                            "ASSISTANT",
                            call.getArgument(4),
                            call.getArgument(5),
                            call.getArgument(6),
                            java.time.Instant.now()));
                    return null;
                })
                .when(requests)
                .complete(
                        eq(1L),
                        eq(request.clientRequestId()),
                        eq("attempt"),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        anyList());
        var disconnected = new SseEmitter();
        doAnswer(call -> {
                    assertThat(saved.get()).isNotNull();
                    throw new IllegalStateException("socket closed before done");
                })
                .when(events)
                .send(eq(disconnected), eq("done"), any());

        assertThatThrownBy(() -> service.stream(principal, "session", request, disconnected))
                .hasMessage("socket closed before done");
        var retry = new SseEmitter();
        service.stream(principal, "session", request, retry);

        verify(events).send(retry, "token", "你好， 欢迎。\n下一行");
        verify(events)
                .send(
                        retry,
                        "done",
                        Map.of(
                                "messageId",
                                saved.get().publicId(),
                                "intent",
                                "CHAT",
                                "citations",
                                List.of(),
                                "events",
                                List.of(new ChatModels.Event(
                                        saved.get().publicId() + ":0",
                                        request.clientRequestId(),
                                        "message",
                                        "ASSISTANT",
                                        "你好， 欢迎。\n下一行")),
                                "replayed",
                                true));
        verify(ai).streamAnswer(anyString(), eq(request.message()), any());
        verify(requests, never()).fail(anyLong(), anyString(), anyString(), anyString());
        verifyNoInteractions(memory);
    }

    @Test
    void failedModelRetryUsesTheNewExecutionWithoutAppendingTheUserAgain() {
        var principal = new CurrentPrincipal("owner", "CUSTOMER", 1L);
        var request = new ChatModels.MessageRequest("你好", UUID.randomUUID().toString(), null);
        doAnswer(call -> {
                    ServiceFlowState state = call.getArgument(0);
                    state.intent(Intent.CHAT);
                    return new CustomerWorkflow.Result("unused", List.of());
                })
                .when(workflow)
                .execute(any(), any());
        doThrow(new com.serviceflow.exception.ServiceFlowException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        com.serviceflow.exception.ErrorCode.MODEL_UNAVAILABLE,
                        "模型暂时不可用",
                        true))
                .doAnswer(call -> {
                    java.util.function.Consumer<String> consumer = call.getArgument(2);
                    consumer.accept("完整回复");
                    return null;
                })
                .when(ai)
                .streamAnswer(anyString(), eq(request.message()), any());
        when(requests.begin(eq(1L), eq(request.clientRequestId()), eq(request.message()), anyString()))
                .thenReturn(
                        new ChatRequestStore.BeginResult("previous", true, null),
                        new ChatRequestStore.BeginResult("replacement", false, null));

        assertThatThrownBy(() -> service.stream(principal, "session", request, new SseEmitter()))
                .hasMessage("模型暂时不可用");
        var retry = new SseEmitter();
        service.stream(principal, "session", request, retry);
        verify(requests).fail(1L, request.clientRequestId(), "previous", "MODEL_UNAVAILABLE");
        verify(requests)
                .complete(
                        eq(1L),
                        eq(request.clientRequestId()),
                        eq("replacement"),
                        anyString(),
                        eq("完整回复"),
                        eq("CHAT"),
                        anyString(),
                        any(),
                        eq(List.of()));
        verifyNoInteractions(memory);
        verify(events).send(retry, "token", "完整回复");
        verify(events).send(eq(retry), eq("done"), any());
    }

    private void send(String query, Long page) {
        service.stream(
                new CurrentPrincipal("owner", "CUSTOMER", 1L),
                "session",
                new ChatModels.MessageRequest(
                        query, UUID.randomUUID().toString(), page == null ? null : new ChatModels.PageContext(page)),
                new SseEmitter());
    }

    private ProductModels.ProductView product(long id, String sku, String model) {
        return new ProductModels.ProductView(id, sku, model, "brand", model, "phone", Map.of(), null, "OFF_SALE");
    }
}
