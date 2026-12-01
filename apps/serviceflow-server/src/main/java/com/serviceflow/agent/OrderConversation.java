package com.serviceflow.agent;

import com.serviceflow.ai.AiGateway;
import com.serviceflow.ai.AiGateway.OrderCommand;
import com.serviceflow.ai.AiGateway.ProductReference;
import com.serviceflow.ai.AiGateway.ProductTarget;
import com.serviceflow.ai.OrderCancellationIntent;
import com.serviceflow.model.ChatActionModels;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.ChatModels.OrderCandidates;
import com.serviceflow.model.OrderModels;
import com.serviceflow.service.ActionDecisionService;
import com.serviceflow.service.OrderService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.web.server.ResponseStatusException;

/** Executes a bounded, read-only order plan; cancellation still requires a separate confirmation. */
final class OrderConversation {
    private static final Logger log = LoggerFactory.getLogger(OrderConversation.class);
    private static final Pattern ORDER_NO = Pattern.compile("SF\\d{12,}", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXACT_LOOKUP =
            Pattern.compile("^(?:查询|查看|查)?(?:订单)?[:：\\s]*SF\\d{12,}[\\s。]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LAST_REFUND_PROGRESS =
            Pattern.compile("(?:(?:请问|问一下|(?:麻烦|请|帮我)?(?:查|看)(?:一下|下))[，,]?)?"
                    + "(?:刚(?:才|刚)?(?:查(?:过|到)?的)?)?[这那](?:一)?(?:笔|单)(?:订单)?(?:的)?"
                    + "退款(?:现在)?(?:到哪(?:一)?步|到哪|(?:什么|啥)?状态|进度(?:如何|怎么样)?)[了呢吗]?[。！？?!]*");
    private static final java.util.Set<String> CURRENT_LOOKUPS = java.util.Set.of(
            "查询订单状态", "订单状态", "查物流", "查询物流", "它的物流呢", "退款进度", "查询退款进度", "它的退款进度呢", "退货进度", "查询退货进度", "工单进度", "查询退款工单",
            "退款工单结果");
    private static final Pattern ORDINAL = Pattern.compile("^(?:选|选择)?第?([1-9一二三四五六七八九十两])(?:笔|个|单)(?:订单)?[。！!\\s]*$");
    private final AiGateway ai;
    private final OrderService orders;
    private final ActionDecisionService actions;
    private final ProductReferenceResolver products;

    OrderConversation(
            AiGateway ai, OrderService orders, ActionDecisionService actions, ProductReferenceResolver products) {
        this.ai = ai;
        this.orders = orders;
        this.actions = actions;
        this.products = products;
    }

    static boolean isSelection(String query) {
        return ORDINAL.matcher(query.strip()).matches();
    }

    static boolean isExactLookup(String query) {
        return EXACT_LOOKUP.matcher(query.strip()).matches();
    }

    static boolean isCurrentLookup(String query) {
        return CURRENT_LOOKUPS.contains(query.replaceAll("[\\s。！？?!]", ""));
    }

    static boolean isLastRefundLookup(String query) {
        return LAST_REFUND_PROGRESS.matcher(query.replaceAll("\\s+", "")).matches();
    }

    CustomerWorkflow.Result respond(ServiceFlowState state, BiConsumer<String, Object> events) {
        if (state.principal().guest()) return answer("订单服务需要登录客户账号后使用。");
        try {
            return respondToCustomer(state, events);
        } catch (DataAccessException unavailable) {
            return unavailable();
        } catch (ResponseStatusException unavailable) {
            if (!unavailable.getStatusCode().is5xxServerError()) throw unavailable;
            return unavailable();
        }
    }

    private CustomerWorkflow.Result respondToCustomer(ServiceFlowState state, BiConsumer<String, Object> events) {
        OrderCandidates pending = state.conversation().orders();
        // 用户改为查询时，将候选卡的待处理意图切回查询，后续点选也沿用这个意图。
        if (pending != null && pending.cancellation() && OrderCancellationIntent.readOnly(state.query())) {
            pending = new OrderCandidates(pending.queryId(), pending.items(), pending.hasMore(), false);
            events.accept(ChatModels.ORDER_STATE, pending);
        }
        if (state.orderSelection() != null) {
            // 卡片的 queryId 必须匹配当前候选组，订单号也必须在该组中。
            var selection = state.orderSelection();
            if (pending == null
                    || !pending.queryId().equals(selection.queryId())
                    || pending.items().stream().noneMatch(item -> item.orderNo().equals(selection.orderNo()))) {
                return answer("这组订单选项已过期或已被新的查询替换，请重新查询后选择。");
            }
            return show(state, selection.orderNo(), pending.cancellation(), events);
        }
        List<String> explicit = ORDER_NO.matcher(state.query())
                .results()
                .map(match -> match.group().toUpperCase(Locale.ROOT))
                .distinct()
                .limit(11)
                .toList();
        // 用户是否明确要求取消由本轮原话决定。工具命令负责定位要查的订单。
        boolean cancel = wantsCancellation(state.query());
        if (explicit.size() > 1) {
            return cancel ? answer("请逐笔选择需要取消的订单。") : showMany(state, explicit, events);
        }
        if (!explicit.isEmpty()) {
            return show(state, explicit.getFirst(), cancel, events);
        }
        // A reference to the order just viewed must resolve to a single order in this session.
        if (OrderCancellationIntent.directOrderRequest(state.query()) || isLastRefundLookup(state.query())) {
            String last = state.conversation().orderNo();
            if (last == null
                    || pending != null
                    || !state.conversation().orderNos().isEmpty()
                    || (state.activeOrderNo() != null && !last.equals(state.activeOrderNo()))) {
                return ask(pending, events);
            }
            return show(state, last, cancel, events);
        }
        var ordinal = ORDINAL.matcher(state.query().strip());
        if (ordinal.matches()) {
            String value = ordinal.group(1).replace("两", "二");
            int index = Character.isDigit(value.charAt(0)) ? Integer.parseInt(value) : "一二三四五六七八九十".indexOf(value) + 1;
            return choose(state, pending, index, pending != null && pending.cancellation(), events);
        }
        String current = pending == null ? state.activeOrderNo() : null;
        if (current == null && pending == null) current = state.conversation().orderNo();
        List<String> batch =
                pending == null && current == null ? state.conversation().orderNos() : List.of();
        if (current != null && isCurrentLookup(state.query())) return show(state, current, false, events);
        if (OrderSearchRules.ambiguousStatus(state.query())) {
            return answer("未发货涉及待付款、已付款和处理中，请明确要查询的状态。");
        }
        // 页面传来的订单号先按登录客户校验归属，再作为「当前订单」提示给模型。
        if (current != null) orders.get(current, state.principal().requireCustomerId());
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var selectedProducts = confirmedProducts(state);
        OrderCommand command = null;
        try {
            // 明确的订单号和序号在上面已处理。这里用近期对话和候选帮助模型理解剩下的自然语言。
            command = ai.requestOrderTool(
                            state.query(),
                            today,
                            current != null || !batch.isEmpty(),
                            pending == null ? List.of() : pending.items(),
                            state.promptContext(),
                            !selectedProducts.isEmpty())
                    .orElse(null);
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            log.debug("Order tool planning degraded ({})", failure.getClass().getSimpleName());
        }
        // 工具关闭、调用失败或计划不可用时，先尝试本地规则。
        // 只有用户明确要求看订单列表，才接受没有筛选条件的搜索计划。
        if (command == null
                || (command instanceof OrderCommand.Search search
                        && search.filters().equals(new OrderModels.Search(null, null, null, null))
                        && search.productMentions().isEmpty()
                        && !search.useCurrentProducts()
                        && !OrderSearchRules.listsOrders(state.query()))) {
            OrderModels.Search fallback = OrderSearchRules.search(state.query(), today);
            command = fallback == null ? new OrderCommand.AskUser() : new OrderCommand.Search(fallback);
            log.debug("Order tool source=rules command={}", command.getClass().getSimpleName());
        } else {
            log.debug("Order tool source=model command={}", command.getClass().getSimpleName());
        }
        return switch (command) {
            case OrderCommand.Search search -> searchProducts(state, search, selectedProducts, cancel, events);
            case OrderCommand.ReadCurrent ignored -> {
                // 取消请求有本地规则能识别的新条件时，按新条件搜索，避免沿用上一笔订单。
                var explicitFilters = cancel ? OrderSearchRules.search(state.query(), today) : null;
                if (explicitFilters != null) yield search(state, explicitFilters, true, Set.of(), events);
                if (!batch.isEmpty()) {
                    yield cancel ? answer("请逐笔选择需要取消的订单。") : showMany(state, batch, events);
                }
                yield current == null ? ask(pending, events) : show(state, current, cancel, events);
            }
            case OrderCommand.SelectCandidate selected -> {
                // 序号只对发给模型的那组候选有效。模型推断的选择仅用于读单。
                // 提交前会校验这一组候选仍是当前版本。
                yield choose(state, pending, selected.index(), false, events);
            }
            case OrderCommand.ReadCandidates read -> {
                var candidates = pending;
                if (cancel) yield answer("请逐笔选择需要取消的订单。");
                if (candidates == null
                        || read.indices().size() < 2
                        || read.indices().stream()
                                .anyMatch(index ->
                                        index < 1 || index > candidates.items().size())) {
                    yield ask(candidates, events);
                }
                yield showMany(
                        state,
                        read.indices().stream()
                                .distinct()
                                .map(index -> candidates.items().get(index - 1).orderNo())
                                .toList(),
                        events);
            }
            case OrderCommand.AskUser ignored -> ask(pending, events);
        };
    }

    private List<ChatModels.ComparisonProduct> confirmedProducts(ServiceFlowState state) {
        var comparison = state.conversation().comparison();
        if (comparison == null) return List.of();
        return comparison.targets().stream()
                .filter(target -> target.confirmed() != null)
                .map(ChatModels.ComparisonTarget::confirmed)
                .toList();
    }

    private CustomerWorkflow.Result searchProducts(
            ServiceFlowState state,
            OrderCommand.Search plan,
            List<ChatModels.ComparisonProduct> currentProducts,
            boolean cancel,
            BiConsumer<String, Object> events) {
        if (plan.useCurrentProducts() && currentProducts.isEmpty()) {
            return answer("请先确认当前清单中的商品，我再按这些商品查询订单。");
        }
        var productsById = new LinkedHashMap<Long, String>();
        if (plan.useCurrentProducts()) currentProducts.forEach(item -> productsById.put(item.id(), item.sku()));
        for (String term : plan.productMentions()) {
            var result = products.resolveComparisonTarget(new ProductTarget(ProductReference.NEW, term), null, true);
            if (!result.resolved()) return answer("请提供「" + term + "」的完整型号或 SKU，再查询对应的订单。");
            var confirmed = result.products().getFirst();
            productsById.put(confirmed.id(), confirmed.sku());
        }
        if (productsById.size() > 10) return answer("请将查询的商品缩小到 10 款以内。");
        boolean multipleProducts = plan.useCurrentProducts() || productsById.size() > 1;
        if (multipleProducts && cancel) return answer("请明确选择要取消的一笔订单。");
        return search(
                state,
                plan.filters().withProducts(List.copyOf(productsById.keySet())),
                cancel,
                new LinkedHashSet<>(productsById.values()),
                events);
    }

    private CustomerWorkflow.Result search(
            ServiceFlowState state,
            OrderModels.Search filters,
            boolean cancellation,
            Set<String> matchingSkus,
            BiConsumer<String, Object> events) {
        // 筛选条件可以来自模型。订单归属始终由当前登录的客户身份限定。
        OrderModels.Page found = orders.search(state.principal().requireCustomerId(), filters, null, 10);
        var matchingNames = found.items().stream()
                .flatMap(order -> order.items().stream())
                .filter(item -> matchingSkus.contains(item.sku()))
                .map(OrderModels.Item::productName)
                .distinct()
                .toList();
        String matched = matchingNames.isEmpty() ? "" : " 本页订单匹配的商品有" + String.join("、", matchingNames) + "。";
        if (found.items().size() == 1 && found.nextCursor() == null) {
            var details = show(state, found.items().getFirst().orderNo(), cancellation, events);
            return matched.isEmpty() ? details : answer(details.answer() + matched);
        }
        var candidates = new OrderCandidates(
                UUID.randomUUID().toString(), found.items(), found.nextCursor() != null, cancellation);
        events.accept(ChatModels.ORDER_STATE, found.items().isEmpty() ? null : candidates);
        events.accept("order_selection_required", candidates);
        if (found.items().isEmpty()) return answer("没有找到符合条件的本人订单，请检查商品名称或下单日期，也可以在“我的订单”中查看。");
        return answer((found.nextCursor() == null
                        ? "找到多笔符合条件的订单，请点击要处理的订单，或回复“第一笔”“第二笔”。"
                        : "符合条件的订单较多，先展示最近的10笔。请选择其中一笔，或补充商品名称、日期缩小范围。")
                + matched);
    }

    private CustomerWorkflow.Result choose(
            ServiceFlowState state,
            OrderCandidates pending,
            Integer index,
            boolean cancel,
            BiConsumer<String, Object> events) {
        if (pending == null
                || index == null
                || index < 1
                || index > pending.items().size()) return ask(pending, events);
        return show(state, pending.items().get(index - 1).orderNo(), cancel, events);
    }

    private CustomerWorkflow.Result ask(OrderCandidates pending, BiConsumer<String, Object> events) {
        if (pending != null) {
            events.accept("order_selection_required", pending);
            return answer("还不能确定您指的是哪一笔，请点击订单卡片或回复对应序号。");
        }
        return answer("请告诉我订单号、商品名称或下单日期，也可以从“我的订单”选择一笔后咨询。");
    }

    private CustomerWorkflow.Result showMany(
            ServiceFlowState state, List<String> orderNumbers, BiConsumer<String, Object> events) {
        if (orderNumbers.size() < 2 || orderNumbers.size() > 10) return answer("请明确提供 2 到 10 笔要查看的订单。");
        long owner = state.principal().requireCustomerId();
        // 所有编号都查过归属后才发布列表。多订单请求只读，不生成取消动作。
        var views =
                orderNumbers.stream().map(number -> orders.get(number, owner)).toList();
        events.accept(ChatModels.ORDER_STATE, views);
        events.accept("orders", views);
        return answer("已查到 " + views.size() + " 笔本人订单的最新状态和物流。");
    }

    private CustomerWorkflow.Result show(
            ServiceFlowState state, String orderNo, boolean cancel, BiConsumer<String, Object> events) {
        long customerId = state.principal().requireCustomerId();
        OrderModels.OrderView order = orders.get(orderNo, customerId);
        boolean canCancel = cancel && orders.canCancel(orderNo, customerId);
        // 这里只创建待确认动作。实际取消要等用户提交确认，再由决定接口校验并执行。
        String actionId = canCancel
                ? actions.prepare(
                        new ChatActionModels.Pending(
                                "CANCEL_ORDER",
                                state.principal().subject(),
                                customerId,
                                state.sessionId(),
                                orderNo,
                                state.query()),
                        state.clientRequestId())
                : null;
        events.accept(ChatModels.ORDER_STATE, order);
        events.accept("order", order);
        if (cancel) {
            if (!canCancel) return answer("该订单已发货或结束，不能直接取消；可以咨询退货政策。");
            String purchase = order.items().isEmpty()
                    ? "该订单"
                    : order.items().getFirst().productName()
                            + (order.items().size() > 1 ? "等" + order.items().size() + "种商品" : "");
            events.accept(
                    "action_required",
                    Map.of(
                            "actionId",
                            actionId,
                            "actionType",
                            "CANCEL_ORDER",
                            "orderNo",
                            orderNo,
                            "message",
                            "确认取消" + purchase + "（订单 " + orderNo + "，¥" + order.totalAmount() + "）吗？"));
            return answer("订单当前可以取消，请在确认卡片中二次确认。");
        }
        String refund = order.payment() == null ? "暂无" : order.payment().refundStatus();
        String shipment =
                order.shipment().isEmpty() ? "暂无" : order.shipment().getFirst().description();
        String progress = order.refund() != null && order.refund().failureReason() != null
                ? "退款处理说明：" + order.refund().failureReason() + "。"
                : "";
        if (order.refundReview() != null) {
            var review = order.refundReview();
            progress += "人工核验工单 " + review.publicId() + "，" + review.progress() + "。";
            if (review.customerMessage() != null) progress += "客服回复：" + review.customerMessage() + "。";
        }
        if (order.returnRequest() != null) {
            var application = order.returnRequest();
            String stage =
                    switch (application.status()) {
                        case "REQUESTED" -> "等待客服审核";
                        case "APPROVED" -> "审核通过，请按指引退回商品";
                        case "REJECTED" -> "审核未通过";
                        case "RECEIVED" -> switch (application.refundStatus() == null
                                ? ""
                                : application.refundStatus()) {
                            case "SUCCEEDED" -> "退货退款已完成";
                            case "FAILED" -> "商家已收到退货，退款失败，等待客服处理";
                            default -> "商家已收到退货，退款处理中";
                        };
                        default -> application.status();
                    };
            progress += "退货单 " + application.publicId() + "，" + stage + "。";
            if (application.reviewNote() != null) progress += "审核说明：" + application.reviewNote() + "。";
        } else if ("DELIVERED".equals(order.status()) && state.query().contains("退货")) {
            progress += "请在订单详情填写退货原因并提交申请，客服审核后会提供退回指引。";
        }
        return answer("订单 " + orderNo + " 当前状态为 " + order.status() + "，退款状态为 " + refund + "，最新物流：" + shipment + "。"
                + progress);
    }

    static boolean wantsCancellation(String query) {
        return OrderCancellationIntent.requested(query);
    }

    private CustomerWorkflow.Result answer(String text) {
        return new CustomerWorkflow.Result(text, List.of());
    }

    private CustomerWorkflow.Result unavailable() {
        return answer("订单服务暂时不可用，请稍后重试。");
    }
}
