package com.serviceflow.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.serviceflow.ai.AiGateway;
import com.serviceflow.ai.AiGateway.ProductRouting;
import com.serviceflow.exception.ErrorCode;
import com.serviceflow.exception.ServiceFlowException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class CustomerWorkflowIntentRoutingTest {

    @Test
    void validStructuredChatDoesNotFallBackToKeywords() {
        AiGateway ai = mock(AiGateway.class);
        String question = "暂时不需要商品推荐，谢谢";
        var routing = new ProductRouting(Intent.CHAT, false, java.util.List.of());
        when(ai.classifyProductReference(question, "")).thenReturn(Optional.of(routing));

        assertThat(CustomerWorkflow.classifyIntent(ai, question, "")).contains(routing);
        verify(ai).classifyProductReference(question, "");
        verifyNoMoreInteractions(ai);
    }

    @Test
    void invalidStructuredOutputUsesKeywordsDirectly() {
        AiGateway ai = mock(AiGateway.class);
        String question = "这款的续航如何？";
        when(ai.classifyProductReference(question, "")).thenReturn(Optional.empty());
        assertThat(CustomerWorkflow.classifyIntent(ai, question, "")).isEmpty();
        assertThat(Intent.fromKeywords(question)).isEqualTo(Intent.PRODUCT_QUERY);
        verify(ai).classifyProductReference(question, "");
        verifyNoMoreInteractions(ai);
    }

    @Test
    void unavailableModelUsesRulesOnTheOriginalQuestion() {
        AiGateway ai = mock(AiGateway.class);
        String question = "保修政策是什么？";
        String context = "当前商品：某型号。\n";
        when(ai.classifyProductReference(question, context)).thenThrow(new IllegalStateException("unavailable"));
        assertThat(CustomerWorkflow.classifyIntent(ai, question, context)).isEmpty();
        assertThat(Intent.fromKeywords(question)).isEqualTo(Intent.KNOWLEDGE_QUERY);
        verify(ai).classifyProductReference(question, context);
        verifyNoMoreInteractions(ai);
    }

    @Test
    void modelTimeoutUsesKeywordsDirectly() {
        AiGateway ai = mock(AiGateway.class);
        String question = "退款进度怎么样？";
        when(ai.classifyProductReference(question, ""))
                .thenThrow(
                        new ServiceFlowException(HttpStatus.GATEWAY_TIMEOUT, ErrorCode.MODEL_TIMEOUT, "timeout", true));

        assertThat(CustomerWorkflow.classifyIntent(ai, question, "")).isEmpty();
        assertThat(Intent.fromKeywords(question)).isEqualTo(Intent.ORDER_QUERY);
        verify(ai).classifyProductReference(question, "");
        verifyNoMoreInteractions(ai);
    }

    @Test
    void extractsRealWorldModelsWithSpacesAndSuffixes() {
        assertThat(CustomerWorkflow.modelMentions("这款和 HUAWEI Pura 80 Pro、Pura 80 Ultra 有什么区别？"))
                .containsExactly("HUAWEI Pura 80 Pro", "Pura 80 Ultra");
    }

    @Test
    void extractsSkuEmbeddedInNaturalLanguage() {
        assertThat(CustomerWorkflow.skuMentions("请查询 HUAWEI-PURA80-12-256 的屏幕参数"))
                .containsExactly("HUAWEI-PURA80-12-256");
    }

    @Test
    void distinguishesAnExplicitTwoSkuDifferenceFromAListOrBackgroundMention() {
        String pair = "S76-PANG14 和 S76-PANG15";
        assertThat(CustomerWorkflow.skuDifferenceTargets("请问 " + pair + " 这两款的处理器有何差异？"))
                .extracting(AiGateway.ProductTarget::mention)
                .containsExactly("S76-PANG14", "S76-PANG15");
        assertThat(CustomerWorkflow.skuDifferenceTargets("列出 " + pair)).isEmpty();
        assertThat(CustomerWorkflow.skuDifferenceTargets("上次比较了 " + pair + "，现在想问退款"))
                .isEmpty();
        assertThat(CustomerWorkflow.skuDifferenceTargets("S76-PANG14 与 s76-pang14 有什么区别"))
                .isEmpty();
        assertThat(CustomerWorkflow.skuMentions("S76-PANG14 的 USB-C 接口")).containsExactly("S76-PANG14");
    }

    @Test
    void pageProductReferenceOverridesKnowledgeClassification() {
        Intent result = CustomerWorkflow.prioritizePageProduct(Intent.KNOWLEDGE_QUERY, 2L, "这款手机充电和防水需要注意什么？");

        assertThat(result).isEqualTo(Intent.PRODUCT_QUERY);
    }

    @Test
    void pageContextDoesNotOverrideOrderOrComplaint() {
        assertThat(CustomerWorkflow.prioritizePageProduct(Intent.ORDER_QUERY, 2L, "这个订单到哪了？"))
                .isEqualTo(Intent.ORDER_QUERY);
        assertThat(CustomerWorkflow.prioritizePageProduct(Intent.COMPLAINT, 2L, "我要投诉这款商品"))
                .isEqualTo(Intent.COMPLAINT);
    }

    @Test
    void unrelatedKnowledgeQuestionKeepsItsClassification() {
        Intent result = CustomerWorkflow.prioritizePageProduct(Intent.KNOWLEDGE_QUERY, 2L, "七天无理由退货政策是什么？");

        assertThat(result).isEqualTo(Intent.KNOWLEDGE_QUERY);
    }
}
