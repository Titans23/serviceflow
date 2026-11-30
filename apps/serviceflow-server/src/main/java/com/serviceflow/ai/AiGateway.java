package com.serviceflow.ai;

import com.serviceflow.agent.Intent;
import com.serviceflow.model.OrderModels;
import com.serviceflow.model.PreferenceModels;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

public interface AiGateway {
    default Optional<ProductRouting> classifyProductReference(String message, String routingContext) {
        return Optional.empty();
    }

    enum ProductReference {
        CURRENT,
        NEW,
        COLLECTION_ITEM,
        UNCLEAR
    }

    record ProductTarget(ProductReference reference, String mention, Integer position) {
        public ProductTarget(ProductReference reference, String mention) {
            this(reference, mention, null);
        }
    }

    enum ProductOperation {
        QUERY,
        COMPARE,
        APPEND,
        REPLACE,
        RECOMMEND,
        PREFERENCE
    }

    record ProductRouting(
            Intent intent,
            ProductOperation operation,
            List<ProductTarget> targets,
            Integer replacePosition,
            List<PreferenceModels.Edit> preferences,
            PreferenceModels.Recommendation recommendation) {
        public ProductRouting(
                Intent intent, ProductOperation operation, List<ProductTarget> targets, Integer replacePosition) {
            this(intent, operation, targets, replacePosition, List.of(), null);
        }

        public ProductRouting(Intent intent, boolean comparison, List<ProductTarget> targets) {
            this(intent, comparison ? ProductOperation.COMPARE : ProductOperation.QUERY, targets, null);
        }
    }

    default Optional<OrderCommand> requestOrderTool(
            String message, LocalDate today, boolean hasCurrentOrder, List<OrderModels.Summary> candidates) {
        return requestOrderTool(message, today, hasCurrentOrder, candidates, "", false);
    }

    default Optional<OrderCommand> requestOrderTool(
            String message,
            LocalDate today,
            boolean hasCurrentOrder,
            List<OrderModels.Summary> candidates,
            String dialogueContext,
            boolean hasProductCollection) {
        return Optional.empty();
    }

    sealed interface OrderCommand {
        record Search(OrderModels.Search filters, List<String> productMentions, boolean useCurrentProducts)
                implements OrderCommand {
            public Search(OrderModels.Search filters) {
                this(filters, List.of(), false);
            }
        }

        record ReadCurrent() implements OrderCommand {}

        record SelectCandidate(int index) implements OrderCommand {}

        record ReadCandidates(List<Integer> indices) implements OrderCommand {}

        record AskUser() implements OrderCommand {}
    }

    void streamAnswer(String systemPrompt, String userPrompt, Consumer<String> tokenConsumer);

    default Optional<String> summarizeConversation(String previousSummary, List<String> olderTurns) {
        return Optional.empty();
    }

    default boolean supportsGroundedGeneration() {
        return false;
    }

    default EvidenceEvaluation evaluateEvidence(String query, List<EvidenceCandidate> candidates) {
        return new EvidenceEvaluation(
                !candidates.isEmpty(),
                candidates.stream().limit(5).map(EvidenceCandidate::chunkId).toList());
    }

    default String rewriteQuery(String query) {
        return query;
    }

    record EvidenceCandidate(String chunkId, String title, String content) {}

    record EvidenceEvaluation(boolean sufficient, List<String> rankedChunkIds) {}
}
