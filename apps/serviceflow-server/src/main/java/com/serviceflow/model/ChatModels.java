package com.serviceflow.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.List;

public final class ChatModels {
    public static final String PRODUCT_STATE = "product_state";
    public static final String ORDER_STATE = "order_state";
    public static final String COMPARISON_STATE = "comparison_state";
    public static final String PREFERENCE_EDITS = "preference_edits";

    private ChatModels() {}

    public record PageContext(Long productId, String orderNo) {
        public PageContext(Long productId) {
            this(productId, null);
        }
    }

    public record OrderSelection(@NotBlank String queryId, @NotBlank String orderNo) {}

    public record ComparisonSelection(
            @NotBlank @jakarta.validation.constraints.Size(max = 36) String comparisonId,
            @jakarta.validation.constraints.Min(0) @jakarta.validation.constraints.Max(9) Integer targetIndex,
            @jakarta.validation.constraints.Positive Long productId,
            @jakarta.validation.constraints.Size(max = 120) String term,
            boolean compareConfirmed,
            boolean skipTarget,
            @jakarta.validation.constraints.Size(max = 36) String revision) {
        public ComparisonSelection(
                String comparisonId,
                Integer targetIndex,
                Long productId,
                String term,
                boolean compareConfirmed,
                boolean skipTarget) {
            this(comparisonId, targetIndex, productId, term, compareConfirmed, skipTarget, null);
        }

        public ComparisonSelection(
                String comparisonId, Integer targetIndex, Long productId, String term, boolean compareConfirmed) {
            this(comparisonId, targetIndex, productId, term, compareConfirmed, false);
        }
    }

    public record ComparisonProduct(long id, String name, String sku) {}

    public record ComparisonTarget(
            String label,
            ComparisonProduct confirmed,
            List<ComparisonProduct> candidates,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean skipped) {
        public ComparisonTarget(String label, ComparisonProduct confirmed, List<ComparisonProduct> candidates) {
            this(label, confirmed, candidates, false);
        }
    }

    public record PendingComparison(
            String comparisonId,
            List<ComparisonTarget> targets,
            @JsonInclude(JsonInclude.Include.NON_NULL) String revision,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean productList) {
        public PendingComparison(String comparisonId, List<ComparisonTarget> targets) {
            this(comparisonId, targets, null);
        }

        public PendingComparison(String comparisonId, List<ComparisonTarget> targets, String revision) {
            this(comparisonId, targets, revision, false);
        }

        public ComparisonProduct confirmedAt(Integer position) {
            return position == null || position < 1 || position > targets.size()
                    ? null
                    : targets.get(position - 1).confirmed();
        }
    }

    public record OrderCandidates(
            String queryId, List<OrderModels.Summary> items, boolean hasMore, boolean cancellation) {}

    public record ConversationContext(
            Long productId,
            String orderNo,
            OrderCandidates orders,
            PendingComparison comparison,
            boolean comparisonSelectable,
            List<String> orderNos) {
        public static final ConversationContext EMPTY = new ConversationContext(null, null, null, null);

        public ConversationContext(
                Long productId, String orderNo, OrderCandidates orders, PendingComparison comparison) {
            this(productId, orderNo, orders, comparison, true, List.of());
        }
    }

    public record ContextUpdate(String expected, String next) {}

    public record ContextTurn(
            long position, String eventId, String question, String answer, String selectionJson, String replyJson) {}

    public record MessageRequest(
            @NotBlank String message,
            @NotNull
                    @Pattern(
                            regexp =
                                    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$")
                    String clientRequestId,
            PageContext pageContext,
            @jakarta.validation.Valid OrderSelection orderSelection,
            @jakarta.validation.constraints.Positive Long selectedProductId,
            @jakarta.validation.Valid ComparisonSelection comparisonSelection,
            @jakarta.validation.constraints.Size(max = 64) String sourceCardEventId) {
        public MessageRequest(
                String message,
                String clientRequestId,
                PageContext pageContext,
                OrderSelection orderSelection,
                Long selectedProductId,
                ComparisonSelection comparisonSelection) {
            this(message, clientRequestId, pageContext, orderSelection, selectedProductId, comparisonSelection, null);
        }

        public MessageRequest(
                String message,
                String clientRequestId,
                PageContext pageContext,
                OrderSelection orderSelection,
                Long selectedProductId) {
            this(message, clientRequestId, pageContext, orderSelection, selectedProductId, null);
        }

        public MessageRequest(
                String message, String clientRequestId, PageContext pageContext, OrderSelection orderSelection) {
            this(message, clientRequestId, pageContext, orderSelection, null);
        }

        public MessageRequest(String message, String clientRequestId, PageContext pageContext) {
            this(message, clientRequestId, pageContext, null);
        }
    }

    public record Session(String publicId, String title, Instant createdAt, Instant updatedAt) {}

    public record Message(
            String publicId, String role, String content, String intent, String metadataJson, Instant createdAt) {}

    public record Event(String eventId, String turnId, String type, String name, Object data) {}

    public record CreateSessionRequest(String title) {}

    public record ConfirmRequest(@NotBlank @Pattern(regexp = "CONFIRM|REJECT") String decision) {}
}
