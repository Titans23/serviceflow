package com.serviceflow.agent;

import com.serviceflow.ai.AiGateway.ProductRouting;
import com.serviceflow.model.ChatModels;
import com.serviceflow.security.CurrentPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

public final class ServiceFlowState {
    private final String sessionId;
    private final CurrentPrincipal principal;
    private final String query;
    private final Long pageProductId;
    private final String clientRequestId;
    private Intent intent;
    private final List<Long> productIds = new ArrayList<>();
    private String activeOrderNo;
    private ChatModels.OrderSelection orderSelection;
    private Long selectedProductId;
    private ProductRouting productRouting;
    private ChatModels.ComparisonSelection comparisonSelection;
    private ChatModels.ConversationContext conversation = ChatModels.ConversationContext.EMPTY;
    private Supplier<String> memoryLoader = () -> "";
    private String promptContext;
    private boolean clearProductContext;
    private int retryCount;

    public ServiceFlowState(String sessionId, CurrentPrincipal principal, String query, Long pageProductId) {
        this(sessionId, principal, query, pageProductId, null);
    }

    public ServiceFlowState(
            String sessionId, CurrentPrincipal principal, String query, Long pageProductId, String clientRequestId) {
        this.sessionId = sessionId;
        this.principal = principal;
        this.query = query;
        this.pageProductId = pageProductId;
        this.clientRequestId = clientRequestId;
    }

    public String sessionId() {
        return sessionId;
    }

    public CurrentPrincipal principal() {
        return principal;
    }

    public String query() {
        return query;
    }

    public Long pageProductId() {
        return pageProductId;
    }

    public String clientRequestId() {
        return clientRequestId;
    }

    public Intent intent() {
        return intent;
    }

    public void intent(Intent intent) {
        this.intent = intent;
    }

    public List<Long> productIds() {
        return productIds;
    }

    public String activeOrderNo() {
        return activeOrderNo;
    }

    public void activeOrderNo(String value) {
        activeOrderNo = value;
    }

    public ChatModels.OrderSelection orderSelection() {
        return orderSelection;
    }

    public void orderSelection(ChatModels.OrderSelection value) {
        orderSelection = value;
    }

    public Long selectedProductId() {
        return selectedProductId;
    }

    public void selectedProductId(Long value) {
        selectedProductId = value;
    }

    ProductRouting productRouting() {
        return productRouting;
    }

    void productRouting(ProductRouting value) {
        productRouting = value;
    }

    public ChatModels.ComparisonSelection comparisonSelection() {
        return comparisonSelection;
    }

    public void comparisonSelection(ChatModels.ComparisonSelection value) {
        comparisonSelection = value;
    }

    public ChatModels.ConversationContext conversation() {
        return conversation;
    }

    public void conversation(ChatModels.ConversationContext value) {
        conversation = value;
    }

    public void memoryLoader(Supplier<String> loader) {
        memoryLoader = loader;
    }

    public String promptContext() {
        if (promptContext == null) promptContext = memoryLoader.get();
        return promptContext;
    }

    public boolean clearProductContext() {
        return clearProductContext;
    }

    void clearProductContext(boolean value) {
        clearProductContext = value;
    }

    public int retryCount() {
        return retryCount;
    }

    public void incrementRetry() {
        retryCount++;
    }
}
