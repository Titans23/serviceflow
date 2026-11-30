package com.serviceflow.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.ai.AiGateway.OrderCommand;
import com.serviceflow.model.OrderModels;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.openai.api.OpenAiApi.FunctionTool;

final class OrderTools {
    private static final Set<String> SEARCH_FIELDS =
            Set.of("keyword", "status", "fromDate", "toDate", "period", "productMentions", "useCurrentProducts");

    // 随订单规划请求发给模型的工具列表，描述每种查单方式和它能接收的参数。
    static final List<FunctionTool> DEFINITIONS = List.of(
            tool(
                    "search_orders",
                    "用户要求列出订单或给了新的商品、下单日期、订单状态筛选条件。",
                    """
                    {"type":"object","additionalProperties":false,"properties":{
                      "keyword":{"type":"string","maxLength":80,"description":"从用户原文摘录一个商品名、型号、SKU或类别，不含修饰词"},
                      "status":{"type":"string","enum":[%s]},
                      "fromDate":{"type":"string","format":"date","description":"按传入的北京时间 today 解析起始日，包含该日"},
                      "toDate":{"type":"string","format":"date","description":"结束日，包含该日"},
                      "period":{"type":"string","enum":["PREVIOUS_MONTH"],"description":"上个自然月。使用时不传 fromDate、toDate"},
                      "productMentions":{"type":"array","maxItems":10,"items":{"type":"string","maxLength":120},
                        "description":"从本轮原文逐字摘录指定的商品型号、名称或 SKU"},
                      "useCurrentProducts":{"type":"boolean","description":"按当前清单已确认商品查询"}
                    }}
                    """
                            .formatted(String.join(
                                    ",",
                                    OrderModels.STATUSES.stream()
                                            .sorted()
                                            .map(status -> "\"" + status + "\"")
                                            .toList()))),
            tool(
                    "read_order_candidates",
                    "只查询当前候选中明确指代的多笔订单。按用户提到的顺序列序号。",
                    """
                    {"type":"object","additionalProperties":false,"properties":{"indices":{"type":"array",
                     "minItems":2,"maxItems":10,"uniqueItems":true,"items":{"type":"integer","minimum":1}}},
                     "required":["indices"]}
                    """),
            tool(
                    "read_current_order",
                    "仅当明确指代当前订单、存在当前订单且没有新筛选条件时读取当前订单。",
                    """
                    {"type":"object","additionalProperties":false,"properties":{}}
                    """),
            tool(
                    "select_order_candidate",
                    "仅当用户明确指向当前候选中的唯一一笔时选择。",
                    """
                    {"type":"object","additionalProperties":false,"properties":{"index":{"type":"integer","minimum":1}},
                     "required":["index"]}
                    """),
            tool(
                    "ask_order_clarification",
                    "无法确定订单、条件不完整或状态可能对应多个枚举时，请用户澄清。",
                    """
                    {"type":"object","additionalProperties":false,"properties":{}}
                    """));

    private OrderTools() {}

    static OrderCommand parse(
            ObjectMapper mapper,
            ToolCall call,
            String message,
            List<OrderModels.Summary> candidates,
            LocalDate today,
            boolean hasProductCollection)
            throws JsonProcessingException {
        // 模型按工具定义生成参数。Java 再检查字段、类型和候选范围，转换成业务命令。
        JsonNode arguments = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .readTree(call.arguments());
        if (!arguments.isObject() || !"function".equals(call.type())) throw invalid();
        return switch (call.name()) {
            case "search_orders" -> search(arguments, message, today, hasProductCollection);
            case "read_current_order" -> {
                if (!arguments.isEmpty()) throw invalid();
                yield new OrderCommand.ReadCurrent();
            }
            case "select_order_candidate" -> {
                var index = arguments.path("index");
                if (arguments.size() != 1
                        || !index.isIntegralNumber()
                        || !index.canConvertToInt()
                        || index.intValue() < 1
                        || index.intValue() > candidates.size()) throw invalid();
                yield new OrderCommand.SelectCandidate(index.intValue());
            }
            case "read_order_candidates" -> {
                var indices = arguments.path("indices");
                if (arguments.size() != 1 || !indices.isArray() || indices.size() < 2 || indices.size() > 10)
                    throw invalid();
                Set<Integer> unique = new LinkedHashSet<>();
                for (var index : indices) {
                    if (!index.isIntegralNumber()
                            || !index.canConvertToInt()
                            || index.intValue() < 1
                            || index.intValue() > candidates.size()
                            || !unique.add(index.intValue())) throw invalid();
                }
                yield new OrderCommand.ReadCandidates(List.copyOf(unique));
            }
            case "ask_order_clarification" -> {
                if (!arguments.isEmpty()) throw invalid();
                yield new OrderCommand.AskUser();
            }
            default -> throw invalid();
        };
    }

    private static OrderCommand search(
            JsonNode arguments, String message, LocalDate today, boolean hasProductCollection) {
        var names = arguments.fieldNames();
        while (names.hasNext()) {
            if (!SEARCH_FIELDS.contains(names.next())) throw invalid();
        }
        // 本轮的商品关键词和后面逐个解析的商品名称，都要能在用户原话里找到。
        String keyword = text(arguments, "keyword");
        String status = text(arguments, "status");
        if ((keyword != null && (keyword.length() > 80 || !message.contains(keyword)))
                || (status != null && !OrderModels.STATUSES.contains(status))) throw invalid();
        LocalDate from = date(arguments, "fromDate");
        LocalDate to = date(arguments, "toDate");
        if (from != null && to != null && from.isAfter(to)) throw invalid();
        var filters = new OrderModels.Search(keyword, status, from, to);
        String period = text(arguments, "period");
        if (period != null) {
            // 模型只传「上个月」的标记，Java 用传入的北京时间日期计算整月范围。
            if (!"PREVIOUS_MONTH".equals(period) || from != null || to != null) throw invalid();
            filters = filters.duringPreviousMonth(today);
        }
        JsonNode useCurrent = arguments.path("useCurrentProducts");
        if ((!useCurrent.isMissingNode() && !useCurrent.isBoolean())
                || (useCurrent.asBoolean() && !hasProductCollection)) throw invalid();
        var mentions = new ArrayList<String>();
        var supplied = arguments.path("productMentions");
        if (!supplied.isMissingNode()) {
            if (!supplied.isArray() || supplied.size() > 10) throw invalid();
            for (JsonNode term : supplied) {
                if (!term.isTextual()
                        || term.textValue().isBlank()
                        || term.textValue().length() > 120
                        || !message.contains(term.textValue())) throw invalid();
                mentions.add(term.textValue());
            }
        }
        return new OrderCommand.Search(filters, List.copyOf(mentions), useCurrent.asBoolean());
    }

    private static String text(JsonNode arguments, String name) {
        JsonNode value = arguments.path(name);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue().strip();
    }

    private static LocalDate date(JsonNode arguments, String name) {
        String value = text(arguments, name);
        if (value == null) return null;
        var date = LocalDate.parse(value);
        if (date.getYear() < 2000 || date.getYear() > 2100) throw invalid();
        return date;
    }

    private static FunctionTool tool(String name, String description, String schema) {
        return new FunctionTool(new FunctionTool.Function(description, name, schema));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid order tool arguments");
    }
}
