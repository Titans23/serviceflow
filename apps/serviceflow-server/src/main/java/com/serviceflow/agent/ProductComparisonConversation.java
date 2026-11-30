package com.serviceflow.agent;

import com.serviceflow.ai.AiGateway.ProductOperation;
import com.serviceflow.ai.AiGateway.ProductReference;
import com.serviceflow.ai.AiGateway.ProductRouting;
import com.serviceflow.ai.AiGateway.ProductTarget;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.ChatModels.ComparisonProduct;
import com.serviceflow.model.ChatModels.ComparisonTarget;
import com.serviceflow.model.ChatModels.PendingComparison;
import com.serviceflow.model.ProductModels;
import com.serviceflow.service.ProductService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import org.springframework.dao.DataAccessException;
import org.springframework.web.server.ResponseStatusException;

final class ProductComparisonConversation {
    private final ProductService products;
    private final ProductReferenceResolver references;

    ProductComparisonConversation(ProductService products, ProductReferenceResolver references) {
        this.products = products;
        this.references = references;
    }

    CustomerWorkflow.Result start(
            ServiceFlowState state,
            List<ProductTarget> targets,
            int expected,
            boolean allowSemanticMatching,
            BiConsumer<String, Object> events) {
        return start(state, targets, expected, allowSemanticMatching, false, events);
    }

    CustomerWorkflow.Result listProducts(
            ServiceFlowState state, List<ProductTarget> targets, BiConsumer<String, Object> events) {
        return start(state, targets, targets.size(), true, true, events);
    }

    private CustomerWorkflow.Result start(
            ServiceFlowState state,
            List<ProductTarget> targets,
            int expected,
            boolean allowSemanticMatching,
            boolean productList,
            BiConsumer<String, Object> events) {
        if (targets.size() > ProductModels.MAX_CHAT_COMPARISON || expected > ProductModels.MAX_CHAT_COMPARISON) {
            // A new comparison invalidates any preceding card, even when the new request exceeds the limit.
            events.accept(ChatModels.COMPARISON_STATE, null);
            return answer(productList ? "一次最多查询 10 款商品，请缩小范围。" : "一次最多比较 10 款商品，请缩小比较范围。");
        }
        var resolved = resolveTargets(state, targets, allowSemanticMatching);
        List<ComparisonTarget> items = new ArrayList<>();
        addTargets(items, resolved);
        while (items.size() < Math.max(productList ? 1 : 2, expected)) {
            items.add(new ComparisonTarget("第 " + (items.size() + 1) + " 款商品", null, List.of()));
        }
        return save(
                new PendingComparison(
                        UUID.randomUUID().toString(),
                        List.copyOf(items),
                        UUID.randomUUID().toString(),
                        productList),
                resolved,
                events);
    }

    CustomerWorkflow.Result amend(ServiceFlowState state, ProductRouting routing, BiConsumer<String, Object> events) {
        var previous = state.conversation().comparison();
        if (previous == null) return answer("请先告诉我原先想比较或查询的商品，再补充新商品。");
        List<ComparisonTarget> items = new ArrayList<>(previous.targets());
        boolean replace = routing.operation() == ProductOperation.REPLACE;
        Integer position = routing.replacePosition();
        if (replace
                && (position == null
                        || position < 1
                        || position > items.size()
                        || routing.targets().size() != 1)) {
            return ask(previous, "请指出要替换的是清单中的哪一款，并提供新型号。", false, events);
        }
        if (!replace && items.size() + routing.targets().size() > ProductModels.MAX_CHAT_COMPARISON) {
            return answer("该清单最多容纳 10 款商品，请减少新增项或指定要替换的位置。");
        }
        if (routing.targets().isEmpty()) return answer("请告诉我需要补充的商品型号。");
        var resolved = resolveTargets(state, routing.targets(), true);
        if (replace) {
            int index = position - 1;
            var match = resolved.getFirst();
            var item = match.target();
            if (match.degraded()
                    && item.confirmed() == null
                    && item.candidates().isEmpty()) {
                return ask(previous, "暂时无法核对新型号，请稍后重试。", true, events);
            }
            var replaced = items.get(index);
            if (item.confirmed() != null
                    && items.stream()
                            .filter(existing -> existing != replaced)
                            .map(ComparisonTarget::confirmed)
                            .filter(Objects::nonNull)
                            .anyMatch(
                                    product -> product.id() == item.confirmed().id())) {
                return ask(previous, "这款商品已在清单的其他位置，请指定另一款。", false, events);
            }
            items.set(index, item);
        } else {
            addTargets(items, resolved);
        }
        // 只解析新增项，保留原清单和位置。提交前由会话存储核对状态引用。
        return save(
                new PendingComparison(
                        previous.comparisonId(),
                        List.copyOf(items),
                        UUID.randomUUID().toString(),
                        previous.productList()),
                resolved,
                events);
    }

    private List<TargetMatch> resolveTargets(
            ServiceFlowState state, List<ProductTarget> targets, boolean allowSemanticMatching) {
        List<TargetMatch> resolved;
        if (allowSemanticMatching && references.semanticEnabled() && targets.size() > 1) {
            // 各商品可以并行检索。按提交顺序收集结果，候选卡位置和最终表格列仍对应原文顺序。
            try (var lookups = Executors.newVirtualThreadPerTaskExecutor()) {
                var tasks = targets.stream()
                        .map(target -> CompletableFuture.supplyAsync(() -> resolve(target, state, true), lookups))
                        .toList();
                resolved = tasks.stream().map(CompletableFuture::join).toList();
            }
        } else {
            resolved = targets.stream()
                    .map(target -> resolve(target, state, allowSemanticMatching))
                    .toList();
        }
        return resolved;
    }

    private void addTargets(List<ComparisonTarget> items, List<TargetMatch> resolved) {
        var confirmed = new HashSet<Long>();
        items.stream()
                .map(ComparisonTarget::confirmed)
                .filter(Objects::nonNull)
                .forEach(product -> confirmed.add(product.id()));
        for (TargetMatch match : resolved) {
            var item = match.target();
            if (item.confirmed() != null && !confirmed.add(item.confirmed().id())) {
                item = new ComparisonTarget(item.label() + "（与已确认商品重复）", null, List.of());
            }
            items.add(item);
        }
    }

    private CustomerWorkflow.Result save(
            PendingComparison comparison, List<TargetMatch> resolved, BiConsumer<String, Object> events) {
        events.accept(ChatModels.COMPARISON_STATE, comparison);
        return finishOrAsk(comparison, false, resolved.stream().anyMatch(TargetMatch::degraded), events);
    }

    CustomerWorkflow.Result continueComparison(ServiceFlowState state, BiConsumer<String, Object> events) {
        var selection = state.comparisonSelection();
        var comparison = state.conversation().comparison();
        if (comparison == null
                || !state.conversation().comparisonSelectable()
                || !comparison.comparisonId().equals(selection.comparisonId())) {
            return answer("这个比较已过期或已被新的比较替换，请重新发起。");
        }
        if (selection.revision() != null && !selection.revision().equals(comparison.revision())) {
            return ask(comparison, "比较选项已更新，请根据最新清单操作。", false, events);
        }
        Integer index = selection.targetIndex();
        Long selectedId = selection.productId();
        String term = selection.term() == null ? "" : selection.term().strip();
        boolean skip = selection.skipTarget();
        // 先比较只取当前确认的商品。保留待确认项，用户看完部分结果后还能继续补充。
        if (selection.compareConfirmed() && !skip && index == null && selectedId == null && term.isEmpty()) {
            return finishOrAsk(comparison, true, false, events);
        }
        if (selection.compareConfirmed()
                || index == null
                || index < 0
                || index >= comparison.targets().size()
                || (skip ? selectedId != null || !term.isEmpty() : (selectedId == null) == term.isEmpty())) {
            return ask(comparison, "请为一个待确认项选择商品、补充型号或跳过该项。", false, events);
        }
        var previous = comparison.targets().get(index);
        if (previous.skipped()) {
            if (skip) return finishOrAsk(comparison, false, false, events);
            return ask(comparison, "这一项已跳过，请选择其他待确认的商品。", false, events);
        }
        if (previous.confirmed() != null) {
            // 重复选择相同商品时，按已提交的清单返回结果。
            if (!skip
                    && (selectedId != null
                            ? previous.confirmed().id() == selectedId
                            : previous.label().equals(term))) {
                return finishOrAsk(comparison, false, false, events);
            }
            return ask(comparison, "这一项已经确认，请选择其他待确认的商品。", false, events);
        }
        TargetMatch match;
        if (skip) {
            // 保留原位置，使旧卡片和断线重试仍指向同一项。
            match = new TargetMatch(new ComparisonTarget(previous.label(), null, List.of(), true), false);
        } else if (selectedId != null) {
            if (previous.candidates().stream().noneMatch(candidate -> candidate.id() == selectedId)) {
                return ask(comparison, "该商品不在这一项的候选中，请重新选择。", false, events);
            }
            try {
                var current = references.find(selectedId);
                if (current == null) {
                    match = new TargetMatch(new ComparisonTarget(previous.label(), null, List.of()), false);
                } else {
                    match = new TargetMatch(new ComparisonTarget(previous.label(), choice(current), List.of()), false);
                }
            } catch (DataAccessException unavailable) {
                return ask(comparison, "商品目录暂时不可用，请稍后重试。", true, events);
            }
        } else {
            match = resolve(new ProductTarget(ProductReference.NEW, term), state, true);
            if (match.degraded()
                    && match.target().confirmed() == null
                    && match.target().candidates().isEmpty()) {
                return ask(comparison, "暂时无法核对这款商品，请稍后重试或补充 SKU。", true, events);
            }
        }
        ComparisonProduct confirmed = match.target().confirmed();
        if (confirmed != null
                && comparison.targets().stream()
                        .map(ComparisonTarget::confirmed)
                        .filter(Objects::nonNull)
                        .anyMatch(product -> product.id() == confirmed.id())) {
            return ask(comparison, "这款商品已经在比较列表中，请指定另一款或具体规格。", false, events);
        }
        var items = new ArrayList<>(comparison.targets());
        items.set(index, match.target());
        var updated = new PendingComparison(
                comparison.comparisonId(), List.copyOf(items), UUID.randomUUID().toString(), comparison.productList());
        events.accept(ChatModels.COMPARISON_STATE, updated);
        return finishOrAsk(updated, false, match.degraded(), events);
    }

    private CustomerWorkflow.Result finishOrAsk(
            PendingComparison comparison,
            boolean compareConfirmed,
            boolean degraded,
            BiConsumer<String, Object> events) {
        List<Long> ids = comparison.targets().stream()
                .map(ComparisonTarget::confirmed)
                .filter(Objects::nonNull)
                .map(ComparisonProduct::id)
                .toList();
        int total = (int) comparison.targets().stream()
                .filter(target -> !target.skipped())
                .count();
        int minimum = comparison.productList() ? 1 : 2;
        if (total < minimum) {
            events.accept("comparison_selection_required", comparison);
            return answer(comparison.productList() ? "已跳过全部商品，请重新发起查询。" : "跳过后剩余商品不足 2 款，请重新发起比较。");
        }
        // 有待确认项时先发候选卡。用户主动选择部分比较时，仍需至少两款才能生成表格。
        if (ids.size() < minimum || (!compareConfirmed && ids.size() < total)) {
            return ask(
                    comparison,
                    countMessage(ids.size(), total, comparison.productList()) + (degraded ? " 部分商品暂时无法核对。" : ""),
                    degraded,
                    events);
        }
        try {
            if (comparison.productList()) {
                events.accept("products", ids.stream().map(products::get).toList());
                if (ids.size() < total) events.accept("comparison_selection_required", comparison);
                String pending = ids.size() < total ? "还有 " + (total - ids.size()) + " 款待确认。" : "";
                return new CustomerWorkflow.Result("已查到 " + ids.size() + " 款商品的目录信息。" + pending, List.of(), ids);
            }
            var table = products.compareForChat(ids);
            events.accept("product_comparison", table);
            if (ids.size() < total) {
                events.accept("comparison_selection_required", comparison);
                return new CustomerWorkflow.Result(
                        "本次比较已确认的 " + ids.size() + " 款商品。还有 " + (total - ids.size()) + " 款待确认，可以继续补充。", List.of(), ids);
            }
            // 保存跳过状态，恢复历史时也能停用该轮旧候选卡。
            if (total < comparison.targets().size()) events.accept("comparison_selection_required", comparison);
            return new CustomerWorkflow.Result("已按所选商品的顺序列出规格差异。", List.of(), ids);
        } catch (DataAccessException unavailable) {
            return ask(comparison, "商品目录暂时不可用，请稍后重试。", true, events);
        } catch (ResponseStatusException invalid) {
            if (invalid.getStatusCode().is5xxServerError()) {
                return ask(comparison, "商品目录暂时不可用，请稍后重试。", true, events);
            }
            return answer(Objects.requireNonNullElse(invalid.getReason(), "无法比较这些商品，请重新检查选择。"));
        }
    }

    private TargetMatch resolve(ProductTarget target, ServiceFlowState state, boolean allowRerank) {
        String label =
                switch (target.reference()) {
                    case CURRENT -> "当前商品";
                    case COLLECTION_ITEM -> "清单第 " + target.position() + " 款";
                    default -> target.mention();
                };
        try {
            if (target.reference() == ProductReference.COLLECTION_ITEM) {
                var source = state.conversation().comparison();
                var confirmed = source == null ? null : source.confirmedAt(target.position());
                var product = confirmed == null ? null : references.find(confirmed.id());
                return new TargetMatch(
                        new ComparisonTarget(label, product == null ? null : choice(product), List.of()), false);
            }
            var resolution = references.resolveComparisonTarget(target, state.pageProductId(), allowRerank);
            if (resolution.resolved()) {
                return new TargetMatch(
                        new ComparisonTarget(label, choice(resolution.products().getFirst()), List.of()), false);
            }
            return new TargetMatch(
                    new ComparisonTarget(
                            label,
                            null,
                            resolution.products().stream()
                                    .map(ProductComparisonConversation::choice)
                                    .toList()),
                    resolution.degraded());
        } catch (DataAccessException unavailable) {
            return new TargetMatch(new ComparisonTarget(label, null, List.of()), true);
        }
    }

    private static String countMessage(int confirmed, int total, boolean productList) {
        return "已确认 " + confirmed + " 款商品，还有 " + (total - confirmed) + " 款待确认。"
                + (productList ? "可以补充待确认项，或先查看已确认的商品。" : confirmed < 2 ? "请至少确认 2 款再比较。" : "可以补充待确认项，也可以先比较已确认的商品。");
    }

    private CustomerWorkflow.Result ask(
            PendingComparison comparison, String message, boolean degraded, BiConsumer<String, Object> events) {
        events.accept("comparison_selection_required", comparison);
        return new CustomerWorkflow.Result(message, List.of(), degraded);
    }

    private CustomerWorkflow.Result answer(String message) {
        return new CustomerWorkflow.Result(message, List.of());
    }

    private static ComparisonProduct choice(ProductModels.ProductView product) {
        return new ComparisonProduct(product.id(), product.name(), product.sku());
    }

    private record TargetMatch(ComparisonTarget target, boolean degraded) {}
}
