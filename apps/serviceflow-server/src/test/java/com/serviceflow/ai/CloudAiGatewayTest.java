package com.serviceflow.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.agent.Intent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;

class CloudAiGatewayTest {
    private ChatModel chatModel;
    private CloudAiGateway gateway;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        gateway = new CloudAiGateway(
                chatModel,
                new AiCallExecutor(new SimpleMeterRegistry()),
                new ObjectMapper().findAndRegisterModules(),
                true,
                5000);
    }

    @Test
    void acceptsAValidChatIntent() {
        streamReturns("{\"intent\":\"CHAT\",\"operation\":\"QUERY\",\"targets\":[]}");

        assertThat(gateway.classifyProductReference("你好", ""))
                .contains(new AiGateway.ProductRouting(Intent.CHAT, false, List.of()));
    }

    @Test
    void rejectsInvalidStructuredRoutingOutput() {
        streamReturns("{\"intent\":\"PRODUCT_ASK\",\"operation\":\"QUERY\",\"targets\":[]}");
        assertThat(gateway.classifyProductReference("这款手机怎么样", "")).isEmpty();

        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"QUERY","targets":[{"reference":"PREVIOUS","mention":null}]}
                """);
        assertThat(gateway.classifyProductReference("这款手机怎么样", "")).isEmpty();

        streamReturns("不是 JSON");
        assertThat(gateway.classifyProductReference("这款手机怎么样", "")).isEmpty();

        streamReturns("{\"intent\":\"PRODUCT_QUERY\",\"operation\":\"QUERY\",\"targets\":[]} 多余文本");
        assertThat(gateway.classifyProductReference("这款手机怎么样", "")).isEmpty();
    }

    @Test
    void productRoutingKeepsOnlyMentionsCopiedFromTheUserMessage() {
        String question = "苹果16promax 的屏幕呢？";
        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"QUERY","targets":[{"reference":"NEW","mention":"苹果16promax"}]}
                """);
        assertThat(gateway.classifyProductReference(question, "当前商品：iPhone 16"))
                .contains(new AiGateway.ProductRouting(
                        Intent.PRODUCT_QUERY,
                        false,
                        List.of(new AiGateway.ProductTarget(AiGateway.ProductReference.NEW, "苹果16promax"))));

        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"QUERY","targets":[{"reference":"NEW","mention":"iPhone 16 Pro Max"}]}
                """);
        assertThat(gateway.classifyProductReference(question, "当前商品：iPhone 16")).isEmpty();
    }

    @Test
    void keepsOrderedProductTargetsAndExcludesTheBackgroundProduct() {
        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"COMPARE","targets":[
                  {"reference":"NEW","mention":"苹果16"},
                  {"reference":"NEW","mention":"Pixel 9"}]}
                """);
        assertThat(gateway.classifyProductReference("之前聊的是 Galaxy S24，这次比较苹果16和 Pixel 9", ""))
                .contains(new AiGateway.ProductRouting(
                        Intent.PRODUCT_QUERY,
                        true,
                        List.of(
                                new AiGateway.ProductTarget(AiGateway.ProductReference.NEW, "苹果16"),
                                new AiGateway.ProductTarget(AiGateway.ProductReference.NEW, "Pixel 9"))));
    }

    @Test
    void streamsOnlyTextDeltas() {
        when(chatModel.stream(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(Flux.just(response("你"), response("好")));
        List<String> tokens = new ArrayList<>();

        gateway.streamAnswer("system", "user", tokens::add);

        assertThat(tokens).containsExactly("你", "好");
    }

    @Test
    void rejectsResponseWithoutMessageContent() {
        when(chatModel.stream(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(Flux.error(new IllegalStateException("no message content")));

        assertThatThrownBy(() -> gateway.classifyProductReference("hello", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no message content");
    }

    @Test
    void evidenceEvaluationKeepsOnlyKnownDistinctChunkIds() throws Exception {
        String payload = new ObjectMapper()
                .writeValueAsString(Map.of("sufficient", true, "rankedChunkIds", List.of("c2", "unknown", "c2", "c1")));
        streamReturns(payload);

        AiGateway.EvidenceEvaluation result = gateway.evaluateEvidence(
                "query",
                List.of(
                        new AiGateway.EvidenceCandidate("c1", "one", "content one"),
                        new AiGateway.EvidenceCandidate("c2", "two", "content two")));

        assertThat(result.sufficient()).isTrue();
        assertThat(result.rankedChunkIds()).containsExactly("c2", "c1");
    }

    private ChatResponse response(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    @Test
    void requestsOrderSearchWithNativeTools() {
        toolsReturn(
                tool(
                        "search_orders",
                        """
                {"keyword":"耳机","fromDate":"2026-11-03","toDate":"2026-11-03"}
                """));
        var result = gateway.requestOrderTool("昨天买的耳机不要了", LocalDate.of(2026, 11, 4), false, List.of());
        assertThat(result)
                .contains(new AiGateway.OrderCommand.Search(new com.serviceflow.model.OrderModels.Search(
                        "耳机", null, LocalDate.of(2026, 11, 3), LocalDate.of(2026, 11, 3))));
        var prompt = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        org.mockito.Mockito.verify(chatModel).call(prompt.capture());
        assertThat(prompt.getValue().getContents()).contains("2026-11-04").contains("昨天买的耳机不要了");
        var options = (OpenAiChatOptions) prompt.getValue().getOptions();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
        assertThat(options.getTools())
                .extracting(t -> t.getFunction().getName())
                .containsExactly(
                        "search_orders",
                        "read_order_candidates",
                        "read_current_order",
                        "select_order_candidate",
                        "ask_order_clarification");
    }

    @Test
    void serializesOwnedCandidatesAndRejectsIgnoredFilters() {
        toolsReturn(tool("select_order_candidate", "{\"index\":1}"));
        var candidates = List.of(new com.serviceflow.model.OrderModels.Summary(
                "SF202611030001",
                "PAID",
                new java.math.BigDecimal("299.00"),
                java.time.Instant.parse("2026-11-03T01:00:00Z"),
                List.of()));
        assertThat(gateway.requestOrderTool("查一下便宜的那笔", LocalDate.of(2026, 11, 4), false, candidates))
                .contains(new AiGateway.OrderCommand.SelectCandidate(1));
        var prompt = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        org.mockito.Mockito.verify(chatModel).call(prompt.capture());
        assertThat(prompt.getValue().getContents()).contains("299.00").doesNotContain("SF202611030001");
        toolsReturn(tool("read_current_order", "{\"keyword\":\"耳机\"}"));
        assertThatThrownBy(() -> gateway.requestOrderTool("耳机不要了", LocalDate.now(), true, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnrecognizedMultipleOrAbsentOrderTools() {
        toolsReturn(tool("unknown", "{}"));
        assertThatThrownBy(() -> gateway.requestOrderTool("查询", LocalDate.now(), false, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        toolsReturn(tool("read_current_order", "{}"), tool("ask_order_clarification", "{}"));
        assertThatThrownBy(() -> gateway.requestOrderTool("查询", LocalDate.now(), false, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        toolsReturn();
        assertThatThrownBy(() -> gateway.requestOrderTool("查询", LocalDate.now(), false, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private AssistantMessage.ToolCall tool(String name, String arguments) {
        return new AssistantMessage.ToolCall(name, "function", name, arguments);
    }

    @Test
    void modelsCanAppendGroundedMentionsAndCannotReplaceAnInvalidPosition() {
        String query = "前面三款留着，苹果16和 S24 也放进去";
        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"APPEND","targets":[
                  {"reference":"NEW","mention":"苹果16"},{"reference":"NEW","mention":"S24"}]}
                """);
        var plan = gateway.classifyProductReference(query, "当前商品清单：三款").orElseThrow();
        assertThat(plan.operation()).isEqualTo(AiGateway.ProductOperation.APPEND);
        assertThat(plan.targets()).extracting(AiGateway.ProductTarget::mention).containsExactly("苹果16", "S24");
        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"REPLACE","replacePosition":0,
                 "targets":[{"reference":"NEW","mention":"苹果16"}]}
                """);
        assertThat(gateway.classifyProductReference("换成苹果16", "当前商品清单：三款")).isEmpty();
    }

    @Test
    void orderToolBindsCalendarPeriodAndOnlyAcceptsExistingCandidatePositions() {
        var today = LocalDate.of(2026, 1, 15);
        toolsReturn(tool(
                "search_orders",
                """
                {"period":"PREVIOUS_MONTH","useCurrentProducts":true}
                """));
        var filters = new com.serviceflow.model.OrderModels.Search(
                null, null, LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 31));
        assertThat(gateway.requestOrderTool("这些里上个月我买过哪些", today, false, List.of(), "近期对话", true))
                .contains(new AiGateway.OrderCommand.Search(filters, List.of(), true));
        toolsReturn(tool("read_order_candidates", "{\"indices\":[2,1]}"));
        var sample = new com.serviceflow.model.OrderModels.Summary(
                "order", "PAID", java.math.BigDecimal.TEN, java.time.Instant.now(), List.of());
        assertThat(gateway.requestOrderTool("第二单和第一单的物流", today, false, List.of(sample, sample)))
                .contains(new AiGateway.OrderCommand.ReadCandidates(List.of(2, 1)));
        assertThatThrownBy(() -> gateway.requestOrderTool("第二单和第一单的物流", today, false, List.of(sample)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyAnExplicitOwnPreferenceCanBecomeALongTermEdit() {
        streamReturns(
                """
                {"intent":"PRODUCT_QUERY","operation":"PREFERENCE","targets":[],
                 "preferenceEvidence":"以后优先推荐小屏手机",
                 "preferences":[{"kind":"SCREEN","value":"SMALL"}]}
                """);
        assertThat(gateway.classifyProductReference("以后优先推荐小屏手机", "")
                        .orElseThrow()
                        .preferences())
                .containsExactly(new com.serviceflow.model.PreferenceModels.Edit(
                        com.serviceflow.model.PreferenceModels.Kind.SCREEN, "SMALL"));
        assertThat(gateway.classifyProductReference("给爸爸选手机，以后优先推荐小屏手机", "")).isEmpty();
        assertThat(gateway.classifyProductReference("这次就看看小屏手机", "")).isEmpty();
    }

    private void toolsReturn(AssistantMessage.ToolCall... tools) {
        when(chatModel.call(org.mockito.ArgumentMatchers.any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("")
                        .toolCalls(List.of(tools))
                        .build()))));
    }

    private void streamReturns(String content) {
        when(chatModel.stream(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(Flux.just(response(content)));
    }
}
